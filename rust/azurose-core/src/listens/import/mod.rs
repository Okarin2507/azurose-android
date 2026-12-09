//! Parsers for downloaded listening-history files.
//!
//! Detection is by content, never by file name: ZIP/HTML are rejected with a hint, JSON
//! (array, single object or JSONL) is classified by the keys of its first object, anything
//! else is treated as CSV and classified by its header. Imported listens carry `id: None`; the
//! controller matches them to library tracks later. Rows a parser drops are counted in
//! [`ParsedFile::skipped`].

mod apple;
mod csv;
mod export;
mod lastfm;
mod listenbrainz;
mod spotify;
mod youtube;

use std::path::Path;

use serde_json::{Map, Value};

use super::Listen;

pub use export::{export_csv, export_jsonl};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImportFormat {
    SpotifyExtended,
    SpotifyBasic,
    AppleMusicActivity,
    AppleMusicDaily,
    LastFmCsv,
    ListenBrainz,
    YouTubeMusicTakeout,
    Azurose,
}

impl ImportFormat {
    pub fn label(self) -> &'static str {
        match self {
            Self::SpotifyExtended => "Spotify extended streaming history",
            Self::SpotifyBasic => "Spotify account data",
            Self::AppleMusicActivity => "Apple Music play activity",
            Self::AppleMusicDaily => "Apple Music daily tracks",
            Self::LastFmCsv => "Last.fm CSV",
            Self::ListenBrainz => "ListenBrainz",
            Self::YouTubeMusicTakeout => "YouTube Music (Google Takeout)",
            Self::Azurose => "Azurose export",
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedFile {
    pub format: ImportFormat,
    pub listens: Vec<Listen>,
    pub skipped: usize,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum ImportError {
    #[error("{0}")]
    Io(String),
    #[error("file is larger than 256 MB")]
    TooLarge,
    #[error("this is an HTML export; choose JSON in Google Takeout")]
    Html,
    #[error("ZIP archives are not read directly; extract it and pick the JSON/CSV files inside")]
    Zip,
    #[error("unrecognized listening-history format")]
    Unrecognized,
}

pub const MAX_IMPORT_BYTES: u64 = 256 * 1024 * 1024;

/// Longest heard time / track length accepted from a file (24 h).
pub(crate) const MAX_LISTEN_MS: i64 = 86_400_000;

/// Earliest accepted listen start: 2000-01-01T00:00:00Z.
pub(crate) const MIN_LISTEN_TS: i64 = 946_684_800_000;

/// Minimum heard time for providers that log skips (Spotify, Apple Music).
pub(crate) const MIN_PLAY_MS: i64 = 30_000;

pub fn parse_path(path: &Path) -> Result<ParsedFile, ImportError> {
    let meta = std::fs::metadata(path).map_err(|e| ImportError::Io(e.to_string()))?;
    if meta.len() > MAX_IMPORT_BYTES {
        return Err(ImportError::TooLarge);
    }
    let bytes = std::fs::read(path).map_err(|e| ImportError::Io(e.to_string()))?;
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    parse_bytes(&name, &bytes)
}

/// Parses an in-memory history file. `_name` is informational only (detection is by content).
pub fn parse_bytes(name: &str, bytes: &[u8]) -> Result<ParsedFile, ImportError> {
    let mut parsed = parse_bytes_unfiltered(name, bytes)?;
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(i64::MAX / 2, |d| d.as_millis() as i64);
    let max_ts = now.saturating_add(86_400_000);
    let before = parsed.listens.len();
    parsed
        .listens
        .retain(|l| (MIN_LISTEN_TS..=max_ts).contains(&l.ts));
    parsed.skipped += before - parsed.listens.len();
    Ok(parsed)
}

fn parse_bytes_unfiltered(_name: &str, bytes: &[u8]) -> Result<ParsedFile, ImportError> {
    if bytes.len() as u64 > MAX_IMPORT_BYTES {
        return Err(ImportError::TooLarge);
    }
    if bytes.starts_with(b"PK\x03\x04") {
        return Err(ImportError::Zip);
    }
    let bytes = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(bytes);
    let start = bytes
        .iter()
        .position(|b| !b.is_ascii_whitespace())
        .ok_or(ImportError::Unrecognized)?;
    match bytes[start] {
        b'<' => Err(ImportError::Html),
        b'[' | b'{' => parse_json(&bytes[start..]),
        _ => csv::parse_csv_file(&String::from_utf8_lossy(bytes)),
    }
}

fn parse_json(bytes: &[u8]) -> Result<ParsedFile, ImportError> {
    let items = match serde_json::from_slice::<Value>(bytes) {
        Ok(Value::Array(a)) => a,
        Ok(Value::Object(o)) => unwrap_object(o),
        Ok(_) => return Err(ImportError::Unrecognized),
        Err(_) => parse_jsonl(bytes).ok_or(ImportError::Unrecognized)?,
    };
    let first = items
        .iter()
        .find_map(Value::as_object)
        .ok_or(ImportError::Unrecognized)?;
    let has = |k: &str| field(first, &[k]).is_some();
    if has("ts") && has("ms_played") {
        Ok(spotify::parse_extended(&items))
    } else if has("endTime") && has("msPlayed") {
        Ok(spotify::parse_basic(&items))
    } else if has("listened_at") || has("track_metadata") {
        Ok(listenbrainz::parse(&items))
    } else if has("ts") && has("title") {
        Ok(export::parse_own(&items))
    } else if has("time") && (has("header") || has("titleUrl")) {
        Ok(youtube::parse(&items))
    } else {
        Err(ImportError::Unrecognized)
    }
}

/// A top-level object is either a ListenBrainz API payload or a lone record.
fn unwrap_object(o: Map<String, Value>) -> Vec<Value> {
    let listens = field(&o, &["payload"])
        .and_then(Value::as_object)
        .and_then(|p| field(p, &["listens"]))
        .or_else(|| field(&o, &["listens"]));
    match listens {
        Some(Value::Array(a)) => a.clone(),
        _ => vec![Value::Object(o)],
    }
}

/// Every non-blank line must be a JSON object, else this is not JSONL.
fn parse_jsonl(bytes: &[u8]) -> Option<Vec<Value>> {
    let mut out = Vec::new();
    for line in bytes.split(|&b| b == b'\n') {
        if line.iter().all(u8::is_ascii_whitespace) {
            continue;
        }
        match serde_json::from_slice::<Value>(line) {
            Ok(v @ Value::Object(_)) => out.push(v),
            _ => return None,
        }
    }
    (!out.is_empty()).then_some(out)
}

/// Case-insensitive lookup; earlier names win.
pub(crate) fn field<'a>(o: &'a Map<String, Value>, names: &[&str]) -> Option<&'a Value> {
    names.iter().find_map(|n| {
        o.get(*n).or_else(|| {
            o.iter()
                .find(|(k, _)| k.eq_ignore_ascii_case(n))
                .map(|(_, v)| v)
        })
    })
}

/// Trimmed string value (numbers are stringified, everything else is empty).
pub(crate) fn text(v: Option<&Value>) -> String {
    match v {
        Some(Value::String(s)) => s.trim().to_string(),
        Some(Value::Number(n)) => n.to_string(),
        _ => String::new(),
    }
}

/// Integer from a JSON number (floats truncate) or numeric string.
pub(crate) fn int(v: Option<&Value>) -> Option<i64> {
    match v? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Value::String(s) => num(s),
        _ => None,
    }
}

