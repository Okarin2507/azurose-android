//! Spotify "extended streaming history" and the older "account data" StreamingHistory files.

use serde_json::Value;

use super::{ImportFormat, MAX_LISTEN_MS, MIN_PLAY_MS, ParsedFile, clamp_u32, field, int, text};
use crate::listens::time::parse_iso8601;
use crate::listens::{Listen, ListenSource};

fn run(
    items: &[Value],
    format: ImportFormat,
    time: &str,
    played: &str,
    names: [&str; 3],
) -> ParsedFile {
    let mut listens = Vec::new();
    let mut skipped = 0;
    for v in items {
        let Some(o) = v.as_object() else {
            skipped += 1;
            continue;
        };
        let ms = int(field(o, &[played])).unwrap_or(0).min(MAX_LISTEN_MS);
        let title = text(field(o, &[names[0]]));
        let end = parse_iso8601(&text(field(o, &[time])));
        let start = end.and_then(|e| e.checked_sub(ms));
        let (Some(start), false) = (start, title.is_empty()) else {
            skipped += 1;
            continue;
        };
        if ms < MIN_PLAY_MS {
            skipped += 1;
            continue;
        }
        listens.push(Listen {
            ts: start,
            ms: clamp_u32(ms),
            title,
            artist: text(field(o, &[names[1]])),
            album: text(field(o, &[names[2]])),
            dur: 0,
            id: None,
            src: ListenSource::Spotify,
        });
    }
    ParsedFile {
        format,
        listens,
        skipped,
    }
}

pub(super) fn parse_extended(items: &[Value]) -> ParsedFile {
    run(
        items,
        ImportFormat::SpotifyExtended,
        "ts",
        "ms_played",
        [
            "master_metadata_track_name",
            "master_metadata_album_artist_name",
            "master_metadata_album_album_name",
        ],
    )
}

pub(super) fn parse_basic(items: &[Value]) -> ParsedFile {
    run(
        items,
        ImportFormat::SpotifyBasic,
        "endTime",
        "msPlayed",
        ["trackName", "artistName", "albumName"],
    )
}
