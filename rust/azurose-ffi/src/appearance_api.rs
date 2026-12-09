//! Theme and artist-picture helpers for the Android UI: the Material 3 scheme of a cover accent
//! (`azurose_core::ui_scheme`, identical to the desktop build), theme settings, and the
//! on-disk artist picture store (`azurose_core::artist_images`).

use std::time::{SystemTime, UNIX_EPOCH};

use azurose_core::artist_images::{
    ArtistImageMisses, clear_artist_images, remove_custom_artist_image, resolve_artist_image_path,
    save_artist_image, save_custom_artist_image,
};
use azurose_core::{ColorSchemePref, material_scheme};

use crate::AzuroseEngine;
use crate::error::EngineError;

/// The Material 3 roles the app draws with, as `0xRRGGBB`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MaterialSchemeInfo {
    pub dark: bool,
    pub primary: u32,
    pub on_primary: u32,
    pub primary_container: u32,
    pub on_primary_container: u32,
    pub inverse_primary: u32,
    pub secondary: u32,
    pub on_secondary: u32,
    pub secondary_container: u32,
    pub on_secondary_container: u32,
    pub tertiary: u32,
    pub on_tertiary: u32,
    pub tertiary_container: u32,
    pub on_tertiary_container: u32,
    pub error: u32,
    pub on_error: u32,
    pub error_container: u32,
    pub on_error_container: u32,
    pub surface: u32,
    pub surface_dim: u32,
    pub surface_bright: u32,
    pub surface_container_lowest: u32,
    pub surface_container_low: u32,
    pub surface_container: u32,
    pub surface_container_high: u32,
    pub surface_container_highest: u32,
    pub on_surface: u32,
    pub on_surface_variant: u32,
    pub outline: u32,
    pub outline_variant: u32,
    pub inverse_surface: u32,
    pub inverse_on_surface: u32,
}

fn rgb(c: [u8; 3]) -> u32 {
    (u32::from(c[0]) << 16) | (u32::from(c[1]) << 8) | u32::from(c[2])
}

fn unrgb(c: u32) -> [u8; 3] {
    [(c >> 16) as u8, (c >> 8) as u8, c as u8]
}

/// The Tonal Spot scheme of a cover accent (`0xRRGGBB`); a colorless cover (`vivid == false`)
/// uses the default accent seed.
#[uniffi::export]
pub fn material_scheme_of(accent: u32, vivid: bool, dark: bool) -> MaterialSchemeInfo {
    let s = material_scheme(unrgb(accent), vivid, dark);
    MaterialSchemeInfo {
        dark: s.dark,
        primary: rgb(s.primary),
        on_primary: rgb(s.on_primary),
        primary_container: rgb(s.primary_container),
        on_primary_container: rgb(s.on_primary_container),
        inverse_primary: rgb(s.inverse_primary),
        secondary: rgb(s.secondary),
        on_secondary: rgb(s.on_secondary),
        secondary_container: rgb(s.secondary_container),
        on_secondary_container: rgb(s.on_secondary_container),
        tertiary: rgb(s.tertiary),
        on_tertiary: rgb(s.on_tertiary),
        tertiary_container: rgb(s.tertiary_container),
        on_tertiary_container: rgb(s.on_tertiary_container),
        error: rgb(s.error),
        on_error: rgb(s.on_error),
        error_container: rgb(s.error_container),
        on_error_container: rgb(s.on_error_container),
        surface: rgb(s.surface),
        surface_dim: rgb(s.surface_dim),
        surface_bright: rgb(s.surface_bright),
        surface_container_lowest: rgb(s.surface_container_lowest),
        surface_container_low: rgb(s.surface_container_low),
        surface_container: rgb(s.surface_container),
        surface_container_high: rgb(s.surface_container_high),
        surface_container_highest: rgb(s.surface_container_highest),
        on_surface: rgb(s.on_surface),
        on_surface_variant: rgb(s.on_surface_variant),
        outline: rgb(s.outline),
        outline_variant: rgb(s.outline_variant),
        inverse_surface: rgb(s.inverse_surface),
        inverse_on_surface: rgb(s.inverse_on_surface),
    }
}

/// The active picture of an artist: custom pictures win over auto-fetched ones.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ArtistPictureState {
    /// `None` when neither a custom nor an auto-fetched picture exists.
    pub path: Option<String>,
    /// The user picked this picture; it survives cache refreshes and rescans.
    pub is_custom: bool,
}

/// The stored custom picture and the re-encoded JPEG bytes, so the UI can refresh its texture
/// cache without reading the file back.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SavedCustomArtistPicture {
    pub path: String,
    pub bytes: Vec<u8>,
}

