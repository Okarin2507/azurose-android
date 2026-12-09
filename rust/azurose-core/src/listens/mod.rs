//! Listening history: one record per listen, kept for recaps and the Stats tab.
//!
//! `native-stats.json` ([`crate::stats::PlayStats`]) only knows a play count and the last play
//! per file, which cannot answer "what did I play in March". This module keeps every listen
//! with a metadata snapshot, so a listen still counts after a file moves or was never in the
//! library at all (imports from Spotify, Apple Music, Last.fm, ListenBrainz, YouTube Music).
//!
//! - [`store`]: `<app_dir>/listens/<year>.jsonl`, one JSON object per line (PascalCase keys).
//!   Local plays are appended (a torn last line is skipped on load); imports, clears and edits
//!   rewrite a whole year file atomically.
//! - [`time`]: local-time calendar math (the UTC offset comes from `localtime_r`), ISO-8601 and
//!   the other timestamp shapes the importers meet.
//! - [`import`]: parsers for the providers' downloaded history files.
//! - [`recap`]: pure aggregation of a period into a [`recap::RecapSummary`].
//!
//! Imported listens never change `PlayStats` play counts.

pub mod history;
pub mod import;
pub mod recap;
pub mod store;
pub mod time;

use serde::{Deserialize, Serialize};

pub use recap::{RecapPeriod, RecapSummary};
pub use history::ListenHistory;
pub use store::{ListenStore, MergeReport};

/// Where a listen came from.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ListenSource {
    /// Played in Azurose.
    #[default]
    Local,
    Spotify,
    #[serde(rename = "applemusic")]
    AppleMusic,
    #[serde(rename = "lastfm")]
    LastFm,
    #[serde(rename = "listenbrainz")]
    ListenBrainz,
    #[serde(rename = "youtubemusic")]
    YouTubeMusic,
}

impl ListenSource {
    pub fn label(self) -> &'static str {
        match self {
            Self::Local => "Azurose",
            Self::Spotify => "Spotify",
            Self::AppleMusic => "Apple Music",
            Self::LastFm => "Last.fm",
            Self::ListenBrainz => "ListenBrainz",
            Self::YouTubeMusic => "YouTube Music",
        }
    }
}

fn is_zero(v: &u32) -> bool {
    *v == 0
}

/// One listen. `ts` is the **start** of the listen in ms since the Unix epoch (UTC); importers
/// whose files store the end time subtract `ms`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "PascalCase", default)]
pub struct Listen {
    pub ts: i64,
    /// Milliseconds actually heard (0 = unknown; aggregation then uses `dur`, else 3 min).
    #[serde(skip_serializing_if = "is_zero")]
    pub ms: u32,
    pub title: String,
    pub artist: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub album: String,
    /// Track length in ms (0 = unknown).
    #[serde(skip_serializing_if = "is_zero")]
    pub dur: u32,
    /// The local `Track.id` (absolute path) when the listen maps to a library track.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    pub src: ListenSource,
}

/// Fallback length of a listen whose provider gives no duration (YouTube Music, Last.fm).
pub const UNKNOWN_LISTEN_MS: u32 = 180_000;

impl Listen {
    /// Milliseconds this listen counts for in totals.
    pub fn effective_ms(&self) -> u64 {
        if self.ms > 0 {
            self.ms as u64
        } else if self.dur > 0 {
            self.dur as u64
        } else {
            UNKNOWN_LISTEN_MS as u64
        }
    }
}

/// Case/accent-insensitive comparison key for titles and artist names: lowercase, trimmed,
/// inner whitespace collapsed. Kept simple and stable because it is part of dedupe keys.
pub fn norm_key(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut space = false;
    for ch in s.trim().chars() {
        if ch.is_whitespace() {
            space = true;
            continue;
        }
        if space && !out.is_empty() {
            out.push(' ');
        }
        space = false;
        out.extend(ch.to_lowercase());
    }
    out
}
