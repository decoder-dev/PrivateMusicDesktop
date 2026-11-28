use pm_engine::controller::QueueCheckpoint;
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use std::fs;
use std::io::{self, ErrorKind};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct AudioPreferences {
    pub prefetch: bool,
    pub gapless: bool,
    pub crossfade_seconds: f64,
    pub normalization: bool,
    pub output_device: Option<String>,
}

impl Default for AudioPreferences {
    fn default() -> Self {
        Self {
            prefetch: true,
            gapless: true,
            crossfade_seconds: 0.0,
            normalization: false,
            output_device: None,
        }
    }
}

impl AudioPreferences {
    pub(crate) fn load(path: &Path) -> Self {
        let mut preferences = read_json::<Self>(path).unwrap_or_default();
        if !(0.0..=10.0).contains(&preferences.crossfade_seconds) {
            preferences.crossfade_seconds = 0.0;
        }
        if preferences.output_device.as_deref().is_some_and(|name| !valid_output(name)) {
            preferences.output_device = None;
        }
        preferences
    }
}

pub(crate) fn valid_output(name: &str) -> bool {
    !name.trim().is_empty() && name.len() <= 512 && !name.contains('\0')
}

#[derive(Serialize, Deserialize)]
pub(crate) struct SavedQueue {
    at: u64,
    pub checkpoint: QueueCheckpoint,
}

impl SavedQueue {
    pub(crate) fn id(&self, scope: &str) -> String {
        format!("{scope}:{}", self.at)
    }

    pub(crate) fn summary(&self, scope: &str) -> Option<serde_json::Value> {
        let track = self.checkpoint.tracks.get(self.checkpoint.current)?;
        Some(serde_json::json!({
            "id": self.id(scope),
            "saved_at": self.at,
            "title": track.title,
            "artist": track.artist,
            "count": self.checkpoint.tracks.len(),
            "position": self.checkpoint.position,
        }))
    }
}

pub(crate) fn archive_queue(path: &Path, checkpoint: QueueCheckpoint) -> io::Result<()> {
    const LIMIT: usize = 10;
    let mut history: Vec<SavedQueue> = read_json(path)?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
    let at = history.first().map_or(now, |entry| now.max(entry.at.saturating_add(1)));
    history.insert(0, SavedQueue { at, checkpoint });
    history.truncate(LIMIT);
    write_json(path, &history)
}

pub(crate) fn read_json<T: DeserializeOwned + Default>(path: &Path) -> io::Result<T> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(io::Error::other),
        Err(error) if error.kind() == ErrorKind::NotFound => Ok(T::default()),
        Err(error) => Err(error),
    }
}

pub(crate) fn write_json(path: &Path, value: &impl Serialize) -> io::Result<()> {
    fs::create_dir_all(path.parent().expect("playback storage is inside the data directory"))?;
    let bytes = serde_json::to_vec(value).map_err(io::Error::other)?;
    let temporary = path.with_extension(format!("json.{}.tmp", std::process::id()));
    fs::write(&temporary, bytes)?;
    fs::rename(temporary, path)
}
