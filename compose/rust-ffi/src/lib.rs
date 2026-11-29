mod playback_storage;
#[cfg(test)]
mod playback_tests;

use playback_storage::{archive_queue, default_smart_rules, imported_lrc, read_json, valid_equalizer, valid_output, validate_lyrics, write_json, AudioPreferences, PersonalLyrics, SavedQueue, SmartRule};
use pm_engine::app::{App, AppOptions, RadioSource};
use pm_engine::audio::processing::AudioSettings;
use pm_engine::audio::{output_devices, CpalSink, Sink};
use pm_engine::lyrics::Lyrics;
use pm_engine::queue::Repeat;
use pm_engine::taste::Taste;
use pm_engine::store::SecretStore;
#[cfg(any(target_os = "android", test))]
use pm_engine::store::MemoryStore;
#[cfg(not(any(target_os = "android", test)))]
use pm_engine::store::KeyringStore;
use pm_engine::vk::{Album, Playlist, Session, Track, VkClient};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

struct Engine {
    app: App,
    events: Arc<Mutex<VecDeque<String>>>,
    output_device: Arc<Mutex<Option<String>>>,
    audio: AudioPreferences,
    data_dir: PathBuf,
}

type Shared = Mutex<Engine>;

#[derive(Deserialize)]
#[serde(tag = "command", rename_all = "snake_case")]
enum Command {
    PlayTracks { tracks: Vec<Track>, index: usize },
    PlayRadio { source: RadioSource, tracks: Vec<Track>, index: usize, next_offset: Option<u32> },
    Toggle,
    Next,
    Previous,
    Seek { seconds: f64 },
    SetVolume { volume: f32 },
    Jump { index: usize },
    PlayerState,
    QueueSnapshot,
    QueueHistory,
    RestoreQueue { id: String },
    PlayNext { track: Track },
    PlayLast { track: Track },
    MoveUpcoming { from: usize, to: usize },
    RemoveFromQueue { index: usize },
    ClearUpcoming,
    SignIn { session: Session },
    SignOut,
    SessionState,
    Library { offset: u32, count: u32 },
    Search { query: String, offset: u32, count: u32 },
    CatalogMixes,
    StreamMix { mix_id: String, options: Option<String>, offset: u32 },
    Recommendations,
    Playlists { offset: u32, count: u32 },
    PlaylistTracks { playlist: Playlist, offset: u32, count: u32 },
    CreatePlaylist { title: String, description: String, hidden: Option<bool> },
    EditPlaylist { playlist: Playlist, title: String, description: String },
    DeletePlaylist { playlist: Playlist },
    AddToPlaylist { playlist: Playlist, track: Track },
    RemoveFromPlaylist { playlist: Playlist, track: Track },
    FollowedAlbums { offset: u32, count: u32 },
    SearchAlbums { query: String, offset: u32, count: u32 },
    AlbumTracks { album: Album, offset: u32, count: u32 },
    FollowAlbum { album: Album, follow: bool },
    SearchArtists { query: String, offset: u32, count: u32 },
    ArtistTracks { id: String, offset: u32, count: u32 },
    ArtistAlbums { id: String, offset: u32, count: u32 },
    Friends { offset: u32, count: u32 },
    FriendTracks { id: i64, offset: u32, count: u32 },
    FriendPlaylists { id: i64, offset: u32, count: u32 },
    ListeningHistory,
    MonthPlays,
    SmartRules,
    SaveSmartRules { rules: Vec<SmartRule> },
    TastePreferences,
    SetTaste { preferences: Taste },
    RemoveListeningHistory { track_id: String },
    ClearListeningHistory,
    ListeningStats { scope: String, choice: Option<String> },
    ResetListeningStats,
    SetUtcOffset { minutes: i32 },
    NewReleases,
    Downloads,
    LocalAudio,
    ImportLocalAudio { path: PathBuf, name: String },
    Download { track: Track },
    RemoveDownload { track_id: String },
    Lyrics { track: Track },
    LyricsVersions { track: Track },
    PersonalLyrics { track: Track },
    SetLyricsOffset { track: Track, offset: f64 },
    SaveLyricsVersion { track: Track, lyrics: Lyrics },
    ImportLyrics { track: Track, raw: String },
    ResetPersonalLyrics { track: Track },
    AddToLibrary { track: Track },
    RemoveFromLibrary { track: Track },
    SetShuffle { on: bool },
    SetRepeat { repeat: Repeat },
    Equalizer,
    SetEqualizer { gains: Option<[f32; 10]> },
    SleepTimer,
    SetSleepTimer { seconds: Option<u64>, end_of_track: bool },
    SetVisualizer { on: bool },
    AudioPreferences,
    SetTransitions { prefetch: bool, gapless: bool, crossfade_seconds: f64 },
    SetNormalization { on: bool },
    SetPlaybackPreferences { high_quality: Option<bool>, advance_on_error: Option<bool> },
    SetAudioProcessing { settings: AudioSettings },
    OutputDevices,
    SetOutputDevice { name: Option<String> },
}

