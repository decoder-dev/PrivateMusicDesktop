//! Клиент VK и уровень приложения, когда сеть изменяется под ними: мертвые соединения в пуле, повторные
//! попытки, которые остаются ограниченными, записи, которые никогда не повторяются, сеанс VK перестает
//! принимать новый IP, детектор изменений.

mod common;

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use common::*;
use pm_engine::app::{App, AppOptions};
use pm_engine::audio::{SimulatedSink, Sink};
use pm_engine::controller::UiEvent;
use pm_engine::net::{AddressSource, Fingerprint, MonitorConfig, NetState};
use pm_engine::store::MemoryStore;
use pm_engine::vk::{Session, VkClient};
use pm_engine::Error;

/// Подсчеты подключений имеют смысл только в том случае, если никакой другой тест одновременно не
/// удаляет соединения из пула всего процесса.
fn serial() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: Mutex<()> = Mutex::new(());
    LOCK.lock().unwrap_or_else(|p| p.into_inner())
}

fn session(token: &str) -> Session {
    Session {
        access_token: token.into(),
        user_id: Some(7),
        expires_at: None,
        api_user_agent: "agent-for-api".into(),
        refresh_cookie: "remixsid=cookie".into(),
        web_user_agent: "agent-for-web".into(), vkid: None,
    }
}

#[test]
fn long_retry_after_is_shared_by_client_clones_without_early_requests() {
    let api = FakeApi::start_with_headers(|_, _, _| (429, "{}".into(), vec![("Retry-After", "120".into())]));
    let client = VkClient::with_base(&api.base).unwrap();
    let started = Instant::now();
    assert!(matches!(client.profile(&session("token")), Err(Error::RetryAfter {status:429,seconds:120})));
    assert!(matches!(client.clone().profile(&session("token")), Err(Error::RetryAfter {status:429,..})));
    assert!(started.elapsed() < Duration::from_secs(2), "cooldown must not block the caller");
    assert_eq!(api.call_count("users.get"),1);
    assert!(client.cooldown_remaining() > Duration::from_secs(115));
}

#[test]
fn nested_rate_limit_defers_other_calls_without_replaying_partial_execute() {
    let api = FakeApi::start_with_headers(|_, _, _| (200,
        r#"{"response":{"audios":[]},"execute_errors":[{"error_code":6}]}"#.into(),
        vec![("Retry-After", "120".into())]));
    let client = VkClient::with_base(&api.base).unwrap();
    assert!(matches!(client.call(&session("fixture"), "execute.getPlaylist", &[]), Err(Error::Vk {code:6,..})));
    assert!(matches!(client.clone().profile(&session("fixture")), Err(Error::RetryAfter {status:429,..})));
    assert_eq!(api.call_count("execute.getPlaylist"), 1);
    assert_eq!(api.call_count("users.get"), 0);
}

#[test]
fn retry_after_http_date_preserves_service_error_and_defers_other_calls() {
    let date = httpdate::fmt_http_date(std::time::SystemTime::now() + Duration::from_secs(60));
    let api = FakeApi::start_with_headers(move |_, _, _| (503, "{}".into(), vec![("Retry-After",date.clone())]));
    let client = VkClient::with_base(&api.base).unwrap();
    let error = client.profile(&session("token")).unwrap_err();
    assert!(matches!(error, Error::RetryAfter {status:503,seconds:59..=60}));
    assert_eq!(error.kind(),"service");
    assert!(client.call_once(&session("token"),"audio.add",&[]).is_err());
    assert_eq!(api.call_count("audio.add"),0);
}

