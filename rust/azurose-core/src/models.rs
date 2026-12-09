use std::borrow::Cow;
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;

use regex::Regex;

/// Fallback identities used across the scanner/library; the exact strings are stored data and
/// must not change (smart rules and old libraries compare them).
pub const UNKNOWN_ARTIST: &str = "Unknown Artist";
pub const UNKNOWN_ALBUM: &str = "Unknown Album";
pub const VARIOUS_ARTISTS: &str = "Various Artists";

/// ReplayGain tags of a track (dB gain, linear sample peak). `None` = the tag is absent.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct ReplayGain {
    pub track_gain_db: Option<f32>,
    pub track_peak: Option<f32>,
    pub album_gain_db: Option<f32>,
    pub album_peak: Option<f32>,
}

impl ReplayGain {
    pub fn is_empty(&self) -> bool {
        *self == Self::default()
    }

    /// Linear factor to apply for `mode` (`"track"`, `"album"`, anything else = off), like mpv's
    /// `--replaygain`: album mode falls back to the track tags, a track without tags is left
    /// unchanged (fallback 0 dB), and a boost is limited by the peak so it cannot clip.
    pub fn factor(&self, mode: &str) -> f32 {
        let (gain, peak) = match mode {
            "track" => (self.track_gain_db, self.track_peak),
            "album" => match self.album_gain_db {
                Some(g) => (Some(g), self.album_peak),
                None => (self.track_gain_db, self.track_peak),
            },
            _ => return 1.0,
        };
        let Some(gain) = gain.filter(|g| g.is_finite()) else {
            return 1.0;
        };
        // A corrupt tag must not turn into an absurd (or infinite) boost.
        let mut factor = 10f32.powf(gain.clamp(-40.0, 24.0) / 20.0);
        if let Some(peak) = peak.filter(|p| p.is_finite() && *p > 0.0)
            && factor * peak > 1.0
        {
            factor = 1.0 / peak;
        }
        factor
    }

    /// Peak-limited gain in dB to apply for `mode` (`"track"`, `"album"`, anything else = 0 dB).
    /// Matches [`Self::factor`] (used for bit-perfect hardware DAC volume ReplayGain).
    pub fn gain_db(&self, mode: &str) -> f32 {
        let f = self.factor(mode);
        if f <= 0.0 || !f.is_finite() || (f - 1.0).abs() < 1e-6 {
            return 0.0;
        }
        (20.0 * f.log10()).clamp(-40.0, 24.0)
    }
}

/// The short display name of an upper-case codec description or file extension
/// (`"FLAC"`, `"ALAC"`, `"AAC"`, `"OPUS"`, `"OGG"`, `"MP3"`, `"WAV"`, `"AIFF"`, `"WMA"`), or `None`
/// when it is not one we know. Shared by [`Track::short_codec`] and `smart::Codecs::short`.
pub(crate) fn canonical_codec(upper: &str) -> Option<&'static str> {
    Some(if upper.contains("FLAC") {
        "FLAC"
    } else if upper.contains("ALAC") || upper.contains("APPLE LOSSLESS") {
        "ALAC"
    } else if upper.contains("AAC") || upper == "M4A" {
        "AAC"
    } else if upper.contains("OPUS") {
        "OPUS"
    } else if upper.contains("VORBIS") || upper == "OGG" {
        "OGG"
    } else if upper.contains("MP3") || upper.contains("MPEG") {
        "MP3"
    } else if upper.contains("WAV") || upper.contains("PCM") {
        "WAV"
    } else if upper.contains("AIFF") {
        "AIFF"
    } else if upper.contains("WINDOWS MEDIA") {
        "WMA"
    } else {
        return None;
    })
}

/// Case-insensitive ASCII containment without uppercasing the whole string first.
fn contains_ascii_ci(haystack: &str, needle: &str) -> bool {
    let (haystack, needle) = (haystack.as_bytes(), needle.as_bytes());
    !needle.is_empty()
        && haystack.len() >= needle.len()
        && haystack
            .windows(needle.len())
            .any(|window| window.eq_ignore_ascii_case(needle))
}