/// The active picture of the artist with this key (custom first), when one exists.
#[uniffi::export]
pub fn artist_picture_state(key: String) -> ArtistPictureState {
    let resolved = resolve_artist_image_path(&key);
    ArtistPictureState {
        path: resolved.as_ref().map(|(path, _)| path.to_string_lossy().into_owned()),
        is_custom: resolved.is_some_and(|(_, custom)| custom),
    }
}

/// [`artist_picture_state`] for a whole list, in the same order (one disk check per key).
#[uniffi::export]
pub fn artist_picture_states(keys: Vec<String>) -> Vec<ArtistPictureState> {
    keys.into_iter().map(artist_picture_state).collect()
}

/// The path of the active picture (custom first), or `None` when the artist has no picture yet.
#[uniffi::export]
pub fn artist_picture_path(key: String) -> Option<String> {
    artist_picture_state(key).path
}

/// Decodes downloaded picture bytes, crops them square, caps them at 600 px and stores them as
/// the artist's auto-fetched picture. Returns the saved file's path.
#[uniffi::export]
pub fn save_artist_picture(key: String, bytes: Vec<u8>) -> Result<String, EngineError> {
    save_artist_image(&key, &bytes)
        .map(|p| p.to_string_lossy().into_owned())
        .map_err(|e| EngineError::Library(e.to_string()))
}

/// Stores a user-picked artist picture as `c_<hash>.jpg` (it wins over auto-fetched pictures and
/// survives cache refreshes), and forgets this artist's recorded miss.
#[uniffi::export]
pub fn save_custom_artist_picture(key: String, bytes: Vec<u8>) -> Result<SavedCustomArtistPicture, EngineError> {
    let (path, bytes) = save_custom_artist_image(&key, &bytes).map_err(|e| EngineError::Library(e.to_string()))?;
    let mut misses = ArtistImageMisses::load();
    if misses.misses.remove(&key).is_some()
        && let Err(e) = misses.save()
    {
        azurose_core::error_log::write("artist-images", &format!("could not save misses.json: {e}"));
    }
    Ok(SavedCustomArtistPicture {
        path: path.to_string_lossy().into_owned(),
        bytes,
    })
}

/// Deletes the user-customized picture of `key`; the next resolution falls back to the
/// auto-fetched picture. Returns whether a file was removed.
#[uniffi::export]
pub fn remove_custom_artist_picture(key: String) -> Result<bool, EngineError> {
    remove_custom_artist_image(&key).map_err(|e| EngineError::Library(e.to_string()))
}

/// Clears every auto-fetched artist picture and recorded miss (`c_*.jpg` custom pictures are
/// preserved). Returns how many files were removed.
#[uniffi::export]
pub fn clear_artist_pictures() -> Result<u32, EngineError> {
    clear_artist_images()
        .map(|removed| removed as u32)
        .map_err(|e| EngineError::Library(e.to_string()))
}

fn now_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// Keys among `keys` that missed recently (no picture anywhere) and should not be asked again yet.
#[uniffi::export]
pub fn artist_picture_recent_misses(keys: Vec<String>) -> Vec<String> {
    let misses = ArtistImageMisses::load();
    let now = now_secs();
    keys.into_iter().filter(|k| misses.is_fresh(k, now)).collect()
}

/// Remembers that no service had a picture of this artist (asked again after 30 days).
#[uniffi::export]
pub fn record_artist_picture_miss(key: String) {
    if let Err(e) = ArtistImageMisses::record(&key, now_secs()) {
        azurose_core::error_log::write("artist-images", &format!("could not save misses.json: {e}"));
    }
}

/// [`record_artist_picture_miss`] for a batch of artists in one `misses.json` write.
#[uniffi::export]
pub fn record_artist_picture_misses(keys: Vec<String>) {
    if let Err(e) = ArtistImageMisses::record_many(&keys, now_secs()) {
        azurose_core::error_log::write("artist-images", &format!("could not save misses.json: {e}"));
    }
}

/// Clears all recorded artist-picture misses (called when sources widen in Settings).
#[uniffi::export]
pub fn clear_artist_picture_misses() {
    if let Err(e) = ArtistImageMisses::clear() {
        azurose_core::error_log::write("artist-images", &format!("could not clear misses.json: {e}"));
    }
}

/// fanart.tv project key baked at compile time from `AZUROSE_FANART_KEY` (empty when absent).
const FANART_PROJECT_KEY: &str = match option_env!("AZUROSE_FANART_KEY") {
    Some(key) => key,
    None => "",
};

