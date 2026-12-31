//! Shared transport for JNA and JNI. Handles are monotonic opaque IDs, not dereferenceable
//! addresses. Removing an ID only prevents new calls; an in-flight call owns an Arc.
use super::{dispatch, encode_result, from_result, read_command, Command, CommandError, Engine};
use pm_engine::controller::UiEvent;
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

const MAX_PENDING: usize = 96;
const MAX_REQUEST_BYTES: usize = 8 * 1024 * 1024;

#[derive(Default)]
pub(super) struct Events(VecDeque<UiEvent>);

impl Events {
    pub(super) fn push(&mut self, event: UiEvent) {
        let kind = std::mem::discriminant(&event);
        // Keep only the newest complete snapshot for each stateful stream. An error is a
        // notification, not a snapshot. Preserve its order and never displace SessionExpired.
        if !matches!(event, UiEvent::Error { .. }) {
            self.0.retain(|old| std::mem::discriminant(old) != kind);
        }
        if self.0.len() >= MAX_PENDING {
            // At most eight entries are stateful snapshots: an oldest error always exists.
            if let Some(i) = self
                .0
                .iter()
                .position(|e| matches!(e, UiEvent::Error { .. }))
            {
                self.0.remove(i);
            }
        }
        self.0.push_back(event);
    }
    pub(super) fn clear(&mut self) {
        self.0.clear();
    }
    pub(super) fn pop(&mut self) -> Option<UiEvent> {
        self.0.pop_front()
    }
}

pub(super) struct Bridge {
    app: Arc<pm_engine::app::App>,
    events: Arc<Mutex<Events>>,
    // The short read-side critical sections only sample/validate a generation; no gate is
    // held across a remote catalog query. Account handovers exclude those snapshots.
    handover: RwLock<()>,
    generation: AtomicU64,
    commands: Mutex<Engine>,
    offline_ops: Mutex<()>,
}

impl Bridge {
    pub(super) fn new(engine: Engine) -> Self {
        Self {
            app: engine.app.clone(),
            events: engine.events.clone(),
            handover: RwLock::new(()),
            generation: AtomicU64::new(0),
            commands: Mutex::new(engine),
            offline_ops: Mutex::new(()),
        }
    }

    fn generation(&self) -> u64 {
        let _handover = self.handover.read().unwrap_or_else(|e| e.into_inner());
        self.generation.load(Ordering::Acquire)
    }

    fn account_epoch(&self) -> (u64, u64) {
        let _handover = self.handover.read().unwrap_or_else(|e| e.into_inner());
        (self.generation.load(Ordering::Acquire), self.app.session_generation())
    }

    pub(super) fn command(&self, raw: &str) -> String {
        from_result(self.execute(raw))
    }

