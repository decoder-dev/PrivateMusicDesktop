use super::*;
use pm_engine::controller::QueueCheckpoint;
use pm_engine::radio::RadioContinuation;
use std::fs;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

pub(super) struct DataDir(pub(super) PathBuf);

impl DataDir {
    pub(super) fn new() -> Self {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let nonce = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let path = std::env::temp_dir().join(format!(
            "pm-playback-{}-{nonce}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed),
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }
}

impl Drop for DataDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn send(engine: &mut Engine, input: Value) -> Value {
    serde_json::from_str(&command(engine, &input.to_string())).unwrap()
}

#[test]
fn named_sound_presets_persist_and_apply_only_sound_settings() {
    let dir = DataDir::new();
    let mut engine = new_engine_with_data_dir(Some(dir.0.clone()));
    let gains = [2.0f32; 10];
    assert_eq!(send(&mut engine, json!({"command":"set_equalizer","gains":gains})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"set_normalization","on":true})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"set_audio_processing","settings":{"preamp":-2.0,"compression":true,"spatial":false,"spatialIntensity":0.4}})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"save_sound_preset","name":"Наушники"})), Value::Null);
    let saved = send(&mut engine, json!({"command":"sound_presets"}));
    let id = saved[0]["id"].as_u64().unwrap();
    assert_eq!(send(&mut engine, json!({"command":"set_equalizer","gains":null})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"set_normalization","on":false})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"set_playback_preferences","high_quality":false})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"apply_sound_preset","id":id})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"equalizer"})), json!(gains));
    let audio = send(&mut engine, json!({"command":"audio_preferences"}));
    assert_eq!(audio["normalization"], true);
    assert_eq!(audio["high_quality"], false);
    assert_eq!(audio["processing"]["preamp"], -2.0);
    assert_eq!(send(&mut engine, json!({"command":"rename_sound_preset","id":id,"name":"Вечер"})), Value::Null);
    let exported = send(&mut engine, json!({"command":"export_sound_preset","id":id})).as_str().unwrap().to_owned();
    assert!(!exported.contains("output_device") && !exported.contains("high_quality"));
    assert_eq!(send(&mut engine, json!({"command":"delete_sound_preset","id":id})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"import_sound_preset","document":exported})), Value::Null);
    drop(engine);
    let mut engine = new_engine_with_data_dir(Some(dir.0.clone()));
    let restored = send(&mut engine, json!({"command":"sound_presets"}));
    assert_eq!(restored[0]["name"], "Вечер");
    assert!(restored[0]["id"].as_u64().unwrap() > id);
    assert!(send(&mut engine, json!({"command":"apply_sound_preset","id":id}))["error"].is_string());
}

fn sample_queue() -> QueueCheckpoint {
    let tracks = (1..=3)
        .map(|id| serde_json::from_value(json!({
            "track_id": id,
            "owner_id": 10,
            "title": format!("Track {id}"),
            "artist": "Fixture",
            "duration": 180,
            "stream_url": "https://example.invalid/temporary",
            "is_hq": false
        })).unwrap())
        .collect();
    QueueCheckpoint {
        tracks, order: vec![2, 0, 1], current: 2, position: 42.0, shuffle: true, repeat: Repeat::All,
        radio: Some(RadioContinuation {
            source: RadioSource::Personal { options: None },
            next_offset: 400,
        }),
    }
}