fn new_engine() -> Box<Shared> {
    new_engine_with_data_dir(None)
}

fn new_engine_with_data_dir(data_dir: Option<PathBuf>) -> Box<Shared> {
    let events = Arc::new(Mutex::new(VecDeque::new()));
    let event_sink = events.clone();
    #[cfg(not(any(target_os = "android", test)))]
    let store: Box<dyn SecretStore> = Box::new(KeyringStore::new("PrivateMusicDesktop"));
    #[cfg(any(target_os = "android", test))]
    let store: Box<dyn SecretStore> = Box::<MemoryStore>::default();
    let data_dir = data_dir
        .or_else(|| std::env::var_os("PM_DATA_DIR").map(PathBuf::from))
        .or_else(|| std::env::var_os("APPDATA").map(|path| PathBuf::from(path).join("PrivateMusicDesktop")))
        .or_else(|| std::env::var_os("HOME").map(|path| PathBuf::from(path).join(".local/share/private-music")))
        .unwrap_or_else(|| std::env::temp_dir().join("private-music"));
    let audio = AudioPreferences::load(&data_dir.join("audio-preferences.json"));
    let output_device = Arc::new(Mutex::new(audio.output_device.clone()));
    let device_for_sink = output_device.clone();
    let app = App::new(
        VkClient::new().expect("built-in VK endpoint"),
        move || {
            let name = device_for_sink.lock().unwrap_or_else(|poison| poison.into_inner()).clone();
            CpalSink::open(name.as_deref()).map(|sink| Box::new(sink) as Box<dyn Sink>)
        },
        store,
        move |event| {
            if let Ok(raw) = serde_json::to_string(&event) {
                event_sink.lock().unwrap_or_else(|poison| poison.into_inner()).push_back(raw);
            }
        },
        AppOptions {
            offline_dir: Some(data_dir.join("downloads")),
            history_dir: Some(data_dir.join("history")),
            watch_network: false,
            ..AppOptions::default()
        },
    );
    let controller = app.controller();
    controller.set_transitions(audio.prefetch, audio.prefetch && audio.gapless,
        if audio.prefetch { audio.crossfade_seconds } else { 0.0 });
    controller.set_normalization(audio.normalization);
    controller.set_high_quality(audio.high_quality);
    controller.set_advance_on_error(audio.advance_on_error);
    controller.set_audio_processing(audio.processing);
    controller.set_equalizer(audio.equalizer);
    let engine = Engine { app, events, output_device, audio, data_dir };
    engine.apply_stored_taste();
    Box::new(Mutex::new(engine))
}

impl Engine {
    fn queue_scope(&self) -> Option<String> {
        match self.app.controller().session() {
            None => Some("offline".to_owned()),
            Some(session) => session.user_id.filter(|id| *id > 0).map(|id| format!("vk-{id}")),
        }
    }

    fn account_file(&self, name: &str) -> Result<PathBuf, String> {
        let scope = self.queue_scope().ok_or_else(|| "Профиль ещё не загружен.".to_owned())?;
        Ok(self.data_dir.join(format!("{name}-{scope}.json")))
    }

    fn taste(&self) -> Result<Taste, String> {
        read_json(&self.account_file("taste")?).map_err(|error| format!("Не удалось открыть предпочтения: {error}"))
    }

