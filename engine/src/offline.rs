//! Загруженные треки: аудиофайлы в собственной папке приложения плюс индекс.
//!
//! Файл содержит элементарный поток, который плеер мог бы создать из сети (расшифровать,
//! демультиплексировать), поэтому для его воспроизведения не требуется ни VK, ни Интернета. Окно
//! никогда не называет файл: треки ищутся по идентификатору, а имена файлов здесь составляются только
//! из цифр.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::{self, Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use crate::store::disk;
use crate::stream::fetch::{safe_offline_name, OFFLINE_SCHEME};
use crate::stream::ElementaryKind;
use crate::vk::Track;
use crate::{Error, Result};

const INDEX: &str = "index.json";
const MAX_INDEX_BYTES: u64 = 64 * 1024 * 1024;

fn remote_stem(track: &Track) -> String {
    // unsigned_abs also handles the minimum representable owner ID.
    let owner = if track.owner_id < 0 { format!("m{}", track.owner_id.unsigned_abs()) } else { track.owner_id.to_string() };
    format!("{owner}_{}", track.track_id)
}

fn generation_matches(stem: &str, preferred: &str) -> bool {
    stem == preferred || stem.strip_prefix(preferred).and_then(|suffix| suffix.strip_prefix('-')).is_some_and(|suffix| {
        suffix.len() == 16 && suffix.bytes().all(|c| c.is_ascii_hexdigit())
    })
}

fn local_digest(stem: &str) -> Option<&str> {
    let candidate = stem.strip_prefix("local_")?.split('-').next()?;
    (candidate.len() == 64 && candidate.bytes().all(|c| c.is_ascii_hexdigit())).then_some(candidate)
}

fn local_id(digest: &str) -> Option<i64> {
    let prefix = u64::from_str_radix(digest.get(..16)?, 16).ok()?;
    Some(((prefix & ((1u64 << 53) - 1)) as i64).max(1))
}

/// A hostile or corrupted index must not name another track's file, even
/// when the filename itself is confined to the download directory.
fn valid_entry(entry: &OfflineTrack) -> bool {
    if !safe_offline_name(&entry.file) || entry.track.track_id <= 0 || entry.bytes == 0 { return false; }
    let Some((stem, ext)) = entry.file.rsplit_once('.') else { return false };
    if entry.track.is_local() {
        let Some(digest) = local_digest(stem) else { return false };
        entry.bytes <= crate::local_audio::MAXIMUM_BYTES && crate::local_audio::EXTENSIONS.contains(&ext)
            && local_id(digest) == Some(entry.track.track_id)
            && generation_matches(stem, &format!("local_{digest}"))
    } else {
        matches!(ext, "aac" | "mp3") && generation_matches(stem, &remote_stem(&entry.track))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct OfflineTrack {
    pub track: Track,
    pub file: String,
    pub bytes: u64,
    /// Unix-секунды.
    pub added: u64,
}

/// Public file facts; private cache names and paths are never serialized to the UI.
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct DownloadDetails {
    pub bytes: u64,
    pub added: u64,
    pub format: String,
    pub available: bool,
}

#[derive(Default)]
struct OfflineIndex {
    entries: BTreeMap<String, OfflineTrack>,
    /// A valid local import with a missing/damaged cache file is not a
    /// playable download. Keep its edited labels until removal or re-import
    /// of the same original, even across subsequent saves and restarts.
    missing_locals: BTreeSet<String>,
}

pub struct OfflineStore {
    writes: Mutex<()>,
    dir: PathBuf,
    index: Mutex<OfflineIndex>,
}

/// A complete private copy not yet in the index. Cancellation leaves previous
/// entries intact and removes only this writer's exclusively created file.
pub(crate) struct StagedRemote<'a> {
    store: &'a OfflineStore,
    entry: Option<OfflineTrack>,
}

impl StagedRemote<'_> {
    pub(crate) fn commit(mut self) -> Result<OfflineTrack> {
        let _write = self.store.writes.lock().unwrap_or_else(|p| p.into_inner());
        self.store.commit_media(self.entry.take().expect("uncommitted remote file"))
    }
}

