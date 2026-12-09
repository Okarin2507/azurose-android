//! Tag editing: writes tags (and optional cover/lyrics) into one audio file.

use std::path::{Path, PathBuf};

use azurose_core::{TagEdit, TagWriter};

use crate::error::EngineError;

/// Fields left `None` are not touched. `0` for year/track/disc removes the value.
#[derive(Debug, Clone, Default, uniffi::Record)]
pub struct TagEditInfo {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub year: Option<u32>,
    pub track: Option<u32>,
    pub disc: Option<u32>,
    /// A jpg/png/webp file to embed as the front cover.
    pub cover_image_path: Option<String>,
    pub remove_cover: bool,
    /// Optional lyrics (synced LRC or plain text) to embed into the audio file's lyrics tag.
    pub lyrics: Option<String>,
}

/// Writes tags into `path`. Android never lets Rust open the music file for writing, so Kotlin
/// edits a temp copy with this and writes the result back through the system.
#[uniffi::export]
pub fn edit_tags_in_file(path: String, edit: TagEditInfo) -> Result<(), EngineError> {
    let edit = TagEdit {
        title: edit.title,
        artist: edit.artist,
        album: edit.album,
        album_artist: edit.album_artist,
        year: edit.year,
        track: edit.track,
        disc: edit.disc,
        cover_image: edit.cover_image_path.map(PathBuf::from),
        remove_cover: edit.remove_cover,
        lyrics: edit.lyrics,
        replay_gain: None,
    };
    TagWriter::write(Path::new(&path), &edit).map_err(|e| EngineError::Library(e.to_string()))
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::Path;

    use azurose_core::testing::{Fixture, TestEnv, write_flac, write_png};

    use super::*;
    use crate::dto::ScanRequest;
    use crate::engine::AzuroseEngine;

    fn scan_dir(lib: &AzuroseEngine, env: &TestEnv) {
        let req = ScanRequest { dirs: vec![env.music.to_string_lossy().into_owned()], ..ScanRequest::default() };
        lib.scan_sources(req, None, None).unwrap();
    }

    /// The Android write path: edit a temp copy, write it back over the original, rescan just that file.
    fn edit_like_android(lib: &AzuroseEngine, env: &TestEnv, file: &Path, edit: TagEditInfo, stale_albums: Vec<String>) {
        let temp = env.root.join("temp-copy.flac");
        fs::copy(file, &temp).unwrap();
        edit_tags_in_file(temp.to_string_lossy().into_owned(), edit).unwrap();
        fs::copy(&temp, file).unwrap();
        fs::remove_file(&temp).unwrap();
        lib.clear_album_covers(stale_albums).unwrap();
        let req = ScanRequest { files: vec![file.to_string_lossy().into_owned()], force: true, ..ScanRequest::default() };
        lib.scan_sources(req, None, None).unwrap();
    }

    #[test]
    fn a_tag_edit_moves_the_track_to_its_new_album_and_replaces_the_cover() {
        let env = TestEnv::new("p4-tags");
        let one = env.music.join("A/01.flac");
        write_flac(&one, &Fixture::new("One", "Artist", "Old Album", 1).with_cover());
        write_flac(&env.music.join("A/02.flac"), &Fixture::new("Two", "Artist", "Old Album", 2));
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        scan_dir(&lib, &env);
        let old_thumb_path = lib
            .get_album_detail("Old Album".into())
            .unwrap()
            .unwrap()
            .album
            .thumb_path
            .unwrap();
        let old_thumb = fs::read(&old_thumb_path).unwrap();

        let new_cover = env.root.join("new.png");
        write_png(&new_cover, [10, 200, 30]);
        edit_like_android(
            &lib,
            &env,
            &one,
            TagEditInfo {
                title: Some("One (edited)".into()),
                album: Some("New Album".into()),
                year: Some(1999),
                cover_image_path: Some(new_cover.to_string_lossy().into_owned()),
                ..TagEditInfo::default()
            },
            vec!["Old Album".into()],
        );

        let new = lib.get_album_detail("New Album".into()).unwrap().expect("the track moved");
        assert_eq!((new.tracks.len(), new.tracks[0].title.as_str(), new.album.year), (1, "One (edited)", 1999));
        let old = lib.get_album_detail("Old Album".into()).unwrap().expect("the other track stays");
        assert_eq!(old.tracks.len(), 1);
        let new_thumb_path = new.album.thumb_path.as_deref().expect("the new cover was extracted");
        let new_thumb = fs::read(new_thumb_path).expect("the new cover file exists");
        assert_ne!(new_thumb, old_thumb, "it is the replaced picture, not the old one");

        // Editing only text keeps working, and a missing file is an error rather than a crash.
        edit_like_android(&lib, &env, &one, TagEditInfo { artist: Some("Someone Else".into()), ..TagEditInfo::default() }, vec![]);
        assert_eq!(lib.get_album_detail("New Album".into()).unwrap().unwrap().tracks[0].artist, "Someone Else");
        assert!(edit_tags_in_file("/nope/missing.flac".into(), TagEditInfo::default()).is_err());
    }

    #[test]
    fn removing_the_cover_clears_it_from_the_cache() {
        let env = TestEnv::new("p4-tags-nocover");
        let one = env.music.join("A/01.flac");
        write_flac(&one, &Fixture::new("One", "Artist", "Alb", 1).with_cover());
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        scan_dir(&lib, &env);
        let alb_thumb = lib
            .get_album_detail("Alb".into())
            .unwrap()
            .unwrap()
            .album
            .thumb_path
            .expect("Alb cover extracted");
        assert!(Path::new(&alb_thumb).exists());
        let blur = crate::artwork_api::blurred_cover(alb_thumb.clone()).expect("blur");
        assert!(Path::new(&blur).exists());
        edit_like_android(&lib, &env, &one, TagEditInfo { remove_cover: true, ..TagEditInfo::default() }, vec!["Alb".into()]);
        assert!(!Path::new(&alb_thumb).exists(), "no embedded art left to extract");
        assert!(!Path::new(&blur).exists(), "the blurred backdrop goes with the cover");
        assert!(lib.get_album_detail("Alb".into()).unwrap().unwrap().album.thumb_path.is_none());
    }
}
