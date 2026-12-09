//! ReplayGain persistence and the streaming EBU R128 loudness analyzer.

use std::sync::Mutex;

use azurose_core::{
    LibraryStore, ReplayGain,
    r128::{R128Analyzer, R128TrackResult, compute_album_replay_gain_iter},
};

use crate::engine::AzuroseEngine;
use crate::error::EngineError;

#[derive(Debug, Clone, uniffi::Record)]
pub struct ReplayGainUpdateDto {
    pub track_id: String,
    pub track_gain_db: Option<f32>,
    pub track_peak: Option<f32>,
    pub album_gain_db: Option<f32>,
    pub album_peak: Option<f32>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct R128TrackSummaryDto {
    pub track_id: String,
    pub gain_db: f32,
    pub peak: f32,
    pub integrated_lufs: f32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct R128AlbumSummaryDto {
    pub album_gain_db: f32,
    pub album_peak: f32,
    pub tracks: Vec<R128TrackSummaryDto>,
}

struct R128BatchState {
    active_track_id: Option<String>,
    active: Option<R128Analyzer>,
    finished: Vec<(String, R128TrackResult)>,
}

/// Streaming EBU R128 / ITU-R BS.1770-4 loudness analyzer for one album (or loose track).
/// Kotlin decodes PCM with Android's `MediaExtractor` + `MediaCodec` and streams chunks here.
#[derive(uniffi::Object)]
pub struct R128BatchScanner {
    inner: Mutex<R128BatchState>,
}

#[uniffi::export]
impl R128BatchScanner {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(R128BatchState {
                active_track_id: None,
                active: None,
                finished: Vec::new(),
            }),
        }
    }

    pub fn begin_track(&self, track_id: String, sample_rate: u32, channels: u8) {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        g.active_track_id = Some(track_id);
        g.active = Some(R128Analyzer::new(sample_rate, channels));
    }

    pub fn feed_s16le(&self, pcm: Vec<u8>) {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(a) = g.active.as_mut() {
            a.feed_s16le(&pcm);
        }
    }

    /// Feeds interleaved signed 24-bit little-endian packed PCM (3 bytes/sample).
    pub fn feed_s24le(&self, pcm: Vec<u8>) {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(a) = g.active.as_mut() {
            a.feed_s24le(&pcm);
        }
    }

    /// Feeds interleaved signed 32-bit little-endian PCM.
    pub fn feed_s32le(&self, pcm: Vec<u8>) {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(a) = g.active.as_mut() {
            a.feed_s32le(&pcm);
        }
    }

    pub fn feed_f32le(&self, pcm: Vec<u8>) {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(a) = g.active.as_mut() {
            a.feed_f32le(&pcm);
        }
    }

    pub fn finish_track(&self) -> Option<R128TrackSummaryDto> {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        let id = g.active_track_id.take()?;
        let analyzer = g.active.take()?;
        let res = analyzer.finish();
        let summary = R128TrackSummaryDto {
            track_id: id.clone(),
            gain_db: res.gain_db,
            peak: res.peak,
            integrated_lufs: res.integrated_lufs,
        };
        g.finished.push((id, res));
        Some(summary)
    }

    pub fn finish_album(&self) -> R128AlbumSummaryDto {
        let mut g = self.inner.lock().unwrap_or_else(|p| p.into_inner());
        let finished = std::mem::take(&mut g.finished);
        let (album_gain_db, album_peak) = compute_album_replay_gain_iter(finished.iter().map(|(_, r)| r));
        let tracks = finished
            .into_iter()
            .map(|(track_id, r)| R128TrackSummaryDto {
                track_id,
                gain_db: r.gain_db,
                peak: r.peak,
                integrated_lufs: r.integrated_lufs,
            })
            .collect();
        R128AlbumSummaryDto {
            album_gain_db,
            album_peak,
            tracks,
        }
    }
}

impl Default for R128BatchScanner {
    fn default() -> Self {
        Self::new()
    }
}

#[uniffi::export]
impl AzuroseEngine {
    /// Persists scanned EBU R128 ReplayGain values directly into `library.json`.
    pub fn apply_replay_gain_results(&self, entries: Vec<ReplayGainUpdateDto>) -> Result<u32, EngineError> {
        if self.scan_running() {
            return Err(EngineError::ScanInProgress);
        }
        let pairs: Vec<(String, ReplayGain)> = entries
            .into_iter()
            .map(|entry| {
                (
                    entry.track_id,
                    ReplayGain {
                        track_gain_db: entry.track_gain_db,
                        track_peak: entry.track_peak,
                        album_gain_db: entry.album_gain_db,
                        album_peak: entry.album_peak,
                    },
                )
            })
            .collect();
        let updated = LibraryStore::set_tracks_replay_gain(&pairs)?;
        if updated > 0 {
            self.invalidate_cache();
        }
        Ok(updated as u32)
    }
}