#[test]
fn previous_queues_survive_restart_and_restore_playback_order_and_radio_while_stopped() {
    let data = DataDir::new();
    {
        let mut engine = new_engine_with_data_dir(Some(data.0.clone()));
        engine.app.restore_queue_checkpoint(sample_queue()).unwrap();
        assert_eq!(send(&mut engine, json!({"command":"clear_upcoming"})), Value::Null);
        assert_eq!(send(&mut engine, json!({"command":"queue_snapshot"}))["tracks"].as_array().unwrap().len(), 1);
        let saved = fs::read_to_string(data.0.join("queue-history-offline.json")).unwrap();
        assert!(!saved.contains("example.invalid"));
    }

    let mut engine = new_engine_with_data_dir(Some(data.0.clone()));
    let history = send(&mut engine, json!({"command":"queue_history"}));
    let id = history[0]["id"].as_str().unwrap();
    assert_eq!(history[0]["count"], 3);
    assert_eq!(history[0]["title"], "Track 3");
    assert_eq!(send(&mut engine, json!({"command":"restore_queue", "id":id})), Value::Null);
    let state = send(&mut engine, json!({"command":"player_state"}));
    assert_eq!(state["position"], 42.0);
    assert_eq!(state["status"], "idle");
    assert_eq!(state["shuffle"], true);
    assert_eq!(state["repeat"], "all");
    assert_eq!(state["radio_context"]["next_offset"], 400);
    let queue = send(&mut engine, json!({"command":"queue_snapshot"}));
    assert_eq!(queue["order"], json!([2, 0, 1]));
    assert_eq!(queue["current"], 2);

    engine.app.controller().set_session(Some(Session {
        user_id: Some(53),
        access_token: "fixture".to_owned(),
        expires_at: None,
        api_user_agent: String::new(),
        refresh_cookie: String::new(),
        web_user_agent: String::new(), vkid: None,
    }));
    assert_eq!(send(&mut engine, json!({"command":"queue_history"})), json!([]));
    assert!(send(&mut engine, json!({"command":"restore_queue", "id":id}))["error"].is_string());
}

#[test]
fn smart_rules_and_taste_persist_with_account_scoping() {
    let data = DataDir::new();
    let mut first = new_engine_with_data_dir(Some(data.0.clone()));
    let defaults = send(&mut first, json!({"command":"smart_rules"}));
    assert_eq!(defaults.as_array().unwrap().len(), 4);
    assert_eq!(send(&mut first, json!({"command":"save_smart_rules", "rules":[]})), Value::Null);
    assert_eq!(send(&mut first, json!({
        "command":"set_taste","preferences":{"tracks":["7_1"],"novelty":70}
    })), Value::Null);
    assert!(send(&mut first, json!({
        "command":"set_taste","preferences":{"novelty":101}
    }))["error"].is_string());
    drop(first);
    let mut reopened = new_engine_with_data_dir(Some(data.0.clone()));
    assert_eq!(send(&mut reopened, json!({"command":"smart_rules"})), json!([]));
    let taste = send(&mut reopened, json!({"command":"taste_preferences"}));
    assert_eq!(taste["novelty"], 70);
    assert_eq!(taste["tracks"], json!(["7_1"]));
    reopened.app.controller().set_session(Some(Session {
        access_token: String::new(),
        user_id: Some(42),
        expires_at: None,
        api_user_agent: String::new(),
        refresh_cookie: String::new(),
        web_user_agent: String::new(), vkid: None,
    }));
    assert_eq!(send(&mut reopened, json!({"command":"smart_rules"})), defaults);
    assert_eq!(send(&mut reopened, json!({"command":"taste_preferences"}))["tracks"], json!([]));
    assert!(send(&mut reopened, json!({"command":"listening_stats","scope":"month"}))["summary"]["is_empty"].as_bool().unwrap());
}

#[test]
fn replacing_account_archives_the_old_queue_and_never_reuses_its_taste() {
    let dir = DataDir::new();
    let mut engine = new_engine_with_data_dir(Some(dir.0.clone()));
    let login = |token, id| json!({"command":"sign_in","session":{
        "access_token":token,"user_id":id,"api_user_agent":"fixture",
        "web_user_agent":"fixture","refresh_cookie":""
    }});
    assert_eq!(send(&mut engine, login("synthetic-one", 31)), Value::Null);
    let mut checkpoint = sample_queue();
    checkpoint.radio = None;
    let track = checkpoint.tracks[0].clone();
    engine.app.restore_queue_checkpoint(checkpoint).unwrap();
    assert_eq!(send(&mut engine, json!({"command":"set_taste","preferences":{"tracks":[track.id()]}})), Value::Null);
    assert!(engine.app.controller().recommendations(vec![track.clone()]).is_empty());
    // An unreadable preference file in the next account must not retain the last filter.
    fs::write(dir.0.join("taste-vk-32.json"), "{").unwrap();
    assert_eq!(send(&mut engine, login("synthetic-two", 32)), Value::Null);
    let history: Vec<Value> = read_json(&dir.0.join("queue-history-vk-31.json")).unwrap();
    assert_eq!(history.len(), 1);
    assert_eq!(send(&mut engine, json!({"command":"queue_history"})), json!([]));
    assert_eq!(engine.app.controller().recommendations(vec![track]).len(), 1);
}

