//! Artist pictures fetched online for the Artists list, kept in `{app_dir}/artists` (the desktop
//! build's `~/.azurose/artists`, same names and format).
//!
//! - Auto-fetched pictures live at `a_<sha256 prefix of the artist key>.jpg`.
//! - User-customized pictures live at `c_<sha256 prefix of the artist key>.jpg`, take priority
//!   over auto-fetched pictures, and are never overwritten or cleared by library rescans or
//!   automatic artist-picture refreshes unless the user explicitly resets them.
//! - Pictures are cropped square (the artist rows and the artist page header are square) and
//!   re-encoded to at most [`ARTIST_IMAGE_EDGE`] px. The artist key is the folded name an artist
//!   page is opened with, so an artist keeps its picture across rescans and renames of its albums.
//! - `misses.json` (camelCase) remembers artists no service had a picture for, so the list does
//!   not ask again every time it opens; they are retried after [`MISS_RETRY_SECS`].
//!
//! The folder is separate from `covers/`, whose sweep deletes every file no album or playlist
//! references. Nothing here touches the network: the app downloads and hands the bytes over.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{LazyLock, Mutex};

use image::DynamicImage;
use serde::{Deserialize, Serialize};

use crate::covers::{CoverError, ImageLimits, encode_capped_jpeg, sha256_hex_prefix};
use crate::fsutil::write_atomic;
use crate::paths::CoverPaths;

/// Longest edge of a stored artist picture: the artist page header at 2× scale.
pub const ARTIST_IMAGE_EDGE: u32 = 600;
/// How long an artist without a picture is left alone before it is looked up again.
pub const MISS_RETRY_SECS: u64 = 30 * 24 * 60 * 60;

/// Serialises read-modify-write of `misses.json` between the fetch workers.
static MISSES_LOCK: LazyLock<Mutex<()>> = LazyLock::new(|| Mutex::new(()));

pub fn artist_image_dir() -> PathBuf {
    CoverPaths::app_dir().join("artists")
}

/// Where the auto-fetched picture of the artist with this key lives (whether or not it exists).
pub fn artist_image_path(key: &str) -> PathBuf {
    artist_image_dir().join(format!("a_{}.jpg", sha256_hex_prefix(key.as_bytes())))
}

/// Where the user-customized picture of the artist with this key lives (whether or not it exists).
pub fn custom_artist_image_path(key: &str) -> PathBuf {
    artist_image_dir().join(format!("c_{}.jpg", sha256_hex_prefix(key.as_bytes())))
}

/// Resolves the active picture on disk for `key`, preferring a user-customized picture
/// (`is_custom = true`) over an auto-fetched picture (`is_custom = false`).
pub fn resolve_artist_image_path(key: &str) -> Option<(PathBuf, bool)> {
    let custom = custom_artist_image_path(key);
    if custom.is_file() {
        return Some((custom, true));
    }
    let auto = artist_image_path(key);
    if auto.is_file() {
        return Some((auto, false));
    }
    None
}

/// The largest square of an image: centred across, and a quarter of the way down a portrait
/// photo rather than halfway, where the face usually is.
fn square(img: DynamicImage) -> DynamicImage {
    let (w, h) = (img.width(), img.height());
    let side = w.min(h);
    if w == h || side == 0 {
        return img;
    }
    let x = (w - side) / 2;
    let y = (h - side) / 4;
    img.crop_imm(x, y, side, side)
}

/// Decodes `bytes`, crops them square, caps them at [`ARTIST_IMAGE_EDGE`] and atomically writes
/// the JPEG to `dest`. Returns the encoded bytes so the UI can refresh a texture cache at once.
fn write_artist_jpeg(dest: &Path, bytes: &[u8]) -> Result<Vec<u8>, CoverError> {
    if !ImageLimits::is_sane_bytes(bytes) {
        return Err(CoverError::InsaneImage);
    }
    let img = image::load_from_memory(bytes).map_err(|e| CoverError::Image(e.to_string()))?;
    let jpeg = encode_capped_jpeg(&square(img), ARTIST_IMAGE_EDGE, 90)?;
    fs::create_dir_all(artist_image_dir())?;
    write_atomic(dest, &jpeg)?;
    Ok(jpeg)
}

/// Decodes `bytes`, crops them square, fits them within [`ARTIST_IMAGE_EDGE`], and atomically
/// writes the JPEG to [`artist_image_path`]. Blocking.
pub fn save_artist_image(key: &str, bytes: &[u8]) -> Result<PathBuf, CoverError> {
    let dest = artist_image_path(key);
    write_artist_jpeg(&dest, bytes)?;
    Ok(dest)
}

