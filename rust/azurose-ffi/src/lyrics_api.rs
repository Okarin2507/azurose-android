//! Track lyrics: online cache, sidecar `.lrc`, embedded tags and SAF documents.

use std::path::Path;
use std::sync::Arc;

use azurose_core::{LyricsLoader, is_saf_path};

use crate::engine::{FdOpener, AzuroseEngine, UriOpener};
use crate::error::EngineError;

#[derive(Debug, Clone, uniffi::Record)]
pub struct LyricLineInfo {
    /// Seconds, or a negative number for unsynced lines.
    pub time_s: f64,
    pub text: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct LyricsInfo {
    pub lines: Vec<LyricLineInfo>,
    pub synced: bool,
    /// `LRC` (sidecar file) or `TAG` (embedded).
    pub source: String,
}

impl From<azurose_core::LyricsDoc> for LyricsInfo {
    fn from(doc: azurose_core::LyricsDoc) -> Self {
        Self {
            synced: doc.is_synced,
            source: doc.source.to_owned(),
            lines: doc
                .lines
                .into_iter()
                .map(|line| LyricLineInfo { time_s: line.time, text: line.text })
                .collect(),
        }
    }
}

#[uniffi::export]
impl AzuroseEngine {
    /// Lyrics of a track: cached online-fetched lyrics first, else sidecar `.lrc` next to a real
    /// file, else embedded tag. SAF documents read embedded lyrics through [`UriOpener`].
    pub fn lyrics(&self, track_id: String, opener: Option<Arc<dyn UriOpener>>) -> Result<Option<LyricsInfo>, EngineError> {
        let data = self.library()?;
        let Some(track) = data.lookup().get(&track_id) else {
            return Ok(None);
        };
        let doc = LyricsLoader::load_cached(&track.id).or_else(|| {
            if is_saf_path(&track.file_path) {
                let opener = opener?;
                let file = azurose_core::FileOpener::open(&FdOpener::new(opener), &track.play_uri)?;
                LyricsLoader::load_embedded(std::io::BufReader::new(file), Path::new(&track.file_path))
            } else {
                LyricsLoader::load(Path::new(&track.file_path))
            }
        });
        Ok(doc.map(LyricsInfo::from))
    }

    /// Saves online-fetched lyrics into the persistent app-private lyrics cache for `track_id`
    /// and returns the parsed [`LyricsInfo`] immediately.
    pub fn save_track_lyrics(&self, track_id: String, text: String) -> Result<Option<LyricsInfo>, EngineError> {
        let doc = LyricsLoader::save_cached(&track_id, &text).map_err(|e| EngineError::Library(e.to_string()))?;
        Ok(doc.map(LyricsInfo::from))
    }

    /// Removes cached online-fetched lyrics for `track_id` so file/tag lyrics take over again.
    pub fn clear_cached_lyrics(&self, track_id: String) {
        LyricsLoader::clear_cached(&track_id);
    }

    /// Reads raw lyrics text (cached -> sidecar `.lrc` -> embedded tag) for the Tag Editor.
    pub fn raw_lyrics(&self, track_id: String, opener: Option<Arc<dyn UriOpener>>) -> Result<Option<String>, EngineError> {
        let data = self.library()?;
        let Some(track) = data.lookup().get(&track_id) else {
            return Ok(None);
        };
        let text = LyricsLoader::load_raw_cached(&track.id).or_else(|| {
            if is_saf_path(&track.file_path) {
                let opener = opener?;
                let file = azurose_core::FileOpener::open(&FdOpener::new(opener), &track.play_uri)?;
                LyricsLoader::load_raw_embedded(std::io::BufReader::new(file), Path::new(&track.file_path))
            } else {
                LyricsLoader::load_raw(Path::new(&track.file_path))
            }
        });
        Ok(text)
    }
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::os::fd::IntoRawFd;

    use azurose_core::testing::{Fixture, TestEnv, set_lyrics, write_flac};

    use super::*;
    use crate::dto::{SafDocument, ScanRequest};

    #[test]
    fn lyrics_come_from_a_sidecar_the_tag_or_a_saf_document() {
        struct Opener(std::path::PathBuf);
        impl UriOpener for Opener {
            fn open_fd(&self, uri: String) -> Option<i32> {
                fs::File::open(self.0.join(uri.strip_prefix("test://")?)).ok().map(|f| f.into_raw_fd())
            }
        }
        let env = TestEnv::new("p4-lyrics");
        let plain = env.music.join("A/01.flac");
        let tagged = env.music.join("A/02.flac");
        let none = env.music.join("A/03.flac");
        write_flac(&plain, &Fixture::new("Sidecar", "X", "Alb", 1));
        write_flac(&tagged, &Fixture::new("Tagged", "X", "Alb", 2));
        write_flac(&none, &Fixture::new("Silent", "X", "Alb", 3));
        fs::write(plain.with_extension("lrc"), "[00:01.00]hello\n[00:03.50]world").unwrap();
        set_lyrics(&tagged, "[00:02.00]in the tag");
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        let req = ScanRequest { dirs: vec![env.music.to_string_lossy().into_owned()], ..ScanRequest::default() };
        lib.scan_sources(req, None, None).unwrap();

        let id_of = |t: &str| lib.search_library(t.into()).unwrap().tracks.into_iter().find(|x| x.title == t).unwrap().id;
        let l = lib.lyrics(id_of("Sidecar"), None).unwrap().unwrap();
        assert_eq!((l.source.as_str(), l.synced, l.lines.len()), ("LRC", true, 2));
        assert_eq!(l.lines[1].time_s, 3.5);
        assert_eq!(lib.lyrics(id_of("Tagged"), None).unwrap().unwrap().source, "TAG");
        assert!(lib.lyrics(id_of("Silent"), None).unwrap().is_none());
        assert!(lib.lyrics("unknown id".into(), None).unwrap().is_none());

        // A SAF document: the embedded lyrics are read through the opener; without one there are none.
        let req = ScanRequest {
            saf_files: vec![SafDocument {
                document_id: "primary:Music/Saf/01.flac".into(),
                uri: "test://A/02.flac".into(),
                mtime_ms: 1,
                size: 1,
            }],
            saf_roots: vec!["primary:Music".into()],
            ..ScanRequest::default()
        };
        lib.scan_sources(req, None, Some(Arc::new(Opener(env.music.clone())))).unwrap();
        let saf_id = "/saf/primary:Music/Saf/01.flac".to_string();
        assert!(lib.lyrics(saf_id.clone(), None).unwrap().is_none());
        let l = lib.lyrics(saf_id, Some(Arc::new(Opener(env.music.clone())))).unwrap().unwrap();
        assert_eq!((l.source.as_str(), l.lines[0].text.as_str()), ("TAG", "in the tag"));
    }
}
