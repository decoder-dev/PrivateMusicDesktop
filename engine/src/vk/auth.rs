//! Превращает зарегистрированный веб-сеанс vk.ru (его файлы cookie) в токен API — тот же обмен, который
//! выполняет приложение iOS (`login.vk.ru/?act=web_token`).

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use reqwest::blocking::Client;
use reqwest::header::{ACCEPT, CONTENT_TYPE, COOKIE, ORIGIN, REFERER, SET_COOKIE, USER_AGENT};
use serde_json::Value;

use super::client::{read_api_body, retry_delay, Session};
use crate::net::{self, RequestBudget};
use super::model::int;
use crate::{Error, Result};

/// Идентификатор общедоступного веб-клиента VK, который использует сам веб-клиент vk.ru.
const WEB_CLIENT_ID: &str = "6287487";
const TOKEN_URL: &str = "https://login.vk.ru/?act=web_token";
const AUTH_BODY_LIMIT: usize = 256 * 1024;
const AUTH_BUDGET: Duration = Duration::from_secs(30);
const MAX_AUTH_WAIT: Duration = Duration::from_secs(8);
static EXCHANGE_SEQUENCE: AtomicU64 = AtomicU64::new(0);

/// Только признаки и числовой код: строки ответа VK могут содержать токены и коды входа.
#[derive(Debug)]
struct ResponseSummary {
    response_type: &'static str,
    has_data: bool,
    has_token: bool,
    error_code: Option<i64>,
}

impl ResponseSummary {
    fn from_body(body: &Value) -> Self {
        Self {
            response_type: match body.get("type").and_then(Value::as_str) {
                Some("okay") => "okay",
                Some("error") => "error",
                Some(_) => "other",
                None => "missing",
            },
            has_data: body.get("data").is_some_and(Value::is_object),
            has_token: body.pointer("/data/access_token").and_then(Value::as_str).is_some_and(|s| !s.trim().is_empty()),
            error_code: ["/error/error_code", "/data/error_code", "/error_code"]
                .iter()
                .find_map(|path| body.pointer(path).and_then(Value::as_i64)),
        }
    }
}

impl std::fmt::Display for ResponseSummary {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "type={} data={} token={} vk_code={:?}",
            self.response_type, self.has_data, self.has_token, self.error_code
        )
    }
}
/// Аудио-методы отвечают по-разному в зависимости от пользовательского агента мобильного приложения.
pub const API_USER_AGENT: &str =
    "KateMobileAndroid/56 lite-460 (Android 4.4.2; SDK 19; x86; unknown Android SDK built for x86; ru)";

pub fn exchange_web_session(cookie_header: &str, web_user_agent: &str) -> Result<Session> {
    exchange_at(TOKEN_URL, cookie_header, web_user_agent, now_unix())
}

/// Builds a session from a `web_token` answer that something else already
/// fetched (the Android sign-in plugin asks VK from inside its own browser
/// session, so the sign-in can wait out a 2FA step without losing the page).
/// `set_cookies` are the `Set-Cookie` headers of that answer, if any.
pub fn session_from_web_token(
    body_json: &str,
    cookie_header: &str,
    set_cookies: &[String],
    web_user_agent: &str,
) -> Result<Session> {
    let agent = web_user_agent.trim();
    if cookie_header.trim().is_empty() || agent.is_empty() {
        return Err(Error::Unauthorized);
    }
    if body_json.len() > AUTH_BODY_LIMIT {
        return Err(Error::Format("web_token response exceeds size limit".into()));
    }
    let body: Value = serde_json::from_str(body_json).map_err(|_| Error::Format("web_token body".into()))?;
    decode(&body, merge_cookies(cookie_header.trim(), set_cookies), agent, now_unix())
}

