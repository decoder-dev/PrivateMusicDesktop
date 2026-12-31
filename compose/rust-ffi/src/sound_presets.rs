//! Device-local, portable sound profiles. No account data, route name or
//! network preferences are included in a preset or exported document.
use crate::playback_storage::{valid_equalizer, write_json, AudioPreferences};
use pm_engine::audio::processing::AudioSettings;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{ErrorKind, Read};
use std::path::Path;

const VERSION: u32 = 1;
const MAGIC: &str = "private-music-sound-preset";
const MAX_PRESETS: usize = 50;
const MAX_STORE_BYTES: u64 = 64 * 1024;
const MAX_DOCUMENT_BYTES: usize = 16 * 1024;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct SoundSettings {
    normalization: bool,
    processing: AudioSettings,
    equalizer: Option<[f32; 10]>,
}

impl SoundSettings {
    pub(crate) fn from_audio(audio: &AudioPreferences) -> Self {
        Self { normalization: audio.normalization, processing: audio.processing, equalizer: audio.equalizer }
    }

    fn valid(&self) -> bool {
        self.processing.valid() && self.equalizer.as_ref().is_none_or(valid_equalizer)
    }

    pub(crate) fn apply(&self, audio: &AudioPreferences) -> AudioPreferences {
        AudioPreferences { normalization: self.normalization, processing: self.processing,
            equalizer: self.equalizer, ..audio.clone() }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct SoundPreset {
    pub id: u64,
    pub name: String,
    pub settings: SoundSettings,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct PortablePreset { format: String, version: u32, name: String, settings: SoundSettings }

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct PresetStore { version: u32, next_id: u64, pub items: Vec<SoundPreset> }

impl Default for PresetStore {
    fn default() -> Self { Self { version: VERSION, next_id: 1, items: Vec::new() } }
}

fn checked_name(name: &str) -> Result<String, String> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 48 || name.chars().any(char::is_control) {
        return Err("Название должно содержать от 1 до 48 символов без управляющих знаков.".into());
    }
    Ok(name.to_owned())
}

impl PresetStore {
    fn valid(&self) -> bool {
        let mut ids = HashSet::new();
        let mut names = HashSet::new();
        self.version == VERSION && self.items.len() <= MAX_PRESETS && self.next_id > 0
            && self.next_id <= i64::MAX as u64
            && self.items.iter().all(|preset| preset.id > 0 && preset.id < self.next_id
                && ids.insert(preset.id) && checked_name(&preset.name).as_deref() == Ok(preset.name.as_str())
                && names.insert(preset.name.to_lowercase()) && preset.settings.valid())
    }

    pub(crate) fn load(path: &Path) -> Result<Self, String> {
        let meta = match fs::symlink_metadata(path) {
            Ok(meta) => meta,
            Err(error) if error.kind() == ErrorKind::NotFound => return Ok(Self::default()),
            Err(_) => return Err("Не удалось открыть хранилище пресетов.".into()),
        };
        if !meta.is_file() || meta.len() > MAX_STORE_BYTES { return Err("Некорректное хранилище пресетов.".into()); }
        let mut bytes = Vec::new();
        File::open(path).and_then(|file| file.take(MAX_STORE_BYTES + 1).read_to_end(&mut bytes))
            .map_err(|_| "Не удалось прочитать пресеты.".to_owned())?;
        if bytes.len() as u64 > MAX_STORE_BYTES { return Err("Хранилище пресетов слишком большое.".into()); }
        let result: Self = serde_json::from_slice(&bytes).map_err(|_| "Хранилище пресетов повреждено.".to_owned())?;
        if !result.valid() { return Err("Неподдерживаемое или повреждённое хранилище пресетов.".into()); }
        Ok(result)
    }

    pub(crate) fn persist(&self, path: &Path) -> Result<(), String> {
        if !self.valid() { return Err("Некорректное хранилище пресетов.".into()); }
        write_json(path, self).map_err(|_| "Не удалось сохранить пресеты.".into())
    }

    fn unique_name(&self, name: &str, except: Option<u64>) -> Result<String, String> {
        let name = checked_name(name)?;
        if self.items.iter().any(|entry| Some(entry.id) != except && entry.name.to_lowercase() == name.to_lowercase()) {
            return Err("Пресет с таким названием уже существует.".into());
        }
        Ok(name)
    }

    pub(crate) fn add(&mut self, name: &str, settings: SoundSettings) -> Result<(), String> {
        if self.items.len() >= MAX_PRESETS || self.next_id >= i64::MAX as u64 {
            return Err("Достигнут лимит пресетов (50).".into());
        }
        if !settings.valid() { return Err("Некорректные настройки звука.".into()); }
        let name = self.unique_name(name, None)?;
        self.items.push(SoundPreset { id: self.next_id, name, settings });
        self.next_id += 1;
        Ok(())
    }

    pub(crate) fn find(&self, id: u64) -> Result<&SoundPreset, String> {
        self.items.iter().find(|entry| entry.id == id).ok_or_else(|| "Пресет больше не существует.".into())
    }

    pub(crate) fn rename(&mut self, id: u64, name: &str) -> Result<(), String> {
        let name = self.unique_name(name, Some(id))?;
        self.items.iter_mut().find(|entry| entry.id == id).ok_or_else(|| "Пресет больше не существует.".to_owned())?.name = name;
        Ok(())
    }

    pub(crate) fn delete(&mut self, id: u64) -> Result<(), String> {
        let index = self.items.iter().position(|entry| entry.id == id).ok_or_else(|| "Пресет больше не существует.".to_owned())?;
        self.items.remove(index);
        Ok(())
    }

    pub(crate) fn export(&self, id: u64) -> Result<String, String> {
        let item = self.find(id)?;
        serde_json::to_string_pretty(&PortablePreset { format: MAGIC.into(), version: VERSION,
            name: item.name.clone(), settings: item.settings.clone() }).map_err(|_| "Не удалось экспортировать пресет.".into())
    }

    pub(crate) fn import(&mut self, raw: &str) -> Result<(), String> {
        if raw.len() > MAX_DOCUMENT_BYTES { return Err("Документ пресета должен быть не больше 16 КБ.".into()); }
        let parsed: PortablePreset = serde_json::from_str(raw).map_err(|_| "Некорректный JSON пресета.".to_owned())?;
        if parsed.format != MAGIC || parsed.version != VERSION { return Err("Неподдерживаемый формат пресета.".into()); }
        self.add(&parsed.name, parsed.settings)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sound_profile_round_trips_without_device_or_network_settings() {
        let initial = AudioPreferences { equalizer: Some([2.0; 10]), normalization: true, high_quality: false,
            output_device: Some("fixture route".into()), ..Default::default() };
        let mut store = PresetStore::default();
        store.add("  Тест  ", SoundSettings::from_audio(&initial)).unwrap();
        let exported = store.export(1).unwrap();
        assert!(!exported.contains("fixture route") && !exported.contains("high_quality"));
        let mut restored = PresetStore::default();
        restored.import(&exported).unwrap();
        assert_eq!(restored.items, store.items);
        let target = AudioPreferences { output_device: Some("other route".into()), ..Default::default() };
        let applied = restored.find(1).unwrap().settings.apply(&target);
        assert_eq!(applied.output_device, target.output_device);
        assert_eq!(applied.high_quality, target.high_quality);
        assert_eq!(applied.equalizer, initial.equalizer);
        assert!(applied.normalization);
    }

    #[test]
    fn invalid_documents_duplicate_names_and_stale_ids_do_not_mutate_store() {
        let mut store = PresetStore::default();
        let settings = SoundSettings::from_audio(&AudioPreferences::default());
        store.add("Первый", settings.clone()).unwrap();
        assert!(store.add("первый", settings.clone()).is_err());
        assert!(store.rename(999, "Нет").is_err());
        assert!(store.import(&"x".repeat(MAX_DOCUMENT_BYTES + 1)).is_err());
        let valid = store.export(1).unwrap();
        assert!(store.import(&valid.replace("\"version\": 1", "\"version\": 2")).is_err());
        let invalid = valid.replace("\"name\": \"Первый\"", "\"name\": \"Другой\", \"token\": \"fixture\"");
        assert!(store.import(&invalid).is_err());
        assert_eq!(store.items.len(), 1);
        store.delete(1).unwrap();
        store.add("Другой", settings).unwrap();
        assert_eq!(store.items[0].id, 2);
    }

    #[test]
    fn maximum_and_corrupt_store_are_not_silently_overwritten() {
        let mut store = PresetStore::default();
        let settings = SoundSettings::from_audio(&AudioPreferences::default());
        for index in 0..MAX_PRESETS { store.add(&format!("Fixture {index}"), settings.clone()).unwrap(); }
        assert!(store.add("One too many", settings).is_err());
        assert_eq!(store.items.len(), MAX_PRESETS);
        let dir = crate::playback_tests::DataDir::new();
        let path = dir.0.join("presets.json");
        store.persist(&path).unwrap();
        assert_eq!(PresetStore::load(&path).unwrap().items, store.items);
        fs::write(&path, b"{broken").unwrap();
        assert!(PresetStore::load(&path).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"{broken");
    }
    #[cfg(unix)]
    #[test]
    fn symbolic_links_are_rejected_as_preset_storage() {
        let dir = crate::playback_tests::DataDir::new();
        let real = dir.0.join("real.json");
        PresetStore::default().persist(&real).unwrap();
        let link = dir.0.join("link.json");
        std::os::unix::fs::symlink(&real, &link).unwrap();
        assert!(PresetStore::load(&link).is_err());
    }
}