#[test]
fn connection_probe_bypasses_caches_and_has_one_attempt() {
    let _serial = serial();
    let api=FakeApi::start(|_,_,_| (200,r#"{"response":[{"id":7,"first_name":"A","last_name":"B"}]}"#.into()));
    let client=VkClient::with_base(&api.base).unwrap();
    client.probe_network(&session("token")).unwrap();
    client.probe_network(&session("token")).unwrap();
    assert_eq!(api.call_count("users.get"),2);
    let failed=FakeApi::start(|_,_,_| (500,"{}".into()));
    let client=VkClient::with_base(&failed.base).unwrap();
    assert_eq!(client.probe_network(&session("token")),Err(Error::Http(500)));
    assert_eq!(failed.call_count("users.get"),1);
}

#[test]
fn connection_probe_rejects_portal_html_and_malformed_success_payloads() {
    let _serial = serial();
    for body in ["<html>Sign in to Wi-Fi</html>",r#"{"response":null}"#,r#"{"response":[]}"#] {
        let api=FakeApi::start(move |_,_,_| (200,body.into()));
        let client=VkClient::with_base(&api.base).unwrap();
        assert!(matches!(client.probe_network(&session("token")),Err(Error::Format(_))));
        assert_eq!(api.call_count("users.get"),1);
    }
}

#[test]
fn a_permanently_unsupported_method_is_not_retried_as_a_temporary_outage() {
    let api=FakeApi::start(|_,_,_|(501,"{}".into()));
    let client=VkClient::with_base(&api.base).unwrap();
    assert_eq!(client.profile(&session("token")),Err(Error::Http(501)));
    assert_eq!(api.call_count("users.get"),1);
}

#[test]
fn service_failure_never_repeats_a_write_and_oversized_json_is_bounded() {
    let api=FakeApi::start(|_,_,_|(503,"{}".into()));
    let client=VkClient::with_base(&api.base).unwrap();
    assert_eq!(client.call_once(&session("token"),"audio.add",&[]),Err(Error::UnconfirmedWrite));
    assert_eq!(api.call_count("audio.add"),1);
    let broken=FakeApi::start(|_,_,_|(200,"<html>Unexpected upstream reply</html>".into()));
    let client=VkClient::with_base(&broken.base).unwrap();
    assert_eq!(client.call_once(&session("token"),"audio.add",&[]),Err(Error::UnconfirmedWrite));
    assert_eq!(broken.call_count("audio.add"),1);
    let huge=FakeApi::start(|_,_,_| (200," ".repeat(16*1024*1024+1)));
    let client=VkClient::with_base(&huge.base).unwrap();
    assert!(matches!(client.profile(&session("token")),Err(Error::Format(_))));
    assert_eq!(huge.call_count("users.get"),1);
}

/// Альтернатива VK на простых сокетах с поддержкой активности, поэтому соединения можно подсчитывать и
/// отключать: считываются первые запросы `cut`, а затем соединение закрывается без ответа (что
/// коммутатор VPN делает с сокетом в пуле).
struct RawVk {
    base: String,
    accepted: Arc<AtomicUsize>,
    requests: Arc<AtomicUsize>,
    stop: Arc<AtomicBool>,
}

impl RawVk {
    fn start(cut: usize) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let base = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
        let (accepted, requests) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let cut = Arc::new(AtomicUsize::new(cut));
        let stop = Arc::new(AtomicBool::new(false));
        let (a, r, c, s) = (accepted.clone(), requests.clone(), cut.clone(), stop.clone());
        std::thread::spawn(move || {
            while !s.load(Ordering::Relaxed) {
                let Ok((stream, _)) = listener.accept() else {
                    std::thread::sleep(Duration::from_millis(5));
                    continue;
                };
                a.fetch_add(1, Ordering::SeqCst);
                let (r, c) = (r.clone(), c.clone());
                std::thread::spawn(move || serve(stream, &r, &c));
            }
        });
        Self { base, accepted, requests, stop }
    }
}

impl Drop for RawVk {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn serve(mut stream: TcpStream, requests: &AtomicUsize, cut: &AtomicUsize) {
    let _ = stream.set_nonblocking(false);
    loop {
        let mut head = Vec::new();
        let mut byte = [0u8; 1];
        while !head.ends_with(b"\r\n\r\n") {
            if stream.read(&mut byte).unwrap_or(0) == 0 {
                return;
            }
            head.push(byte[0]);
        }
        let text = String::from_utf8_lossy(&head).to_lowercase();
        let length: usize = text
            .lines()
            .find_map(|l| l.strip_prefix("content-length:"))
            .and_then(|v| v.trim().parse().ok())
            .unwrap_or(0);
        let mut body = vec![0u8; length];
        if stream.read_exact(&mut body).is_err() {
            return;
        }
        requests.fetch_add(1, Ordering::SeqCst);
        if cut.load(Ordering::SeqCst) > 0 {
            cut.fetch_sub(1, Ordering::SeqCst);
            return; // упал: сокет закрывается без слов
        }
        let json = r#"{"response":[{"id":7,"first_name":"A","last_name":"B","photo_200":""}]}"#;
        let reply = format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{json}", json.len());
        if stream.write_all(reply.as_bytes()).is_err() {
            return;
        }
    }
}

#[test]
fn connections_are_pooled_and_a_network_change_makes_the_next_call_dial_again() {
    let _serial = serial();
    let vk = RawVk::start(0);
    let client = VkClient::with_base(&vk.base).unwrap();
    let s = session("tokentokentoken-1");
    client.call(&s, "users.get", &[]).unwrap();
    client.call(&s, "users.get", &[]).unwrap();
    assert_eq!(vk.accepted.load(Ordering::SeqCst), 1, "keep-alive: one connection for two calls");
    pm_engine::net::drop_connections(); // что делает детектор при изменении
    client.call(&s, "users.get", &[]).unwrap();
    assert_eq!(vk.accepted.load(Ordering::SeqCst), 2, "a fresh connection after the change");
}

#[test]
fn a_read_after_a_dead_connection_is_retried_on_a_fresh_one() {
    let _serial = serial();
    let vk = RawVk::start(1);
    let client = VkClient::with_base(&vk.base).unwrap();
    let started = Instant::now();
    let value = client.call(&session("tokentokentoken-1"), "users.get", &[]).unwrap();
    assert!(value.is_array());
    assert_eq!(vk.requests.load(Ordering::SeqCst), 2, "the cut request, then the retry");
    assert_eq!(vk.accepted.load(Ordering::SeqCst), 2, "the retry did not reuse the dead socket");
    assert!(started.elapsed() < Duration::from_secs(5), "bounded wait: {:?}", started.elapsed());
}

#[test]
fn a_connection_probe_never_reuses_a_socket_from_the_previous_route() {
    let _serial = serial();
    let vk = RawVk::start(0);
    let client = VkClient::with_base(&vk.base).unwrap();
    let session = session("token");
    client.profile(&session).unwrap();
    assert_eq!(vk.accepted.load(Ordering::SeqCst),1);
    client.probe_network(&session).unwrap();
    assert_eq!(vk.accepted.load(Ordering::SeqCst),2,"the probe must open a fresh connection");
    assert_eq!(vk.requests.load(Ordering::SeqCst),2);
}

#[test]
fn reads_give_up_after_a_bounded_number_of_tries() {
    let _serial = serial();
    let vk = RawVk::start(100);
    let client = VkClient::with_base(&vk.base).unwrap();
    let started = Instant::now();
    let error = client.call(&session("tokentokentoken-1"), "users.get", &[]).unwrap_err();
    assert!(matches!(error, Error::Transport(_) | Error::Offline), "{error:?}");
    assert_eq!(vk.requests.load(Ordering::SeqCst), 3, "three tries in all, never more");
    assert!(started.elapsed() < Duration::from_secs(8), "{:?}", started.elapsed());
}

#[test]
fn a_write_is_never_repeated_after_a_dead_connection() {
    let _serial = serial();
    let vk = RawVk::start(1);
    let client = VkClient::with_base(&vk.base).unwrap();
    let s = session("tokentokentoken-1");
    let error = client.call_once(&s, "audio.add", &[("audio_id", "1".into()), ("owner_id", "-3".into())]).unwrap_err();
    assert_eq!(error,Error::UnconfirmedWrite);
    assert_eq!(vk.requests.load(Ordering::SeqCst), 1, "a retried write could be applied twice");
    // Сбой все-таки устранили: следующий звонок начнется по новому соединению.
    client.call(&s, "users.get", &[]).unwrap();
    assert_eq!(vk.accepted.load(Ordering::SeqCst), 2);
}

fn app_for(api_base: &str, token_url: String) -> (App, Arc<Mutex<Vec<UiEvent>>>) {
    let events = Arc::new(Mutex::new(Vec::new()));
    let log = events.clone();
    let app = App::new(
        VkClient::with_base(api_base).unwrap(),
        || Ok(Box::new(SimulatedSink::new(44_100, 2, 1.0)) as Box<dyn Sink>),
        Box::new(MemoryStore::default()),
        move |e| log.lock().unwrap().push(e),
        AppOptions { fetch: lab_config(), token_url, watch_network: false, ..AppOptions::default() },
    );
    (app, events)
}

fn token_ok(token: &str) -> String {
    format!(r#"{{"type":"okay","data":{{"access_token":"{token}","user_id":7,"expires":0}}}}"#)
}

#[test]
fn a_write_through_the_app_is_not_retried_either() {
    let _serial = serial();
    let vk = RawVk::start(1);
    let (app, _) = app_for(&vk.base, "http://127.0.0.1:9/never".into());
    app.sign_in(session("tokentokentoken-1"));
    let track = pm_engine::vk::Track {
        track_id: 5, owner_id: -3, title: "T".into(), artist: "A".into(), album_title: None, duration: 10, stream_url: None,
        artwork_url: None, access_key: None, lyrics_id: None, is_hq: false, track_code: None, artists: Vec::new(), album: None,
    };
    assert!(app.add_to_library(&track).is_err());
    assert_eq!(vk.requests.load(Ordering::SeqCst), 1);
}

#[test]
fn an_expired_vk_session_gets_exactly_one_renewal_and_one_new_attempt() {
    let _serial = serial();
    let api = FakeApi::start(|_, body, _| {
        if body.contains("tokentokentoken-OLD") {
            (200, r#"{"error":{"error_code":5}}"#.into())
        } else {
            (200, r#"{"response":{"count":0,"items":[]}}"#.into())
        }
    });
    let token = FakeApi::start(|_, _, _| (200, token_ok("tokentokentoken-NEW")));
    let (app, events) = app_for(&api.base, format!("{}/web_token", token.base));
    app.sign_in(session("tokentokentoken-OLD"));
    assert!(app.library(0, 10).is_ok());
    assert_eq!(token.call_count("web_token"), 1);
    assert_eq!(api.call_count("audio.get"), 2);
    assert!(!events.lock().unwrap().iter().any(|e| matches!(e, UiEvent::SessionExpired)));
}

#[test]
fn a_session_rejected_even_after_renewal_does_not_loop() {
    let _serial = serial();
    let api = FakeApi::start(|_, _, _| (200, r#"{"error":{"error_code":5}}"#.into()));
    let token = FakeApi::start(|_, _, _| (200, token_ok("tokentokentoken-NEW")));
    let (app, _) = app_for(&api.base, format!("{}/web_token", token.base));
    app.sign_in(session("tokentokentoken-OLD"));
    assert_eq!(app.library(0, 10).unwrap_err(), Error::Unauthorized);
    assert_eq!(token.call_count("web_token"), 1);
    assert_eq!(api.call_count("audio.get"), 2);
}

#[test]
fn verification_and_application_permissions_do_not_refresh_or_discard_the_user_session() {
    let _serial = serial();
    for code in [14, 17, 28] {
        let api = FakeApi::start(move |_, _, _| (200, format!(r#"{{"error":{{"error_code":{code},"error_msg":"private-marker"}}}}"#)));
        let token = FakeApi::start(|_, _, _| (418, "{}".into()));
        let (app, events) = app_for(&api.base, format!("{}/web_token", token.base));
        app.sign_in(session("tokentokentoken-OLD"));
        let err = app.library(0, 10).unwrap_err();
        assert!(matches!(err, Error::Vk {code: c, ..} if c == code));
        assert!(!err.to_string().contains("private-marker"));
        assert!(app.session_state().signed_in);
        assert_eq!((token.call_count(""), api.call_count("")), (0, 1));
        assert!(!events.lock().unwrap().iter().any(|e| matches!(e, UiEvent::SessionExpired)));
    }
}

#[test]
fn a_rate_limited_login_honors_retry_after_without_replaying_or_signing_out() {
    let _serial = serial();
    let api = FakeApi::start(|_, _, _| (401, "{}".into()));
    let token = FakeApi::start_with_headers(|_, _, _| (429, "{}".into(), vec![("Retry-After", "90".into())]));
    let (app, events) = app_for(&api.base, format!("{}/web_token", token.base));
    app.sign_in(session("tokentokentoken-OLD"));
    assert_eq!(app.library(0, 10).unwrap_err(), Error::RetryAfter {status: 429, seconds: 90});
    assert_eq!((token.call_count(""), api.call_count("")), (1, 1));
    assert!(app.session_state().signed_in);
    assert!(!events.lock().unwrap().iter().any(|e| matches!(e, UiEvent::SessionExpired)));
}

#[test]
fn invalid_login_payloads_are_not_proof_of_expired_cookies() {
    let _serial = serial();
    let api = FakeApi::start(|_, _, _| (401, "{}".into()));
    for body in ["{}".to_owned(), r#"{"type":"unexpected","data":{}}"#.into(), r#"{"type":"error"}"#.into(),
        r#"{"type":"error","error":{"error_code":"not-an-integer"}}"#.into(), "x".repeat(256 * 1024 + 1)] {
        let token = FakeApi::start(move |_, _, _| (200, body.clone()));
        let (app, events) = app_for(&api.base, format!("{}/web_token", token.base));
        app.sign_in(session("tokentokentoken-OLD"));
        assert!(matches!(app.library(0, 10), Err(Error::Format(_))));
        assert!(app.session_state().signed_in);
        assert_eq!(token.call_count(""), 1);
        assert!(!events.lock().unwrap().iter().any(|e| matches!(e, UiEvent::SessionExpired)));
    }
}

#[test]
fn invalid_and_reserved_api_fields_are_rejected_before_io() {
    let api = FakeApi::start(|_, _, _| (200, r#"{"response":1}"#.into()));
    let client = VkClient::with_base(&api.base).unwrap();
    let user = session("example");
    for method in ["audio..get", ".users", "users.", "users.get/other"] {
        assert_eq!(client.call(&user, method, &[]), Err(Error::InvalidRequest));
    }
    for key in ["", "access_token", "lang", "v", "https"] {
        assert_eq!(client.call(&user, "users.get", &[(key, "example".into())]), Err(Error::InvalidRequest));
    }
    assert_eq!(client.call(&user, "users.get", &[("fields", "a".into()), ("fields", "b".into())]), Err(Error::InvalidRequest));
    assert_eq!(api.call_count(""), 0);
}

#[test]
fn a_malformed_internal_error_or_write_receipt_never_replays_a_mutation() {
    let _serial = serial();
    for body in [r#"{"error":{"error_code":10}}"#, r#"{"error":{"error_code":5.1}}"#,
        r#"{"response":1,"error":{"error_code":5}}"#,
        "bad JSON", r#"{"response":false}"#, r#"{"response":0}"#, r#"{"response":{"owner_id":7}}"#,
        r#"{"response":{"id":12,"owner_id":64}}"#] {
        let api = FakeApi::start(move |_, _, _| (200, body.into()));
        let (app, _) = app_for(&api.base, "http://127.0.0.1:9/never".into());
        app.sign_in(session("token"));
        assert_eq!(app.create_playlist("Test", "").unwrap_err(), Error::UnconfirmedWrite, "{body}");
        assert_eq!(api.call_count("audio.createPlaylist"), 1);
    }
    let api = FakeApi::start(|_, _, _| (503, "{}".into()));
    let client = VkClient::with_base(&api.base).unwrap();
    assert_eq!(client.call_limited(&session("token"), "audio.add", &[], 42), Err(Error::UnconfirmedWrite));
    assert_eq!(api.call_count(""), 1);
}

#[test]
fn vk_rate_limit_with_a_long_retry_after_and_preflight_remain_distinct_from_ambiguous_writes() {
    let api = FakeApi::start_with_headers(|_, _, _| (200, r#"{"error":{"error_code":6}}"#.into(),
        vec![("Retry-After", "60".into())]));
    let client = VkClient::with_base(&api.base).unwrap();
    let s = session("token");
    assert_eq!(client.call(&s, "users.get", &[]), Err(Error::RetryAfter {status: 429, seconds: 60}));
    assert!(matches!(client.call_once(&s, "audio.add", &[]), Err(Error::RetryAfter {status:429,..})));
    assert_eq!(api.call_count(""), 1);
}

#[test]
fn overflowing_remote_counts_and_page_ends_do_not_wrap() {
    let api = FakeApi::start(|_,_,_| (200,r#"{"response":{"count":4294967298,"items":[{"id":1,"owner_id":7,"title":"example"}]}}"#.into()));
    let client = VkClient::with_base(&api.base).unwrap();
    let page = client.followed_albums(&session("token"), u32::MAX, 1).unwrap();
    assert_eq!(page.total, u32::MAX);
    assert_eq!(page.next_offset, None);
}

#[test]
fn an_invalid_library_response_does_not_replace_the_users_library_with_an_empty_page() {
    for body in [r#"{"response":false}"#, r#"{"response":{"count":12,"items":"broken"}}"#] {
        let api = FakeApi::start(move |_, _, _| (200, body.into()));
        let (app, _) = app_for(&api.base, "http://127.0.0.1:9/never".into());
        app.sign_in(session("token"));
        assert!(matches!(app.library(0, 10), Err(Error::Format(_))));
        assert_eq!(api.call_count("audio.get"), 1);
    }
}

#[test]
fn replacing_a_session_cancels_sleeping_retries_without_resetting_server_cooldown() {
    let api = FakeApi::start_with_headers(|_, _, _| (429, "{}".into(), vec![("Retry-After", "6".into())]));
    let client = VkClient::with_base(&api.base).unwrap();
    let worker = client.clone();
    let (result, done) = std::sync::mpsc::channel();
    let thread = std::thread::spawn(move || {
        result.send(worker.call(&session("old"), "users.get", &[])).unwrap();
    });
    let started = Instant::now();
    while client.cooldown_remaining().is_zero() && started.elapsed() < Duration::from_secs(3) {
        std::thread::sleep(Duration::from_millis(5));
    }
    assert!(client.cooldown_remaining() > Duration::from_secs(2));
    client.cancel_pending();
    assert_eq!(done.recv_timeout(Duration::from_secs(2)).unwrap(), Err(Error::Cancelled));
    thread.join().unwrap();
    assert!(matches!(client.call(&session("new"), "users.get", &[]), Err(Error::RetryAfter {status:429,..})));
    assert_eq!(api.call_count(""), 1);
}

#[test]
fn cancellation_rejects_an_in_flight_response_from_the_previous_account() {
    let (started, seen) = std::sync::mpsc::channel();
    let (release, proceed) = std::sync::mpsc::channel();
    let api = FakeApi::start(move |_, _, _| {
        started.send(()).unwrap();
        proceed.recv_timeout(Duration::from_secs(3)).unwrap();
        (200, r#"{"response":[{"id":7,"first_name":"Old","last_name":"User"}]}"#.into())
    });
    let client = VkClient::with_base(&api.base).unwrap();
    let old = client.clone();
    let thread = std::thread::spawn(move || old.profile(&session("old")));
    seen.recv_timeout(Duration::from_secs(3)).unwrap();
    client.cancel_pending();
    release.send(()).unwrap();
    assert_eq!(thread.join().unwrap().unwrap_err(), Error::Cancelled);
    assert_eq!(api.call_count(""), 1);
}

#[test]
fn a_partial_mix_does_not_hide_a_permission_error() {
    let api = FakeApi::start(|_, body, _| {
        if body.split('&').any(|p| p == "offset=0") {
            (200, r#"{"response":[{"id":7,"owner_id":-2,"artist":"Fixture","title":"Example","duration":5}]}"#.into())
        } else {
            (403, "{}".into())
        }
    });
    let (app, _) = app_for(&api.base, "http://127.0.0.1:9/never".into());
    app.sign_in(session("token"));
    assert_eq!(app.mix().unwrap_err(), Error::Http(403));
    assert!(app.session_state().signed_in);
}

/// Скриптовый источник локальных адресов.
struct Script(Mutex<Vec<Fingerprint>>);

impl AddressSource for Script {
    fn read(&self) -> Fingerprint {
        let mut prints = self.0.lock().unwrap();
        if prints.len() > 1 { prints.remove(0) } else { prints[0] }
    }
}

fn print(ip: &str) -> Fingerprint {
    let ip = Some(ip.parse().unwrap());
    Fingerprint { v4: ip, v4_vk: ip, v6: None }
}

#[test]
fn the_app_tells_the_window_when_the_network_changes_and_settles() {
    let _serial = serial();
    let source = Arc::new(Script(Mutex::new(vec![print("192.168.1.5"), print("10.8.0.2")])));
    let events: Arc<Mutex<Vec<UiEvent>>> = Arc::default();
    let log = events.clone();
    let before = pm_engine::net::epoch();
    let app = App::new(
        VkClient::with_base("http://127.0.0.1:9").unwrap(),
        || Ok(Box::new(SimulatedSink::new(44_100, 2, 1.0)) as Box<dyn Sink>),
        Box::new(MemoryStore::default()),
        move |e| log.lock().unwrap().push(e),
        AppOptions {
            address_source: Some(source),
            network_config: MonitorConfig { poll: Duration::from_millis(20), confirm: Duration::from_millis(10) },
            ..AppOptions::default()
        },
    );
    // Ничего не играет и окно не сфокусировано: никто не смотрит.
    std::thread::sleep(Duration::from_millis(150));
    assert!(!events.lock().unwrap().iter().any(|e| matches!(e, UiEvent::Network { .. })));

    app.set_window_focused(true);
    let deadline = Instant::now() + Duration::from_secs(5);
    let states = || -> Vec<NetState> {
        events.lock().unwrap().iter().filter_map(|e| if let UiEvent::Network { state } = e { Some(*state) } else { None }).collect()
    };
    while states().len() < 2 {
        assert!(Instant::now() < deadline, "no network events: {:?}", states());
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(states(), vec![NetState::Changed, NetState::Ok]);
    assert!(pm_engine::net::epoch() > before, "pooled connections were dropped");
}