pub(crate) fn exchange_at(url: &str, cookie_header: &str, web_user_agent: &str, now: i64) -> Result<Session> {
    let exchange_id = EXCHANGE_SEQUENCE.fetch_add(1, Ordering::Relaxed) + 1;
    let started = std::time::Instant::now();
    let cookies = cookie_header.trim();
    let agent = web_user_agent.trim();
    if cookies.is_empty() || agent.is_empty() {
        log::info!(
            "web_token id={exchange_id}: skipped, cookies_present={} agent_present={}",
            !cookies.is_empty(),
            !agent.is_empty()
        );
        return Err(Error::Unauthorized);
    }
    // A custom endpoint is for loopback fixtures, not a way to send the
    // browser's cookies to an arbitrary host. Redirects are disabled below.
    let target = url::Url::parse(url).map_err(|_| Error::InvalidRequest)?;
    let local = match target.host() {
        Some(url::Host::Ipv4(ip)) => ip.is_loopback(),
        Some(url::Host::Ipv6(ip)) => ip.is_loopback(),
        Some(url::Host::Domain("localhost")) => true,
        _ => false,
    };
    if !target.username().is_empty() || target.password().is_some() || target.fragment().is_some()
        || !(target.as_str() == TOKEN_URL || local && matches!(target.scheme(), "http" | "https"))
    {
        return Err(Error::InvalidRequest);
    }
    let budget = RequestBudget::new(AUTH_BUDGET);
    let http = Client::builder()
        .retry(reqwest::retry::never())
        .timeout(Duration::from_secs(30))
        .connect_timeout(Duration::from_secs(15))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;

    const ATTEMPTS: u32 = 3;
    let mut attempt = 0;
    loop {
        attempt += 1;
        let last = attempt >= ATTEMPTS;
        let request_started = std::time::Instant::now();
        log::info!("web_token id={exchange_id}: request attempt={attempt}/{ATTEMPTS}");
        let sent = http
            .post(target.clone())
            .timeout(budget.remaining().ok_or(Error::Timeout)?.min(Duration::from_secs(15)))
            .header(CONTENT_TYPE, "application/x-www-form-urlencoded; charset=utf-8")
            .header(ACCEPT, "application/json")
            .header(ORIGIN, "https://vk.ru")
            .header(REFERER, "https://vk.ru/")
            .header(COOKIE, cookies)
            .header(USER_AGENT, agent)
            .body(format!("version=1&app_id={WEB_CLIENT_ID}"))
            .send();
        let response = match sent {
            Ok(r) => r,
            Err(err) => {
                let mapped = Error::from(err);
                log::warn!(
                    "web_token id={exchange_id}: request failed attempt={attempt} kind={} elapsed_ms={}",
                    mapped.kind(),
                    request_started.elapsed().as_millis()
                );
                if !last && net::is_connectivity(&mapped)
                    && budget.wait(Duration::from_secs_f64(retry_delay(attempt - 1, None, 1.0)))? {
                    continue;
                }
                return Err(mapped);
            }
        };
        let status = response.status().as_u16();
        let retryable = matches!(status, 408 | 429 | 500 | 502..=504);
        log::info!("web_token id={exchange_id}: response status={status} elapsed_ms={}", request_started.elapsed().as_millis());
        if retryable {
            let announced = net::retry_after(response.headers());
            let delay = announced.unwrap_or_else(|| Duration::from_secs_f64(retry_delay(attempt - 1, None, 1.0)))
                .max(Duration::from_millis(200));
            drop(response);
            if !last && delay <= MAX_AUTH_WAIT && budget.wait(delay)? {
                continue;
            }
            if announced.is_some() || status == 429 {
                return Err(Error::RetryAfter { status, seconds: (delay.as_secs_f64().ceil() as u64).max(1) });
            }
            return Err(Error::Http(status));
        }
        if !(200..300).contains(&status) {
            return Err(if status == 401 { Error::Unauthorized } else { Error::Http(status) });
        }
        let set_cookies: Vec<String> =
            response.headers().get_all(SET_COOKIE).iter().filter_map(|v| v.to_str().ok().map(str::to_string)).collect();
        let bytes = read_api_body(response, AUTH_BODY_LIMIT as u64, budget.remaining().ok_or(Error::Timeout)?)?;
        let body: Value = serde_json::from_slice(&bytes).map_err(|_| {
            log::warn!("web_token id={exchange_id}: invalid JSON response status={status}");
            Error::Format("web_token body".into())
        })?;
        let summary = ResponseSummary::from_body(&body);
        let result = decode(&body, merge_cookies(cookies, &set_cookies), agent, now);
        log::info!(
            "web_token id={exchange_id}: decoded {summary} result={} response_cookies={} total_ms={}",
            result.as_ref().err().map(Error::kind).unwrap_or("success"),
            set_cookies.len(),
            started.elapsed().as_millis()
        );
        return result;
    }
}

