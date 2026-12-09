//! Apple Music privacy-export CSVs: "Play Activity" and "Daily Tracks".

use super::ImportFormat;
use super::csv::{Table, cell};
use super::{MAX_LISTEN_MS, MIN_PLAY_MS, ParsedFile, clamp_u32, num};
use crate::listens::time::{days_from_civil, parse_iso8601};
use crate::listens::{Listen, ListenSource};

const MAX_DAILY_EXPANSION: i64 = 200;

fn split_artist_title(desc: &str) -> (String, String) {
    match desc.split_once(" - ") {
        Some((a, t)) => (a.trim().to_string(), t.trim().to_string()),
        None => (String::new(), desc.trim().to_string()),
    }
}

pub(super) fn parse_activity(t: &Table) -> Option<ParsedFile> {
    let song = t.col(&["song name", "content name", "item description"]);
    let start = t.col(&["event start timestamp"]);
    let dur_col = t.col(&["play duration milliseconds"]);
    song?;
    if start.is_none() && dur_col.is_none() {
        return None;
    }
    let artist_c = t.col(&["artist name", "container artist name"]);
    let album_c = t.col(&["album name", "container album name", "container name"]);
    let event_c = t.col(&["event timestamp"]);
    let end_c = t.col(&["event end timestamp"]);
    let media_c = t.col(&["media type"]);
    let len_c = t.col(&["media duration in milliseconds"]);

    let mut listens = Vec::new();
    let mut skipped = 0;
    for row in &t.rows {
        let ms = num(cell(row, dur_col)).map(|m| m.min(MAX_LISTEN_MS));
        let title = cell(row, song);
        let media = cell(row, media_c);
        let ts = parse_iso8601(cell(row, start))
            .or_else(|| parse_iso8601(cell(row, event_c)))
            .or_else(|| {
                parse_iso8601(cell(row, end_c)).and_then(|e| e.checked_sub(ms.unwrap_or(0).max(0)))
            });
        let (Some(ts), false) = (ts, title.is_empty()) else {
            skipped += 1;
            continue;
        };
        if ms.is_some_and(|m| m < MIN_PLAY_MS)
            || (!media.is_empty() && !media.eq_ignore_ascii_case("audio"))
        {
            skipped += 1;
            continue;
        }
        let (artist, title) = match artist_c {
            Some(_) => (cell(row, artist_c).to_string(), title.to_string()),
            None if title.contains(" - ") => split_artist_title(title),
            None => (String::new(), title.to_string()),
        };
        listens.push(Listen {
            ts,
            ms: clamp_u32(ms.unwrap_or(0)),
            title,
            artist,
            album: cell(row, album_c).to_string(),
            dur: clamp_u32(num(cell(row, len_c)).unwrap_or(0)),
            id: None,
            src: ListenSource::AppleMusic,
        });
    }
    Some(ParsedFile {
        format: ImportFormat::AppleMusicActivity,
        listens,
        skipped,
    })
}

pub(super) fn parse_daily(t: &Table) -> Option<ParsedFile> {
    let desc_c = t.col(&["track description"])?;
    let date_c = t.col(&["date played"])?;
    let count_c = t.col(&["play count"]);
    let dur_c = t.col(&["play duration milliseconds"]);
    let hours_c = t.col(&["hours"]);

    let mut listens = Vec::new();
    let mut skipped = 0;
    for row in &t.rows {
        let desc = cell(row, Some(desc_c));
        let date = cell(row, Some(date_c));
        let ymd = (date.len() == 8 && date.bytes().all(|b| b.is_ascii_digit())).then(|| {
            (
                date[..4].parse::<i32>().unwrap_or(0),
                date[4..6].parse::<u32>().unwrap_or(0),
                date[6..].parse::<u32>().unwrap_or(0),
            )
        });
        let valid = ymd.filter(|&(y, m, d)| {
            (1..=12).contains(&m)
                && d >= 1
                && d <= crate::listens::time::days_in_month(y, m)
                && (1970..=9999).contains(&y)
        });
        let (Some((y, m, d)), false) = (valid, desc.is_empty()) else {
            skipped += 1;
            continue;
        };
        let count = num(cell(row, count_c))
            .unwrap_or(1)
            .clamp(1, MAX_DAILY_EXPANSION);
        let total = num(cell(row, dur_c)).unwrap_or(0).max(0);
        let each = (total / count).min(MAX_LISTEN_MS);
        let hour = cell(row, hours_c)
            .split(|c: char| !c.is_ascii_digit())
            .find(|s| !s.is_empty())
            .and_then(|s| s.parse::<i64>().ok())
            .filter(|h| *h < 24)
            .unwrap_or(12);
        let (artist, title) = split_artist_title(desc);
        let base = days_from_civil(y, m, d) * 86_400_000 + hour * 3_600_000;
        let spacing = each.max(1000);
        for i in 0..count {
            let Some(ts) = i.checked_mul(spacing).and_then(|o| base.checked_add(o)) else {
                skipped += 1;
                continue;
            };
            listens.push(Listen {
                ts,
                ms: clamp_u32(each),
                title: title.clone(),
                artist: artist.clone(),
                album: String::new(),
                dur: 0,
                id: None,
                src: ListenSource::AppleMusic,
            });
        }
    }
    Some(ParsedFile {
        format: ImportFormat::AppleMusicDaily,
        listens,
        skipped,
    })
}