/// [`canonical_codec`] for a codec description in any case: the common case (`"flac"`) is
/// recognized in place, so [`Track::short_codec`] allocates only for unknown codecs.
fn canonical_codec_ci(raw: &str) -> Option<&'static str> {
    fn is(raw: &str, name: &str) -> bool {
        raw.eq_ignore_ascii_case(name)
    }
    Some(if contains_ascii_ci(raw, "FLAC") {
        "FLAC"
    } else if contains_ascii_ci(raw, "ALAC") || contains_ascii_ci(raw, "APPLE LOSSLESS") {
        "ALAC"
    } else if contains_ascii_ci(raw, "AAC") || is(raw, "M4A") {
        "AAC"
    } else if contains_ascii_ci(raw, "OPUS") {
        "OPUS"
    } else if contains_ascii_ci(raw, "VORBIS") || is(raw, "OGG") {
        "OGG"
    } else if contains_ascii_ci(raw, "MP3") || contains_ascii_ci(raw, "MPEG") {
        "MP3"
    } else if contains_ascii_ci(raw, "WAV") || contains_ascii_ci(raw, "PCM") {
        "WAV"
    } else if contains_ascii_ci(raw, "AIFF") {
        "AIFF"
    } else if contains_ascii_ci(raw, "WINDOWS MEDIA") {
        "WMA"
    } else {
        return None;
    })
}

#[derive(Debug, Clone)]
pub struct Track {
    /// Track identity is the absolute file path.
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration: f64,
    pub file_path: String,
    /// What a player opens: a `file://` URL, or the `content://` URI of a SAF document.
    pub play_uri: String,
    pub replay_gain: ReplayGain,
    pub track_number: i32,
    pub disc_number: i32,
    pub codec: String,
    pub sample_rate: i32,
    pub bits_per_sample: i32,
    pub channels: i32,
    pub cover_thumb_path: Option<PathBuf>,
    pub cover_full_path: Option<PathBuf>,
}

/// `2.8 MHz` for a DSD bit rate (at least 1 MHz), `None` for PCM rates.
fn dsd_rate_label(sample_rate: i32) -> Option<String> {
    (sample_rate >= 1_000_000).then(|| format!("{:.1} MHz", f64::from(sample_rate) / 1_000_000.0))
}

impl Track {
    /// Canonical short codec (`FLAC`, `ALAC`, `AAC`, …) as a `Cow`: known codecs borrow a static
    /// label, so displaying a library no longer allocates one `String` per track. Unknown codecs
    /// (and a missing codec with an unknown extension) are upper-cased once into the owned arm.
    pub fn short_codec(&self) -> Cow<'static, str> {
        let raw = if self.codec.is_empty() {
            Path::new(&self.file_path)
                .extension()
                .and_then(|e| e.to_str())
                .unwrap_or("")
        } else {
            self.codec.as_str()
        };
        let raw = raw.trim();
        if raw.is_empty() {
            return Cow::Borrowed("");
        }
        if let Some(name) = canonical_codec_ci(raw) {
            return Cow::Borrowed(name);
        }
        Cow::Owned(raw.to_ascii_uppercase())
    }

    #[cfg(test)]
    pub fn quality_label(&self) -> String {
        self.quality_label_with_codec(&self.short_codec())
    }

    /// [`Self::quality_label`] for a caller that already computed [`Self::short_codec`]. Builds the
    /// label in one pre-sized `String` (no `format!` per part, no intermediate DSD-rate string).
    pub fn quality_label_with_codec(&self, short_codec: &str) -> String {
        use std::fmt::Write as _;

        let mut label = String::with_capacity(short_codec.len() + 24);
        label.push_str(short_codec);
        if self.sample_rate >= 1_000_000 {
            // `DSD64 · 2.8 MHz`: a 1-bit depth says nothing useful.
            let _ = write!(
                label,
                " · {:.1} MHz",
                f64::from(self.sample_rate) / 1_000_000.0
            );
            return label;
        }
        if self.bits_per_sample > 0 {
            let _ = write!(label, " · {}-bit", self.bits_per_sample);
        }
        if self.sample_rate > 0 {
            let sr = self.sample_rate;
            if sr >= 1000 {
                if sr % 1000 == 0 {
                    let _ = write!(label, " · {} kHz", sr / 1000);
                } else {
                    let _ = write!(label, " · {:.1} kHz", f64::from(sr) / 1000.0);
                }
            } else {
                let _ = write!(label, " · {sr} Hz");
            }
        }
        label
    }

    pub fn album_quality_label(tracks: &[Track]) -> Option<String> {
        let first = tracks.first()?;
        let first_codec = first.short_codec();
        let mixed = tracks.iter().skip(1).any(|t| t.short_codec() != first_codec);
        let mut parts = vec![if mixed {
            "Mixed".to_owned()
        } else {
            first_codec.into_owned()
        }];
        if let Some(rate) = dsd_rate_label(first.sample_rate) {
            parts.push(rate);
            return Some(parts.join(" · "));
        }
        if first.bits_per_sample > 0 {
            parts.push(format!("{}-bit", first.bits_per_sample));
        }
        if first.sample_rate > 0 {
            if first.sample_rate >= 1000 {
                let sr = first.sample_rate;
                parts.push(if sr % 1000 == 0 {
                    format!("{} kHz", sr / 1000)
                } else {
                    format!("{:.1} kHz", sr as f64 / 1000.0)
                });
            } else {
                parts.push(format!("{} Hz", first.sample_rate));
            }
        }
        Some(parts.join(" · "))
    }
}