/// Like [`save_artist_image`], but writes the user-customized picture
/// ([`custom_artist_image_path`]) and also returns the encoded JPEG bytes. Blocking.
pub fn save_custom_artist_image(key: &str, bytes: &[u8]) -> Result<(PathBuf, Vec<u8>), CoverError> {
    let dest = custom_artist_image_path(key);
    let jpeg = write_artist_jpeg(&dest, bytes)?;
    Ok((dest, jpeg))
}

/// Deletes the user-customized picture (`c_*.jpg`) for `key` if present. Blocking.
pub fn remove_custom_artist_image(key: &str) -> std::io::Result<bool> {
    match fs::remove_file(custom_artist_image_path(key)) {
        Ok(()) => Ok(true),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

/// Removes every auto-fetched cached artist picture (`a_*.jpg`), staging temp files and
/// `misses.json` from `artists/` so artists are looked up again on the next visit. User-customized
/// pictures (`c_*.jpg`) and unrelated files are preserved. Blocking.
///
/// Takes [`MISSES_LOCK`] so it cannot race [`ArtistImageMisses::record`]'s read-modify-write.
pub fn clear_artist_images() -> std::io::Result<usize> {
    let _guard = MISSES_LOCK.lock().unwrap_or_else(|p| p.into_inner());
    let entries = match fs::read_dir(artist_image_dir()) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(e) => return Err(e),
    };
    let mut removed = 0;
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        let is_managed = (name.starts_with("a_") && name.ends_with(".jpg"))
            || name.starts_with(".a_tmp.")
            || (name.starts_with(".a_") && name.contains(".tmp"))
            || name == "misses.json"
            || name == "misses.json.bak";
        if is_managed && fs::remove_file(entry.path()).is_ok() {
            removed += 1;
        }
    }
    Ok(removed)
}

/// Artists no service had a picture for, by key, with the Unix time of the lookup.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ArtistImageMisses {
    #[serde(default)]
    pub misses: BTreeMap<String, u64>,
}

impl ArtistImageMisses {
    fn path() -> PathBuf {
        artist_image_dir().join("misses.json")
    }

    /// Reads `misses.json`; a missing or unreadable file is an empty list (it is only a cache).
    pub fn load() -> Self {
        fs::read(Self::path())
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default()
    }

    pub fn save(&self) -> std::io::Result<()> {
        let bytes = serde_json::to_vec_pretty(self).map_err(std::io::Error::other)?;
        fs::create_dir_all(artist_image_dir())?;
        write_atomic(&Self::path(), &bytes)
    }

    /// Whether `key` missed recently enough that it should not be looked up yet.
    pub fn is_fresh(&self, key: &str, now: u64) -> bool {
        self.misses
            .get(key)
            .is_some_and(|&at| now.saturating_sub(at) < MISS_RETRY_SECS)
    }

    /// Drops misses old enough to be retried, so the file doesn't grow forever.
    pub fn prune(&mut self, now: u64) {
        self.misses
            .retain(|_, at| now.saturating_sub(*at) < MISS_RETRY_SECS);
    }

    /// Records `key` as having no picture at `now`, and drops expired entries. Safe to call from
    /// several threads at once.
    pub fn record(key: &str, now: u64) -> std::io::Result<()> {
        Self::record_keys(std::iter::once(key), now)
    }

    /// Records a batch of misses in one read-modify-write under [`MISSES_LOCK`].
    pub fn record_many(keys: &[String], now: u64) -> std::io::Result<()> {
        Self::record_keys(keys.iter().map(String::as_str), now)
    }

