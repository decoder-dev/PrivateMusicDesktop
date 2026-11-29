use super::*;
use pm_engine::controller::QueueCheckpoint;
use pm_engine::radio::RadioContinuation;
use std::fs;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

struct DataDir(PathBuf);

impl DataDir {
    fn new() -> Self {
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
        let mut engine = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
        engine.app.restore_queue_checkpoint(sample_queue()).unwrap();
        assert_eq!(send(&mut engine, json!({"command":"clear_upcoming"})), Value::Null);
        assert_eq!(send(&mut engine, json!({"command":"queue_snapshot"}))["tracks"].as_array().unwrap().len(), 1);
        let saved = fs::read_to_string(data.0.join("queue-history-offline.json")).unwrap();
        assert!(!saved.contains("example.invalid"));
    }

    let mut engine = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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
        web_user_agent: String::new(),
    }));
    assert_eq!(send(&mut engine, json!({"command":"queue_history"})), json!([]));
    assert!(send(&mut engine, json!({"command":"restore_queue", "id":id}))["error"].is_string());
}

#[test]
fn smart_rules_and_taste_persist_with_account_scoping() {
    let data = DataDir::new();
    let mut first = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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
    let mut reopened = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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
        web_user_agent: String::new(),
    }));
    assert_eq!(send(&mut reopened, json!({"command":"smart_rules"})), defaults);
    assert_eq!(send(&mut reopened, json!({"command":"taste_preferences"}))["tracks"], json!([]));
    assert!(send(&mut reopened, json!({"command":"listening_stats","scope":"month"}))["summary"]["is_empty"].as_bool().unwrap());
}

#[test]
fn local_audio_and_personal_lrc_round_trip_through_native_commands() {
    let data = DataDir::new();
    let path = data.0.join("fixture.wav");
    fs::write(&path, include_bytes!("../../../engine/tests/fixtures/local-audio/sample.wav")).unwrap();
    let mut engine = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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
    let mut reopened = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
    let stored = send(&mut reopened, json!({"command":"personal_lyrics","track":track}));
    assert_eq!(stored["lyrics"], saved["lyrics"]);
    assert_eq!(stored["offset"], -0.5);
    assert_eq!(send(&mut reopened, json!({"command":"reset_personal_lyrics","track":track}))["lyrics"], Value::Null);
}

#[test]
fn audio_preferences_round_trip_and_reject_invalid_changes() {
    let data = DataDir::new();
    {
        let mut engine = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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

    let mut engine = new_engine_with_data_dir(Some(data.0.clone())).into_inner().unwrap();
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