pub(crate) fn num(s: &str) -> Option<i64> {
    let s = s.trim();
    s.parse::<i64>().ok().or_else(|| {
        s.parse::<f64>()
            .ok()
            .filter(|f| f.is_finite())
            .map(|f| f as i64)
    })
}

pub(crate) fn clamp_u32(v: i64) -> u32 {
    v.clamp(0, MAX_LISTEN_MS) as u32
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::listens::ListenSource;

    const T0: i64 = 1_706_704_496_000; // 2024-01-31T12:34:56Z

    fn p(s: &str) -> Result<ParsedFile, ImportError> {
        parse_bytes("x", s.as_bytes())
    }

    #[test]
    fn spotify_extended_filters_and_end_to_start() {
        let j = r#"[
 {"ts":"2024-01-31T12:34:56Z","ms_played":200000,"master_metadata_track_name":"Song","master_metadata_album_artist_name":"Band","master_metadata_album_album_name":"LP"},
 {"ts":"2024-01-31T12:34:56Z","ms_played":200000,"master_metadata_track_name":null,"episode_name":"Pod"},
 {"ts":"2024-01-31T12:34:56Z","ms_played":10000,"master_metadata_track_name":"Skipped","master_metadata_album_artist_name":"Band"}
]"#;
        let r = p(j).unwrap();
        assert_eq!(r.format, ImportFormat::SpotifyExtended);
        assert_eq!(r.skipped, 2);
        assert_eq!(r.listens.len(), 1);
        let l = &r.listens[0];
        assert_eq!(l.ts, T0 - 200_000);
        assert_eq!(l.ms, 200_000);
        assert_eq!(
            (l.title.as_str(), l.artist.as_str(), l.album.as_str()),
            ("Song", "Band", "LP")
        );
        assert_eq!(l.src, ListenSource::Spotify);
        assert!(l.id.is_none());
    }

    #[test]
    fn spotify_basic_with_bom() {
        let j = "\u{feff}\n[{\"endTime\":\"2024-01-31 12:34\",\"artistName\":\"A\",\"trackName\":\"T\",\"msPlayed\":60000},{\"endTime\":\"2024-01-31 12:34\",\"artistName\":\"A\",\"trackName\":\"T\",\"msPlayed\":5}]";
        let r = p(j).unwrap();
        assert_eq!(r.format, ImportFormat::SpotifyBasic);
        assert_eq!(r.skipped, 1);
        assert_eq!(r.listens[0].ts, T0 - 56_000 - 60_000);
        assert_eq!(r.listens[0].src, ListenSource::Spotify);
    }

    #[test]
    fn listenbrainz_array_jsonl_and_payload() {
        let one = r#"{"listened_at":1706704496,"track_metadata":{"artist_name":"A","track_name":"T","release_name":"R","additional_info":{"duration_ms":123000}}}"#;
        let sec = r#"{"listened_at":1706704500,"track_metadata":{"artist_name":"A","track_name":"U","additional_info":{"duration":90}}}"#;
        let jsonl = format!("{one}\n\n{sec}\n");
        let r = p(&jsonl).unwrap();
        assert_eq!(r.format, ImportFormat::ListenBrainz);
        assert_eq!(r.listens.len(), 2);
        assert_eq!(r.listens[0].ts, T0);
        assert_eq!(r.listens[0].dur, 123_000);
        assert_eq!(r.listens[0].ms, 0);
        assert_eq!(r.listens[0].album, "R");
        assert_eq!(r.listens[1].dur, 90_000);
        assert_eq!(r.listens[0].src, ListenSource::ListenBrainz);
        let arr = format!("[{one},{sec}]");
        assert_eq!(p(&arr).unwrap().listens.len(), 2);
        let pay =
            format!(r#"{{"payload":{{"count":2,"listens":[{one},{sec},{{"listened_at":1}}]}}}}"#);
        let r = p(&pay).unwrap();
        assert_eq!(r.listens.len(), 2);
        assert_eq!(r.skipped, 1);
        // single-object JSONL file
        assert_eq!(p(one).unwrap().listens.len(), 1);
    }

    #[test]
    fn youtube_filters() {
        let j = r#"[
 {"header":"YouTube Music","title":"Watched Song A","titleUrl":"https://music.youtube.com/watch?v=1","subtitles":[{"name":"Band - Topic","url":"x"}],"time":"2024-01-31T12:34:56.123Z","products":["YouTube"]},
 {"header":"YouTube","title":"Watched Cat video","titleUrl":"https://www.youtube.com/watch?v=2","subtitles":[{"name":"Cats"}],"time":"2024-01-31T12:34:56Z"},
 {"header":"YouTube","title":"Watched Song B","titleUrl":"https://music.youtube.com/watch?v=3","time":"2024-01-31T12:34:56Z"},
 {"header":"YouTube Music","title":"Watched https://www.youtube.com/watch?v=4","titleUrl":"https://www.youtube.com/watch?v=4","time":"2024-01-31T12:34:56Z"}
]"#;
        let r = p(j).unwrap();
        assert_eq!(r.format, ImportFormat::YouTubeMusicTakeout);
        assert_eq!(r.listens.len(), 2);
        assert_eq!(r.skipped, 2);
        assert_eq!(r.listens[0].title, "Song A");
        assert_eq!(r.listens[0].artist, "Band");
        assert_eq!(r.listens[0].ts, T0 + 123);
        assert_eq!(r.listens[0].ms, 0);
        assert_eq!(r.listens[0].src, ListenSource::YouTubeMusic);
        assert_eq!(r.listens[1].artist, "");
    }

    #[test]
    fn azurose_round_trip() {
        let ls = vec![
            Listen {
                ts: T0,
                ms: 1000,
                title: "Hi, \"there\"".into(),
                artist: "A".into(),
                album: "".into(),
                dur: 5,
                id: Some("/home/x/a.flac".into()),
                src: ListenSource::Local,
            },
            Listen {
                ts: T0 + 1,
                title: "B".into(),
                artist: "B".into(),
                src: ListenSource::LastFm,
                ..Default::default()
            },
        ];
        let mut buf = Vec::new();
        assert_eq!(export_jsonl(ls.iter(), &mut buf).unwrap(), 2);
        let r = parse_bytes("e.jsonl", &buf).unwrap();
        assert_eq!(r.format, ImportFormat::Azurose);
        assert_eq!(r.listens.len(), 2);
        assert_eq!(r.listens[0].id, None);
        assert_eq!(r.listens[0].title, ls[0].title);
        assert_eq!(r.listens[1].src, ListenSource::LastFm);
        // JSON array variant
        let arr = serde_json::to_string(&ls).unwrap();
        assert_eq!(p(&arr).unwrap().format, ImportFormat::Azurose);
    }

    #[test]
    fn csv_export_quotes() {
        let l = Listen {
            ts: T0,
            ms: 5,
            title: "a,b".into(),
            artist: "say \"hi\"".into(),
            id: Some("/p".into()),
            ..Default::default()
        };
        let mut buf = Vec::new();
        export_csv(std::iter::once(&l), &mut buf).unwrap();
        let s = String::from_utf8(buf).unwrap();
        assert!(s.starts_with(
            "timestamp_utc,ms_played,artist,title,album,duration_ms,source,local_path\r\n"
        ));
        assert!(s.contains("2024-01-31T12:34:56Z,5,\"say \"\"hi\"\"\",\"a,b\",,0,Azurose,/p"));
    }

    #[test]
    fn detection_errors() {
        assert_eq!(p("PK\x03\x04abc"), Err(ImportError::Zip));
        assert_eq!(p("  <html></html>"), Err(ImportError::Html));
        assert_eq!(p("\u{feff}<!doctype html>"), Err(ImportError::Html));
        assert_eq!(p("[]"), Err(ImportError::Unrecognized));
        assert_eq!(p("[{\"a\":1}]"), Err(ImportError::Unrecognized));
        assert_eq!(p("   \n"), Err(ImportError::Unrecognized));
        assert_eq!(p("foo,bar\n1,2\n"), Err(ImportError::Unrecognized));
    }

    #[test]
    fn apple_activity_csv() {
        let c = "\u{feff}Event Start Timestamp,Play Duration Milliseconds,Song Name,Artist Name,Album Name,Media Type\n\
2024-01-31T12:34:56.000Z,200000,\"Hello, World\",\"The \"\"Band\"\"\",LP,AUDIO\n\
2024-01-31T12:34:56.000Z,1000,Short,A,B,AUDIO\n\
2024-01-31T12:34:56.000Z,200000,Video,A,B,VIDEO\n\
2024-01-31T12:34:56.000Z,200000,,A,B,AUDIO\n";
        let r = p(c).unwrap();
        assert_eq!(r.format, ImportFormat::AppleMusicActivity);
        assert_eq!(r.listens.len(), 1);
        assert_eq!(r.skipped, 3);
        let l = &r.listens[0];
        assert_eq!(l.title, "Hello, World");
        assert_eq!(l.artist, "The \"Band\"");
        assert_eq!(l.ts, T0);
        assert_eq!(l.ms, 200_000);
        assert_eq!(l.src, ListenSource::AppleMusic);
    }

    #[test]
    fn apple_activity_split_description_crlf() {
        let c = "Event End Timestamp;Play Duration Milliseconds;Item Description\r\n2024-01-31T12:34:56Z;200000;Band - Song - Live\r\n";
        let r = p(c).unwrap();
        assert_eq!(r.format, ImportFormat::AppleMusicActivity);
        assert_eq!(r.listens[0].artist, "Band");
        assert_eq!(r.listens[0].title, "Song - Live");
        assert_eq!(r.listens[0].ts, T0 - 200_000);
    }

    #[test]
    fn apple_daily_expansion() {
        let c = "Track Description,Date Played,Hours,Play Count,Play Duration Milliseconds\n\
Band - Song,20240131,\"14, 15\",2,400000\n\
Other - Thing,20240131,,0,0\n";
        let r = p(c).unwrap();
        assert_eq!(r.format, ImportFormat::AppleMusicDaily);
        assert_eq!(r.listens.len(), 3);
        let day = 1_706_659_200_000;
        assert_eq!(r.listens[0].ts, day + 14 * 3_600_000);
        assert_eq!(r.listens[1].ts, day + 14 * 3_600_000 + 200_000);
        assert_eq!(r.listens[0].ms, 200_000);
        assert_eq!(r.listens[0].title, "Song");
        assert_eq!(r.listens[0].artist, "Band");
        assert_eq!(r.listens[2].ts, day + 12 * 3_600_000);
        assert_eq!(r.listens[2].ms, 0);
    }

    #[test]
    fn lastfm_headered_and_headerless() {
        let c = "artist,album,track,date\nBand,LP,Song,\"31 Jan 2024, 12:34\"\nBand,LP,Old,01 Jan 1970 00:00\nBand,LP,Bad,nonsense\n";
        let r = p(c).unwrap();
        assert_eq!(r.format, ImportFormat::LastFmCsv);
        assert_eq!(r.listens.len(), 1);
        assert_eq!(r.skipped, 2);
        assert_eq!(r.listens[0].ts, 1_706_704_440_000);
        assert_eq!(r.listens[0].src, ListenSource::LastFm);

        let h =
            "\u{feff}Band,LP,Song,\"31 Jan 2024, 12:34\"\nBand,,\"Hi, you\",31 Jan 2024 12:35\n";
        let r = p(h).unwrap();
        assert_eq!(r.format, ImportFormat::LastFmCsv);
        assert_eq!(r.listens.len(), 2);
        assert_eq!(r.listens[1].title, "Hi, you");

        let u = "uts,utc_time,artist,artist_mbid,album,album_mbid,track\n1706704496,\"31 Jan 2024, 12:34\",A,,B,,T\n";
        let r = p(u).unwrap();
        assert_eq!(r.listens[0].ts, T0);
        assert_eq!(r.listens[0].title, "T");

        let s = "Artist;Album;Track;Timestamp\nA;B;T;1706704496000\n";
        let r = p(s).unwrap();
        assert_eq!(r.listens[0].ts, T0);
    }

    #[test]
    fn out_of_range_and_overflowing_listens_are_skipped() {
        let json = r#"[
            {"ts":"2024-01-31T12:34:56Z","ms_played":60000,"master_metadata_track_name":"Ok"},
            {"ts":"1971-01-01T00:00:00Z","ms_played":60000,"master_metadata_track_name":"Old"},
            {"ts":"9999-01-01T00:00:00Z","ms_played":60000,"master_metadata_track_name":"Future"},
            {"ts":"2024-01-31T12:34:56Z","ms_played":9e18,"master_metadata_track_name":"Huge"}
        ]"#;
        let f = p(json).unwrap();
        assert!(f.listens.len() <= 2);
        assert!(f.listens.iter().any(|l| l.title == "Ok"));
        assert!(
            f.listens
                .iter()
                .all(|l| l.title != "Old" && l.title != "Future")
        );
        assert!(f.listens.iter().all(|l| l.ms <= 86_400_000));
        assert!(f.skipped >= 2);
    }

    #[test]
    fn daily_expansion_overflow_is_skipped() {
        let csv = "Track Description,Date Played,Play Count,Play Duration Milliseconds\n\
                   A - B,20240131,200,9000000000000000000\n";
        let f = p(csv).unwrap();
        assert!(f.listens.iter().all(|l| l.ms <= 86_400_000));
    }
}