impl Drop for StagedRemote<'_> {
    fn drop(&mut self) {
        if let Some(entry) = self.entry.take() {
            let _ = fs::remove_file(self.store.dir.join(entry.file));
        }
    }
}

fn media_exists(dir: &Path, entry: &OfflineTrack) -> bool {
    fs::symlink_metadata(dir.join(&entry.file))
        .is_ok_and(|file| file.is_file() && file.len() > 0 && file.len() == entry.bytes)
}

/// Re-importing the same local file is also an explicit opportunity to
/// repair same-size corruption. Normal playback does not rehash large files.
fn local_media_matches(dir: &Path, entry: &OfflineTrack, digest: &str) -> bool {
    use sha2::{Digest, Sha256};
    if !media_exists(dir, entry) || entry.bytes > crate::local_audio::MAXIMUM_BYTES { return false; }
    let Ok(file) = crate::stream::fetch::open_regular_file(&dir.join(&entry.file)) else { return false; };
    let mut hash = Sha256::new();
    let Ok(bytes) = io::copy(&mut file.take(entry.bytes.saturating_add(1)), &mut hash) else { return false; };
    bytes == entry.bytes && format!("{:x}", hash.finalize()) == digest
}

fn now() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

impl OfflineStore {
    /// Открывает (или создает) папку. Поврежденный индекс откладывается, это не фатально.
    pub fn open(dir: impl Into<PathBuf>) -> Result<Self> {
        let dir = dir.into();
        fs::create_dir_all(&dir).map_err(|e| Error::Stream(format!("downloads folder: {e}")))?;
        let path = dir.join(INDEX);
        let index = match disk::read_regular_bounded(&path, MAX_INDEX_BYTES) {
            Ok(bytes) => match serde_json::from_slice::<Vec<OfflineTrack>>(&bytes) {
                Ok(entries) => entries,
                Err(error) => {
                    log::warn!("downloads index unreadable ({error}); preserving it before starting a new one");
                    disk::preserve_damaged(&path, &dir.join("index.damaged.json"))
                        .map_err(|e| Error::Stream(format!("preserving the downloads index: {e}")))?;
                    Vec::new()
                }
            },
            Err(error) if error.kind() == io::ErrorKind::NotFound => Vec::new(),
            // Never replace an unreadable index with an empty one.
            Err(error) => return Err(Error::Stream(format!("reading the downloads index: {error}"))),
        };
        let mut state = OfflineIndex::default();
        for mut entry in index.into_iter().filter(valid_entry) {
            let id = entry.track.id();
            if media_exists(&dir, &entry) {
                state.missing_locals.remove(&id);
            } else if entry.track.is_local() && !state.entries.contains_key(&id) {
                state.missing_locals.insert(id.clone());
            } else {
                continue;
            }
            entry.track.stream_url = None;
            state.entries.insert(id, entry);
        }
        Ok(Self { writes: Mutex::new(()), dir, index: Mutex::new(state) })
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, OfflineIndex> {
        self.index.lock().unwrap_or_else(|p| p.into_inner())
    }

    /// Сначала самые новые.
    pub fn list(&self) -> Vec<OfflineTrack> {
        let state = self.lock();
        let mut all: Vec<_> = state.entries.iter().filter(|(id, _)| !state.missing_locals.contains(*id))
            .map(|(_, entry)| entry.clone()).collect();
        drop(state);
        all.sort_by(|a, b| b.added.cmp(&a.added).then(a.file.cmp(&b.file)));
        all
    }

    pub fn details(&self, track_id: &str) -> Option<DownloadDetails> {
        let entry = self.lock().entries.get(track_id)?.clone();
        if !valid_entry(&entry) { return None; }
        let format = match Path::new(&entry.file).extension()?.to_str()? {
            "mp3" => "MP3",
            "aac" => "AAC",
            "m4a" => "M4A",
            "wav" => "WAV",
            "flac" => "FLAC",
            _ => return None,
        };
        let available = media_exists(&self.dir, &entry);
        Some(DownloadDetails { bytes: entry.bytes, added: entry.added, format: format.into(), available })
    }

    pub fn contains(&self, track_id: &str) -> bool {
        let state = self.lock();
        state.entries.contains_key(track_id) && !state.missing_locals.contains(track_id)
    }

    /// Адрес `offline:` понятен плееру, если он скачан.
    pub fn address(&self, track_id: &str) -> Option<String> {
        let state = self.lock();
        if state.missing_locals.contains(track_id) { return None; }
        let entry = state.entries.get(track_id)?.clone();
        drop(state);
        let valid = valid_entry(&entry) && media_exists(&self.dir, &entry);
        valid.then(|| format!("{OFFLINE_SCHEME}{}", entry.file))
    }

    pub fn total_bytes(&self) -> u64 {
        let state = self.lock();
        state.entries.iter().filter(|(id, _)| !state.missing_locals.contains(*id))
            .fold(0u64, |total, (_, entry)| total.saturating_add(entry.bytes))
    }

    /// The new media is written under a fresh filename, never over the
    /// committed file. The index is the single publication point. If a
    /// process stops before that point, the previous indexed media remains
    /// playable. Unindexed files are not treated as downloads on restart.
    fn stage_media(&self, id: &str, stem: &str, ext: &str) -> Result<(String, fs::File)> {
        for attempt in 0..17 {
            let file = if attempt == 0 { format!("{stem}.{ext}") }
                else { format!("{stem}-{}.{ext}", disk::unique_suffix()) };
            if !safe_offline_name(&file) { return Err(Error::InvalidRequest); }
            // The currently indexed generation may be temporarily missing.
            // Never make that path visible with partial bytes before commit.
            if attempt == 0 && self.lock().entries.get(id).is_some_and(|entry| entry.file == file) { continue; }
            match disk::create_new(&self.dir.join(&file)) {
                Ok(output) => return Ok((file, output)),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(error) => return Err(Error::Stream(format!("staging audio: {error}"))),
            }
        }
        Err(Error::Stream("could not create a new audio file".into()))
    }

    fn commit_media(&self, entry: OfflineTrack) -> Result<OfflineTrack> {
        let mut index = self.lock();
        let id = entry.track.id();
        let previous = index.entries.insert(id.clone(), entry.clone());
        if let Err(error) = self.write_index(&index.entries) {
            index.entries.remove(&id);
            if let Some(previous) = previous { index.entries.insert(id, previous); }
            let _ = fs::remove_file(self.dir.join(&entry.file));
            return Err(error);
        }
        index.missing_locals.remove(&id);
        if let Some(previous) = previous.filter(|old| old.file != entry.file) {
            // After publication the previous file is unreachable. Windows
            // may hold it open during playback; retaining it is safer than
            // making the successfully committed replacement look like a failure.
            let _ = fs::remove_file(self.dir.join(&previous.file));
        }
        Ok(entry)
    }

    /// Import only a file already validated by the local audio probe. The UI
    /// never supplies a destination name or filesystem path.
    pub fn import_local(&self, mut audio: crate::local_audio::LocalAudio) -> Result<OfflineTrack> {
        use sha2::{Digest, Sha256};
        let _write = self.writes.lock().unwrap_or_else(|p| p.into_inner());
        let stem = format!("local_{}", audio.digest);
        let canonical = OfflineTrack {
            track: audio.track.clone(), file: format!("{stem}.{}", audio.extension),
            bytes: audio.bytes, added: 0,
        };
        if !audio.track.is_local() || !valid_entry(&canonical) { return Err(Error::InvalidRequest); }
        let id = audio.track.id();
        let existing = self.lock().entries.get(&id).cloned();
        let added = existing.as_ref().map_or_else(now, |entry| entry.added);
        if let Some(existing) = existing {
            let Some((stored_stem, stored_ext)) = existing.file.rsplit_once('.') else { return Err(Error::InvalidRequest); };
            if stored_ext != audio.extension || !generation_matches(stored_stem, &stem) { return Err(Error::InvalidRequest); }
            if local_media_matches(&self.dir, &existing, &audio.digest) {
                self.lock().missing_locals.remove(&id);
                return Ok(existing);
            }
            // Rebuilding a missing/damaged local copy must keep the labels
            // the user has edited in the library.
            audio.track.title = existing.track.title;
            audio.track.artist = existing.track.artist;
            audio.track.album_title = existing.track.album_title;
        }
        audio.file.rewind().map_err(|_| Error::InvalidRequest)?;
        let (file, mut output) = self.stage_media(&id, &stem, &audio.extension)?;
        let target = self.dir.join(&file);
        let copied = (|| -> io::Result<(u64, String)> {
            let mut hash = Sha256::new();
            let mut count = 0u64;
            let mut block = [0; 65_536];
            loop {
                let n = audio.file.read(&mut block)?;
                if n == 0 { break; }
                count += n as u64;
                if count > crate::local_audio::MAXIMUM_BYTES { return Err(io::ErrorKind::InvalidData.into()); }
                output.write_all(&block[..n])?;
                hash.update(&block[..n]);
            }
            output.sync_all()?;
            Ok((count, format!("{:x}", hash.finalize())))
        })();
        drop(output);
        if !copied.is_ok_and(|(bytes, digest)| bytes == audio.bytes && digest == audio.digest) {
            let _ = fs::remove_file(&target); return Err(Error::InvalidRequest);
        }
        disk::sync_directory(&target);
        self.commit_media(OfflineTrack { track: audio.track, file, bytes: audio.bytes, added })
    }

    /// Edit only an imported file's local library labels. The original picker
    /// source, cached audio bytes, content-derived identity and import time
    /// stay unchanged. No VK method is called for these edits.
    pub fn update_local_metadata(
        &self,
        track_id: &str,
        title: &str,
        artist: &str,
        album: Option<&str>,
    ) -> Result<OfflineTrack> {
        fn label(raw: &str) -> Result<String> {
            // Imported labels are bounded to 500 characters by the probe too.
            if raw.len() > 2000 || raw.chars().any(char::is_control) { return Err(Error::InvalidRequest); }
            let trimmed = raw.trim();
            if trimmed.chars().count() > 500 { return Err(Error::InvalidRequest); }
            Ok(trimmed.to_owned())
        }
        let title = label(title)?;
        let artist = label(artist)?;
        let album = album.map(label).transpose()?.filter(|text| !text.is_empty());
        if title.is_empty() { return Err(Error::InvalidRequest); }

        let _write = self.writes.lock().unwrap_or_else(|p| p.into_inner());
        let mut index = self.lock();
        let existing = index.entries.get(track_id).ok_or(Error::Unavailable)?;
        if !existing.track.is_local() || !valid_entry(existing) { return Err(Error::InvalidRequest); }
        if !media_exists(&self.dir, existing) { return Err(Error::Unavailable); }
        if existing.track.title == title && existing.track.artist == artist && existing.track.album_title == album {
            return Ok(existing.clone());
        }
        let mut updated = existing.clone();
        updated.track.title = title;
        updated.track.artist = artist;
        updated.track.album_title = album;
        let previous = index.entries.insert(track_id.to_owned(), updated.clone());
        if let Err(error) = self.write_index(&index.entries) {
            if let Some(previous) = previous { index.entries.insert(track_id.to_owned(), previous); }
            return Err(error);
        }
        Ok(updated)
    }

    pub fn save(&self, track: &Track, kind: ElementaryKind, audio: &[u8]) -> Result<OfflineTrack> {
        self.stage_remote(track, kind, audio)?.commit()
    }

    pub(crate) fn stage_remote(&self, track: &Track, kind: ElementaryKind, audio: &[u8]) -> Result<StagedRemote<'_>> {
        if track.track_id <= 0 || track.owner_id == 0 || audio.is_empty() {
            return Err(Error::InvalidRequest);
        }
        let extension = match kind {
            ElementaryKind::AdtsAac => "aac",
            ElementaryKind::Mp3 => "mp3",
            ElementaryKind::LocalFile => return Err(Error::InvalidRequest),
        };
        let (file, mut output) = self.stage_media(&track.id(), &remote_stem(track), extension)?;
        let result = output.write_all(audio).and_then(|_| output.sync_all());
        drop(output);
        if let Err(error) = result {
            let _ = fs::remove_file(self.dir.join(&file));
            return Err(Error::Stream(format!("saving the download: {error}")));
        }
        disk::sync_directory(&self.dir.join(&file));
        Ok(StagedRemote { store: self, entry: Some(OfflineTrack {
            track: Track { stream_url: None, ..track.clone() },
            file,
            bytes: audio.len() as u64,
            added: now(),
        }) })
    }