fn decode(body: &Value, cookies: String, web_user_agent: &str, now: i64) -> Result<Session> {
    match body.get("type").and_then(Value::as_str) {
        Some("okay") => {}
        Some("error") => {
            // A typed VK response distinguishes an expired login from throttling,
            // a challenge, etc. Never echo the body or treat a strange envelope
            // as proof that the user's locally stored session has expired.
            let code = ["/error/error_code", "/data/error_code", "/error_code"]
                .iter().find_map(|path| body.pointer(path));
            return match code {
                Some(value) => Err(super::model::exact_int(value).filter(|n| *n > 0)
                    .map(|code| Error::from_vk(code, None))
                    .unwrap_or_else(|| Error::Format("web_token error code".into()))),
                None if body.get("error_info").and_then(Value::as_str)
                    .is_some_and(|s| s.trim().eq_ignore_ascii_case("not signed in")) => Err(Error::Unauthorized),
                None => Err(Error::Format("web_token: unspecified refusal".into())),
            };
        }
        _ => return Err(Error::Format("web_token response type".into())),
    }
    let data = body.get("data").ok_or_else(|| Error::Format("web_token data".into()))?;
    let token = data
        .get("access_token")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|t| t.len() >= 16)
        .ok_or_else(|| Error::Format("web_token access_token".into()))?;
    let expires_at = data.get("expires").and_then(int).filter(|raw| *raw > 0).map(|raw| {
        // Текущий web_token возвращает секунды Unix; сохраняйте форму продолжительности работающей.
        if raw > 1_000_000_000 {
            raw
        } else {
            now.saturating_add(raw)
        }
    });
    Ok(Session {
        access_token: token.to_string(),
        user_id: data.get("user_id").and_then(super::model::exact_int).filter(|id| *id > 0),
        expires_at,
        api_user_agent: API_USER_AGENT.to_string(),
        refresh_cookie: cookies,
        web_user_agent: web_user_agent.to_string(), vkid: None,
    })
}

/// Исходные файлы cookie, наложенные на имена VK, повторно заданные в ответе.
pub(crate) fn merge_cookies(original: &str, set_cookie_headers: &[String]) -> String {
    let mut values: BTreeMap<String, String> = BTreeMap::new();
    for part in original.split(';') {
        if let Some((name, value)) = part.split_once('=') {
            let name = name.trim();
            if !name.is_empty() {
                values.insert(name.to_string(), value.to_string());
            }
        }
    }
    for header in set_cookie_headers {
        let pair = header.split(';').next().unwrap_or("");
        if let Some((name, value)) = pair.split_once('=') {
            let name = name.trim();
            if !name.is_empty() {
                values.insert(name.to_string(), value.trim().to_string());
            }
        }
    }
    values.iter().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("; ")
}

pub(crate) fn now_unix() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0)
}

