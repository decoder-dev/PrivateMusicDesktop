use pm_engine::audio::processing::AudioSettings;
use pm_engine::controller::QueueCheckpoint;
use pm_engine::lyrics::{parse_lrc, Lyrics};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use std::fs;
use std::io::{self, BufWriter, ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct AudioPreferences {
    pub prefetch: bool,
    pub gapless: bool,
    pub crossfade_seconds: f64,
    pub normalization: bool,
    pub high_quality: bool,
    pub advance_on_error: bool,
    pub processing: AudioSettings,
    pub equalizer: Option<[f32; 10]>,
    pub output_device: Option<String>,
}

impl Default for AudioPreferences {
    fn default() -> Self {
        Self {
            prefetch: true,
            gapless: true,
            crossfade_seconds: 0.0,
            normalization: false,
            high_quality: true,
            advance_on_error: true,
            processing: AudioSettings::default(),
            equalizer: None,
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
        if !preferences.processing.valid() {
            preferences.processing = AudioSettings::default();
        }
        preferences.equalizer = preferences.equalizer.filter(valid_equalizer);
        preferences
    }
}

pub(crate) fn valid_equalizer(gains: &[f32; 10]) -> bool {
    gains.iter().all(|gain| (-12.0..=12.0).contains(gain))
}

pub(crate) fn valid_output(name: &str) -> bool {
    !name.trim().is_empty() && name.len() <= 512 && !name.contains('\0')
}

#[derive(Debug, Default, Serialize, Deserialize)]
pub(crate) struct PersonalLyrics {
    pub lyrics: Option<Lyrics>,
    pub offset: f64,
}

const MAX_LYRICS_LENGTH: usize = 256 * 1024;

pub(crate) fn imported_lrc(raw: &str) -> Result<Lyrics, String> {
    if raw.len() > MAX_LYRICS_LENGTH {
        return Err("LRC должен быть не больше 256 КБ.".to_owned());
    }
    let raw = raw.trim_start_matches('\u{feff}');
    let offset = raw.lines().find_map(|line| {
        let tag = line.trim().to_ascii_lowercase();
        tag.strip_prefix("[offset:")?.strip_suffix(']')?.trim().parse::<i64>().ok()
    }).unwrap_or_default() as f64 / 1_000.0;
    let mut lines = parse_lrc(raw);
    for line in &mut lines {
        line.time += offset;
    }
    lines.retain(|line| line.time >= 0.0);
    if lines.is_empty() || lines.len() > 10_000 {
        return Err("В LRC должно быть от 1 до 10 000 строк с отметками времени.".to_owned());
    }
    let text = lines.iter().map(|line| line.text.as_str()).collect::<Vec<_>>().join("\n");
    Ok(Lyrics { source: "Личный LRC".to_owned(), text, lines })
}

pub(crate) fn validate_lyrics(lyrics: &Lyrics) -> bool {
    lyrics.text.len() <= MAX_LYRICS_LENGTH
        && lyrics.lines.len() <= 10_000
        && lyrics.lines.iter().all(|line| line.time.is_finite() && line.time >= 0.0)
        && lyrics.lines.windows(2).all(|pair| pair[0].time <= pair[1].time)
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub(crate) struct SmartRule {
    pub id: String,
    pub title: String,
    pub kind: String,
    pub days: u32,
    pub limit: u32,
}

impl SmartRule {
    pub fn valid(&self) -> bool {
        !self.id.is_empty() && self.id.len() <= 64 && !self.title.trim().is_empty()
            && self.title.chars().count() <= 128 && (1..=5_000).contains(&self.limit)
            && matches!(self.kind.as_str(), "forgotten" | "recent" | "month" | "offline")
            && (self.kind != "forgotten" || (1..=3_650).contains(&self.days))
    }
}

pub(crate) fn default_smart_rules() -> Vec<SmartRule> {
    [
        ("forgotten", "Давно не слушал", 200),
        ("recent", "Недавно добавлено", 100),
        ("month", "Любимые за месяц", 100),
        ("offline", "Скачанное избранное", 1000),
    ].into_iter().map(|(kind, title, limit)| SmartRule {
        id: kind.into(), title: title.into(), kind: kind.into(), days: 30, limit,
    }).collect()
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
    stage_json(path, value)?.commit()
}

/// Fully written in the destination directory. Dropping a cancelled edit only removes its
/// own temporary file; the short commit phase only renames, it never serializes or fsyncs.
pub(crate) struct StagedJson { temporary: Option<PathBuf>, destination: PathBuf }

impl StagedJson {
    pub(crate) fn commit(mut self) -> io::Result<()> {
        fs::rename(self.temporary.as_ref().expect("uncommitted staging file"), &self.destination)?;
        self.temporary = None;
        Ok(())
    }
}

impl Drop for StagedJson {
    fn drop(&mut self) {
        if let Some(path) = self.temporary.take() { let _ = fs::remove_file(path); }
    }
}

pub(crate) fn stage_json(path: &Path, value: &impl Serialize) -> io::Result<StagedJson> {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let parent = path.parent().ok_or_else(|| io::Error::other("missing parent directory"))?;
    fs::create_dir_all(parent)?;
    // Multiple engines in the same process can share a data directory. Each writer owns
    // its staging file exclusively; readers see either the old or the complete new JSON.
    let mut options = fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)] {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let (temporary, file) = loop {
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let path = path.with_extension(format!("json.{}.{n}.tmp", std::process::id()));
        match options.open(&path) {
            Ok(file) => break (path, file),
            Err(error) if error.kind() == ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error),
        }
    };
    let staged = StagedJson { temporary: Some(temporary), destination: path.to_owned() };
    let mut writer = BufWriter::new(file);
    serde_json::to_writer(&mut writer, value).map_err(io::Error::other)?;
    writer.flush()?;
    writer.get_ref().sync_all()?;
    drop(writer); // Windows must be able to rename the closed file.
    Ok(staged)
}
