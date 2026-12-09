use std::fs;
use std::path::PathBuf;
use std::sync::{LazyLock, Mutex};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::fsutil::{JsonLoad, load_with_backup_locked};
use crate::paths::CoverPaths;
use crate::peq::{PeqBand, PeqProfile};

static WRITE_LOCK: LazyLock<Mutex<()>> = LazyLock::new(|| Mutex::new(()));

/// Preferred light or dark appearance; `System` follows the OS.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum ColorSchemePref {
    /// Follow the system preference.
    #[default]
    System,
    Dark,
    Light,
}

impl ColorSchemePref {
    pub fn as_str(self) -> &'static str {
        match self {
            ColorSchemePref::System => "system",
            ColorSchemePref::Dark => "dark",
            ColorSchemePref::Light => "light",
        }
    }

    /// `"dark"` / `"light"`; anything else follows the system.
    pub fn parse(s: &str) -> Self {
        match s.to_ascii_lowercase().as_str() {
            "dark" => ColorSchemePref::Dark,
            "light" => ColorSchemePref::Light,
            _ => ColorSchemePref::System,
        }
    }
}

/// Persistent settings stored in `~/.azurose/native-settings.json` (PascalCase keys).
///
/// Only keys the Android app reads are typed. Desktop-only keys (audio device, tray, window
/// position, GPU/display/performance options, MPRIS, Discord, …) round-trip untouched through
/// `extra`, so a desktop backup restored here and exported again keeps them.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase", default)]
pub struct AppSettings {
    pub volume: f64,
    pub library_sort: String,
    pub replay_gain: String,
    pub library_folders: Vec<String>,
    pub crossfade_seconds: i32,
    pub eq_enabled: bool,
    pub eq_preset: String,
    pub eq_gains: Vec<f64>,
    pub peq_enabled: bool,
    pub peq_preamp_db: f64,
    pub peq_auto_preamp: bool,
    pub peq_active_profile: String,
    pub peq_bands: Vec<PeqBand>,
    pub peq_profiles: Vec<PeqProfile>,
    pub scan_on_startup: bool,
    pub auto_replay_gain: bool,
    pub accent_from_cover: bool,
    pub color_scheme: ColorSchemePref,
    pub library_view: String,
    pub artwork_itunes: bool,
    pub artwork_deezer: bool,
    pub artwork_musicbrainz: bool,
    /// Discogs Personal Access Token (shared with desktop `DiscogsToken`).
    pub discogs_token: String,
    /// Artist pictures (Artists tab): enabled services and optional keys (mirrors desktop `540520e`).
    pub artist_deezer: bool,
    pub artist_netease: bool,
    pub artist_theaudiodb: bool,
    /// Optional supporter TheAudioDB key; empty uses the free shared key `123`.
    pub theaudiodb_key: String,
    /// fanart.tv: on by default; uses the build's project key and/or the user's personal key.
    pub artist_fanart: bool,
    /// Optional personal fanart.tv API key.
    pub fanart_key: String,
    /// Discogs artist pictures (uses `discogs_token`).
    pub artist_discogs: bool,
    /// Lyrics providers (desktop parity): each may be turned off in Settings.
    pub lyrics_lrclib: bool,
    pub lyrics_netease: bool,
    pub lyrics_kugou: bool,
    pub lyrics_ovh: bool,
    /// Record a local listening history; also shows the Stats tab and the recaps.
    pub listening_stats: bool,
    /// Show the monthly card / yearly story automatically when one is due.
    pub recap_popups: bool,
    /// `"YYYY-MM"` of the last monthly recap shown (empty when none yet).
    pub recap_seen_month: String,
    /// Year of the last yearly recap shown (0 when none yet).
    pub recap_seen_year: i32,

    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            volume: 0.5,
            library_sort: "added_desc".to_owned(),
            replay_gain: "no".to_owned(),
            library_folders: Vec::new(),
            crossfade_seconds: 0,
            eq_enabled: false,
            eq_preset: "FLAT".to_owned(),
            eq_gains: Vec::new(),
            peq_enabled: false,
            peq_preamp_db: 0.0,
            peq_auto_preamp: true,
            peq_active_profile: String::new(),
            peq_bands: Vec::new(),
            peq_profiles: Vec::new(),
            scan_on_startup: false,
            auto_replay_gain: false,
            accent_from_cover: true,
            color_scheme: ColorSchemePref::System,
            library_view: "albums".to_owned(),
            artwork_itunes: true,
            artwork_deezer: true,
            artwork_musicbrainz: true,
            discogs_token: String::new(),
            artist_deezer: true,
            artist_netease: true,
            artist_theaudiodb: true,
            theaudiodb_key: String::new(),
            artist_fanart: true,
            fanart_key: String::new(),
            artist_discogs: false,
            lyrics_lrclib: true,
            lyrics_netease: true,
            lyrics_kugou: true,
            lyrics_ovh: true,
            listening_stats: true,
            recap_popups: true,
            recap_seen_month: String::new(),
            recap_seen_year: 0,
            extra: Map::new(),
        }
    }
}

