#[cfg(target_os = "android")]
mod android_store;
mod bridge;
mod playback_storage;
mod sound_presets;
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
use pm_engine::controller::UiEvent;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

struct Engine {
    app: Arc<App>,
    events: Arc<Mutex<bridge::Events>>,
    output_device: Arc<Mutex<Option<String>>>,
    audio: AudioPreferences,
    data_dir: PathBuf,
}

#[derive(Deserialize)]
#[serde(tag = "command", rename_all = "snake_case")]
enum Command {
    PlayTracks { tracks: Vec<Track>, index: usize },
    PlayRadio { source: RadioSource, tracks: Vec<Track>, index: usize, next_offset: Option<u32> },
    Toggle,
    Pause,
    Resume,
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
    EditLocalAudioMetadata { track_id: String, title: String, artist: String, album: Option<String> },
    DownloadDetails { track_id: String },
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
    SoundPresets,
    SaveSoundPreset { name: String },
    ApplySoundPreset { id: u64 },
    RenameSoundPreset { id: u64, name: String },
    DeleteSoundPreset { id: u64 },
    ExportSoundPreset { id: u64 },
    ImportSoundPreset { document: String },
    SetTransitions { prefetch: bool, gapless: bool, crossfade_seconds: f64 },
    SetNormalization { on: bool },
    SetPlaybackPreferences { high_quality: Option<bool>, advance_on_error: Option<bool> },
    SetAudioProcessing { settings: AudioSettings },
    OutputDevices,
    SetOutputDevice { name: Option<String> },
}

fn new_engine_with_data_dir(data_dir: Option<PathBuf>) -> Engine {
    build_engine(data_dir, VkClient::new().expect("built-in VK endpoint"))
}

fn build_engine(data_dir: Option<PathBuf>, client: VkClient) -> Engine {
    let data_dir = data_dir
        .or_else(|| std::env::var_os("PM_DATA_DIR").map(PathBuf::from))
        .or_else(|| std::env::var_os("APPDATA").map(|path| PathBuf::from(path).join("PrivateMusicDesktop")))
        .or_else(|| std::env::var_os("HOME").map(|path| PathBuf::from(path).join(".local/share/private-music")))
        .unwrap_or_else(|| std::env::temp_dir().join("private-music"));
    #[cfg(not(any(target_os = "android", test)))]
    let store: Box<dyn SecretStore> = Box::new(
        KeyringStore::new("PrivateMusicDesktop").with_logout_marker(data_dir.join("session.signed-out")),
    );
    // The context-free C ABI cannot access an Android Keystore. The actual APK
    // uses the JNI constructor and injects its durable application-scoped backend.
    #[cfg(any(target_os = "android", test))]
    let store: Box<dyn SecretStore> = Box::<MemoryStore>::default();
    build_engine_with_store(data_dir, client, store)
}