#[test]
fn local_audio_and_personal_lrc_round_trip_through_native_commands() {
    let data = DataDir::new();
    let path = data.0.join("fixture.wav");
    fs::write(&path, include_bytes!("../../../engine/tests/fixtures/local-audio/sample.wav")).unwrap();
    let mut engine = new_engine_with_data_dir(Some(data.0.clone()));
    let entry = send(&mut engine, json!({"command":"import_local_audio","path":path,"name":"fixture.wav"}));
    let track = entry["track"].clone();
    assert_eq!(track["owner_id"], 0);
    assert_eq!(send(&mut engine, json!({"command":"local_audio"}))[0]["track"], track);
    let saved = send(&mut engine, json!({
        "command":"import_lyrics","track":track,"raw":"[offset:500]\n[00:01.00][00:02.00]Строка"
    }));
    assert_eq!(saved["lyrics"]["lines"][0]["time"], 1.5);
    assert_eq!(saved["lyrics"]["lines"][1]["time"], 2.5);
    assert!(send(&mut engine, json!({"command":"import_lyrics","track":track,"raw":"недопустимый текст"}))["error"].is_string());
    assert_eq!(send(&mut engine, json!({"command":"set_lyrics_offset","track":track,"offset":-0.5}))["offset"], -0.5);

    drop(engine);
    let mut reopened = new_engine_with_data_dir(Some(data.0.clone()));
    let stored = send(&mut reopened, json!({"command":"personal_lyrics","track":track}));
    assert_eq!(stored["lyrics"], saved["lyrics"]);
    assert_eq!(stored["offset"], -0.5);
    assert_eq!(send(&mut reopened, json!({"command":"reset_personal_lyrics","track":track}))["lyrics"], Value::Null);
}

#[test]
fn audio_preferences_round_trip_and_reject_invalid_changes() {
    let data = DataDir::new();
    {
        let mut engine = new_engine_with_data_dir(Some(data.0.clone()));
        assert_eq!(send(&mut engine, json!({
            "command":"set_transitions", "prefetch":false, "gapless":true, "crossfade_seconds":3.5
        })), Value::Null);
        assert_eq!(send(&mut engine, json!({"command":"set_normalization", "on":true})), Value::Null);
        assert_eq!(send(&mut engine, json!({
            "command":"set_audio_processing", "settings":{"preamp":-3.5,"compression":true,"spatial":true,"spatialIntensity":0.6}
        })), Value::Null);
        assert!(send(&mut engine, json!({
            "command":"set_audio_processing", "settings":{"preamp":12}
        }))["error"].is_string());
        assert_eq!(send(&mut engine, json!({"command":"set_playback_preferences","high_quality":false,"advance_on_error":false})), Value::Null);
        assert_eq!(send(&mut engine, json!({"command":"set_equalizer","gains":[2,0,0,0,0,0,0,0,0,-1]})), Value::Null);
        assert!(send(&mut engine, json!({
            "command":"set_transitions", "prefetch":true, "gapless":false, "crossfade_seconds":10.5
        }))["error"].is_string());
        assert!(send(&mut engine, json!({"command":"set_output_device", "name":""}))["error"].is_string());
    }

    let mut engine = new_engine_with_data_dir(Some(data.0.clone()));
    let prefs = send(&mut engine, json!({"command":"audio_preferences"}));
    assert_eq!(prefs["prefetch"], false);
    assert_eq!(prefs["gapless"], true);
    assert_eq!(prefs["crossfade_seconds"], 3.5);
    assert_eq!(prefs["normalization"], true);
    assert_eq!(prefs["high_quality"], false);
    assert_eq!(prefs["advance_on_error"], false);
    assert_eq!(prefs["output_device"], Value::Null);
    assert_eq!(prefs["processing"], json!(AudioSettings {
        preamp: -3.5, compression: true, spatial: true, spatial_intensity: 0.6,
    }));
    assert_eq!(send(&mut engine, json!({"command":"equalizer"})), json!([2.,0.,0.,0.,0.,0.,0.,0.,0.,-1.]));
}

