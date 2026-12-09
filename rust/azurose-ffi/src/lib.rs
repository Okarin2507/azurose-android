//! UniFFI bridge between the Android (Kotlin) UI and `azurose-core`.
//!
//! The surface is coarse-grained on purpose: [`AzuroseEngine`] (library, scanning, collections,
//! stats, listening history, settings, backup, lyrics, tags, artwork, artists, playlist import) and `PlayerEngine`
//! (queue, play counting, session) return whole snapshots, so Compose never crosses the FFI once
//! per row.

mod appearance_api;
mod artist_api;
mod artwork_api;
mod audio_fx;
mod backup_api;
mod collections_api;
mod dsd_api;
mod dto;
mod engine;
mod error;
mod listens_api;
mod lyrics_api;
mod playlist_import_api;
mod player;
mod replay_gain_api;
mod tags_api;
mod usb_audio;

pub use appearance_api::*;
pub use artist_api::*;
pub use artwork_api::*;
pub use audio_fx::*;
pub use backup_api::*;
pub use collections_api::*;
pub use dsd_api::*;
pub use dto::*;
pub use engine::{AzuroseEngine, ScanProgressListener, UriOpener};
pub use error::EngineError;
pub use listens_api::*;
pub use lyrics_api::*;
pub use player::*;
pub use playlist_import_api::*;
pub use replay_gain_api::*;
pub use tags_api::*;
pub use usb_audio::*;

uniffi::setup_scaffolding!();

/// Version of the Rust core, shown on the splash screen as `AZUROSE // VER x.y.z`.
#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}