/// Returns the sanitized compile-time fanart.tv project key, or empty string if this build has none.
#[uniffi::export]
pub fn fanart_project_key() -> String {
    let clean: String = FANART_PROJECT_KEY.chars().filter(|c| !c.is_control()).collect();
    let trimmed = clean.trim();
    if !trimmed.is_empty() && trimmed.bytes().all(|b| b.is_ascii_alphanumeric()) {
        trimmed.to_owned()
    } else {
        String::new()
    }
}

/// Artist picture source toggles and keys persisted in `native-settings.json`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ArtistPictureSettingsInput {
    pub deezer: bool,
    pub netease: bool,
    pub theaudiodb: bool,
    pub theaudiodb_key: String,
    pub fanart: bool,
    pub fanart_key: String,
    pub discogs: bool,
    pub discogs_token: String,
}

#[uniffi::export]
impl AzuroseEngine {
    /// `"system"`, `"dark"` or `"light"`; anything else follows the system.
    pub fn set_color_scheme(&self, scheme: String) {
        let scheme = ColorSchemePref::parse(&scheme);
        self.update_settings_field(|s| s.color_scheme = scheme);
    }

    /// Saves all artist-picture source toggles and API keys/tokens atomically.
    pub fn set_artist_picture_settings(&self, input: ArtistPictureSettingsInput) {
        self.update_settings_field(|s| {
            s.artist_deezer = input.deezer;
            s.artist_netease = input.netease;
            s.artist_theaudiodb = input.theaudiodb;
            s.theaudiodb_key = input.theaudiodb_key;
            s.artist_fanart = input.fanart;
            s.fanart_key = input.fanart_key;
            s.artist_discogs = input.discogs;
            s.discogs_token = input.discogs_token;
        });
    }
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    use azurose_core::testing::{TestEnv, write_png};

    use super::*;

    fn png(env: &TestEnv) -> Vec<u8> {
        let path = env.root.join("artist.png");
        write_png(&path, [40, 120, 200]);
        std::fs::read(path).unwrap()
    }

    #[test]
    fn custom_pictures_win_survive_clear_and_fall_back_when_removed() {
        let env = TestEnv::new("api-artist-custom");
        let key = "daft punk".to_owned();
        let bytes = png(&env);

        assert_eq!(artist_picture_state(key.clone()), ArtistPictureState { path: None, is_custom: false });
        assert!(artist_picture_path(key.clone()).is_none());

        // An auto-fetched picture is the active one until the user picks a custom one.
        let auto = save_artist_picture(key.clone(), bytes.clone()).unwrap();
        let state = artist_picture_state(key.clone());
        assert_eq!(state.path.as_deref(), Some(auto.as_str()));
        assert!(!state.is_custom);
        assert_eq!(artist_picture_path(key.clone()).as_deref(), Some(auto.as_str()));

        record_artist_picture_misses(vec![key.clone(), "other".into()]);
        assert!(artist_picture_recent_misses(vec![key.clone()]).contains(&key));
        let saved = save_custom_artist_picture(key.clone(), bytes).unwrap();
        assert!(saved.path.ends_with(".jpg") && !saved.bytes.is_empty());
        assert!(Path::new(&saved.path).is_file());
        assert_eq!(artist_picture_state(key.clone()), ArtistPictureState {
            path: Some(saved.path.clone()),
            is_custom: true,
        });
        assert!(
            !artist_picture_recent_misses(vec![key.clone()]).contains(&key),
            "saving a custom picture forgets the miss"
        );

        // Clearing the cache preserves the custom picture; removing it falls back to the auto one.
        let removed = clear_artist_pictures().unwrap();
        assert!(removed >= 1);
        assert!(!Path::new(&auto).exists());
        assert_eq!(artist_picture_state(key.clone()).path.as_deref(), Some(saved.path.as_str()));
        let auto = save_artist_picture(key.clone(), std::fs::read(&saved.path).unwrap()).unwrap();
        assert!(remove_custom_artist_picture(key.clone()).unwrap());
        assert_eq!(artist_picture_state(key.clone()), ArtistPictureState {
            path: Some(auto.clone()),
            is_custom: false,
        });
        assert!(!remove_custom_artist_picture(key.clone()).unwrap());

        // Batch state preserves order and reports both artists.
        assert_eq!(
            artist_picture_states(vec![key.clone(), "nobody".into()]),
            vec![
                ArtistPictureState { path: Some(auto), is_custom: false },
                ArtistPictureState { path: None, is_custom: false },
            ]
        );
        assert!(save_custom_artist_picture("broken".into(), b"not an image".to_vec()).is_err());
        assert!(save_artist_picture("broken".into(), b"not an image".to_vec()).is_err());
    }
}