/// Every `LibrarySort` key in menu order.
/// `library_sort` itself stays an opaque string so any of these round-trips unchanged.
pub const LIBRARY_SORT_KEYS: [&str; 12] = [
    "added_desc",
    "added_asc",
    "name_asc",
    "name_desc",
    "artist_asc",
    "artist_desc",
    "year_desc",
    "year_asc",
    "played_desc",
    "played_asc",
    "plays_desc",
    "plays_asc",
];

/// `extra` keys the Android app keeps in `native-settings.json` (device-local: not taken from backups).
pub const KEY_SAF_TREES: &str = "AndroidSafTrees";
pub const KEY_USE_MEDIA_STORE: &str = "AndroidUseMediaStore";
pub const KEY_USB_BIT_PERFECT: &str = "AndroidUsbBitPerfect";
/// How DSD reaches a Direct USB DAC: `"auto"` (native, else PCM), `"native"`, `"dop"` or `"pcm"`.
pub const KEY_USB_DSD_MODE: &str = "AndroidUsbDsdMode";
/// Silence (ms) sent before a new USB stream's first audio so the DAC locks and unmutes.
pub const KEY_USB_WARMUP_MS: &str = "AndroidUsbWarmupMs";
/// Inaudible AudioTrack heartbeat that keeps OEM power managers from killing Direct USB playback.
pub const KEY_USB_KEEP_ALIVE: &str = "AndroidUsbKeepAlive";
pub const DEFAULT_USB_WARMUP_MS: i32 = 300;
pub const MAX_USB_WARMUP_MS: i32 = 2000;

/// `"auto"`, `"native"`, `"dop"` or `"pcm"`; anything else is `"auto"`.
pub fn normalize_usb_dsd_mode(mode: &str) -> &'static str {
    match mode.trim().to_ascii_lowercase().as_str() {
        "native" => "native",
        "dop" => "dop",
        "pcm" => "pcm",
        _ => "auto",
    }
}

/// Equalizer gains are decibels in `-12..=12`; a non-finite value (which serializes as `null` and
/// breaks the next strict parse) becomes 0 dB.
pub fn sanitize_eq_gains(gains: impl IntoIterator<Item = f64>) -> Vec<f64> {
    gains
        .into_iter()
        .map(|g| if g.is_finite() { g.clamp(-12.0, 12.0) } else { 0.0 })
        .collect()
}

/// `"track"` / `"album"`; anything else is `"no"`.
pub fn normalize_replay_gain(mode: &str) -> &'static str {
    match mode {
        "track" => "track",
        "album" => "album",
        _ => "no",
    }
}

/// `"albums"` / `"artists"`; anything else is `"albums"`.
pub fn normalize_library_view(view: &str) -> &'static str {
    if view == "artists" { "artists" } else { "albums" }
}

/// Maps a stored sort key to one of [`LIBRARY_SORT_KEYS`]: the old Rust `title_asc` reads as
/// `name_asc`, anything unknown as the default `added_desc`.
pub fn canonical_library_sort(key: &str) -> &'static str {
    if key == "title_asc" {
        return "name_asc";
    }
    LIBRARY_SORT_KEYS
        .iter()
        .copied()
        .find(|k| *k == key)
        .unwrap_or("added_desc")
}