#[derive(Debug, Clone)]
pub struct Album {
    pub name: String,
    pub artist: String,
    pub cover_thumb_path: Option<PathBuf>,
    pub cover_full_path: Option<PathBuf>,
    pub year: i32,
    pub added_at: i64,
    pub tracks: Vec<Track>,
}

#[derive(Debug, Clone)]
pub struct ArtistSummary {
    pub name: String,
    /// Indices into the album slice the artists were grouped from, newest album first.
    pub album_indices: Vec<usize>,
    pub track_count: usize,
    pub newest_added_at: i64,
}

impl ArtistSummary {
    /// This artist's albums, newest first; `albums` is the slice they were grouped from.
    pub fn albums<'a>(&'a self, albums: &'a [Album]) -> impl Iterator<Item = &'a Album> + 'a {
        self.album_indices.iter().filter_map(|&i| albums.get(i))
    }
}

/// Well-known single-artist names containing `/`, `,`, or `&` that must not be split.
const PRESERVED_ARTIST_EXCEPTIONS: &[&str] = &[
    // Slash-bearing artists
    "ac/dc",
    "22/7",
    "n/a",
    "+/-",
    "love/hate",
    "s/mileage",
    "au/ra",
    "a/n",
    "d/a",
    "r/n",
    // Comma-bearing artists
    "tyler, the creator",
    "earth, wind & fire",
    "crosby, stills, nash & young",
    "crosby, stills & nash",
    "blood, sweat & tears",
    "emerson, lake & palmer",
    "peter, paul & mary",
    "peter, paul and mary",
    "black country, new road",
    "me, myself & i",
    "now, now",
    // Ampersand-bearing duos/groups (bands of the form "X & The Y" are also kept automatically)
    "simon & garfunkel",
    "above & beyond",
    "mumford & sons",
    "hall & oates",
    "daryl hall & john oates",
    "tegan & sara",
    "chase & status",
    "brooks & dunn",
    "belle & sebastian",
    "coheed & cambria",
    "ike & tina turner",
    "sonny & cher",
    "sam & dave",
    "gloria estefan & miami sound machine",
];

static FEAT_BRACKET_RX: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:\(\s*(?:feat\.?|ft\.?|featuring)\s+([^()]+)\)|\[\s*(?:feat\.?|ft\.?|featuring)\s+([^\[\]]+)\])")
        .unwrap()
});

static PRIMARY_ARTIST_SEP_RX: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)\x00|[;；、]|\s+[/／×]\s+|\s+(?:feat\.?|ft\.?|featuring)\s+").unwrap()
});

static AMP_ARTIST_SEP_RX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\s+&\s+|＆").unwrap());

fn is_preserved_artist(s: &str) -> bool {
    PRESERVED_ARTIST_EXCEPTIONS
        .iter()
        .any(|ex| s.eq_ignore_ascii_case(ex))
}

fn starts_with_the_word(s: &str) -> bool {
    let bytes = s.as_bytes();
    bytes.len() >= 4 && bytes[..3].eq_ignore_ascii_case(b"the") && bytes[3].is_ascii_whitespace()
}