    fn apply_stored_taste(&self) {
        if let Ok(taste) = self.taste() {
            let _ = self.app.controller().set_taste(taste);
        }
    }

    fn lyrics_path(&self, track: &Track) -> Result<PathBuf, String> {
        let scope = self.queue_scope().ok_or_else(|| "Профиль ещё не загружен.".to_owned())?;
        Ok(self.data_dir.join("personal-lyrics").join(scope).join(format!("{}.json", track.id())))
    }

    fn read_personal_lyrics(&self, track: &Track) -> Result<PersonalLyrics, String> {
        let Some(_) = self.queue_scope() else { return Ok(PersonalLyrics::default()) };
        read_json(&self.lyrics_path(track)?).map_err(|error| format!("Не удалось открыть личный текст: {error}"))
    }

    fn save_personal_lyrics(&self, track: &Track, value: PersonalLyrics) -> Result<Value, String> {
        write_json(&self.lyrics_path(track)?, &value)
            .map_err(|error| format!("Не удалось сохранить личный текст: {error}"))?;
        Ok(json!(value))
    }

    fn history_path(&self, scope: &str) -> PathBuf {
        self.data_dir.join(format!("queue-history-{scope}.json"))
    }

    fn queue_history(&self) -> Result<Vec<Value>, String> {
        let Some(scope) = self.queue_scope() else { return Ok(Vec::new()) };
        let entries: Vec<SavedQueue> = read_json(&self.history_path(&scope))
            .map_err(|error| format!("Не удалось открыть историю очередей: {error}"))?;
        Ok(entries.iter().filter_map(|entry| entry.summary(&scope)).take(10).collect())
    }

    fn restore_queue(&self, id: &str) -> Result<(), String> {
        let scope = self.queue_scope().ok_or_else(|| "Профиль ещё не загружен.".to_owned())?;
        let entries: Vec<SavedQueue> = read_json(&self.history_path(&scope))
            .map_err(|error| format!("Не удалось открыть историю очередей: {error}"))?;
        let entry = entries.into_iter().find(|entry| entry.id(&scope) == id)
            .ok_or_else(|| "Эта очередь уже недоступна.".to_owned())?;
        self.edit_queue(|| self.app.restore_queue_checkpoint(entry.checkpoint).map_err(|error| error.to_string()))
    }

    fn edit_queue(&self, edit: impl FnOnce() -> Result<(), String>) -> Result<(), String> {
        let previous = self.queue_scope().and_then(|scope| {
            self.app.controller().queue_checkpoint().map(|checkpoint| (scope, checkpoint))
        });
        edit()?;
        if let Some((scope, checkpoint)) = previous {
            if let Err(error) = archive_queue(&self.history_path(&scope), checkpoint) {
                let event = json!({
                    "type": "error",
                    "message": format!("Не удалось сохранить историю очередей: {error}"),
                });
                self.events.lock().unwrap_or_else(|poison| poison.into_inner()).push_back(event.to_string());
            }
        }
        Ok(())
    }

    fn update_audio(&mut self, next: AudioPreferences) -> Result<(), String> {
        if self.audio == next {
            return Ok(());
        }
        write_json(&self.data_dir.join("audio-preferences.json"), &next)
            .map_err(|error| format!("Не удалось сохранить настройки звука: {error}"))?;
        let controller = self.app.controller();
        if (self.audio.prefetch, self.audio.gapless, self.audio.crossfade_seconds)
            != (next.prefetch, next.gapless, next.crossfade_seconds)
        {
            controller.set_transitions(next.prefetch, next.prefetch && next.gapless,
                if next.prefetch { next.crossfade_seconds } else { 0.0 });
        }
        if self.audio.normalization != next.normalization {
            controller.set_normalization(next.normalization);
        }
        if self.audio.high_quality != next.high_quality {
            controller.set_high_quality(next.high_quality);
        }
        if self.audio.advance_on_error != next.advance_on_error {
            controller.set_advance_on_error(next.advance_on_error);
        }
        if self.audio.processing != next.processing {
            controller.set_audio_processing(next.processing);
        }
        if self.audio.equalizer != next.equalizer {
            controller.set_equalizer(next.equalizer);
        }
        if self.audio.output_device != next.output_device {
            *self.output_device.lock().unwrap_or_else(|poison| poison.into_inner()) = next.output_device.clone();
            controller.reopen_output();
        }
        self.audio = next;
        Ok(())
    }
}