impl AppSettings {
    /// Parses settings JSON. A field whose value does not fit (an unknown enum value written by
    /// another version, a wrong type) falls back to its default instead of failing the whole file.
    /// Returns `None` only when the text is not a JSON object.
    pub fn parse_lenient(text: &str) -> Option<Self> {
        if let Ok(parsed) = serde_json::from_str::<Self>(text) {
            return Some(parsed);
        }
        let Ok(Value::Object(input)) = serde_json::from_str::<Value>(text) else {
            return None;
        };
        let Ok(Value::Object(mut merged)) = serde_json::to_value(Self::default()) else {
            return None;
        };
        // Every field is independent and unknown keys land in `extra`, so a key is judged on its own:
        // put it alone into a probe object and see whether `Self` still deserializes (the container
        // `default` fills in the rest). O(K) overall, and no value is cloned.
        let mut probe = Value::Object(Map::new());
        for (key, val) in input {
            let Value::Object(slot) = &mut probe else {
                return None;
            };
            slot.insert(key.clone(), val);
            let fits = Self::deserialize(&probe).is_ok();
            let Value::Object(slot) = &mut probe else {
                return None;
            };
            let Some(val) = slot.remove(&key) else {
                continue;
            };
            if fits {
                merged.insert(key, val);
            }
        }
        serde_json::from_value(Value::Object(merged)).ok()
    }

    pub fn file_path() -> PathBuf {
        CoverPaths::app_dir().join("native-settings.json")
    }

    pub fn backup_path() -> PathBuf {
        CoverPaths::app_dir().join("native-settings.json.bak")
    }

    pub fn corrupt_path() -> PathBuf {
        CoverPaths::app_dir().join("native-settings.json.corrupt")
    }

    pub fn load() -> Self {
        match load_with_backup_locked(
            &Self::file_path(),
            &Self::backup_path(),
            &Self::corrupt_path(),
            &WRITE_LOCK,
            |bytes| {
                std::str::from_utf8(bytes)
                    .ok()
                    .and_then(Self::parse_lenient)
            },
        ) {
            JsonLoad::Loaded(parsed) | JsonLoad::Restored(parsed) => parsed,
            JsonLoad::Missing | JsonLoad::Corrupt => Self::default(),
        }
    }

    pub fn save(&self) {
        if let Err(e) = self.try_save() {
            crate::error_log::write("settings", &format!("could not save native-settings.json: {e}"));
        }
    }

