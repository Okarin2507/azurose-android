//! Last.fm CSV exports (web exporters; header-driven or the headerless 4-column variant).

use super::csv::{Table, cell};
use super::{ImportFormat, ParsedFile};
use crate::listens::time::{parse_iso8601, parse_lastfm_date};
use crate::listens::{Listen, ListenSource};

/// Anything on or before 1970-01-02 is the exporters' "no date" placeholder.
const PLACEHOLDER_BEFORE_MS: i64 = 86_400_000;

fn parse_date(s: &str) -> Option<i64> {
    let s = s.trim();
    if s.is_empty() {
        return None;
    }
    if s.bytes().all(|b| b.is_ascii_digit()) {
        let v: i64 = s.parse().ok()?;
        return Some(if v > 1_000_000_000_000 {
            v
        } else {
            v.checked_mul(1000)?
        });
    }
    parse_lastfm_date(s).or_else(|| parse_iso8601(s))
}

fn listen(artist: &str, album: &str, title: &str, date: &str) -> Option<Listen> {
    let ts = parse_date(date).filter(|&t| t >= PLACEHOLDER_BEFORE_MS)?;
    if title.is_empty() {
        return None;
    }
    Some(Listen {
        ts,
        ms: 0,
        title: title.to_string(),
        artist: artist.to_string(),
        album: album.to_string(),
        dur: 0,
        id: None,
        src: ListenSource::LastFm,
    })
}

pub(super) fn parse_headered(t: &Table) -> Option<ParsedFile> {
    let artist = t.col(&["artist", "artist_name", "artistname"])?;
    let track = t.col(&["track", "name", "title", "song", "track_name", "trackname"])?;
    let date = t.col(&["uts", "timestamp", "date", "utc_time", "time", "played_at"])?;
    let album = t.col(&["album", "album_name", "albumname"]);
    let mut listens = Vec::new();
    let mut skipped = 0;
    for row in &t.rows {
        match listen(
            cell(row, Some(artist)),
            cell(row, album),
            cell(row, Some(track)),
            cell(row, Some(date)),
        ) {
            Some(l) => listens.push(l),
            None => skipped += 1,
        }
    }
    Some(ParsedFile {
        format: ImportFormat::LastFmCsv,
        listens,
        skipped,
    })
}

/// `artist, album, track, date` with no header row; `rows` includes the first record.
pub(super) fn parse_headerless(rows: &[Vec<String>]) -> Option<ParsedFile> {
    let first = rows.first()?;
    if first.len() != 4 || parse_date(&first[3]).is_none() {
        return None;
    }
    let mut listens = Vec::new();
    let mut skipped = 0;
    for r in rows {
        let c = |i: usize| r.get(i).map_or("", |s| s.trim());
        match listen(c(0), c(1), c(2), c(3)) {
            Some(l) => listens.push(l),
            None => skipped += 1,
        }
    }
    Some(ParsedFile {
        format: ImportFormat::LastFmCsv,
        listens,
        skipped,
    })
}
