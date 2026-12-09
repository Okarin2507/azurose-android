//! ListenBrainz listens (API payload, export array or JSONL dump).

use serde_json::Value;

use super::{ImportFormat, ParsedFile, clamp_u32, field, int, text};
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
        format: ImportFormat::ListenBrainz,
        listens,
        skipped,
    }
}

fn one(v: &Value) -> Option<Listen> {
    let o = v.as_object()?;
    let at = int(field(o, &["listened_at"]))?;
    let meta = field(o, &["track_metadata"])?.as_object()?;
    let title = text(field(meta, &["track_name"]));
    if title.is_empty() || at <= 0 {
        return None;
    }
    let info = field(meta, &["additional_info"]).and_then(Value::as_object);
    let dur = info
        .and_then(|i| {
            int(field(i, &["duration_ms"]))
                .filter(|&d| d > 0)
                .or_else(|| int(field(i, &["duration"])).map(|s| s.saturating_mul(1000)))
        })
        .unwrap_or(0);
    Some(Listen {
        ts: at.saturating_mul(1000),
        ms: 0,
        title,
        artist: text(field(meta, &["artist_name"])),
        album: text(field(meta, &["release_name"])),
        dur: clamp_u32(dur),
        id: None,
        src: ListenSource::ListenBrainz,
    })
}
