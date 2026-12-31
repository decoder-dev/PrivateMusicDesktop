//! Сохранение входа между запусками приложения.
//!
//! Токен и cookie VK хранятся только в защищённом хранилище операционной системы:
//! Keychain, Credential Manager или Secret Service. При временной недоступности
//! хранилища текущая сессия продолжает работать в памяти, а запись можно повторить.

use std::sync::Mutex;

use crate::vk::Session;
use crate::{Error, Result};

pub trait SecretStore: Send + Sync {
    fn load(&self) -> Result<Option<Session>>;
    fn save(&self, session: &Session) -> Result<()>;
    fn clear(&self) -> Result<()>;
    /// Записывает явную замену учетной записи перед попыткой записи учетных данных.
    fn begin_login(&self) -> Result<()> {
        Ok(())
    }
    /// False для магазинов, которые забывают все на выходе.
    fn is_durable(&self) -> bool {
        true
    }
}

/// Сохраняет сеанс только в памяти. Используется в тестах и ​​в качестве запасного варианта, когда у OS
/// нет секретного хранилища.
#[derive(Default)]
pub struct MemoryStore(Mutex<Option<Session>>);

impl SecretStore for MemoryStore {
    fn is_durable(&self) -> bool {
        false
    }

    fn load(&self) -> Result<Option<Session>> {
        Ok(self.0.lock().unwrap_or_else(|p| p.into_inner()).clone())
    }

    fn save(&self, session: &Session) -> Result<()> {
        *self.0.lock().unwrap_or_else(|p| p.into_inner()) = Some(session.clone());
        Ok(())
    }

    fn clear(&self) -> Result<()> {
        *self.0.lock().unwrap_or_else(|p| p.into_inner()) = None;
        Ok(())
    }
}

/// Хранилище, которое держит всю сессию одним текстом за платформенным механизмом
/// (на Android это плагин `secure-store` поверх Android Keystore). Лимита на размер
/// записи там нет, поэтому ни разбиения, ни банков, ни контрольных сумм не нужно:
/// запись атомарна на стороне платформы.
pub trait BlobBackend: Send + Sync {
    fn read(&self) -> Result<Option<String>>;
    fn write(&self, text: &str) -> Result<()>;
    fn remove(&self) -> Result<()>;
}

pub struct BackendStore<B: BlobBackend>(B);

impl<B: BlobBackend> BackendStore<B> {
    pub fn new(backend: B) -> Self {
        Self(backend)
    }
}

impl<B: BlobBackend> SecretStore for BackendStore<B> {
    fn load(&self) -> Result<Option<Session>> {
        // Нечитаемый текст считается выходом из аккаунта, как и у хранилища ОС.
        Ok(self.0.read()?.and_then(|json| serde_json::from_str(&json).ok()))
    }

    fn save(&self, session: &Session) -> Result<()> {
        let json = serde_json::to_string(session).map_err(|e| Error::Format(e.to_string()))?;
        self.0.write(&json)
    }

    fn begin_login(&self) -> Result<()> {
        // Unlike a banked desktop keyring, the backend has one atomic slot.
        // An explicitly replaced account must not return if the new save fails.
        self.0.remove()
    }

    fn clear(&self) -> Result<()> {
        self.0.remove()
    }
}

// У системной связки ключей нет бэкенда под Android: там работает `BackendStore`.
#[cfg(not(target_os = "android"))]
mod os_keyring;
#[cfg(not(target_os = "android"))]
pub use os_keyring::{load_update_token, update_token, KeyringStore};

// Android updates use the public release endpoint; a separate GitHub token is not stored.
#[cfg(target_os = "android")]
pub fn update_token(_token: Option<&str>) -> Result<()> {
    Err(Error::Transport("secret store: not available on Android".into()))
}

#[cfg(target_os = "android")]
pub fn load_update_token() -> Result<Option<String>> {
    Ok(None)
}

/// Nonsecret on-disk manifests and caches share the same bounded, atomically
/// published write primitive. Creating a new inode also avoids following a
/// preexisting fixed-name temporary symlink or truncating a committed hard link.
pub(crate) mod disk {
    use std::fs::{self, File, OpenOptions};
    use std::io::{self, Read, Write};
    use std::path::Path;