#[test]
fn concurrent_preference_writes_publish_only_complete_json_and_clean_staging() {
    let dir = DataDir::new();
    let path = dir.0.join("fixture-preferences.json");
    let barrier = std::sync::Barrier::new(4);
    std::thread::scope(|scope| {
        for n in 0..4 {
            let path = &path;
            let barrier = &barrier;
            scope.spawn(move || {
                barrier.wait();
                for _ in 0..5 {
                    let row = vec![n; 2048];
                    write_json(path, &row).unwrap();
                    let read: Vec<i32> = read_json(path).unwrap();
                    assert_eq!(read.len(), row.len());
                    assert!(read.iter().all(|v| *v == read[0]));
                }
            });
        }
    });
    assert_eq!(fs::read_dir(&dir.0).unwrap().count(), 1);
}

#[test]
fn editing_imported_labels_is_local_persistent_and_never_rewrites_the_audio() {
    // The repository fixture is a generated test tone, not a media download.
    let bytes = include_bytes!("../../../engine/tests/fixtures/local-audio/sample.wav");
    let dir = DataDir::new();
    let source = dir.0.join("original.wav");
    fs::write(&source, bytes).unwrap();
    let open = || build_engine(
        Some(dir.0.clone()), VkClient::with_base("http://127.0.0.1:9").unwrap(),
    );
    let import = json!({"command":"import_local_audio","path":source,"name":"original.wav"});
    let mut engine = open();
    let before = send(&mut engine, import.clone());
    let id = format!("0_{}", before["track"]["track_id"].as_i64().unwrap());
    let cache = dir.0.join("downloads").join(before["file"].as_str().unwrap());
    let details = json!({"command":"download_details","track_id":id});
    let edit = |key: &str, title: &str, album: Option<&str>| json!({
        "command":"edit_local_audio_metadata", "track_id":key,
        "title":title, "artist":" Новый исполнитель ", "album":album,
    });
    let expected_details = json!({"format":"WAV","bytes":bytes.len(),"available":true,"added":before["added"]});
    assert_eq!(send(&mut engine, details.clone()), expected_details);
    assert_eq!(send(&mut engine, edit(&id, "   ", None))["kind"], "invalid");
    assert_eq!(send(&mut engine, edit(&id, "Поле\nс переносом", None))["kind"], "invalid");
    assert_eq!(send(&mut engine, edit(&id, &"а".repeat(501), None))["kind"], "invalid");
    assert!(send(&mut engine, edit("7_123", "Не локальный", None))["error"].is_string());
    assert_eq!(send(&mut engine, json!({"command":"local_audio"})), json!([before]));

    let mut expected = before.clone();
    expected["track"]["title"] = json!("Новое название");
    expected["track"]["artist"] = json!("Новый исполнитель");
    expected["track"]["album_title"] = json!("Локальный альбом");
    assert_eq!(send(&mut engine, edit(&id, " Новое название ", Some(" Локальный альбом "))), expected);
    assert_eq!(send(&mut engine, import.clone()), expected);
    assert_eq!(send(&mut engine, json!({"command":"downloads"})), json!([]));
    assert_eq!(send(&mut engine, json!({"command":"queue_history"})), json!([]));
    assert_eq!(send(&mut engine, json!({"command":"listening_history"})), json!([]));
    drop(engine);

    let mut engine = open();
    assert_eq!(send(&mut engine, json!({"command":"local_audio"})), json!([expected]));
    assert_eq!(send(&mut engine, details.clone()), expected_details);
    assert_eq!(fs::read(&source).unwrap(), bytes.as_slice());
    assert_eq!(fs::read(&cache).unwrap(), bytes.as_slice());
    expected["track"]["album_title"] = Value::Null;
    assert_eq!(send(&mut engine, edit(&id, "Новое название", None)), expected);
    let remove = json!({"command":"remove_download","track_id":id});
    assert_eq!(send(&mut engine, remove.clone()), true);
    assert_eq!(send(&mut engine, remove), false);
    assert_eq!(send(&mut engine, details), Value::Null);
    assert_eq!(send(&mut engine, edit(&id, "Удалён", None))["kind"], "unavailable");
    assert!(!cache.exists());
    assert_eq!(fs::read(&source).unwrap(), bytes.as_slice());
}