    fn execute(&self, raw: &str) -> Result<serde_json::Value, CommandError> {
        let invalid_state = || CommandError::new("Native engine needs to be restarted", "internal");
        if self.commands.is_poisoned() {
            return Err(invalid_state());
        }
        let epoch = self.account_epoch();
        if raw.len() > MAX_REQUEST_BYTES {
            return Err(CommandError::invalid("Command too large"));
        }
        let command = serde_json::from_str::<Command>(raw)
            .map_err(|_| CommandError::invalid("Invalid native command"))?;

        if matches!(command, Command::SessionState) {
            // Profile hydration may wait on the network. Do not hold the command mutex
            // while doing it: explicit logout and transport controls must stay responsive.
            let _ = self.app.session_state(); // first restore temporarily locked credentials, if any
            let hydrated_epoch = self.account_epoch();
            if hydrated_epoch.0 != epoch.0 { return Err(pm_engine::Error::Cancelled.into()); }
            if hydrated_epoch.1 != epoch.1 {
                // Restore account-bound preferences before a potentially slow
                // profile request. A known recovered ID needs this even offline.
                let engine = self.commands.lock().map_err(|_| invalid_state())?;
                if self.account_epoch() != hydrated_epoch { return Err(pm_engine::Error::Cancelled.into()); }
                engine.apply_stored_taste();
            }
            if let Some(session) = self.app.controller().session() {
                if self.app.profile().is_ok() && session.user_id.is_none() {
                    let engine = self.commands.lock().map_err(|_| invalid_state())?;
                    if self.account_epoch() != hydrated_epoch {
                        return Err(pm_engine::Error::Cancelled.into());
                    }
                    engine.apply_stored_taste();
                }
            }
            let state = self.app.session_state();
            // An expiration during profile hydration is a valid new signed-out
            // snapshot, but explicit replacement may have superseded the read.
            if self.generation() != epoch.0 {
                return Err(pm_engine::Error::Cancelled.into());
            }
            return Ok(serde_json::json!(state));
        }
        if let Some(answer) = read_command(&self.app, &command) {
            if self.account_epoch() != epoch {
                return Err(pm_engine::Error::Cancelled.into());
            }
            return answer;
        }

        // A remote copy can be waiting on VK or the media source for a long time.
        // Serialize downloads with each other and removals, never with transport or auth.
        // Local imports have disjoint IDs; OfflineStore serializes actual index commits.
        if matches!(command, Command::Download { .. } | Command::RemoveDownload { .. }) {
            let _offline = self.offline_ops.lock().map_err(|_| invalid_state())?;
            if self.account_epoch() != epoch { return Err(pm_engine::Error::Cancelled.into()); }
            let answer = match command {
                Command::Download { track } => encode_result(self.app.download_for_generation(&track, epoch.1)),
                Command::RemoveDownload { track_id } => encode_result(self.app.with_session_generation(
                    epoch.1, || self.app.remove_download(&track_id),
                )?),
                _ => unreachable!(),
            };
            if self.account_epoch() != epoch { return Err(pm_engine::Error::Cancelled.into()); }
            return answer;
        }

        // Mutable commands (including preferences and account-bound file writes) retain
        // the original ordering. Do not execute a queued old-generation write after auth.
        let mut engine = self.commands.lock().map_err(|_| invalid_state())?;
        if self.account_epoch() != epoch {
            return Err(pm_engine::Error::Cancelled.into());
        }
        if matches!(&command, Command::SignIn { .. } | Command::SignOut) {
            let _handover = self.handover.write().unwrap_or_else(|e| e.into_inner());
            self.generation.fetch_add(1, Ordering::AcqRel);
            self.events
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .clear();
            let result = dispatch(&mut engine, command, epoch.1);
            let latest_queue = engine.app.controller().queue_snapshot();
            let latest_state = UiEvent::State(engine.app.controller().state());
            let mut queue = self.events.lock().unwrap_or_else(|e| e.into_inner());
            queue.push(latest_queue);
            queue.push(latest_state);
            result
        } else {
            dispatch(&mut engine, command, epoch.1)
        }
    }

    pub(super) fn poll(&self) -> Option<String> {
        let _handover = self.handover.read().unwrap_or_else(|e| e.into_inner());
        let next = loop {
            let event = self.events.lock().unwrap_or_else(|e| e.into_inner()).pop()?;
            if matches!(event, UiEvent::SessionExpired) && self.app.controller().session().is_some() {
                continue;
            }
            break event;
        };
        // A producer can finish delivering an older snapshot after an account switch.
        // Treat state/queue notifications as invalidations also for direct JNA/JNI users.
        let current = match next {
            UiEvent::State(_) => UiEvent::State(self.app.controller().state()),
            UiEvent::Queue { .. } => self.app.controller().queue_snapshot(),
            event => event,
        };
        serde_json::to_string(&current).ok()
    }
}

#[derive(Default)]
struct Registry {
    last: usize,
    engines: HashMap<usize, Arc<Bridge>>,
}

fn registry() -> &'static Mutex<Registry> {
    static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(Registry::default()))
}

pub(super) fn register(engine: Engine) -> Option<usize> {
    let mut registry = registry().lock().unwrap_or_else(|e| e.into_inner());
    // Positive IDs fit a C pointer and signed JNI jlong on every supported platform.
    // On exhaustion refuse creation instead of ever selecting an older handle again.
    let id = registry
        .last
        .checked_add(1)
        .filter(|id| *id <= isize::MAX as usize)?;
    registry.last = id;
    registry.engines.insert(id, Arc::new(Bridge::new(engine)));
    Some(id)
}