    pub fn remove(&self, track_id: &str) -> Result<bool> {
        let _write = self.writes.lock().unwrap_or_else(|p| p.into_inner());
        let mut index = self.lock();
        let Some(entry) = index.entries.get(track_id).cloned() else { return Ok(false) };
        let path = self.dir.join(&entry.file);
        // Reject non-file entries before publishing removal. A symlink can be
        // unlinked safely; its target is never opened or deleted.
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.is_file() || meta.file_type().is_symlink() => {},
            Ok(_) => return Err(Error::Stream("download is not a regular file".into())),
            Err(error) if error.kind() == io::ErrorKind::NotFound => {},
            Err(error) => return Err(Error::Stream(format!("checking download: {error}"))),
        }
        index.entries.remove(track_id);
        if let Err(error) = self.write_index(&index.entries) {
            index.entries.insert(track_id.into(), entry);
            return Err(error);
        }
        match fs::remove_file(&path) {
            Ok(()) => {},
            Err(error) if error.kind() == io::ErrorKind::NotFound => {},
            Err(error) => {
                // Removal was already committed; restore the record when
                // possible, but keep the in-memory state aligned with disk
                // if the index cannot be rolled back.
                index.entries.insert(track_id.into(), entry);
                if let Err(rollback) = self.write_index(&index.entries) {
                    index.entries.remove(track_id);
                    index.missing_locals.remove(track_id);
                    log::warn!("could not restore downloads index after removal failure: {rollback}");
                }
                return Err(Error::Stream(format!("removing the download: {error}")));
            }
        }
        index.missing_locals.remove(track_id);
        disk::sync_directory(&path);
        Ok(true)
    }

    fn write_index(&self, index: &BTreeMap<String, OfflineTrack>) -> Result<()> {
        let list: Vec<&OfflineTrack> = index.values().collect();
        let json = serde_json::to_vec_pretty(&list).map_err(|e| Error::Format(e.to_string()))?;
        if json.len() as u64 > MAX_INDEX_BYTES { return Err(Error::Format("downloads index is too large".into())); }
        disk::write_atomic(&self.dir.join(INDEX), &json).map_err(|e| Error::Stream(format!("downloads index: {e}")))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track(owner: i64, id: i64) -> Track {
        Track {
            track_id: id, owner_id: owner, title: format!("T{id}"), artist: "A".into(), album_title: None, duration: 10,
            stream_url: Some("https://cdn.example/x.m3u8".into()), artwork_url: None, access_key: Some("k".into()),
            lyrics_id: None, is_hq: false, track_code: None, artists: Vec::new(), album: None,
        }
    }

    #[test]
    fn a_failed_index_write_removes_the_new_file_and_keeps_the_old_index() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        fs::create_dir(dir.path().join(INDEX)).unwrap();
        let error = store.save(&track(7, 1), ElementaryKind::Mp3, b"audio").unwrap_err();
        assert!(matches!(error, Error::Stream(_)));
        assert!(store.list().is_empty(), "the in-memory index rolls back");
        assert!(!dir.path().join("7_1.mp3").exists(), "the audio file is not left without an index");
    }

    #[test]
    fn cancelling_a_staged_remote_copy_keeps_the_committed_file_and_index() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let track = track(7, 42);
        let old = store.save(&track, ElementaryKind::Mp3, b"old fixture").unwrap();
        let files = fs::read_dir(dir.path()).unwrap().count();
        let staged = store.stage_remote(&track, ElementaryKind::Mp3, b"new fixture").unwrap();
        assert_eq!(store.list(), vec![old.clone()]);
        assert_eq!(fs::read(dir.path().join(&old.file)).unwrap(), b"old fixture");
        drop(staged);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), files);
        assert_eq!(OfflineStore::open(dir.path()).unwrap().list(), vec![old]);
    }

    #[test]
    fn failed_same_format_replacement_and_removal_keep_committed_audio() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let old = store.save(&track(7, 1), ElementaryKind::Mp3, b"old").unwrap();
        let index = dir.path().join(INDEX);
        let backup = dir.path().join("previous-index");
        fs::rename(&index, &backup).unwrap();
        fs::create_dir(&index).unwrap(); // index replacement must fail after staging
        assert!(store.save(&track(7, 1), ElementaryKind::Mp3, b"new").is_err());
        assert!(store.remove("7_1").is_err());
        assert_eq!(store.list(), vec![old.clone()]);
        assert_eq!(fs::read(dir.path().join(&old.file)).unwrap(), b"old");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 3); // no orphan from the failed attempt
        fs::remove_dir(&index).unwrap();
        fs::rename(&backup, &index).unwrap();
        assert_eq!(OfflineStore::open(dir.path()).unwrap().list(), vec![old]);
    }

    #[test]
    fn mismatched_index_identity_is_not_allowed_to_alias_another_track() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let original = store.save(&track(7, 1), ElementaryKind::Mp3, b"one").unwrap();
        let other = OfflineTrack { track: track(8, 2), ..original.clone() };
        fs::write(dir.path().join(INDEX), serde_json::to_vec(&[original.clone(), other]).unwrap()).unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        assert_eq!(store.list(), vec![original.clone()]);
        assert!(!store.remove("8_2").unwrap());
        assert_eq!(fs::read(dir.path().join(original.file)).unwrap(), b"one");
    }

    #[test]
    fn repeated_index_damage_preserves_both_originals() {
        let dir = tempfile::tempdir().unwrap();
        for bytes in [b"first".as_slice(), b"second".as_slice()] {
            fs::write(dir.path().join(INDEX), bytes).unwrap();
            assert!(OfflineStore::open(dir.path()).unwrap().list().is_empty());
        }
        let mut backups: Vec<_> = fs::read_dir(dir.path()).unwrap()
            .map(|file| fs::read(file.unwrap().path()).unwrap()).collect();
        backups.sort();
        assert_eq!(backups, vec![b"first".to_vec(), b"second".to_vec()]);
    }

    #[test]
    fn supported_integer_owner_ids_survive_round_trip() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let t = track(i64::MIN, 1);
        store.save(&t, ElementaryKind::AdtsAac, b"test").unwrap();
        assert!(OfflineStore::open(dir.path()).unwrap().address(&t.id()).is_some());
        assert_eq!(store.update_local_metadata(&t.id(), "X", "Y", None), Err(Error::InvalidRequest));
    }

    #[test]
    fn saves_lists_and_survives_a_restart() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let saved = store.save(&track(-5, 9), ElementaryKind::Mp3, b"audio").unwrap();
        assert_eq!(saved.file, "m5_9.mp3");
        assert_eq!(saved.track.stream_url, None, "expiring addresses are not kept");
        assert_eq!(store.address("-5_9").as_deref(), Some("offline:m5_9.mp3"));
        store.save(&track(7, 1), ElementaryKind::AdtsAac, b"aac!").unwrap();
        assert_eq!(store.total_bytes(), 9);

        let reopened = OfflineStore::open(dir.path()).unwrap();
        assert_eq!(reopened.list().len(), 2);
        assert!(reopened.contains("7_1"));
    }

    #[test]
    fn saving_with_a_new_container_removes_the_previous_file() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        store.save(&track(7, 1), ElementaryKind::Mp3, b"mp3").unwrap();
        assert!(dir.path().join("7_1.mp3").exists());
        store.save(&track(7, 1), ElementaryKind::AdtsAac, b"aac").unwrap();
        assert!(!dir.path().join("7_1.mp3").exists());
        assert!(dir.path().join("7_1.aac").exists());
    }

    #[test]
    fn concurrent_saves_of_the_same_track_keep_complete_audio_and_index() {
        let dir = tempfile::tempdir().unwrap();
        let store = std::sync::Arc::new(OfflineStore::open(dir.path()).unwrap());
        let barrier = std::sync::Arc::new(std::sync::Barrier::new(8));
        let workers: Vec<_> = (0..8).map(|value| {
            let (store, barrier) = (store.clone(), barrier.clone());
            std::thread::spawn(move || {
                barrier.wait();
                store.save(&track(7, 1), ElementaryKind::Mp3, &vec![value; 65536]).unwrap();
            })
        }).collect();
        for worker in workers { worker.join().unwrap(); }
        let audio = fs::read(dir.path().join(&store.list()[0].file)).unwrap();
        assert_eq!(audio.len(), 65536);
        assert!(audio.iter().all(|byte| *byte == audio[0]));
        let reopened = OfflineStore::open(dir.path()).unwrap();
        assert_eq!(reopened.list().len(), 1);
        assert_eq!(reopened.total_bytes(), 65536);
    }

    #[test]
    fn removing_deletes_the_file_and_a_missing_file_drops_the_entry() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        store.save(&track(7, 1), ElementaryKind::Mp3, b"a").unwrap();
        store.save(&track(7, 2), ElementaryKind::Mp3, b"b").unwrap();
        assert!(store.remove("7_1").unwrap());
        assert!(!dir.path().join("7_1.mp3").exists());
        assert!(!store.remove("7_1").unwrap());
        std::fs::remove_file(dir.path().join("7_2.mp3")).unwrap(); // удалено вручную
        assert!(OfflineStore::open(dir.path()).unwrap().list().is_empty());
    }

    #[test]
    fn a_failed_file_removal_keeps_the_index_and_reports_an_error() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        let entry = store.save(&track(7, 1), ElementaryKind::Mp3, b"audio").unwrap();
        fs::remove_file(dir.path().join(&entry.file)).unwrap();
        fs::create_dir(dir.path().join(&entry.file)).unwrap();
        assert!(store.remove("7_1").is_err());
        assert!(store.contains("7_1"));
        assert!(store.address("7_1").is_none());
    }

    #[test]
    fn unreadable_or_unpreservable_indexes_are_never_replaced_with_an_empty_library() {
        let dir = tempfile::tempdir().unwrap();
        fs::create_dir(dir.path().join(INDEX)).unwrap();
        assert!(OfflineStore::open(dir.path()).is_err());
        fs::remove_dir(dir.path().join(INDEX)).unwrap();
        fs::write(dir.path().join(INDEX), b"broken index").unwrap();
        fs::create_dir(dir.path().join("index.damaged.json")).unwrap();
        assert!(OfflineStore::open(dir.path()).is_err());
        assert_eq!(fs::read(dir.path().join(INDEX)).unwrap(), b"broken index");
    }

    #[test]
    fn inconsistent_file_sizes_in_an_index_do_not_become_downloads_or_overflow_totals() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("7_1.mp3"), b"a").unwrap();
        fs::write(dir.path().join("7_2.mp3"), b"b").unwrap();
        let entries: Vec<_> = [1, 2].into_iter().map(|id| OfflineTrack {
            track: track(7, id), file: format!("7_{id}.mp3"), bytes: u64::MAX, added: 0,
        }).collect();
        fs::write(dir.path().join(INDEX), serde_json::to_vec(&entries).unwrap()).unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        assert!(store.list().is_empty());
        assert_eq!(store.total_bytes(), 0);
    }

    #[test]
    fn a_damaged_or_hostile_index_cannot_point_outside_the_folder() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("index.json"), b"{not json").unwrap();
        assert!(OfflineStore::open(dir.path()).unwrap().list().is_empty());
        assert!(dir.path().join("index.damaged.json").exists());

        let outside = dir.path().join("secret.mp3");
        std::fs::write(&outside, b"x").unwrap();
        let sub = dir.path().join("downloads");
        let hostile = serde_json::json!([{ "track": track(7, 1), "file": "../secret.mp3", "bytes": 1, "added": 0 }]);
        std::fs::create_dir_all(&sub).unwrap();
        std::fs::write(sub.join("index.json"), hostile.to_string()).unwrap();
        assert!(OfflineStore::open(&sub).unwrap().list().is_empty());
    }

    #[test]
    fn details_detect_removed_truncated_or_replaced_files_without_exposing_paths() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        store.save(&track(7, 1), ElementaryKind::Mp3, b"audio").unwrap();
        let details = store.details("7_1").unwrap();
        assert!(details.available);
        assert_eq!(details.bytes, 5);
        assert_eq!(details.format, "MP3");
        let json = serde_json::to_value(details).unwrap();
        assert_eq!(json.as_object().unwrap().len(), 4);
        assert!(json.get("file").is_none());
        assert!(json.get("track").is_none());
        fs::write(dir.path().join("7_1.mp3"), b"a").unwrap();
        assert!(!store.details("7_1").unwrap().available);
        assert!(store.address("7_1").is_none(), "truncated files must fall back to streaming");
        fs::remove_file(dir.path().join("7_1.mp3")).unwrap();
        assert!(!store.details("7_1").unwrap().available);
        assert!(store.address("7_1").is_none(), "removed files must fall back to streaming");
        fs::create_dir(dir.path().join("7_1.mp3")).unwrap();
        assert!(!store.details("7_1").unwrap().available);
        assert!(store.details("../secret").is_none());
    }

    #[cfg(unix)]
    #[test]
    fn details_do_not_treat_a_symlink_as_downloaded_audio() {
        let dir = tempfile::tempdir().unwrap();
        let store = OfflineStore::open(dir.path()).unwrap();
        store.save(&track(7, 1), ElementaryKind::AdtsAac, b"audio").unwrap();
        let outside = dir.path().join("outside");
        fs::write(&outside, b"audio").unwrap();
        fs::remove_file(dir.path().join("7_1.aac")).unwrap();
        std::os::unix::fs::symlink(outside, dir.path().join("7_1.aac")).unwrap();
        assert!(!store.details("7_1").unwrap().available);
    }

    #[test]
    fn names_are_checked() {
        for good in ["7_1.mp3", "m5_9.aac"] {
            assert!(safe_offline_name(good), "{good}");
        }
        for bad in ["", "../x.mp3", "a/b.mp3", "a\\\\b.mp3", ".hidden", "x..mp3", "C:x.mp3", &"a".repeat(200)] {
            assert!(!safe_offline_name(bad), "{bad}");
        }
    }
}
