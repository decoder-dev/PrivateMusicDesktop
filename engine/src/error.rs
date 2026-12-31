use std::fmt;

pub type Result<T> = std::result::Result<T, Error>;

/// Ошибки, на которые может реагировать UI. `Unauthorized` означает "sign in again".
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Error {
    Unauthorized,
    Offline,
    Timeout,
    /// VK ответил ошибкой API. `code` — это `error_code` VK.
    Vk { code: i64, message: String },
    Http(u16),
    /// Сервер просит не повторять запрос до истечения указанной задержки.
    RetryAfter { status: u16, seconds: u64 },
    /// Запрос изменения мог примениться на сервере, но подтверждение не получено.
    UnconfirmedWrite,
    /// Ответ не имел той формы, на которую мы рассчитываем.
    Format(String),
    Transport(String),
    /// Поток не удалось получить, расшифровать или декодировать.
    Stream(String),
    /// VK знает трек, но не дает по нему стрим (заблокировано правообладателем или в этом регионе, или
    /// только для подписчиков).
    Unavailable,
    Cancelled,
    InvalidRequest,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Unauthorized => write!(f, "The VK session has expired. Sign in again."),
            Error::Offline => write!(f, "No internet connection."),
            Error::Timeout => write!(f, "The request timed out."),
            Error::Vk { code, message } => write!(f, "VK error {code}: {message}"),
            Error::Http(status) => write!(f, "HTTP status {status}."),
            Error::RetryAfter { status, seconds } => write!(f, "HTTP status {status}; retry after {seconds} seconds."),
            Error::UnconfirmedWrite => write!(f, "The change could not be confirmed. Refresh the list before trying again."),
            Error::Format(what) => write!(f, "Unexpected response: {what}"),
            Error::Transport(what) => write!(f, "Network error: {what}"),
            Error::Stream(what) => write!(f, "Stream error: {what}"),
            Error::Unavailable => write!(f, "This track is not available from VK."),
            Error::Cancelled => write!(f, "Cancelled."),
            Error::InvalidRequest => write!(f, "Invalid request."),
        }
    }
}

impl std::error::Error for Error {}

impl From<reqwest::Error> for Error {
    fn from(err: reqwest::Error) -> Self {
        if err.is_builder() {
            Error::InvalidRequest
        } else if err.is_timeout() {
            Error::Timeout
        } else if err.is_connect() {
            Error::Offline
        } else if let Some(status) = err.status() {
            Error::Http(status.as_u16())
        } else {
            // `reqwest::Error` Display может встроить запрос URL, который для хостов потока содержит
            // подписанный токен. Оставляйте только вид.
            Error::Transport(err.without_url().to_string())
        }
    }
}

impl Error {
    /// Never expose arbitrary server text: `error_msg` can echo request parameters,
    /// URLs with tokens, captcha SIDs, or other credentials. Keep the numeric code
    /// and a fixed human-readable diagnostic (the access-denied hint is required
    /// by the existing album error classifier).
    pub(crate) fn from_vk(code: i64, untrusted_message: Option<&str>) -> Self {
        if code == 5 {
            return Self::Unauthorized;
        }
        let denied = untrusted_message.is_some_and(|message| {
            let lower = message.to_lowercase();
            ["access denied", "access to users audio", "permission to perform this action"]
                .iter().any(|phrase| lower.contains(phrase))
        });
        let message = match code {
            3 => "Unknown method passed",
            6 => "Too many requests per second",
            7 | 15 | 201 | 203 | 204 => "Access denied",
            9 => "Flood control",
            10 => "Internal server error",
            14 => "Manual verification is required in VK",
            17 => "Validation required",
            28 => "Application authorization required",
            100 => "Invalid or missing request parameter",
            _ if denied => "Access denied",
            _ => "Request rejected by VK",
        };
        Self::Vk { code, message: message.into() }
    }

    /// Стабильная машиночитаемая категория для UI.
    pub fn kind(&self) -> &'static str {
        match self {
            Error::Unauthorized => "unauthorized",
            Error::Offline => "offline",
            Error::Timeout => "timeout",
            Error::Vk { code:6 | 9, .. } => "rate",
            Error::Vk { code:10, .. } => "service",
            Error::Vk { .. } => "vk",
            Error::RetryAfter { status:429, .. } => "rate",
            Error::RetryAfter { .. } => "service",
            Error::UnconfirmedWrite => "unconfirmed",
            Error::Http(429) => "rate",
            Error::Http(408 | 500..=599) => "service",
            Error::Http(_) => "http",
            Error::Format(_) => "format",
            Error::Transport(_) => "network",
            Error::Stream(message) if message.contains("audio output") || message.starts_with("audio device") => "device",
            Error::Stream(_) => "stream",
            Error::Unavailable => "unavailable",
            Error::Cancelled => "cancelled",
            Error::InvalidRequest => "invalid",
        }
    }
}