/// Splits on spaced `&` or full-width `＆`, except when the right-hand side begins with `"The "`
/// (preserving band names like `Tom Petty & The Heartbreakers` or `Kool & The Gang`).
fn split_ampersand(s: &str) -> Vec<&str> {
    if is_preserved_artist(s) {
        return vec![s];
    }
    let mut parts = Vec::new();
    let mut start = 0;
    for m in AMP_ARTIST_SEP_RX.find_iter(s) {
        let rest = s[m.end()..].trim_start();
        if starts_with_the_word(rest) {
            continue;
        }
        let head = s[start..m.start()].trim();
        if !head.is_empty() {
            parts.push(head);
        }
        start = m.end();
    }
    let tail = s[start..].trim();
    if !tail.is_empty() {
        parts.push(tail);
    }
    parts
}

/// Whether `trimmed` contains anything [`split_artists_slow`] could split on. The overwhelmingly
/// common single-artist credit takes the fast path: no regex, no `HashSet`, no allocation.
fn needs_artist_split(trimmed: &str) -> bool {
    trimmed.chars().any(|c| {
        matches!(
            c,
            ';' | '；' | '、' | ',' | '，' | '/' | '／' | '&' | '＆' | '×' | '\0'
        )
    }) || contains_ascii_ci(trimmed, "feat")
        || contains_ascii_ci(trimmed, "ft")
}

/// Splits a multi-artist credit into individual trimmed artist names, preserving order and
/// deduplicating case-insensitively.
///
/// Splits on `;`/`；`, `、`, `,`/`，`, `/`/`／`, spaced `&`/`＆`, `feat.`/`ft.`/`featuring`
/// (inline or parenthesized/bracketed), ` × `, and NUL bytes, while preserving whitelisted names
/// (such as `AC/DC`, `22/7`, `Tyler, The Creator`, `Earth, Wind & Fire`, `Simon & Garfunkel`) and
/// `"X & The Y"` band names.
pub fn split_artists(raw: &str) -> Vec<&str> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    if !needs_artist_split(trimmed) {
        return vec![trimmed];
    }
    split_artists_slow(trimmed)
}