    pub fn try_save(&self) -> std::io::Result<()> {
        let _guard = WRITE_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        fs::create_dir_all(CoverPaths::app_dir())?;
        let json = serde_json::to_string_pretty(self)
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
        crate::fsutil::save_with_backup(&Self::file_path(), &Self::backup_path(), json.as_bytes())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn color_scheme_round_trips_and_defaults_when_missing_or_unknown() {
        let old = AppSettings::parse_lenient(r#"{"Volume":0.4}"#).unwrap();
        assert_eq!(old.color_scheme, ColorSchemePref::System);

        let set = AppSettings {
            color_scheme: ColorSchemePref::Light,
            ..AppSettings::default()
        };
        let json = serde_json::to_string(&set).unwrap();
        assert!(json.contains(r#""ColorScheme":"light""#));
        let back = AppSettings::parse_lenient(&json).unwrap();
        assert_eq!(back.color_scheme, ColorSchemePref::Light);

        let odd =
            AppSettings::parse_lenient(r#"{"ColorScheme":"sepia","Volume":0.4}"#).unwrap();
        assert_eq!(odd.color_scheme, ColorSchemePref::System);
        assert_eq!(odd.volume, 0.4);
    }

    #[test]
    fn unknown_extra_keys_from_older_configs_round_trip_untouched() {
        let parsed = AppSettings::parse_lenient(
            r#"{"UiTheme":"legacy-dark","ColorScheme":"light","Volume":0.5}"#,
        )
        .unwrap();
        assert_eq!(parsed.color_scheme, ColorSchemePref::Light);
        assert_eq!(
            parsed.extra.get("UiTheme"),
            Some(&serde_json::Value::String("legacy-dark".to_owned()))
        );
        let reserialized = serde_json::to_string(&parsed).unwrap();
        assert!(reserialized.contains(r#""UiTheme":"legacy-dark""#));
        assert!(reserialized.contains(r#""ColorScheme":"light""#));
    }

    #[test]
    fn artist_picture_settings_round_trip_with_pascal_case_keys() {
        let set = AppSettings {
            artist_netease: false,
            theaudiodb_key: "adb123".to_owned(),
            fanart_key: "fan456".to_owned(),
            artist_discogs: true,
            discogs_token: "pat_test_123".to_owned(),
            ..AppSettings::default()
        };
        let raw = serde_json::to_string_pretty(&set).unwrap();
        assert!(raw.contains("\"ArtistNetease\": false"));
        assert!(raw.contains("\"TheaudiodbKey\": \"adb123\""));
        assert!(raw.contains("\"FanartKey\": \"fan456\""));
        assert!(raw.contains("\"ArtistDiscogs\": true"));
        assert!(raw.contains("\"DiscogsToken\": \"pat_test_123\""));
        let back = AppSettings::parse_lenient(&raw).unwrap();
        assert!(back.artist_deezer && !back.artist_netease && back.artist_theaudiodb);
        assert!(back.artist_fanart && back.artist_discogs);
        assert_eq!(back.theaudiodb_key, "adb123");
        assert_eq!(back.fanart_key, "fan456");
        assert_eq!(back.discogs_token, "pat_test_123");
    }

    #[test]
    fn one_bad_field_falls_back_without_resetting_the_rest() {
        let json = r#"{
            "Volume": 0.3,
            "GpuPreference": "quantum",
            "PerformanceMode": 7,
            "CrossfadeSeconds": "six",
            "LibraryFolders": ["/music"],
            "LibrarySort": "played_desc",
            "SomethingNew": {"a": 1}
        }"#;
        let s = AppSettings::parse_lenient(json).expect("lenient parse");
        assert_eq!(s.volume, 0.3);
        // Desktop-only keys are untyped here: kept verbatim, whatever their value.
        assert_eq!(s.extra.get("GpuPreference"), Some(&Value::from("quantum")));
        assert_eq!(s.extra.get("PerformanceMode"), Some(&Value::from(7)));
        assert_eq!(s.crossfade_seconds, 0);
        assert_eq!(s.library_folders, vec!["/music".to_owned()]);
        assert_eq!(s.library_sort, "played_desc");
        assert!(s.extra.contains_key("SomethingNew"));
        assert!(AppSettings::parse_lenient("not json").is_none());
        assert!(AppSettings::parse_lenient("[1, 2]").is_none());
    }

    #[test]
    fn sort_keys_roundtrip_unchanged() {
        // Fixture shaped like an existing native-settings.json.
        let template = r#"{
  "Volume": 0.5,
  "AudioDevice": "auto",
  "LibrarySort": "KEY",
  "ReplayGain": "no",
  "LibraryFolders": [],
  "MinimizeToTray": null,
  "SidebarVisible": true,
  "CrossfadeSeconds": 0,
  "EqEnabled": false,
  "EqPreset": "FLAT",
  "EqGains": [],
  "WatchFolders": true,
  "AccentFromCover": true,
  "MiniX": null,
  "MiniY": null,
  "LibraryView": "albums"
}"#;
        for key in LIBRARY_SORT_KEYS {
            let s = AppSettings::parse_lenient(&template.replace("KEY", key)).unwrap();
            assert_eq!(s.library_sort, key);
            let back = AppSettings::parse_lenient(&serde_json::to_string(&s).unwrap()).unwrap();
            assert_eq!(back.library_sort, key);
            assert_eq!(canonical_library_sort(key), key);
            // The desktop keys of the fixture survive the round trip through `extra`.
            for desktop_key in ["AudioDevice", "MinimizeToTray", "SidebarVisible", "WatchFolders", "MiniX", "MiniY"] {
                assert_eq!(back.extra.get(desktop_key), s.extra.get(desktop_key), "{desktop_key}");
                assert!(back.extra.contains_key(desktop_key), "{desktop_key}");
            }
        }
        assert_eq!(canonical_library_sort("bogus"), "added_desc");
        assert_eq!(canonical_library_sort("title_asc"), "name_asc");
    }

    #[test]
    fn lenient_parse_with_many_keys_keeps_valid_fields() {
        // One wrongly typed known field + 1_000 unknown keys.
        let mut obj = serde_json::Map::new();
        for i in 0..1_000 {
            obj.insert(format!("Unknown{i}"), serde_json::json!({"n": i, "pad": "x".repeat(20)}));
        }
        obj.insert("Volume".to_owned(), serde_json::json!("loud"));
        obj.insert("LibrarySort".to_owned(), serde_json::json!("plays_desc"));
        obj.insert("EqGains".to_owned(), serde_json::json!([1.5, "bad"]));
        let text = serde_json::to_string(&obj).unwrap();
        let s = AppSettings::parse_lenient(&text).expect("lenient");
        assert_eq!(s.volume, 0.5, "the bad field falls back to its default");
        assert_eq!(s.library_sort, "plays_desc");
        assert!(s.eq_gains.is_empty(), "a field with a bad element is dropped as a whole");
        assert_eq!(s.extra.len(), 1_000);
    }

    #[test]
    fn lyrics_provider_settings_round_trip_with_pascal_case_keys() {
        let defaults = AppSettings::default();
        assert!(
            defaults.lyrics_lrclib
                && defaults.lyrics_netease
                && defaults.lyrics_kugou
                && defaults.lyrics_ovh
        );
        let set = AppSettings {
            lyrics_netease: false,
            lyrics_kugou: false,
            ..AppSettings::default()
        };
        let raw = serde_json::to_string_pretty(&set).unwrap();
        for (key, value) in [
            ("LyricsLrclib", "true"),
            ("LyricsNetease", "false"),
            ("LyricsKugou", "false"),
            ("LyricsOvh", "true"),
        ] {
            assert!(raw.contains(&format!("\"{key}\": {value}")), "{key}: {raw}");
        }
        let back = AppSettings::parse_lenient(&raw).unwrap();
        assert!(back.lyrics_lrclib && !back.lyrics_netease);
        assert!(!back.lyrics_kugou && back.lyrics_ovh);
        // An older file without the keys uses the defaults.
        let old = AppSettings::parse_lenient(r#"{"Volume":0.4}"#).unwrap();
        assert!(old.lyrics_lrclib && old.lyrics_netease && old.lyrics_kugou && old.lyrics_ovh);
    }

    #[test]
    fn lenient_parse_keeps_valid_fields_in_any_key_order() {
        let a = AppSettings::parse_lenient(r#"{"CrossfadeSeconds":"x","Volume":0.9,"EqEnabled":true,"MiniX":"no"}"#).unwrap();
        let b = AppSettings::parse_lenient(r#"{"MiniX":"no","EqEnabled":true,"Volume":0.9,"CrossfadeSeconds":"x"}"#).unwrap();
        for s in [a, b] {
            assert_eq!((s.volume, s.eq_enabled, s.crossfade_seconds), (0.9, true, 0));
            assert_eq!(s.extra.get("MiniX"), Some(&Value::from("no")));
        }
    }

    #[test]
    fn listening_history_settings_default_on_and_round_trip_with_linux_keys() {
        let s = AppSettings::parse_lenient(r#"{"Volume":0.4}"#).unwrap();
        assert!(s.listening_stats && s.recap_popups);
        assert!(s.recap_seen_month.is_empty());
        assert_eq!(s.recap_seen_year, 0);

        let s = AppSettings {
            listening_stats: false,
            recap_popups: false,
            recap_seen_month: "2026-11".to_owned(),
            recap_seen_year: 2025,
            ..Default::default()
        };
        let v = serde_json::to_value(&s).unwrap();
        assert_eq!(v["ListeningStats"], false);
        assert_eq!(v["RecapPopups"], false);
        assert_eq!(v["RecapSeenMonth"], "2026-11");
        assert_eq!(v["RecapSeenYear"], 2025);
        let back: AppSettings = serde_json::from_value(v).unwrap();
        assert!(!back.listening_stats && !back.recap_popups);
        assert_eq!((back.recap_seen_month.as_str(), back.recap_seen_year), ("2026-11", 2025));
        assert!(!back.extra.contains_key("ListeningStats"), "typed, not an extra key");
    }

    #[test]
    fn settings_sanitizers() {
        assert_eq!(sanitize_eq_gains([f64::NAN, f64::INFINITY, -99.0, 5.5, 99.0]), vec![0.0, 0.0, -12.0, 5.5, 12.0]);
        assert_eq!(normalize_replay_gain("track"), "track");
        assert_eq!(normalize_replay_gain("album"), "album");
        assert_eq!(normalize_replay_gain("TRACK"), "no");
        assert_eq!(normalize_library_view("artists"), "artists");
        assert_eq!(normalize_library_view("grid"), "albums");
    }

    #[test]
    fn damaged_settings_are_recovered_from_backup_and_save_keeps_a_backup() {
        let _env = crate::testing::TestEnv::new("settings-recover");
        let mut s = AppSettings { volume: 0.2, ..Default::default() };
        s.try_save().unwrap();
        s.volume = 0.7;
        s.try_save().unwrap();
        fs::write(AppSettings::file_path(), "{ broken").unwrap();
        assert_eq!(AppSettings::load().volume, 0.2, "the backup is the previous save");
        assert!(AppSettings::corrupt_path().exists());
        assert_eq!(AppSettings::load().volume, 0.2, "and it was put back as the live file");
        // A missing live file (not just a damaged one) also recovers from the backup.
        fs::remove_file(AppSettings::file_path()).unwrap();
        assert_eq!(AppSettings::load().volume, 0.2, "the missing file is restored");
        assert!(AppSettings::file_path().exists());
        fs::remove_file(AppSettings::backup_path()).unwrap();
        fs::write(AppSettings::file_path(), "[]").unwrap();
        assert_eq!(AppSettings::load().volume, 0.5, "nothing usable: defaults");
    }

    #[test]
    fn peq_settings_round_trip_with_pascal_case_keys_and_lenient_fallback() {
        use crate::peq::PeqFilterType;

        let defaults = AppSettings::default();
        assert!(!defaults.peq_enabled);
        assert_eq!(defaults.peq_preamp_db, 0.0);
        assert!(defaults.peq_auto_preamp);
        assert!(defaults.peq_bands.is_empty());
        assert!(defaults.peq_profiles.is_empty());

        let set = AppSettings {
            peq_enabled: true,
            peq_preamp_db: -4.5,
            peq_auto_preamp: false,
            peq_active_profile: "HD600".to_owned(),
            peq_bands: vec![PeqBand {
                enabled: true,
                filter_type: PeqFilterType::Ls,
                freq_hz: 105.0,
                gain_db: 4.5,
                q: 0.71,
            }],
            peq_profiles: vec![PeqProfile {
                name: "HD600".to_owned(),
                preamp_db: -4.5,
                bands: vec![PeqBand::default()],
            }],
            ..AppSettings::default()
        };
        let raw = serde_json::to_string_pretty(&set).unwrap();
        for key in [
            "PeqEnabled",
            "PeqPreampDb",
            "PeqAutoPreamp",
            "PeqActiveProfile",
            "PeqBands",
            "PeqProfiles",
        ] {
            assert!(raw.contains(&format!("\"{key}\"")), "{key}: {raw}");
        }
        let back = AppSettings::parse_lenient(&raw).unwrap();
        assert!(back.peq_enabled);
        assert!(!back.peq_auto_preamp);
        assert_eq!(back.peq_preamp_db, -4.5);
        assert_eq!(back.peq_active_profile, "HD600");
        assert_eq!(back.peq_bands.len(), 1);
        assert_eq!(back.peq_bands[0].filter_type, PeqFilterType::Ls);
        assert_eq!(back.peq_profiles.len(), 1);

        // Bad PeqBands falls back cleanly without breaking the rest.
        let bad = AppSettings::parse_lenient(r#"{"PeqEnabled":true,"PeqBands":"bad","Volume":0.8}"#).unwrap();
        assert!(bad.peq_enabled);
        assert!(bad.peq_bands.is_empty());
        assert_eq!(bad.volume, 0.8);
    }
}