fn encode_result<T: serde::Serialize>(value: pm_engine::Result<T>) -> Result<Value, String> {
    let value = value.map_err(|error| error.to_string())?;
    serde_json::to_value(value).map_err(|error| error.to_string())
}

fn command(engine: &mut Engine, raw: &str) -> String {
    let result = (|| -> Result<Value, String> {
        let command: Command = serde_json::from_str(raw).map_err(|error| error.to_string())?;
        let app = &engine.app;
        let controller = app.controller();
        match command {
            Command::PlayTracks { tracks, index } => engine.edit_queue(|| {
                controller.play_tracks(tracks, index);
                Ok(())
            })?,
            Command::PlayRadio { source, tracks, index, next_offset } => engine.edit_queue(|| {
                app.play_radio_from(source, tracks, index, next_offset).map_err(|error| error.to_string())
            })?,
            Command::Toggle => controller.toggle(),
            Command::Next => controller.next(),
            Command::Previous => controller.previous(),
            Command::Seek { seconds } => controller.seek(seconds),
            Command::SetVolume { volume } => controller.set_volume(volume),
            Command::Jump { index } => controller.jump(index),
            Command::PlayerState => return serde_json::to_value(controller.state()).map_err(|error| error.to_string()),
            Command::QueueSnapshot => return serde_json::to_value(controller.queue_snapshot()).map_err(|error| error.to_string()),
            Command::QueueHistory => return engine.queue_history().map(Value::Array),
            Command::RestoreQueue { id } => engine.restore_queue(&id)?,
            Command::PlayNext { track } => controller.play_next(track),
            Command::PlayLast { track } => controller.play_last(track),
            Command::MoveUpcoming { from, to } => engine.edit_queue(|| {
                controller.move_upcoming(from, to);
                Ok(())
            })?,
            Command::RemoveFromQueue { index } => engine.edit_queue(|| {
                controller.remove_from_queue(index);
                Ok(())
            })?,
            Command::ClearUpcoming => engine.edit_queue(|| {
                controller.clear_upcoming();
                Ok(())
            })?,
            Command::SignIn { session } => {
                app.sign_in(session);
                engine.apply_stored_taste();
            }
            Command::SignOut => engine.edit_queue(|| {
                app.sign_out();
                Ok(())
            })?,
            Command::SessionState => {
                let session = controller.session();
                if let Some(session) = session {
                    if app.profile().is_ok() && session.user_id.is_none() {
                        engine.apply_stored_taste();
                    }
                }
                return Ok(json!(app.session_state()));
            }
            Command::Library { offset, count } => return serde_json::to_value(app.library(offset, count).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::Search { query, offset, count } => return serde_json::to_value(app.search(&query, offset, count).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::CatalogMixes => return serde_json::to_value(app.catalog_mixes().map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::StreamMix { mix_id, options, offset } => return serde_json::to_value(app.stream_mix_at(&mix_id, options.as_deref(), offset).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::Recommendations => return serde_json::to_value(app.recommendations().map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::Playlists { offset, count } => return encode_result(app.playlists(offset, count)),
            Command::PlaylistTracks { playlist, offset, count } => return encode_result(app.playlist_tracks(&playlist, offset, count)),
            Command::CreatePlaylist { title, description, hidden } => return encode_result(app.create_playlist_with_discovery(&title, &description, hidden)),
            Command::EditPlaylist { playlist, title, description } => return encode_result(app.edit_playlist(&playlist, &title, &description)),
            Command::DeletePlaylist { playlist } => return encode_result(app.delete_playlist(&playlist)),
            Command::AddToPlaylist { playlist, track } => return encode_result(app.add_to_playlist(&playlist, &track)),
            Command::RemoveFromPlaylist { playlist, track } => return encode_result(app.remove_from_playlist(&playlist, &track)),
            Command::FollowedAlbums { offset, count } => return encode_result(app.followed_albums(offset, count)),
            Command::SearchAlbums { query, offset, count } => return encode_result(app.search_albums(&query, offset, count)),
            Command::AlbumTracks { album, offset, count } => return encode_result(app.album_tracks(&album, offset, count)),
            Command::FollowAlbum { album, follow } => return encode_result(app.follow_album(&album, follow)),
            Command::SearchArtists { query, offset, count } => return encode_result(app.search_artists(&query, offset, count)),
            Command::ArtistTracks { id, offset, count } => return encode_result(app.artist_tracks(&id, offset, count)),
            Command::ArtistAlbums { id, offset, count } => return encode_result(app.artist_albums(&id, offset, count)),
            Command::Friends { offset, count } => return encode_result(app.friends(offset, count)),
            Command::FriendTracks { id, offset, count } => return encode_result(app.friend_tracks(id, offset, count)),
            Command::FriendPlaylists { id, offset, count } => return encode_result(app.friend_playlists(id, offset, count)),
            Command::ListeningHistory => return Ok(json!(app.history())),
            Command::MonthPlays => return Ok(json!(app.month_plays())),
            Command::SmartRules => {
                let rules: Option<Vec<SmartRule>> = read_json(&engine.account_file("smart-rules")?)
                    .map_err(|error| format!("Не удалось открыть правила: {error}"))?;
                return Ok(json!(rules.unwrap_or_else(default_smart_rules)));
            }
            Command::SaveSmartRules { rules } => {
                let mut ids = std::collections::HashSet::new();
                if rules.len() > 100 || !rules.iter().all(|rule| rule.valid() && ids.insert(&rule.id)) {
                    return Err("Некорректные правила умных плейлистов.".to_owned());
                }
                write_json(&engine.account_file("smart-rules")?, &rules)
                    .map_err(|error| format!("Не удалось сохранить правила: {error}"))?;
            }
            Command::TastePreferences => return engine.taste().map(|taste| json!(taste)),
            Command::SetTaste { preferences } => {
                preferences.validate().map_err(|error| error.to_string())?;
                write_json(&engine.account_file("taste")?, &preferences)
                    .map_err(|error| format!("Не удалось сохранить предпочтения: {error}"))?;
                return encode_result(controller.set_taste(preferences));
            }
            Command::RemoveListeningHistory { track_id } => {
                let removed = app.history_remove(&track_id).map_err(|error| error.to_string())?;
                app.flush_history();
                return Ok(json!(removed));
            }
            Command::ClearListeningHistory => {
                app.history_clear();
                app.flush_history();
            }
            Command::ListeningStats { scope, choice } => return encode_result(app.listening_stats(&scope, choice.as_deref())),
            Command::ResetListeningStats => {
                app.reset_listening_stats();
                app.flush_history();
            }
            Command::SetUtcOffset { minutes } => return encode_result(app.set_utc_offset(minutes)),
            Command::NewReleases => return serde_json::to_value(app.new_releases().map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::Downloads => return serde_json::to_value(app.downloads()).map_err(|error| error.to_string()),
            Command::LocalAudio => return Ok(json!(app.local_audio())),
            Command::ImportLocalAudio { path, name } => return encode_result(app.import_local_audio(&path, &name)),
            Command::Download { track } => return serde_json::to_value(app.download(&track).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::RemoveDownload { track_id } => return serde_json::to_value(app.remove_download(&track_id).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::Lyrics { track } => return serde_json::to_value(app.lyrics(&track).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::LyricsVersions { track } => return encode_result(app.lyrics_versions(&track)),
            Command::PersonalLyrics { track } => return engine.read_personal_lyrics(&track).map(|entry| json!(entry)),
            Command::SetLyricsOffset { track, offset } => {
                if !(-30.0..=30.0).contains(&offset) {
                    return Err("Допустимый сдвиг текста от −30 до +30 секунд.".to_owned());
                }
                let mut entry = engine.read_personal_lyrics(&track)?;
                entry.offset = offset;
                return engine.save_personal_lyrics(&track, entry);
            }
            Command::SaveLyricsVersion { track, lyrics } => {
                if !validate_lyrics(&lyrics) {
                    return Err("Некорректная версия текста.".to_owned());
                }
                let mut entry = engine.read_personal_lyrics(&track)?;
                entry.lyrics = Some(lyrics);
                return engine.save_personal_lyrics(&track, entry);
            }
            Command::ImportLyrics { track, raw } => {
                let mut entry = engine.read_personal_lyrics(&track)?;
                entry.lyrics = Some(imported_lrc(&raw)?);
                return engine.save_personal_lyrics(&track, entry);
            }
            Command::ResetPersonalLyrics { track } => {
                return engine.save_personal_lyrics(&track, PersonalLyrics::default());
            }
            Command::AddToLibrary { track } => return serde_json::to_value(app.add_to_library(&track).map_err(|error| error.to_string())?).map_err(|error| error.to_string()),
            Command::RemoveFromLibrary { track } => app.remove_from_library(&track).map_err(|error| error.to_string())?,
            Command::SetShuffle { on } => controller.set_shuffle(on),
            Command::SetRepeat { repeat } => controller.set_repeat(repeat),
            Command::Equalizer => return Ok(json!(engine.audio.equalizer)),
            Command::SetEqualizer { gains } => {
                if gains.as_ref().is_some_and(|values| !valid_equalizer(values)) {
                    return Err("Допустимый уровень эквалайзера: от −12 до +12 дБ.".to_owned());
                }
                engine.update_audio(AudioPreferences { equalizer: gains, ..engine.audio.clone() })?;
            }
            Command::SleepTimer => {
                let (remaining, end_of_track) = controller.sleep_timer();
                return Ok(json!({ "remaining": remaining, "end_of_track": end_of_track }));
            }
            Command::SetSleepTimer { seconds, end_of_track } => {
                controller.set_sleep_timer(seconds, end_of_track).map_err(|error| error.to_string())?;
            }
            Command::SetVisualizer { on } => controller.set_visualizer(on),
            Command::AudioPreferences => return Ok(json!(engine.audio)),
            Command::SetTransitions { prefetch, gapless, crossfade_seconds } => {
                if !(0.0..=10.0).contains(&crossfade_seconds) {
                    return Err("Допустимая длительность перехода: от 0 до 10 секунд.".to_owned());
                }
                engine.update_audio(AudioPreferences { prefetch, gapless, crossfade_seconds, ..engine.audio.clone() })?;
            }
            Command::SetNormalization { on } => {
                engine.update_audio(AudioPreferences { normalization: on, ..engine.audio.clone() })?;
            }
            Command::SetPlaybackPreferences { high_quality, advance_on_error } => {
                engine.update_audio(AudioPreferences {
                    high_quality: high_quality.unwrap_or(engine.audio.high_quality),
                    advance_on_error: advance_on_error.unwrap_or(engine.audio.advance_on_error),
                    ..engine.audio.clone()
                })?;
            }
            Command::SetAudioProcessing { settings } => {
                if !settings.valid() {
                    return Err("Допустимое усиление: от −12 до +6 дБ, ширина стерео: от 0 до 100%.".to_owned());
                }
                engine.update_audio(AudioPreferences { processing: settings, ..engine.audio.clone() })?;
            }
            Command::OutputDevices => {
                return Ok(json!(if cfg!(target_os = "android") { Vec::new() } else { output_devices() }));
            }
            Command::SetOutputDevice { name } => {
                if cfg!(target_os = "android") {
                    return Err("На Android выводом звука управляет система.".to_owned());
                }
                if name.as_ref().is_some_and(|name| !valid_output(name) || !output_devices().contains(name)) {
                    return Err("Аудиоустройство недоступно. Обновите список.".to_owned());
                }
                engine.update_audio(AudioPreferences { output_device: name, ..engine.audio.clone() })?;
            }
        }
        Ok(Value::Null)
    })();
    match result {
        Ok(value) => value.to_string(),
        Err(error) => json!({ "error": error }).to_string(),
    }
}

fn into_c(text: String) -> *mut c_char {
    CString::new(text.replace('\0', " ")).expect("NUL was removed").into_raw()
}

unsafe fn engine_ref<'a>(pointer: *mut c_void) -> Option<&'a Shared> {
    pointer.cast::<Shared>().as_ref()
}

#[no_mangle]
pub extern "C" fn pm_engine_new() -> *mut c_void {
    Box::into_raw(new_engine()).cast()
}

#[no_mangle]
pub unsafe extern "C" fn pm_engine_free(pointer: *mut c_void) {
    if !pointer.is_null() {
        drop(Box::from_raw(pointer.cast::<Shared>()));
    }
}

#[no_mangle]
pub unsafe extern "C" fn pm_engine_command(pointer: *mut c_void, raw: *const c_char) -> *mut c_char {
    let Some(engine) = engine_ref(pointer) else { return into_c(json!({"error":"engine is closed"}).to_string()) };
    if raw.is_null() { return into_c(json!({"error":"missing command"}).to_string()) }
    let raw = CStr::from_ptr(raw).to_string_lossy();
    let result = command(&mut engine.lock().unwrap_or_else(|poison| poison.into_inner()), &raw);
    into_c(result)
}

#[no_mangle]
pub unsafe extern "C" fn pm_engine_poll_event(pointer: *mut c_void) -> *mut c_char {
    let Some(engine) = engine_ref(pointer) else { return std::ptr::null_mut() };
    let events = {
        let engine = engine.lock().unwrap_or_else(|poison| poison.into_inner());
        engine.events.clone()
    };
    let next = events.lock().unwrap_or_else(|poison| poison.into_inner()).pop_front();
    next.map_or(std::ptr::null_mut(), into_c)
}

#[no_mangle]
pub unsafe extern "C" fn pm_string_free(pointer: *mut c_char) {
    if !pointer.is_null() {
        drop(CString::from_raw(pointer));
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::{command, new_engine_with_data_dir, Shared};
    use jni::objects::{GlobalRef, JClass, JObject, JString};
    use jni::sys::{jlong, jstring};
    use jni::JNIEnv;
    use std::path::PathBuf;
    use std::sync::{Mutex, OnceLock};

    // CPAL uses this application context to query the Android audio service.
    // Keep its JNI global reference alive for the whole process.
    static APPLICATION_CONTEXT: OnceLock<GlobalRef> = OnceLock::new();

    fn pointer(engine: jlong) -> *mut super::c_void {
        engine as usize as *mut super::c_void
    }

    #[no_mangle]
    pub extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1new(
        mut env: JNIEnv,
        _class: JClass,
        context: JObject,
        data_dir: JString,
    ) -> jlong {
        APPLICATION_CONTEXT.get_or_init(|| {
            let vm = env.get_java_vm().expect("Android Java VM");
            let context = env.new_global_ref(context).expect("Android application context");
            unsafe {
                ndk_context::initialize_android_context(vm.get_java_vm_pointer().cast(), context.as_obj().as_raw().cast());
            }
            context
        });
        let path: String = env.get_string(&data_dir).expect("UTF-8 data directory").into();
        Box::into_raw(new_engine_with_data_dir(Some(PathBuf::from(path)))) as usize as jlong
    }

    #[no_mangle]
    pub unsafe extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1free(
        _env: JNIEnv,
        _class: JClass,
        engine: jlong,
    ) {
        if engine != 0 {
            drop(Box::from_raw(pointer(engine).cast::<Mutex<super::Engine>>()));
        }
    }

    #[no_mangle]
    pub unsafe extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1command(
        mut env: JNIEnv,
        _class: JClass,
        engine: jlong,
        raw: JString,
    ) -> jstring {
        let raw: String = env.get_string(&raw).expect("UTF-8 command").into();
        let engine = &*pointer(engine).cast::<Shared>();
        let result = command(&mut engine.lock().unwrap_or_else(|poison| poison.into_inner()), &raw);
        env.new_string(result).expect("UTF-8 response").into_raw()
    }

    #[no_mangle]
    pub unsafe extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1poll_1event(
        env: JNIEnv,
        _class: JClass,
        engine: jlong,
    ) -> jstring {
        let engine = &*pointer(engine).cast::<Shared>();
        let events = {
            let engine = engine.lock().unwrap_or_else(|poison| poison.into_inner());
            engine.events.clone()
        };
        let next = events.lock().unwrap_or_else(|poison| poison.into_inner()).pop_front();
        match next {
            Some(raw) => env.new_string(raw).expect("UTF-8 event").into_raw(),
            None => std::ptr::null_mut(),
        }
    }
}