fn split_artists_slow(trimmed: &str) -> Vec<&str> {
    // 1. Unwrap `(feat. ...)` / `[ft. ...]` groups into contiguous subslices of `trimmed`.
    let mut chunks: Vec<&str> = Vec::with_capacity(4);
    let mut cursor = 0;
    for cap in FEAT_BRACKET_RX.captures_iter(trimmed) {
        let whole = cap.get(0).unwrap();
        let before = trimmed[cursor..whole.start()].trim();
        if !before.is_empty() {
            chunks.push(before);
        }
        if let Some(inner) = cap.get(1).or_else(|| cap.get(2)) {
            let inner = inner.as_str().trim();
            if !inner.is_empty() {
                chunks.push(inner);
            }
        }
        cursor = whole.end();
    }
    let mut tail = trimmed[cursor..].trim();
    if cursor > 0 {
        tail = tail
            .trim_start_matches(|c: char| c.is_whitespace() || matches!(c, ',' | '&' | '+'))
            .trim();
    }
    if !tail.is_empty() {
        chunks.push(tail);
    }

    // 2. Split on unambiguous delimiters, then `,`/`，`, then bare `/`/`／`, then spaced `&`/`＆`,
    //    checking `PRESERVED_ARTIST_EXCEPTIONS` before each stage.
    let mut out: Vec<&str> = Vec::with_capacity(chunks.len());
    let mut seen: HashSet<String> = HashSet::new();

    for chunk in chunks {
        for piece in PRIMARY_ARTIST_SEP_RX.split(chunk) {
            let piece = piece.trim();
            if piece.is_empty() {
                continue;
            }
            if is_preserved_artist(piece) {
                if seen.insert(piece.to_lowercase()) {
                    out.push(piece);
                }
                continue;
            }
            let comma_parts: Vec<&str> = if piece.contains([',', '，']) {
                piece
                    .split([',', '，'])
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .collect()
            } else {
                vec![piece]
            };
            for cp in comma_parts {
                if is_preserved_artist(cp) {
                    if seen.insert(cp.to_lowercase()) {
                        out.push(cp);
                    }
                    continue;
                }
                let slash_parts: Vec<&str> = if cp.contains(['/', '／']) {
                    cp.split(['/', '／'])
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .collect()
                } else {
                    vec![cp]
                };
                for sp in slash_parts {
                    for ap in split_ampersand(sp) {
                        if !ap.is_empty() && seen.insert(ap.to_lowercase()) {
                            out.push(ap);
                        }
                    }
                }
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn codec_track(codec: &str, file_path: &str) -> Track {
        Track {
            id: file_path.to_owned(),
            title: String::new(),
            artist: String::new(),
            album: String::new(),
            duration: 0.0,
            file_path: file_path.to_owned(),
            play_uri: String::new(),
            replay_gain: ReplayGain::default(),
            track_number: 0,
            disc_number: 1,
            codec: codec.to_owned(),
            sample_rate: 0,
            bits_per_sample: 0,
            channels: 0,
            cover_thumb_path: None,
            cover_full_path: None,
        }
    }

    #[test]
    fn dsd_quality_labels_show_the_dsd_rate_not_one_bit() {
        let mut t = codec_track("DSD64", "/a.dsf");
        t.sample_rate = 2_822_400;
        t.bits_per_sample = 1;
        assert_eq!(t.quality_label(), "DSD64 · 2.8 MHz");
        assert_eq!(Track::album_quality_label(&[t]).as_deref(), Some("DSD64 · 2.8 MHz"));
        let mut pcm = codec_track("FLAC", "/a.flac");
        pcm.sample_rate = 96_000;
        pcm.bits_per_sample = 24;
        assert_eq!(pcm.quality_label(), "FLAC · 24-bit · 96 kHz");
    }

    #[test]
    fn short_codec_and_smart_codecs_share_one_mapping() {
        for (codec, path) in [
            ("FLAC", "/a.flac"),
            ("Apple Lossless", "/a.m4a"),
            ("MPEG-4 AAC", "/a.m4a"),
            ("Vorbis", "/a.ogg"),
            ("MPEG Layer 3", "/a.mp3"),
            ("PCM", "/a.wav"),
            ("Opus", "/a.opus"),
        ] {
            let t = codec_track(codec, path);
            assert_eq!(
                t.short_codec().as_ref(),
                crate::Codecs::short(codec, path),
                "{codec}"
            );
        }
        assert_eq!(codec_track("", "/x/y.m4a").short_codec(), "AAC");
        assert_eq!(codec_track("", "/x/y.ogg").short_codec(), "OGG");
        assert_eq!(codec_track("Windows Media", "/x.wma").short_codec(), "WMA");
    }

    #[test]
    fn split_artists_handles_common_separators_and_exceptions() {
        assert_eq!(
            split_artists("アトラスサウンドチーム; ATLUS GAME MUSIC"),
            vec!["アトラスサウンドチーム", "ATLUS GAME MUSIC"]
        );
        assert_eq!(
            split_artists("战双帕弥什/GhostFinal"),
            vec!["战双帕弥什", "GhostFinal"]
        );
        assert_eq!(
            split_artists("战双帕弥什/Kinoko蘑菇/GhostFinal/Vanguard Sound"),
            vec!["战双帕弥什", "Kinoko蘑菇", "GhostFinal", "Vanguard Sound"]
        );
        assert_eq!(
            split_artists("梶浦由記、椎名豪；澤野弘之"),
            vec!["梶浦由記", "椎名豪", "澤野弘之"]
        );
        assert_eq!(
            split_artists("Robert del Naja feat. Someone"),
            vec!["Robert del Naja", "Someone"]
        );
        assert_eq!(
            split_artists("Ado (feat. B'z / C)"),
            vec!["Ado", "B'z", "C"]
        );
        assert_eq!(split_artists("Ado [ft. Someone]"), vec!["Ado", "Someone"]);
        assert_eq!(
            split_artists("Ado (feat. B'z) & C"),
            vec!["Ado", "B'z", "C"]
        );
        assert_eq!(
            split_artists("Ado (feat. B'z), C"),
            vec!["Ado", "B'z", "C"]
        );
        assert_eq!(
            split_artists("milet × Aimer × 幾田りら"),
            vec!["milet", "Aimer", "幾田りら"]
        );
        assert_eq!(
            split_artists("Wuthering Waves, Aurora Sky & Laura Shigihara"),
            vec!["Wuthering Waves", "Aurora Sky", "Laura Shigihara"]
        );
        assert_eq!(split_artists("HOYO-MiX，陈致逸"), vec!["HOYO-MiX", "陈致逸"]);
        assert_eq!(split_artists("Revo & 梶浦由記"), vec!["Revo", "梶浦由記"]);
        // Preserves whitelisted slash/comma/ampersand artists, "X & The Y" bands, and non-separator substrings.
        assert_eq!(split_artists("AC/DC"), vec!["AC/DC"]);
        assert_eq!(split_artists("AC/DC; Metallica"), vec!["AC/DC", "Metallica"]);
        assert_eq!(split_artists("AC/DC / Metallica"), vec!["AC/DC", "Metallica"]);
        assert_eq!(split_artists("22/7"), vec!["22/7"]);
        assert_eq!(split_artists("Simon & Garfunkel"), vec!["Simon & Garfunkel"]);
        assert_eq!(
            split_artists("Ado, Simon & Garfunkel"),
            vec!["Ado", "Simon & Garfunkel"]
        );
        assert_eq!(split_artists("Tyler, The Creator"), vec!["Tyler, The Creator"]);
        assert_eq!(split_artists("Earth, Wind & Fire"), vec!["Earth, Wind & Fire"]);
        assert_eq!(
            split_artists("Tom Petty & The Heartbreakers"),
            vec!["Tom Petty & The Heartbreakers"]
        );
        assert_eq!(split_artists("Kool & The Gang"), vec!["Kool & The Gang"]);
        assert_eq!(split_artists("R&B"), vec!["R&B"]);
        assert_eq!(split_artists("Daft Punk"), vec!["Daft Punk"]);
        assert_eq!(split_artists("Taylor Swift"), vec!["Taylor Swift"]);
        assert_eq!(split_artists("SPY×FAMILY"), vec!["SPY×FAMILY"]);
        // Deduplicates case-insensitively, handles NUL separators, and ignores empty segments.
        assert_eq!(split_artists("Ado\0B'z"), vec!["Ado", "B'z"]);
        assert_eq!(split_artists("Ado; ado / ADO"), vec!["Ado"]);
        assert!(split_artists("  / ; ").is_empty());
        assert!(split_artists("").is_empty());
    }

    #[test]
    fn split_artists_fast_path_matches_the_full_parser() {
        for raw in [
            "Daft Punk",
            "Miles Davis",
            "SPY×FAMILY",
            "R&B",
            "AC/DC",
            "Tyler, The Creator",
            "Ado; B'z",
            "  Miles Davis  ",
            "",
        ] {
            let trimmed = raw.trim();
            let expected = if trimmed.is_empty() {
                Vec::new()
            } else {
                split_artists_slow(trimmed)
            };
            assert_eq!(split_artists(raw), expected, "{raw:?}");
        }
        // A plain credit really does take the fast path (no separator/feature marker).
        assert!(!needs_artist_split("Miles Davis"));
        assert!(needs_artist_split("Daft Punk feat. Pharrell"));
    }

    fn rg(track: Option<f32>, tpeak: Option<f32>, album: Option<f32>, apeak: Option<f32>) -> ReplayGain {
        ReplayGain { track_gain_db: track, track_peak: tpeak, album_gain_db: album, album_peak: apeak }
    }

    #[test]
    fn replay_gain_factor_follows_mode_fallbacks_and_peak() {
        let tags = rg(Some(-6.0), Some(0.9), Some(-3.0), Some(0.95));
        let near = |a: f32, b: f32| (a - b).abs() < 1e-3;
        assert!(near(tags.factor("track"), 10f32.powf(-6.0 / 20.0)));
        assert!(near(tags.factor("album"), 10f32.powf(-3.0 / 20.0)));
        assert_eq!(tags.factor("no"), 1.0);
        assert_eq!(tags.factor("anything-else"), 1.0);
        // Album mode without album tags uses the track tags; no tags at all is unity.
        assert!(near(rg(Some(-6.0), None, None, None).factor("album"), 10f32.powf(-6.0 / 20.0)));
        assert_eq!(rg(None, Some(0.5), None, None).factor("track"), 1.0);
        // A boost that would clip is limited to 1 / peak.
        assert!(near(rg(Some(6.0), Some(0.8), None, None).factor("track"), 1.25));
        // Without a peak the boost is applied as is.
        assert!(near(rg(Some(6.0), None, None, None).factor("track"), 10f32.powf(6.0 / 20.0)));
        // Garbage never poisons the output: huge gains are clamped, not infinite.
        assert!(rg(Some(1000.0), None, None, None).factor("track").is_finite());
        assert!(near(rg(Some(1000.0), None, None, None).factor("track"), 10f32.powf(24.0 / 20.0)));
        assert_eq!(rg(Some(f32::NAN), None, None, None).factor("track"), 1.0);
    }
}