impl Session {
    /// Обновите немного, прежде чем токен умрет.
    pub fn needs_refresh(&self, now: i64) -> bool {
        self.expires_at.map(|at| at.saturating_sub(now) < 300).unwrap_or(false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn decodes_unix_and_duration_expiry() {
        let ok = |expires: i64| json!({"type": "okay", "data": {"access_token": "0123456789abcdef0123", "user_id": 77, "expires": expires}});
        let s = decode(&ok(1_900_000_000), "a=b".into(), "ua", 1_000).unwrap();
        assert_eq!(s.expires_at, Some(1_900_000_000));
        assert_eq!(s.user_id, Some(77));
        let s = decode(&ok(3600), "a=b".into(), "ua", 1_000).unwrap();
        assert_eq!(s.expires_at, Some(4_600));
        let s = decode(&ok(0), "a=b".into(), "ua", 1_000).unwrap();
        assert_eq!(s.expires_at, None);
    }

    #[test]
    fn account_identity_must_be_a_positive_exact_integer() {
        for id in [json!(42.6), json!(0), json!(-9), json!("9223372036854775808"), json!(null)] {
            let body = json!({"type":"okay","data":{"access_token":"synthetic-fixture-token","user_id":id}});
            assert!(decode(&body, "a=b".into(), "fixture", 0).unwrap().user_id.is_none());
            assert!(super::super::model::parse_profile(&json!({"id":id,"first_name":"fixture"})).is_none());
        }
        assert_eq!(super::super::model::parse_profile(&json!({"id":"42","first_name":"fixture"})).unwrap().id, 42);
    }

    #[test]
    fn refusal_and_short_tokens_are_errors() {
        assert!(matches!(decode(&json!({"type": "error"}), String::new(), "ua", 0), Err(Error::Format(_))));
        assert_eq!(decode(&json!({"type": "error", "error_info":"not signed in"}), String::new(), "ua", 0).unwrap_err(), Error::Unauthorized);
        let short = json!({"type": "okay", "data": {"access_token": "short"}});
        assert!(matches!(decode(&short, String::new(), "ua", 0), Err(Error::Format(_))));
    }

    #[test]
    fn authentication_contract_distinguishes_rate_service_challenge_and_expiration() {
        for (code, expected) in [(5, "unauthorized"), (6, "rate"), (9, "rate"), (10, "service"), (14, "vk"), (17, "vk")] {
            let error = decode(&json!({"type":"error","error":{"error_code":code,"error_msg":"private-marker"}}),
                String::new(), "ua", 0).unwrap_err();
            assert_eq!(error.kind(), expected);
            assert!(!error.to_string().contains("private-marker"));
        }
        let oversized = " ".repeat(AUTH_BODY_LIMIT + 1);
        assert!(matches!(session_from_web_token(&oversized, "a=b", &[], "ua"), Err(Error::Format(_))));
        for url in ["https://unrelated.invalid/?act=web_token", "http://login.vk.ru/?act=web_token",
            "https://user:example@login.vk.ru/?act=web_token"] {
            assert!(matches!(exchange_at(url, "a=b", "ua", 0), Err(Error::InvalidRequest)));
        }
        let now = i64::MAX - 1;
        let s = decode(&json!({"type":"okay","data":{"access_token":"1234567890123456","expires":300}}),
            String::new(), "ua", now).unwrap();
        assert_eq!(s.expires_at, Some(i64::MAX));
        assert!(!s.needs_refresh(i64::MIN));
    }

    #[test]
    fn cookie_merge_overlays_response_cookies() {
        let merged = merge_cookies(
            "remixsid=old; remixlang=0",
            &["remixsid=new; Path=/; HttpOnly".to_string(), "remixnsid=fresh; Secure".to_string()],
        );
        assert_eq!(merged, "remixlang=0; remixnsid=fresh; remixsid=new");
    }

    #[test]
    fn a_fetched_answer_becomes_a_session() {
        let body = r#"{"type":"okay","data":{"access_token":"0123456789abcdef0123","user_id":5,"expires":3600}}"#;
        let s = session_from_web_token(body, "remixsid=old", &["remixsid=new; Path=/".to_string()], " ua ").unwrap();
        assert_eq!(s.access_token, "0123456789abcdef0123");
        assert_eq!(s.user_id, Some(5));
        assert_eq!(s.refresh_cookie, "remixsid=new");
        assert_eq!(s.web_user_agent, "ua");
        assert!(matches!(session_from_web_token(r#"{"type":"error"}"#, "a=b", &[], "ua"), Err(Error::Format(_))));
        assert!(matches!(session_from_web_token("not json", "a=b", &[], "ua"), Err(Error::Format(_))));
        assert_eq!(session_from_web_token(body, " ", &[], "ua").unwrap_err(), Error::Unauthorized);
    }

    #[test]
    fn empty_inputs_mean_not_signed_in() {
        assert_eq!(exchange_web_session("", "ua").unwrap_err(), Error::Unauthorized);
        assert_eq!(exchange_web_session("a=b", "  ").unwrap_err(), Error::Unauthorized);
    }

    #[test]
    fn refresh_window() {
        let mut s = decode(
            &json!({"type":"okay","data":{"access_token":"0123456789abcdef0123","expires":2_000_000_000i64}}),
            String::new(),
            "ua",
            0,
        )
        .unwrap();
        assert!(!s.needs_refresh(1_000));
        assert!(s.needs_refresh(2_000_000_000 - 100));
        s.expires_at = None;
        assert!(!s.needs_refresh(5));
    }
}
#[test]
fn response_diagnostics_never_include_untrusted_strings_or_credentials() {
    let secret = "CANARY-secret-token-code-cookie";
    let body = serde_json::json!({"type":secret,"data":{"access_token":secret,"user_id":secret},"error":{"error_code":5,"error_msg":secret}});
    let summary = ResponseSummary::from_body(&body);
    let output = format!("{summary} {summary:?}");
    assert!(!output.contains(secret));
    assert!(output.contains("type=other"));
    assert!(output.contains("token=true"));
    assert!(output.contains("Some(5)"));
}