fn build_engine_with_store(data_dir: PathBuf, client: VkClient, store: Box<dyn SecretStore>) -> Engine {
    let events = Arc::new(Mutex::new(bridge::Events::default()));
    let event_sink = events.clone();
    let audio = AudioPreferences::load(&data_dir.join("audio-preferences.json"));
    let output_device = Arc::new(Mutex::new(audio.output_device.clone()));
    let device_for_sink = output_device.clone();
    let app = App::new(
        client,
        move || {
            let name = device_for_sink.lock().unwrap_or_else(|poison| poison.into_inner()).clone();
            CpalSink::open(name.as_deref()).map(|sink| Box::new(sink) as Box<dyn Sink>)
        },
        store,
        move |event| {
            let mut events = event_sink.lock().unwrap_or_else(|p| p.into_inner());
            if matches!(event, UiEvent::SessionExpired) { events.clear(); }
            events.push(event);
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
    let engine = Engine { app: Arc::new(app), events, output_device, audio, data_dir };
    engine.apply_stored_taste();
    engine
}

impl Engine {
    fn queue_scope(&self) -> Option<String> {
        match self.app.controller().session() {
            None => Some("offline".to_owned()),
            Some(session) => session.user_id.filter(|id| *id > 0).map(|id| format!("vk-{id}")),
        }
    }

    fn scope_at(&self, epoch: u64) -> Result<Option<String>, CommandError> {
        Ok(self.app.with_session_generation(epoch, || self.queue_scope())?)
    }

    fn known_scope_at(&self, epoch: u64) -> Result<String, CommandError> {
        self.scope_at(epoch)?.ok_or_else(|| CommandError::new("Профиль ещё не загружен.", "local"))
    }

    fn account_file(&self, scope: &str, name: &str) -> PathBuf {
        self.data_dir.join(format!("{name}-{scope}.json"))
    }

    // Disk reads, parsing and staging never take the session lock. Revalidate at publication.
    fn stage_local(path: &Path, value: &impl serde::Serialize, label: &str)
        -> Result<playback_storage::StagedJson, CommandError> {
        playback_storage::stage_json(path, value).map_err(|error| CommandError::new(format!("{label}: {error}"), "storage"))
    }

    fn commit_local(&self, epoch: u64, staged: playback_storage::StagedJson, label: &str) -> Result<(), CommandError> {
        self.app.with_session_generation(epoch, || staged.commit())?
            .map_err(|error| CommandError::new(format!("{label}: {error}"), "storage"))
    }

    fn taste(&self, epoch: u64) -> Result<Taste, CommandError> {
        let path = self.account_file(&self.known_scope_at(epoch)?, "taste");
        let value = read_json(&path).map_err(|error| format!("Не удалось открыть предпочтения: {error}"))?;
        Ok(self.app.with_session_generation(epoch, || value)?)
    }

    fn apply_stored_taste(&self) {
        let epoch = self.app.session_generation();
        // An unknown account, unreadable file or invalid preferences may never inherit
        // exclusions belonging to the account that just left.
        let taste = self.taste(epoch).ok().filter(|taste| taste.validate().is_ok()).unwrap_or_default();
        let _ = self.app.with_session_generation(epoch, || self.app.controller().set_taste(taste));
    }

    fn lyrics_path(&self, scope: &str, track: &Track) -> PathBuf {
        self.data_dir.join("personal-lyrics").join(scope).join(format!("{}.json", track.id()))
    }

    fn read_lyrics_at(path: &Path) -> Result<PersonalLyrics, CommandError> {
        read_json(path).map_err(|error| CommandError::new(format!("Не удалось открыть личный текст: {error}"), "storage"))
    }

    fn read_personal_lyrics(&self, epoch: u64, track: &Track) -> Result<PersonalLyrics, CommandError> {
        let Some(scope) = self.scope_at(epoch)? else { return Ok(PersonalLyrics::default()); };
        let value = Self::read_lyrics_at(&self.lyrics_path(&scope, track))?;
        Ok(self.app.with_session_generation(epoch, || value)?)
    }

    fn edit_personal_lyrics(&self, epoch: u64, track: &Track, reset: bool,
        edit: impl FnOnce(&mut PersonalLyrics) -> Result<(), CommandError>) -> Result<Value, CommandError> {
        // Resolve ONCE: an automatic expiration can occur while reading/parsing/editing.
        let path = self.lyrics_path(&self.known_scope_at(epoch)?, track);
        let mut value = if reset { PersonalLyrics::default() } else { Self::read_lyrics_at(&path)? };
        edit(&mut value)?;
        let label = "Не удалось сохранить личный текст";
        let staged = Self::stage_local(&path, &value, label)?;
        self.commit_local(epoch, staged, label)?;
        Ok(json!(value))
    }

    fn history_path(&self, scope: &str) -> PathBuf {
        self.data_dir.join(format!("queue-history-{scope}.json"))
    }

    fn queue_history(&self, epoch: u64) -> Result<Vec<Value>, CommandError> {
        let Some(scope) = self.scope_at(epoch)? else { return Ok(Vec::new()); };
        let entries: Vec<SavedQueue> = read_json(&self.history_path(&scope))
            .map_err(|error| format!("Не удалось открыть историю очередей: {error}"))?;
        let summaries = entries.iter().filter_map(|entry| entry.summary(&scope)).take(10).collect();
        Ok(self.app.with_session_generation(epoch, || summaries)?)
    }

    fn restore_queue(&self, epoch: u64, id: &str) -> Result<(), CommandError> {
        let scope = self.known_scope_at(epoch)?;
        let entries: Vec<SavedQueue> = read_json(&self.history_path(&scope))
            .map_err(|error| format!("Не удалось открыть историю очередей: {error}"))?;
        let entry = entries.into_iter().find(|entry| entry.id(&scope) == id)
            .ok_or_else(|| "Эта очередь уже недоступна.".to_owned())?;
        // restore_queue_checkpoint constructs local continuation callbacks; no VK call or disk
        // access occurs here. Archive the prior queue only AFTER releasing the account lock.
        let previous = self.app.with_session_generation(epoch, || -> pm_engine::Result<_> {
            let previous = self.app.controller().queue_checkpoint();
            self.app.restore_queue_checkpoint(entry.checkpoint)?;
            Ok(previous)
        })??;
        self.archive_previous(previous.map(|checkpoint| (scope, checkpoint)));
        Ok(())
    }

    fn edit_queue(&self, edit: impl FnOnce() -> Result<(), String>) -> Result<(), String> {
        let previous = self.queue_scope().and_then(|scope| {
            self.app.controller().queue_checkpoint().map(|checkpoint| (scope, checkpoint))
        });
        edit()?;
        self.archive_previous(previous);
        Ok(())
    }

    fn archive_previous(&self, previous: Option<(String, pm_engine::controller::QueueCheckpoint)>) {
        if let Some((scope, checkpoint)) = previous {
            if let Err(error) = archive_queue(&self.history_path(&scope), checkpoint) {
                self.events.lock().unwrap_or_else(|p| p.into_inner()).push(UiEvent::Error {
                    kind: "storage".into(),
                    message: format!("Не удалось сохранить историю очередей: {error}"),
                });
            }
        }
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

#[derive(Debug)]
struct CommandError {
    message: String,
    kind: &'static str,
    retry_after_seconds: Option<u64>,
    vk_code: Option<i64>,
}

impl CommandError {
    fn new(message: impl Into<String>, kind: &'static str) -> Self {
        Self { message: message.into(), kind, retry_after_seconds: None, vk_code: None }
    }
    fn invalid(message: impl Into<String>) -> Self { Self::new(message, "invalid") }
}

impl From<String> for CommandError {
    fn from(message: String) -> Self { Self::new(message, "local") }
}

impl From<serde_json::Error> for CommandError {
    fn from(_: serde_json::Error) -> Self { Self::new("Invalid native response", "format") }
}

impl From<pm_engine::Error> for CommandError {
    fn from(error: pm_engine::Error) -> Self {
        let mut result = Self::new(error.to_string(), error.kind());
        match error {
            pm_engine::Error::RetryAfter { seconds, .. } => result.retry_after_seconds = Some(seconds),
            pm_engine::Error::Vk { code, .. } => result.vk_code = Some(code),
            _ => {}
        }
        result
    }
}

fn encode_result<T: serde::Serialize>(value: pm_engine::Result<T>) -> Result<Value, CommandError> {
    Ok(serde_json::to_value(value?)?)
}

// These operations do not change playback, auth, local settings or files. Let catalog
// IO run independently of player controls; stale completions are discarded by Bridge.
fn read_command(app: &App, command: &Command) -> Option<Result<Value, CommandError>> {
    let answer = match command {
        Command::PlayerState => Ok(json!(app.controller().state())),
        Command::QueueSnapshot => Ok(json!(app.controller().queue_snapshot())),
        Command::DownloadDetails { track_id } => Ok(json!(app.download_details(track_id))),
        Command::Library { offset, count } => encode_result(app.library(*offset, *count)),
        Command::Search { query, offset, count } => encode_result(app.search(query, *offset, *count)),
        Command::Playlists { offset, count } => encode_result(app.playlists(*offset, *count)),
        Command::PlaylistTracks { playlist, offset, count } => encode_result(app.playlist_tracks(playlist, *offset, *count)),
        Command::FollowedAlbums { offset, count } => encode_result(app.followed_albums(*offset, *count)),
        Command::SearchAlbums { query, offset, count } => encode_result(app.search_albums(query, *offset, *count)),
        Command::AlbumTracks { album, offset, count } => encode_result(app.album_tracks(album, *offset, *count)),
        Command::SearchArtists { query, offset, count } => encode_result(app.search_artists(query, *offset, *count)),
        Command::ArtistTracks { id, offset, count } => encode_result(app.artist_tracks(id, *offset, *count)),
        Command::ArtistAlbums { id, offset, count } => encode_result(app.artist_albums(id, *offset, *count)),
        Command::Friends { offset, count } => encode_result(app.friends(*offset, *count)),
        Command::FriendTracks { id, offset, count } => encode_result(app.friend_tracks(*id, *offset, *count)),
        Command::FriendPlaylists { id, offset, count } => encode_result(app.friend_playlists(*id, *offset, *count)),
        Command::CatalogMixes => encode_result(app.catalog_mixes()),
        Command::StreamMix { mix_id, options, offset } => encode_result(app.stream_mix_at(mix_id, options.as_deref(), *offset)),
        Command::NewReleases => encode_result(app.new_releases()),
        Command::Recommendations => encode_result(app.recommendations()),
        Command::Lyrics { track } => encode_result(app.lyrics(track)),
        Command::LyricsVersions { track } => encode_result(app.lyrics_versions(track)),
        _ => return None,
    };
    Some(answer)
}

fn dispatch(engine: &mut Engine, command: Command, epoch: u64) -> Result<Value, CommandError> {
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
        Command::Pause => controller.pause(),
        Command::Resume => controller.resume(),
        Command::Next => controller.next(),
        Command::Previous => controller.previous(),
        Command::Seek { seconds } => controller.seek(seconds),
        Command::SetVolume { volume } => controller.set_volume(volume),
        Command::Jump { index } => controller.jump(index),
        Command::QueueHistory => return Ok(Value::Array(engine.queue_history(epoch)?)),
        Command::RestoreQueue { id } => engine.restore_queue(epoch, &id)?,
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
            let replacing = controller.session().is_some_and(|old| {
                let same_account = old.user_id.is_some() && old.user_id == session.user_id;
                let known_token_without_id = session.user_id.is_none() && old.access_token == session.access_token;
                !same_account && !known_token_without_id
            });
            if replacing {
                engine.edit_queue(|| { app.sign_in(session); Ok(()) })?;
            } else {
                app.sign_in(session);
            }
            engine.apply_stored_taste();
        }
        Command::SignOut => {
            engine.edit_queue(|| { app.sign_out(); Ok(()) })?;
            engine.apply_stored_taste();
        }
        Command::CreatePlaylist { title, description, hidden } => return encode_result(app.create_playlist_with_discovery(&title, &description, hidden)),
        Command::EditPlaylist { playlist, title, description } => return encode_result(app.edit_playlist(&playlist, &title, &description)),
        Command::DeletePlaylist { playlist } => return encode_result(app.delete_playlist(&playlist)),
        Command::AddToPlaylist { playlist, track } => return encode_result(app.add_to_playlist(&playlist, &track)),
        Command::RemoveFromPlaylist { playlist, track } => return encode_result(app.remove_from_playlist(&playlist, &track)),
        Command::FollowAlbum { album, follow } => return encode_result(app.follow_album(&album, follow)),
        Command::ListeningHistory => return Ok(json!(app.history())),
        Command::MonthPlays => return Ok(json!(app.month_plays())),
        Command::SmartRules => {
            let path = engine.account_file(&engine.known_scope_at(epoch)?, "smart-rules");
            let rules: Option<Vec<SmartRule>> = read_json(&path)
                .map_err(|error| format!("Не удалось открыть правила: {error}"))?;
            app.with_session_generation(epoch, || ())?;
            return Ok(json!(rules.unwrap_or_else(default_smart_rules)));
        }
        Command::SaveSmartRules { rules } => {
            let mut ids = std::collections::HashSet::new();
            if rules.len() > 100 || !rules.iter().all(|rule| rule.valid() && ids.insert(&rule.id)) {
                return Err(CommandError::invalid("Некорректные правила умных плейлистов."));
            }
            let path = engine.account_file(&engine.known_scope_at(epoch)?, "smart-rules");
            let label = "Не удалось сохранить правила";
            engine.commit_local(epoch, Engine::stage_local(&path, &rules, label)?, label)?;
        }
        Command::TastePreferences => return Ok(json!(engine.taste(epoch)?)),
        Command::SetTaste { preferences } => {
            preferences.validate()?;
            let path = engine.account_file(&engine.known_scope_at(epoch)?, "taste");
            let label = "Не удалось сохранить предпочтения";
            let staged = Engine::stage_local(&path, &preferences, label)?;
            app.with_session_generation(epoch, || -> Result<(), CommandError> {
                staged.commit().map_err(|error| CommandError::new(format!("{label}: {error}"), "storage"))?;
                Ok(controller.set_taste(preferences)?)
            })??;
        }
        Command::RemoveListeningHistory { track_id } => {
            let removed = app.history_remove(&track_id)?;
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
        Command::Downloads => return Ok(serde_json::to_value(app.downloads())?),
        Command::LocalAudio => return Ok(json!(app.local_audio())),
        Command::ImportLocalAudio { path, name } => return encode_result(app.import_local_audio(&path, &name)),
        Command::EditLocalAudioMetadata { track_id, title, artist, album } => {
            let entry = app.edit_local_audio_metadata(&track_id, &title, &artist, album.as_deref())
                .map_err(|error| match error {
                    pm_engine::Error::Unavailable => CommandError::new("Локальная копия недоступна. Импортируйте исходный файл ещё раз.", "unavailable"),
                    pm_engine::Error::InvalidRequest => CommandError::invalid("Проверьте поля и выберите трек из локальных файлов."),
                    other => other.into(),
                })?;
            return Ok(json!(entry));
        }
        Command::Download { track } => return encode_result(app.download(&track)),
        Command::RemoveDownload { track_id } => return encode_result(app.remove_download(&track_id)),
        Command::PersonalLyrics { track } => return Ok(json!(engine.read_personal_lyrics(epoch, &track)?)),
        Command::SetLyricsOffset { track, offset } => {
            if !(-30.0..=30.0).contains(&offset) {
                return Err(CommandError::invalid("Допустимый сдвиг текста от −30 до +30 секунд."));
            }
            return engine.edit_personal_lyrics(epoch, &track, false, |entry| { entry.offset = offset; Ok(()) });
        }
        Command::SaveLyricsVersion { track, lyrics } => {
            if !validate_lyrics(&lyrics) {
                return Err(CommandError::invalid("Некорректная версия текста."));
            }
            return engine.edit_personal_lyrics(epoch, &track, false, |entry| { entry.lyrics = Some(lyrics); Ok(()) });
        }
        Command::ImportLyrics { track, raw } => return engine.edit_personal_lyrics(epoch, &track, false, |entry| {
            entry.lyrics = Some(imported_lrc(&raw)?);
            Ok(())
        }),
        Command::ResetPersonalLyrics { track } => return engine.edit_personal_lyrics(epoch, &track, true, |_| Ok(())),
        Command::AddToLibrary { track } => return encode_result(app.add_to_library(&track)),
        Command::RemoveFromLibrary { track } => app.remove_from_library(&track)?,
        Command::SetShuffle { on } => controller.set_shuffle(on),
        Command::SetRepeat { repeat } => controller.set_repeat(repeat),
        Command::Equalizer => return Ok(json!(engine.audio.equalizer)),
        Command::SetEqualizer { gains } => {
            if gains.as_ref().is_some_and(|values| !valid_equalizer(values)) {
                return Err(CommandError::invalid("Допустимый уровень эквалайзера: от −12 до +12 дБ."));
            }
            engine.update_audio(AudioPreferences { equalizer: gains, ..engine.audio.clone() })?;
        }
        Command::SleepTimer => {
            let (remaining, end_of_track) = controller.sleep_timer();
            return Ok(json!({ "remaining": remaining, "end_of_track": end_of_track }));
        }
        Command::SetSleepTimer { seconds, end_of_track } => {
            controller.set_sleep_timer(seconds, end_of_track)?;
        }
        Command::SetVisualizer { on } => controller.set_visualizer(on),
        Command::AudioPreferences => return Ok(json!(engine.audio)),
        Command::SoundPresets => return Ok(json!(sound_presets::PresetStore::load(&engine.data_dir.join("sound-presets.json"))?.items)),
        Command::SaveSoundPreset { name } => {
            let path = engine.data_dir.join("sound-presets.json");
            let mut store = sound_presets::PresetStore::load(&path)?;
            store.add(&name, sound_presets::SoundSettings::from_audio(&engine.audio))?;
            store.persist(&path)?;
        }
        Command::ApplySoundPreset { id } => {
            let store = sound_presets::PresetStore::load(&engine.data_dir.join("sound-presets.json"))?;
            let next = store.find(id)?.settings.apply(&engine.audio);
            engine.update_audio(next)?;
        }
        Command::RenameSoundPreset { id, name } => {
            let path = engine.data_dir.join("sound-presets.json");
            let mut store = sound_presets::PresetStore::load(&path)?;
            store.rename(id, &name)?;
            store.persist(&path)?;
        }
        Command::DeleteSoundPreset { id } => {
            let path = engine.data_dir.join("sound-presets.json");
            let mut store = sound_presets::PresetStore::load(&path)?;
            store.delete(id)?;
            store.persist(&path)?;
        }
        Command::ExportSoundPreset { id } => {
            let store = sound_presets::PresetStore::load(&engine.data_dir.join("sound-presets.json"))?;
            return Ok(json!(store.export(id)?));
        }
        Command::ImportSoundPreset { document } => {
            let path = engine.data_dir.join("sound-presets.json");
            let mut store = sound_presets::PresetStore::load(&path)?;
            store.import(&document)?;
            store.persist(&path)?;
        }
        Command::SetTransitions { prefetch, gapless, crossfade_seconds } => {
            if !(0.0..=10.0).contains(&crossfade_seconds) {
                return Err(CommandError::invalid("Допустимая длительность перехода: от 0 до 10 секунд."));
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
                return Err(CommandError::invalid("Допустимое усиление: от −12 до +6 дБ, ширина стерео: от 0 до 100%."));
            }
            engine.update_audio(AudioPreferences { processing: settings, ..engine.audio.clone() })?;
        }
        Command::OutputDevices => {
            return Ok(json!(if cfg!(target_os = "android") { Vec::new() } else { output_devices() }));
        }
        Command::SetOutputDevice { name } => {
            if cfg!(target_os = "android") {
                return Err(CommandError::invalid("На Android выводом звука управляет система."));
            }
            if name.as_ref().is_some_and(|name| !valid_output(name) || !output_devices().contains(name)) {
                return Err(CommandError::invalid("Аудиоустройство недоступно. Обновите список."));
            }
            engine.update_audio(AudioPreferences { output_device: name, ..engine.audio.clone() })?;
        }
        // The read-only path is normally taken before acquiring the command lock.
        other => return read_command(app, &other).unwrap_or_else(|| {
            Err(CommandError::invalid("Unsupported native command"))
        }),
    }
    Ok(Value::Null)
}

fn from_result(result: Result<Value, CommandError>) -> String {
    match result {
        Ok(value) => value.to_string(),
        Err(error) => {
            let mut out = json!({ "error": error.message, "kind": error.kind });
            if let Some(seconds) = error.retry_after_seconds { out["retry_after_seconds"] = json!(seconds); }
            if let Some(code) = error.vk_code { out["vk_code"] = json!(code); }
            out.to_string()
        }
    }
}

#[cfg(test)]
fn command(engine: &mut Engine, raw: &str) -> String {
    let epoch = engine.app.session_generation();
    from_result(serde_json::from_str(raw).map_err(|_| CommandError::invalid("Invalid native command"))
        .and_then(|cmd| dispatch(engine, cmd, epoch)))
}
fn into_c(text: String) -> *mut c_char {
    CString::new(text.replace('\0', " ")).expect("NUL was removed").into_raw()
}

fn closed() -> String { from_result(Err(CommandError::new("Engine is closed", "closed"))) }

fn exec_handle(id: usize, raw: &str) -> String {
    bridge::lookup(id).map_or_else(closed, |engine| engine.command(raw))
}

fn guarded<T>(fallback: impl FnOnce() -> T, f: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(f)).unwrap_or_else(|_| fallback())
}

fn internal_error() -> String {
    from_result(Err(CommandError::new("Native command failed", "internal")))
}

#[no_mangle]
pub extern "C" fn pm_engine_new() -> *mut c_void {
    guarded(std::ptr::null_mut, ||
        bridge::register(new_engine_with_data_dir(None)).unwrap_or(0) as *mut c_void)
}

#[no_mangle]
pub extern "C" fn pm_engine_free(handle: *mut c_void) {
    guarded(|| (), || bridge::unregister(handle as usize));
}

/// # Safety
/// `raw` must be null or a readable NUL-terminated C string for the duration of this call.
/// The caller must free the returned string exactly once via `pm_string_free`.
#[no_mangle]
pub unsafe extern "C" fn pm_engine_command(handle: *mut c_void, raw: *const c_char) -> *mut c_char {
    guarded(|| into_c(internal_error()), || {
        if raw.is_null() { return into_c(from_result(Err(CommandError::invalid("Missing command")))); }
        let result = match unsafe { CStr::from_ptr(raw) }.to_str() {
            Ok(raw) => exec_handle(handle as usize, raw),
            Err(_) => from_result(Err(CommandError::invalid("Invalid UTF-8 command"))),
        };
        into_c(result)
    })
}

#[no_mangle]
pub extern "C" fn pm_engine_poll_event(handle: *mut c_void) -> *mut c_char {
    guarded(std::ptr::null_mut, || {
        bridge::lookup(handle as usize).and_then(|engine| engine.poll()).map_or(std::ptr::null_mut(), into_c)
    })
}

/// # Safety
/// `pointer` must be null or a still-owned string returned by this library. Call once per result.
#[no_mangle]
pub unsafe extern "C" fn pm_string_free(pointer: *mut c_char) {
    if !pointer.is_null() {
        drop(unsafe { CString::from_raw(pointer) });
    }
}
#[cfg(target_os = "android")]
mod android {
    use super::{android_store::AndroidSessionBlob, bridge, build_engine_with_store, exec_handle, from_result, guarded, internal_error, CommandError};
    use pm_engine::{store::BackendStore, vk::VkClient};
    use jni::objects::{GlobalRef, JClass, JObject, JString};
    use jni::sys::{jlong, jstring};
    use jni::JNIEnv;
    use std::path::{Path, PathBuf};
    use std::sync::Mutex;

    // CPAL uses the Android application (not Activity) context. Hold its JNI global
    // reference for the process; if initialization fails, do not publish a half-ready engine.
    static APPLICATION_CONTEXT: Mutex<Option<GlobalRef>> = Mutex::new(None);

    #[no_mangle]
    pub extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1new(
        mut env: JNIEnv, _class: JClass, context: JObject, data_dir: JString,
    ) -> jlong {
        guarded(|| 0, || {
            let mut make = || -> Option<usize> {
                let path: String = env.get_string(&data_dir).ok()?.into();
                let path = PathBuf::from(path);
                if !path.is_absolute() || context.is_null() { return None; }
                // Resolve the application class on this Java entry thread, not from a
                // Rust worker where FindClass would use the bootstrap class loader.
                let session_store = AndroidSessionBlob::new(&mut env, &context).ok()?;
                let mut retained = APPLICATION_CONTEXT.lock().unwrap_or_else(|e| e.into_inner());
                if retained.is_none() {
                    let vm = env.get_java_vm().ok()?;
                    let context = env.new_global_ref(&context).ok()?;
                    if context.as_obj().is_null() { return None; }
                    unsafe { ndk_context::initialize_android_context(vm.get_java_vm_pointer().cast(), context.as_obj().as_raw().cast()); }
                    *retained = Some(context);
                }
                drop(retained);
                let client = VkClient::new().ok()?;
                bridge::register(build_engine_with_store(path, client, Box::new(BackendStore::new(session_store))))
            };
            let handle = make().unwrap_or(0);
            if handle == 0 && env.exception_check().unwrap_or(true) {
                let _ = env.exception_clear();
            }
            handle as jlong
        })
    }

    fn id_of(handle: jlong) -> usize {
        usize::try_from(handle).unwrap_or(0)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1free(
        _env: JNIEnv, _class: JClass, engine: jlong,
    ) {
        guarded(|| (), || bridge::unregister(id_of(engine)));
    }

    #[no_mangle]
    pub extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1command(
        mut env: JNIEnv, _class: JClass, engine: jlong, raw: JString,
    ) -> jstring {
        guarded(std::ptr::null_mut, || {
            let result = guarded(internal_error, || match env.get_string(&raw) {
                Ok(command) => {
                    let command: String = command.into();
                    exec_handle(id_of(engine), &command)
                }
                Err(_) => from_result(Err(CommandError::invalid("Missing command"))),
            });
            env.new_string(result).map_or(std::ptr::null_mut(), |s| s.into_raw())
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_dec_privatemusic_player_RustPlayerApiJni_pm_1engine_1poll_1event(
        env: JNIEnv, _class: JClass, engine: jlong,
    ) -> jstring {
        guarded(std::ptr::null_mut, || {
            bridge::lookup(id_of(engine)).and_then(|b| b.poll())
                .and_then(|raw| env.new_string(raw).ok()).map_or(std::ptr::null_mut(), |s| s.into_raw())
        })
    }
}
