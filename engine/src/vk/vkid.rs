//! Renewal for an explicitly registered VK ID client (OAuth 2.1).
//! Never falls back to the legacy cookie exchange or changes client identity.
use std::time::Duration;
use rand::{rngs::OsRng, RngCore};
use reqwest::blocking::Client;
use serde_json::Value;
use super::client::{read_api_body, Session, VkIdRenewal};
use crate::{Error, Result};

const TOKEN_URL: &str = "https://id.vk.ru/oauth2/auth";
const MAX_RESPONSE: u64 = 64 * 1024;

fn valid_registration(config: &VkIdRenewal) -> bool {
    config.client_id.parse::<u64>().is_ok_and(|id| id > 0)
        && url::Url::parse(&config.redirect_uri).is_ok_and(|uri|
            uri.scheme() == "http" && uri.host_str() == Some("127.0.0.1")
            && uri.port().is_some_and(|p| p >= 1024)
            && uri.path() != "/" && uri.query().is_none() && uri.fragment().is_none()
            && uri.username().is_empty() && uri.password().is_none())
        && valid_token(&config.device_id, 1)
        && valid_token(&config.refresh_token, 16)
}

fn valid_token(s: &str, min: usize) -> bool {
    (min..=8192).contains(&s.len()) && s.bytes().all(|b| b.is_ascii_graphic())
}

fn random_state() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub(crate) fn renew(stale: &Session, now: i64) -> Result<Session> {
    let config = stale.vkid.as_ref().filter(|v| valid_registration(v)).ok_or(Error::InvalidRequest)?;
    let state = random_state();
    let client = Client::builder()
        .retry(reqwest::retry::never())
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(20))
        .build()?;
    // Refresh tokens may rotate. Never automatically repeat an ambiguous POST.
    let response = client.post(TOKEN_URL)
        .header(reqwest::header::ACCEPT, "application/json")
        .form(&[
            ("grant_type", "refresh_token"),
            ("client_id", config.client_id.as_str()),
            ("redirect_uri", config.redirect_uri.as_str()),
            ("device_id", config.device_id.as_str()),
            ("state", state.as_str()),
            ("refresh_token", config.refresh_token.as_str()),
        ])
        .send()?;
    let status = response.status().as_u16();
    if status == 429 || status == 503 {
        let delay = crate::net::retry_after(response.headers()).unwrap_or(Duration::from_secs(60));
        return Err(Error::RetryAfter { status, seconds: delay.as_secs().saturating_add(u64::from(delay.subsec_nanos()!=0)).max(1) });
    }
    let bytes = read_api_body(response, MAX_RESPONSE, Duration::from_secs(20))?;
    let body: Value = serde_json::from_slice(&bytes).map_err(|_| Error::Format("VK ID token response".into()))?;
    decode(stale, &state, status, &body, now)
}

fn decode(stale: &Session, state: &str, status: u16, body: &Value, now: i64) -> Result<Session> {
    if body.get("error").is_some() {
        // Only a definitive invalid grant means reauthentication. Other errors
        // (including invalid client or permission) do not delete stored credentials.
        return Err(match body.get("error").and_then(Value::as_str) {
            Some("invalid_grant") if (400..=401).contains(&status) => Error::Unauthorized,
            _ if (200..300).contains(&status) => Error::Format("VK ID rejected renewal".into()),
            _ => Error::Http(status),
        });
    }
    if !(200..300).contains(&status) { return Err(Error::Http(status)); }
    if body.get("state").and_then(Value::as_str) != Some(state) {
        return Err(Error::Format("VK ID state mismatch".into()));
    }
    let token = |field: &str| {
        body.get(field).and_then(Value::as_str).filter(|s| valid_token(s, 16))
            .map(str::to_owned).ok_or_else(|| Error::Format("VK ID token fields".into()))
    };
    let seconds = body.get("expires_in").and_then(Value::as_i64)
        .filter(|s| (1..=31_536_000).contains(s)).ok_or_else(|| Error::Format("VK ID expiration".into()))?;
    let id = body.get("user_id").map(|v| super::model::exact_int(v).filter(|id| *id>0).ok_or_else(|| Error::Format("VK ID user identity".into()))).transpose()?;
    if stale.user_id.zip(id).is_some_and(|(a,b)| a!=b) { return Err(Error::Format("VK ID account mismatch".into())); }
    let mut new = stale.clone();
    new.access_token = token("access_token")?;
    new.user_id = id.or(stale.user_id);
    new.expires_at = Some(now.saturating_add(seconds));
    new.refresh_cookie.clear();
    new.web_user_agent.clear();
    new.vkid.as_mut().ok_or(Error::InvalidRequest)?.refresh_token = token("refresh_token")?;
    Ok(new)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn fixture() -> Session {
        Session { access_token: "fixture-old-access".into(), user_id: Some(5), expires_at: Some(50),
            api_user_agent: "PrivateMusic".into(), refresh_cookie: String::new(), web_user_agent: String::new(),
            vkid: Some(VkIdRenewal { client_id: "123".into(), redirect_uri: "http://127.0.0.1:32160/callback".into(),
            device_id: "fixture-device".into(), refresh_token: "fixture-refresh-token".into() }) }
    }
    #[test]
    fn rotates_only_the_matching_official_session() {
        let old=fixture();
        assert!(valid_registration(old.vkid.as_ref().unwrap()));
        let body=json!({"state":"s","user_id":5,"access_token":"fixture-new-access","refresh_token":"fixture-new-refresh","expires_in":3600});
        let next=decode(&old,"s",200,&body,100).unwrap();
        assert_eq!(next.expires_at,Some(3700));
        assert_eq!(next.vkid.unwrap().refresh_token,"fixture-new-refresh");
        assert!(next.refresh_cookie.is_empty());
        assert!(decode(&old,"wrong",200,&body,100).is_err());
        let mut wrong=body; wrong["user_id"]=json!(6);
        assert!(decode(&old,"s",200,&wrong,100).is_err());
    }
    #[test]
    fn only_a_definitive_invalid_grant_expires_the_session() {
        let old=fixture();
        assert_eq!(decode(&old,"s",400,&json!({"error":"invalid_grant"}),100).unwrap_err(),Error::Unauthorized);
        assert_eq!(decode(&old,"s",400,&json!({"error":"invalid_client"}),100).unwrap_err(),Error::Http(400));
        assert!(decode(&old,"s",200,&json!({"state":"s"}),100).is_err());
    }
}