    fn record_keys<'a>(keys: impl IntoIterator<Item = &'a str>, now: u64) -> std::io::Result<()> {
        let _guard = MISSES_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let mut misses = Self::load();
        misses.prune(now);
        for key in keys {
            misses.misses.insert(key.to_owned(), now);
        }
        misses.save()
    }

    /// Forgets every cached miss (called when artist picture sources widen in Settings).
    pub fn clear() -> std::io::Result<()> {
        let _guard = MISSES_LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let path = Self::path();
        if path.exists() {
            Self::default().save()?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::io::Cursor;

    use super::*;
    use crate::testing::TestEnv;

    fn png(w: u32, h: u32, rgb: [u8; 3]) -> Vec<u8> {
        let img = image::RgbImage::from_pixel(w, h, image::Rgb(rgb));
        let mut out = Vec::new();
        DynamicImage::ImageRgb8(img)
            .write_to(&mut Cursor::new(&mut out), image::ImageFormat::Png)
            .unwrap();
        out
    }

    #[test]
    fn pictures_are_saved_square_and_capped_under_a_stable_name() {
        let env = TestEnv::new("artist-images");
        let path = save_artist_image("daft punk", &png(1000, 800, [10, 20, 30])).unwrap();
        assert_eq!(path, artist_image_path("daft punk"));
        assert!(path.starts_with(env.app_dir.join("artists")));
        assert_ne!(path, artist_image_path("daft punk "));
        let img = image::open(&path).unwrap();
        assert_eq!((img.width(), img.height()), (600, 600));
        // No temp file is left behind.
        let names: Vec<_> = fs::read_dir(artist_image_dir()).unwrap().collect();
        assert_eq!(names.len(), 1);
        // Small pictures are not enlarged.
        let small = save_artist_image("justice", &png(120, 90, [1, 2, 3])).unwrap();
        let img = image::open(&small).unwrap();
        assert_eq!((img.width(), img.height()), (90, 90));
        assert!(save_artist_image("x", b"not an image").is_err());
    }

    #[test]
    fn custom_artist_image_is_preferred_and_survives_clear_and_auto_save() {
        let _env = TestEnv::new("artist-custom");
        let auto = save_artist_image("daft punk", &png(200, 200, [1, 2, 3])).unwrap();
        assert_eq!(resolve_artist_image_path("daft punk"), Some((auto.clone(), false)));

        let (custom, bytes) =
            save_custom_artist_image("daft punk", &png(320, 200, [9, 8, 7])).unwrap();
        assert!(!bytes.is_empty());
        assert_eq!(custom, custom_artist_image_path("daft punk"));
        let img = image::open(&custom).unwrap();
        assert_eq!((img.width(), img.height()), (200, 200), "square and capped");
        assert_eq!(resolve_artist_image_path("daft punk"), Some((custom.clone(), true)));

        // A library rescan / automatic refresh may save the auto picture again; the custom one wins.
        let auto_again = save_artist_image("daft punk", &png(180, 180, [5, 5, 5])).unwrap();
        assert_eq!(auto_again, auto);
        assert_eq!(resolve_artist_image_path("daft punk"), Some((custom.clone(), true)));

        let keep = artist_image_dir().join("notes.txt");
        fs::write(&keep, b"keep").unwrap();
        let removed = clear_artist_images().unwrap();
        assert!(removed >= 1, "the auto picture is removed");
        assert!(!auto.exists());
        assert!(custom.exists(), "custom pictures survive clear/refresh");
        assert!(keep.exists());

        assert!(remove_custom_artist_image("daft punk").unwrap());
        assert_eq!(resolve_artist_image_path("daft punk"), None);
        assert!(!remove_custom_artist_image("daft punk").unwrap());
    }

    #[test]
    fn misses_record_many_in_one_batch_and_expire() {
        let _env = TestEnv::new("artist-misses-many");
        let keys = vec!["one".to_owned(), "two".to_owned()];
        ArtistImageMisses::record_many(&keys, 1_000).unwrap();
        let m = ArtistImageMisses::load();
        assert!(m.is_fresh("one", 1_005) && m.is_fresh("two", 1_005));
        assert!(!m.is_fresh("three", 1_005));
        // The next batch prunes what has expired.
        ArtistImageMisses::record_many(&["three".to_owned()], 1_000 + MISS_RETRY_SECS).unwrap();
        let m = ArtistImageMisses::load();
        assert!(!m.misses.contains_key("one") && !m.misses.contains_key("two"));
        assert!(m.is_fresh("three", 1_000 + MISS_RETRY_SECS + 1));
    }

    #[test]
    fn portraits_keep_their_upper_part() {
        let mut img = image::RgbImage::from_pixel(100, 300, image::Rgb([0, 0, 0]));
        // A white band where the face is (rows 75..175 of a 100×300 portrait).
        for y in 75..175 {
            for x in 0..100 {
                img.put_pixel(x, y, image::Rgb([255, 255, 255]));
            }
        }
        let sq = square(DynamicImage::ImageRgb8(img));
        assert_eq!((sq.width(), sq.height()), (100, 100));
        assert_eq!(sq.to_rgb8().get_pixel(50, 50).0, [255, 255, 255]);
        let wide = square(DynamicImage::new_rgb8(300, 100));
        assert_eq!((wide.width(), wide.height()), (100, 100));
    }

    #[test]
    fn misses_round_trip_and_expire() {
        let _env = TestEnv::new("artist-misses");
        assert_eq!(ArtistImageMisses::load(), ArtistImageMisses::default());
        ArtistImageMisses::record("old", 1_000).unwrap();
        ArtistImageMisses::record("new", 1_000 + MISS_RETRY_SECS).unwrap();
        let m = ArtistImageMisses::load();
        // Recording "new" pruned "old", whose retry time had come.
        assert!(!m.misses.contains_key("old"));
        assert!(m.is_fresh("new", 1_000 + MISS_RETRY_SECS + 5));
        assert!(!m.is_fresh("new", 1_000 + 2 * MISS_RETRY_SECS));
        assert!(!m.is_fresh("other", 0));
        assert!(fs::read_to_string(artist_image_dir().join("misses.json")).unwrap().contains("\"misses\""));
        ArtistImageMisses::clear().unwrap();
        assert!(ArtistImageMisses::load().misses.is_empty());
    }
}
