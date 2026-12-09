//! Google Takeout `watch-history.json`, filtered down to YouTube Music entries.

use serde_json::Value;

use super::{ImportFormat, ParsedFile, field, text};
use crate::listens::time::parse_iso8601;
use crate::listens::{Listen, ListenSource};

pub(super) fn parse(items: &[Value]) -> ParsedFile {
    let mut listens = Vec::new();
    let mut skipped = 0;
    for v in items {
        match one(v) {
            Some(l) => listens.push(l),
            None => skipped += 1,
        }
    }
    ParsedFile {
        format: ImportFormat::YouTubeMusicTakeout,
        listens,
        skipped,
    }
}

fn one(v: &Value) -> Option<Listen> {
    let o = v.as_object()?;
    let url = text(field(o, &["titleUrl"]));
    let music = text(field(o, &["header"])).eq_ignore_ascii_case("YouTube Music")
        || url.contains("music.youtube.com");
    if !music {
        return None;
    }
    let raw = text(field(o, &["title"]));
    let title = raw
        .strip_prefix("Watched ")
        .unwrap_or(&raw)
        .trim()
        .to_string();
    let is_url = (title.starts_with("http://") || title.starts_with("https://"))
        && !title.contains(char::is_whitespace);
    if title.is_empty() || is_url {
        return None;
    }
    let ts = parse_iso8601(&text(field(o, &["time"])))?;
    let artist = field(o, &["subtitles"])
        .and_then(Value::as_array)
        .and_then(|a| a.first())
        .and_then(Value::as_object)
        .map(|s| text(field(s, &["name"])))
        .unwrap_or_default();
    let artist = artist
        .strip_suffix(" - Topic")
        .unwrap_or(&artist)
        .trim()
        .to_string();
    Some(Listen {
        ts,
        ms: 0,
        title,
        artist,
        album: String::new(),
        dur: 0,
        id: None,
        src: ListenSource::YouTubeMusic,
    })
}