pub(super) fn lookup(id: usize) -> Option<Arc<Bridge>> {
    registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .engines
        .get(&id)
        .cloned()
}

pub(super) fn unregister(id: usize) {
    // Drop outside the registry lock; an engine destructor may stop audio threads.
    let removed = registry()
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .engines
        .remove(&id);
    drop(removed);
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{json, Value};
    use std::io::{BufRead, BufReader, Read, Write};
    use std::{
        ffi::{CStr, CString},
        net::TcpListener,
        sync::mpsc,
        thread,
        time::Duration,
    };

    fn test_engine() -> (crate::playback_tests::DataDir, Engine) {
        let dir = crate::playback_tests::DataDir::new();
        let engine = crate::new_engine_with_data_dir(Some(dir.0.clone()));
        (dir, engine)
    }

    fn call(id: usize, cmd: Value) -> Value {
        let raw = CString::new(cmd.to_string()).unwrap();
        unsafe {
            let response = crate::pm_engine_command(id as *mut _, raw.as_ptr());
            assert!(!response.is_null());
            let answer = serde_json::from_slice(CStr::from_ptr(response).to_bytes()).unwrap();
            crate::pm_string_free(response);
            answer
        }
    }

    #[test]
    fn closing_is_idempotent_and_stale_handle_never_selects_another_engine() {
        let (_data, first) = test_engine();
        let id = register(first).unwrap();
        assert_eq!(
            call(id, json!({"command":"player_state"}))["status"],
            "idle"
        );
        let inflight = lookup(id).unwrap();
        crate::pm_engine_free(id as *mut _);
        crate::pm_engine_free(id as *mut _);
        assert!(crate::pm_engine_poll_event(id as *mut _).is_null());
        let (_other, second) = test_engine();
        let next = register(second).unwrap();
        assert_ne!(id, next);
        assert_eq!(
            call(id, json!({"command":"set_volume","volume":0.1}))["kind"],
            "closed"
        );
        assert_eq!(call(0, json!({"command":"player_state"}))["kind"], "closed");
        assert_eq!(
            call(next, json!({"command":"player_state"}))["status"],
            "idle"
        );
        // A call which already obtained its handle stays alive until it returns.
        assert!(!inflight
            .command(r#"{"command":"queue_snapshot"}"#)
            .contains("closed"));
        crate::pm_engine_free(next as *mut _);
    }

    #[test]
    fn suspended_window_keeps_latest_snapshots_and_session_expiry_without_unbounded_growth() {
        let mut events = Events::default();
        for n in 0..10_000 {
            events.push(UiEvent::Spectrum {
                bands: vec![n as f32],
            });
            events.push(UiEvent::Error {
                kind: "fixture".into(),
                message: n.to_string(),
            });
            if n == 5 {
                events.push(UiEvent::SessionExpired);
            }
        }
        assert_eq!(events.0.len(), MAX_PENDING);
        assert_eq!(
            events
                .0
                .iter()
                .filter(|e| matches!(e, UiEvent::Spectrum { .. }))
                .count(),
            1
        );
        assert!(events
            .0
            .iter()
            .any(|e| matches!(e, UiEvent::Spectrum { bands } if bands == &[9_999.0])));
        assert!(events
            .0
            .iter()
            .any(|e| matches!(e, UiEvent::SessionExpired)));
    }

    #[test]
    fn state_snapshot_and_event_poll_do_not_wait_for_mutating_command_lock() {
        let (_data, engine) = test_engine();
        let id = register(engine).unwrap();
        let bridge = lookup(id).unwrap();
        let busy = bridge.commands.lock().unwrap();
        bridge.events.lock().unwrap().push(UiEvent::SessionExpired);
        let (tx, rx) = mpsc::channel();
        let worker = thread::spawn(move || {
            let state = call(id, json!({"command":"player_state"}));
            let queue = call(id, json!({"command":"queue_snapshot"}));
            let event = crate::pm_engine_poll_event(id as *mut _);
            let received_event = !event.is_null();
            if received_event {
                unsafe { crate::pm_string_free(event) };
            }
            let _ = tx.send((
                state["status"].clone(),
                queue["type"].clone(),
                received_event,
            ));
        });
        let result = rx.recv_timeout(Duration::from_secs(3));
        drop(busy);
        worker.join().unwrap();
        unregister(id);
        assert_eq!(result.unwrap(), (json!("idle"), json!("queue"), true));
    }

    #[test]
    fn delayed_snapshot_notifications_never_return_previous_account_payloads() {
        let (_data, engine) = test_engine();
        let bridge = Bridge::new(engine);
        let mut stale = bridge.app.controller().state();
        let current_volume = stale.volume;
        stale.volume = if current_volume > 0.5 { 0.1 } else { 0.9 };
        {
            let mut queue = bridge.events.lock().unwrap();
            queue.clear();
            queue.push(UiEvent::State(stale));
            queue.push(UiEvent::Queue {
                tracks: Vec::new(),
                current: Some(12),
                order: vec![12],
            });
        }
        let state: Value = serde_json::from_str(&bridge.poll().unwrap()).unwrap();
        let queue: Value = serde_json::from_str(&bridge.poll().unwrap()).unwrap();
        let volume: f32 = serde_json::from_value(state["volume"].clone()).unwrap();
        assert_eq!(volume, current_volume);
        assert!(queue["current"].is_null());
        assert_eq!(queue["order"], json!([]));
    }

    #[test]
    fn core_account_transition_invalidates_bridge_epoch_and_delayed_expiry() {
        let (_data, engine) = test_engine();
        let bridge = Bridge::new(engine);
        let before = bridge.account_epoch();
        // Core-originated sign-out, as happens on an expired login, bypasses
        // the explicit sign-out command and must still invalidate admissions.
        bridge.app.sign_out();
        let after = bridge.account_epoch();
        assert_eq!(before.0, after.0);
        assert_ne!(before.1, after.1);
        bridge.app.sign_in(pm_engine::vk::Session {
            access_token: "synthetic-not-an-account".into(), user_id: Some(11),
            expires_at: None, api_user_agent: "fixture".into(),
            refresh_cookie: String::new(), web_user_agent: "fixture".into(), vkid: None,
        });
        {
            let mut queue = bridge.events.lock().unwrap();
            queue.clear();
            queue.push(UiEvent::SessionExpired);
        }
        assert!(bridge.poll().is_none());
    }

    #[test]
    fn native_error_envelope_retains_retry_category_and_vk_code_without_breaking_message() {
        let rate: Value = serde_json::from_str(&from_result(Err(pm_engine::Error::RetryAfter {
            status: 429,
            seconds: 31,
        }
        .into())))
        .unwrap();
        assert!(rate["error"].is_string());
        assert_eq!(rate["kind"], "rate");
        assert_eq!(rate["retry_after_seconds"], 31);
        let vk: Value = serde_json::from_str(&from_result(Err(pm_engine::Error::Vk {
            code: 6,
            message: "slow down".into(),
        }
        .into())))
        .unwrap();
        assert_eq!(vk["vk_code"], 6);
        let (_data, engine) = test_engine();
        let id = register(engine).unwrap();
        assert_eq!(
            call(id, json!({"command":"library","count":1,"offset":0}))["kind"],
            "unauthorized"
        );
        assert_eq!(
            call(id, json!({"command":"not-a-command"}))["kind"],
            "invalid"
        );
        unregister(id);
    }

    #[test]
    fn slow_catalog_read_cannot_block_sign_out_or_return_an_old_account_page() {
        let dir = crate::playback_tests::DataDir::new();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = pm_engine::vk::VkClient::with_base(&format!(
            "http://{}",
            listener.local_addr().unwrap()
        ))
        .unwrap();
        let id = register(crate::build_engine(Some(dir.0.clone()), client)).unwrap();
        let login = json!({"command":"sign_in","session":{
            "access_token":"synthetic-not-an-account","api_user_agent":"fixture",
            "web_user_agent":"fixture","refresh_cookie":"","user_id":42
        }});
        assert_eq!(call(id, login), Value::Null);
        let (accepted, ready) = mpsc::channel();
        let (release, wait) = mpsc::channel();
        let server = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            let mut reader = BufReader::new(&socket);
            let mut body_len = 0usize;
            loop {
                let mut header = String::new();
                assert!(reader.read_line(&mut header).unwrap() > 0);
                if header == "\r\n" {
                    break;
                }
                if let Some(len) = header.to_ascii_lowercase().strip_prefix("content-length:") {
                    body_len = len.trim().parse().unwrap();
                }
            }
            reader.read_exact(&mut vec![0; body_len]).unwrap();
            accepted.send(()).unwrap();
            wait.recv_timeout(Duration::from_secs(5)).unwrap();
            let data = r#"{"response":{"count":0,"items":[]}}"#;
            let _ = write!(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}", data.len(), data);
        });
        let reader = thread::spawn(move || {
            call(
                id,
                json!({"command":"search","query":"q","offset":0,"count":3}),
            )
        });
        ready.recv_timeout(Duration::from_secs(4)).unwrap();
        let (done, completed) = mpsc::channel();
        let logout = thread::spawn(move || {
            let _ = done.send(call(id, json!({"command":"sign_out"})));
        });
        let response = completed.recv_timeout(Duration::from_secs(2));
        let _ = release.send(());
        logout.join().unwrap();
        server.join().unwrap();
        let after = reader.join().unwrap();
        unregister(id);
        assert_eq!(response.unwrap(), Value::Null);
        assert_eq!(after["kind"], "cancelled");
    }
    #[test]
    fn blocked_download_does_not_hold_player_or_logout_and_never_commits_after_logout() {
        let dir = crate::playback_tests::DataDir::new();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let client = pm_engine::vk::VkClient::with_base(&format!("http://{}", listener.local_addr().unwrap())).unwrap();
        let id = register(crate::build_engine(Some(dir.0.clone()), client)).unwrap();
        let login = json!({"command":"sign_in","session":{
            "access_token":"synthetic-not-an-account","api_user_agent":"fixture",
            "web_user_agent":"fixture","refresh_cookie":"","user_id":42
        }});
        assert_eq!(call(id, login), Value::Null);
        let (seen, arrived) = mpsc::channel();
        let (release, wait) = mpsc::channel();
        let server = thread::spawn(move || {
            // Hold the metadata response only. No stream URL or real media is supplied.
            let (mut socket, _) = listener.accept().unwrap();
            socket.set_read_timeout(Some(Duration::from_secs(8))).unwrap();
            let mut reader = BufReader::new(&socket);
            let mut bytes = 0usize;
            loop {
                let mut header = String::new();
                assert!(reader.read_line(&mut header).unwrap() > 0);
                if header == "\r\n" { break; }
                if let Some(size) = header.to_ascii_lowercase().strip_prefix("content-length:") {
                    bytes = size.trim().parse().unwrap();
                }
            }
            reader.read_exact(&mut vec![0; bytes]).unwrap();
            seen.send(()).unwrap();
            wait.recv_timeout(Duration::from_secs(8)).unwrap();
            let data = r#"{"response":[]}"#;
            let _ = write!(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}", data.len(), data);
        });
        let download = thread::spawn(move || call(id, json!({"command":"download","track":{
            "owner_id":42,"track_id":1,"title":"Fixture","artist":"Fixture","duration":180,"is_hq":false
        }})));
        arrived.recv_timeout(Duration::from_secs(5)).unwrap();
        let (done, completed) = mpsc::channel();
        let transport = thread::spawn(move || {
            // Both are *mutable* commands. A read-only player_state probe wouldn't catch the regression.
            let control = call(id, json!({"command":"set_volume","volume":0.25}));
            let logout = call(id, json!({"command":"sign_out"}));
            let _ = done.send((control, logout));
        });
        let responses = completed.recv_timeout(Duration::from_secs(3));
        let _ = release.send(());
        transport.join().unwrap();
        server.join().unwrap();
        let stale = download.join().unwrap();
        let cached = call(id, json!({"command":"downloads"}));
        unregister(id);
        assert_eq!(responses.unwrap(), (Value::Null, Value::Null));
        assert_eq!(stale["kind"], "cancelled");
        assert_eq!(cached, json!([]));
    }

}
