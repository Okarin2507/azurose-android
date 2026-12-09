//! Album artwork: applying online covers, clearing stale cache entries and blurred backdrops.

use std::path::Path;

use azurose_core::{LibraryStore, blurred_backdrop};

use crate::engine::AzuroseEngine;
use crate::error::EngineError;

/// A blurred, tiny copy of a cover for the player backdrop on Android < 12 (cached in the app's cover cache).
#[uniffi::export]
pub fn blurred_cover(path: String) -> Option<String> {
    blurred_backdrop(Path::new(&path)).map(|p| p.to_string_lossy().into_owned())
}

#[uniffi::export]
impl AzuroseEngine {
    /// Applies an online-fetched cover image file to `album_key` directly in the app's cover store
    /// and `library.json`, returning the saved cover path.
    pub fn apply_album_cover(&self, album_key: String, image_path: String) -> Result<Option<String>, EngineError> {
        if self.scan_running() {
            return Err(EngineError::ScanInProgress);
        }
        // Refuse oversized files before reading them fully into memory.
        let len = std::fs::metadata(&image_path).map_err(|e| EngineError::Library(e.to_string()))?.len();
        if len > azurose_core::covers::MAX_COVER_FILE_BYTES {
            return Err(EngineError::Library(azurose_core::covers::CoverError::InsaneImage.to_string()));
        }
        let bytes = std::fs::read(&image_path).map_err(|e| EngineError::Library(e.to_string()))?;
        let saved = LibraryStore::set_album_cover(&album_key, &bytes)?;
        self.invalidate_cache();
        Ok(saved.map(|p| p.to_string_lossy().into_owned()))
    }

    /// Forgets the cached covers of these albums; the next scan of any of their files extracts them
    /// again (used after a cover was changed in the tags).
    pub fn clear_album_covers(&self, keys: Vec<String>) -> Result<(), EngineError> {
        LibraryStore::clear_covers(&keys)?;
        self.invalidate_cache();
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::Path;

    use azurose_core::CoverPaths;
    use azurose_core::testing::{Fixture, TestEnv, write_flac, write_png};

    use super::*;
    use crate::dto::ScanRequest;

    #[test]
    fn blur_is_cached_and_rebuilt_when_the_cover_changes() {
        let env = TestEnv::new("api-blur");
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        let cover = env.root.join("cover.png");
        write_png(&cover, [200, 30, 30]);
        let first = blurred_cover(cover.to_string_lossy().into_owned()).expect("blurred copy");
        // The blur lives in the app's cover cache, never next to the source image.
        assert!(Path::new(&first).starts_with(CoverPaths::cover_dir()) && Path::new(&first).exists(), "{first}");
        assert!(!env.root.join("cover_blur.jpg").exists());
        let stamp = fs::metadata(&first).unwrap().modified().unwrap();
        assert_eq!(blurred_cover(cover.to_string_lossy().into_owned()).unwrap(), first);
        assert_eq!(fs::metadata(&first).unwrap().modified().unwrap(), stamp, "the second call reuses the file");

        // A replaced cover (newer than the blur made from the old one) gets a fresh blur.
        std::thread::sleep(std::time::Duration::from_millis(30));
        write_png(&cover, [10, 10, 220]);
        let again = blurred_cover(cover.to_string_lossy().into_owned()).unwrap();
        assert!(fs::metadata(&again).unwrap().modified().unwrap() > stamp, "rebuilt after the cover changed");
        assert!(blurred_cover("/nope.png".into()).is_none());

        // A cover already in the cache keeps `<name>_blur.jpg` beside it.
        fs::create_dir_all(CoverPaths::cover_dir()).unwrap();
        let cached = CoverPaths::cover_dir().join("abc_thumb.jpg");
        write_png(&cached, [1, 2, 3]);
        let blur = blurred_cover(cached.to_string_lossy().into_owned()).unwrap();
        assert!(blur.ends_with("abc_thumb_blur.jpg"), "{blur}");

        // Applying an online cover updates the album in one write.
        write_flac(&env.music.join("A/01.flac"), &Fixture::new("One", "Artist", "Alb", 1));
        let req = ScanRequest { dirs: vec![env.music.to_string_lossy().into_owned()], ..ScanRequest::default() };
        lib.scan_sources(req, None, None).unwrap();
        let saved = lib
            .apply_album_cover("Alb".into(), cover.to_string_lossy().into_owned())
            .unwrap()
            .expect("cover stored");
        assert!(Path::new(&saved).exists());
        assert_eq!(lib.get_album_detail("Alb".into()).unwrap().unwrap().album.thumb_path.as_deref(), Some(saved.as_str()));
        assert!(lib.apply_album_cover("Alb".into(), "/nope/missing.png".into()).is_err());
    }
}