#[test]
fn injected_session_slot_restores_replaces_and_clears_the_account() {
    use pm_engine::store::{BackendStore, BlobBackend};

    #[derive(Default)]
    struct Slot { blob: Option<String>, fail_write: bool }
    struct Backend(Arc<Mutex<Slot>>);
    impl BlobBackend for Backend {
        fn read(&self) -> pm_engine::Result<Option<String>> {
            Ok(self.0.lock().unwrap().blob.clone())
        }
        fn write(&self, text: &str) -> pm_engine::Result<()> {
            let mut slot = self.0.lock().unwrap();
            if slot.fail_write {
                return Err(pm_engine::Error::Transport("fixture store unavailable".into()));
            }
            slot.blob = Some(text.into());
            Ok(())
        }
        fn remove(&self) -> pm_engine::Result<()> {
            self.0.lock().unwrap().blob = None;
            Ok(())
        }
    }

    let dir = DataDir::new();
    let slot = Arc::new(Mutex::new(Slot::default()));
    let reopen = || build_engine_with_store(dir.0.clone(),
        VkClient::with_base("http://127.0.0.1:9").unwrap(),
        Box::new(BackendStore::new(Backend(slot.clone()))));
    let login = |id| json!({"command":"sign_in","session":{
        "access_token":format!("synthetic-fixture-{id}"),"user_id":id,"api_user_agent":"fixture",
        "web_user_agent":"fixture","refresh_cookie":""
    }});

    let mut engine = reopen();
    assert_eq!(send(&mut engine, login(31)), Value::Null);
    assert!(engine.app.session_state().persistent);
    drop(engine);
    let mut engine = reopen();
    assert_eq!(engine.queue_scope().as_deref(), Some("vk-31"));
    slot.lock().unwrap().fail_write = true;
    assert_eq!(send(&mut engine, login(42)), Value::Null);
    assert_eq!(engine.queue_scope().as_deref(), Some("vk-42"));
    assert!(!engine.app.session_state().persistent);
    drop(engine);
    let mut engine = reopen();
    assert_eq!(engine.queue_scope().as_deref(), Some("offline"));
    slot.lock().unwrap().fail_write = false;
    assert_eq!(send(&mut engine, login(42)), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"sign_out"})), Value::Null);
    drop(engine);
    assert!(!reopen().app.session_state().signed_in);
}