    pub fn create_new(path: &Path) -> io::Result<File> {
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)] {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        options.open(path)
    }

    pub fn unique_suffix() -> String {
        format!("{:016x}", rand::random::<u64>())
    }

    /// Inspect the file actually opened, without following a replaced leaf
    /// symlink or blocking on a FIFO. It can still grow, so bound the read too.
    pub fn read_regular_bounded(path: &Path, limit: u64) -> io::Result<Vec<u8>> {
        let file = crate::stream::fetch::open_regular_file(path)?;
        let metadata = file.metadata()?;
        if !metadata.is_file() || metadata.len() > limit {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid manifest file"));
        }
        let mut bytes = Vec::new();
        file.take(limit.saturating_add(1)).read_to_end(&mut bytes)?;
        if bytes.len() as u64 > limit {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "manifest exceeds size limit"));
        }
        Ok(bytes)
    }

    /// Reserve a fresh, private backup before renaming: two openers must not
    /// both choose the same absent name and overwrite each other's original.
    pub fn preserve_damaged(path: &Path, backup: &Path) -> io::Result<()> {
        let name = backup.file_name().unwrap_or_default().to_string_lossy();
        for attempt in 0..17 {
            let destination = if attempt == 0 { backup.to_path_buf() }
                else { backup.with_file_name(format!("{name}-{}", unique_suffix())) };
            match create_new(&destination) {
                Ok(reservation) => drop(reservation),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {
                    if attempt == 0 && !fs::symlink_metadata(&destination)?.is_file() {
                        return Err(io::Error::new(io::ErrorKind::AlreadyExists, "unsafe backup destination"));
                    }
                    continue;
                }
                Err(error) => return Err(error),
            }
            // Atomically replace only the empty reservation we just created.
            if let Err(error) = fs::rename(path, &destination) {
                let _ = fs::remove_file(destination);
                return Err(error);
            }
            sync_directory(&destination);
            return Ok(());
        }
        Err(io::ErrorKind::AlreadyExists.into())
    }

    pub fn sync_directory(path: &Path) {
        #[cfg(unix)]
        if let Some(parent) = path.parent() {
            // The rename is already visible. Failure to sync a directory (for
            // example on a filesystem that does not support this) must not
            // make callers roll back a transaction that has been committed.
            if let Err(error) = File::open(parent).and_then(|dir| dir.sync_all()) {
                log::warn!("could not sync cache directory: {error}");
            }
        }
        #[cfg(not(unix))]
        let _ = path;
    }

    pub fn write_atomic(path: &Path, bytes: &[u8]) -> io::Result<()> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let filename = path.file_name().unwrap_or_default().to_string_lossy();
        for _ in 0..16 {
            let temporary = path.with_file_name(format!(".{filename}.{}.part", unique_suffix()));
            let mut file = match create_new(&temporary) {
                Ok(file) => file,
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(error) => return Err(error),
            };
            let result = file.write_all(bytes).and_then(|_| file.sync_all());
            drop(file); // Windows cannot rename an open, unshareable handle.
            let result = result.and_then(|_| fs::rename(&temporary, path));
            if result.is_err() {
                let _ = fs::remove_file(temporary);
            } else {
                sync_directory(path);
            }
            return result;
        }
        Err(io::ErrorKind::AlreadyExists.into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(crate) fn sample() -> Session {
        Session {
            access_token: "0123456789abcdef0123".into(),
            user_id: Some(5),
            expires_at: Some(1_900_000_000),
            api_user_agent: "ua".into(),
            refresh_cookie: "remixsid=abc".into(),
            web_user_agent: "web".into(), vkid: None,
        }
    }

    #[test]
    fn memory_store_round_trip() {
        let store = MemoryStore::default();
        assert!(store.load().unwrap().is_none());
        store.save(&sample()).unwrap();
        assert_eq!(store.load().unwrap().unwrap().user_id, Some(5));
        store.clear().unwrap();
        assert!(store.load().unwrap().is_none());
    }

    #[test]
    fn session_survives_json() {
        let json = serde_json::to_string(&sample()).unwrap();
        let back: Session = serde_json::from_str(&json).unwrap();
        assert_eq!(back.access_token, "0123456789abcdef0123");
        assert_eq!(back.refresh_cookie, "remixsid=abc");
    }

    struct MemoryBlob(Mutex<Option<String>>);

    impl BlobBackend for MemoryBlob {
        fn read(&self) -> Result<Option<String>> {
            Ok(self.0.lock().unwrap().clone())
        }
        fn write(&self, text: &str) -> Result<()> {
            *self.0.lock().unwrap() = Some(text.to_string());
            Ok(())
        }
        fn remove(&self) -> Result<()> {
            *self.0.lock().unwrap() = None;
            Ok(())
        }
    }

    #[test]
    fn backend_store_keeps_a_long_session_whole() {
        let store = BackendStore::new(MemoryBlob(Mutex::new(None)));
        assert!(store.load().unwrap().is_none());
        let mut session = sample();
        session.refresh_cookie = "remixsid=ё😀".repeat(3000);
        store.save(&session).unwrap();
        assert_eq!(store.load().unwrap().unwrap().refresh_cookie, session.refresh_cookie);
        store.clear().unwrap();
        assert!(store.load().unwrap().is_none());
    }

    #[test]
    fn explicit_account_replacement_does_not_restore_the_previous_blob() {
        let store = BackendStore::new(MemoryBlob(Mutex::new(None)));
        let mut session = sample();
        store.save(&session).unwrap();
        store.begin_login().unwrap();
        assert!(store.load().unwrap().is_none()); // replacement is not persisted yet
        session.user_id = Some(6);
        store.save(&session).unwrap();
        assert_eq!(store.load().unwrap().unwrap().user_id, Some(6));
    }

    #[test]
    fn backend_store_treats_garbage_as_signed_out() {
        let store = BackendStore::new(MemoryBlob(Mutex::new(Some("not json".into()))));
        assert!(store.load().unwrap().is_none());
    }
}