#[test]
fn explicit_transport_commands_stay_idempotent_during_local_playback() {
    use pm_engine::audio::SimulatedSink;
    use pm_engine::controller::Status;
    use std::time::{Duration, Instant};

    let dir = DataDir::new();
    let app = App::new(
        VkClient::with_base("http://127.0.0.1:9").unwrap(),
        || Ok(Box::new(SimulatedSink::new(8_000, 1, 1.0)) as Box<dyn Sink>),
        Box::<MemoryStore>::default(),
        |_| {},
        AppOptions { offline_dir: Some(dir.0.join("downloads")), watch_network: false, ..AppOptions::default() },
    );
    let mut engine = Engine {
        app: Arc::new(app), events: Default::default(), output_device: Default::default(),
        audio: Default::default(), data_dir: dir.0.clone(),
    };
    // A silent, locally generated PCM fixture. No network, device, codec program or music needed.
    let bytes = 8_000u32 * 2 * 12;
    let mut wav = b"RIFF".to_vec();
    wav.extend_from_slice(&(36 + bytes).to_le_bytes());
    wav.extend_from_slice(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    wav.extend_from_slice(&8_000u32.to_le_bytes());
    wav.extend_from_slice(&16_000u32.to_le_bytes());
    wav.extend_from_slice(b"\x02\0\x10\0data");
    wav.extend_from_slice(&bytes.to_le_bytes());
    wav.resize(44 + bytes as usize, 0);
    let path = dir.0.join("silence.wav");
    fs::write(&path, wav).unwrap();
    let track = engine.app.import_local_audio(&path, "silence.wav").unwrap().track;
    let status = |engine: &Engine, expected| {
        let until = Instant::now() + Duration::from_secs(8);
        while engine.app.controller().state().status != expected {
            assert!(Instant::now() < until, "transport did not enter {expected:?}");
            std::thread::sleep(Duration::from_millis(5));
        }
    };
    let id = track.id();
    assert_eq!(send(&mut engine, json!({"command":"play_tracks","tracks":[track],"index":0})), Value::Null);
    status(&engine, Status::Playing);
    for expected in [Status::Paused, Status::Playing] {
        let action = if expected == Status::Paused { "pause" } else { "resume" };
        for _ in 0..2 {
            assert_eq!(send(&mut engine, json!({"command":action})), Value::Null);
            status(&engine, expected);
            std::thread::sleep(Duration::from_millis(80));
            let state = engine.app.controller().state();
            assert_eq!(state.status, expected);
            assert_eq!(state.track.unwrap().id(), id);
        }
    }
}

#[test]
fn implicit_expiry_between_personal_lyrics_read_and_commit_keeps_both_scopes_unchanged() {
    let dir = DataDir::new();
    let mut engine = new_engine_with_data_dir(Some(dir.0.clone()));
    let track = sample_queue().tracks.remove(0);
    let set = |offset| json!({"command":"set_lyrics_offset","track":track,"offset":offset});
    assert_eq!(send(&mut engine, set(2))["offset"], 2.0);
    engine.app.sign_in(Session {
        user_id: Some(31), access_token: "fixture".into(), expires_at: None,
        api_user_agent: "fixture".into(), refresh_cookie: String::new(), web_user_agent: "fixture".into(), vkid: None,
    });
    let epoch = engine.app.session_generation();
    assert_eq!(send(&mut engine, set(5))["offset"], 5.0);
    let before_user = fs::read(engine.lyrics_path("vk-31", &track)).unwrap();
    let before_guest = fs::read(engine.lyrics_path("offline", &track)).unwrap();
    // Deterministically model a native expiration (not a serialized FFI sign_out command).
    let error = engine.edit_personal_lyrics(epoch, &track, false, |entry| {
        assert_eq!(entry.offset, 5.0);
        engine.app.sign_out();
        entry.offset = 9.0;
        Ok(())
    }).unwrap_err();
    assert_eq!(error.kind, "cancelled");
    assert_eq!(fs::read(engine.lyrics_path("vk-31", &track)).unwrap(), before_user);
    assert_eq!(fs::read(engine.lyrics_path("offline", &track)).unwrap(), before_guest);
    assert_eq!(fs::read_dir(dir.0.join("personal-lyrics/vk-31")).unwrap().count(), 1);
    // Edits from the new (offline) session still work.
    assert_eq!(send(&mut engine, set(7))["offset"], 7.0);
}

#[test]
fn stale_local_commands_cannot_read_or_change_the_new_sessions_files_or_queue() {
    let dir = DataDir::new();
    let mut engine = new_engine_with_data_dir(Some(dir.0.clone()));
    let track = sample_queue().tracks.remove(0);
    let key = track.id();
    let taste = dir.0.join("taste-offline.json");
    let rules = dir.0.join("smart-rules-offline.json");
    assert_eq!(send(&mut engine, json!({"command":"set_taste","preferences":{"tracks":[key]}})), Value::Null);
    assert_eq!(send(&mut engine, json!({"command":"save_smart_rules","rules":[]})), Value::Null);
    let saved_taste = fs::read(&taste).unwrap();
    let saved_rules = fs::read(&rules).unwrap();
    let queue_path = engine.history_path("offline");
    archive_queue(&queue_path, sample_queue()).unwrap();
    let history = send(&mut engine, json!({"command":"queue_history"}));
    let id = history[0]["id"].clone();
    engine.app.sign_in(Session {
        user_id: Some(31), access_token: "fixture".into(), expires_at: None,
        api_user_agent: "fixture".into(), refresh_cookie: String::new(), web_user_agent: "fixture".into(), vkid: None,
    });
    let stale = engine.app.session_generation();
    engine.app.sign_out(); // automatic expiration uses the same Core generation fence
    for cmd in [
        json!({"command":"queue_history"}), json!({"command":"restore_queue","id":id}),
        json!({"command":"smart_rules"}), json!({"command":"save_smart_rules","rules":[]}),
        json!({"command":"taste_preferences"}), json!({"command":"set_taste","preferences":{"novelty":42}}),
        json!({"command":"personal_lyrics","track":track}),
        json!({"command":"reset_personal_lyrics","track":track}),
    ] {
        let kind = dispatch(&mut engine, serde_json::from_value(cmd).unwrap(), stale).unwrap_err().kind;
        assert_eq!(kind, "cancelled");
    }
    assert_eq!(fs::read(taste).unwrap(), saved_taste);
    assert_eq!(fs::read(rules).unwrap(), saved_rules);
    assert!(engine.app.controller().queue_checkpoint().is_none());
    assert!(!engine.lyrics_path("offline", &track).exists());
    assert_eq!(engine.app.controller().recommendations(vec![track]).len(), 1);
}
