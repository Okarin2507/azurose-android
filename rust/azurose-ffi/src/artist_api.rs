//! Multi-artist credit support: split credits, album artist links and artist-page resolution.

use std::collections::HashSet;

use azurose_core::{UNKNOWN_ARTIST, VARIOUS_ARTISTS, artist_key, split_artists as core_split_artists};

use crate::engine::AzuroseEngine;
use crate::error::EngineError;

/// One artist of a (possibly multi-artist) credit, with the key its page is opened by.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ArtistLinkInfo {
    pub name: String,
    pub key: String,
}

/// Splits a multi-artist credit into individual names (`"Alice; Bob"` -> `["Alice", "Bob"]`).
#[uniffi::export]
pub fn split_artists(raw: String) -> Vec<String> {
    core_split_artists(&raw).into_iter().map(str::to_owned).collect()
}

/// `UNKNOWN_ARTIST` when the credit cannot be split into anything.
pub(crate) fn artist_links(album_artist: &str) -> Vec<ArtistLinkInfo> {
    let split = core_split_artists(album_artist);
    if split.is_empty() {
        return vec![ArtistLinkInfo {
            name: UNKNOWN_ARTIST.to_owned(),
            key: artist_key(UNKNOWN_ARTIST),
        }];
    }
    split
        .into_iter()
        .map(|name| ArtistLinkInfo {
            name: name.to_owned(),
            key: artist_key(name),
        })
        .collect()
}

fn is_generic(name: &str) -> bool {
    let key = artist_key(name);
    key == artist_key(UNKNOWN_ARTIST) || key == artist_key(VARIOUS_ARTISTS)
}

#[uniffi::export]
impl AzuroseEngine {
    /// Every track of the artist `name`, across all of their albums, in the artist page's album
    /// order and then track order. Each id appears once, so the UI no longer loops over
    /// `getAlbumDetail` for every album. Unknown artists return an empty list.
    pub fn get_artist_track_ids(&self, name: String) -> Result<Vec<String>, EngineError> {
        let data = self.library()?;
        let Some(artist) = data.artist(&artist_key(&name)) else {
            return Ok(Vec::new());
        };
        let mut seen = HashSet::new();
        let mut ids = Vec::new();
        for &album_idx in &artist.album_indices {
            let Some(album) = data.albums.get(album_idx) else {
                continue;
            };
            for track in &album.tracks {
                if seen.insert(track.id.clone()) {
                    ids.push(track.id.clone());
                }
            }
        }
        Ok(ids)
    }

    /// The artist page to open for a track (`OpenCurrentArtist`): the first non-generic album
    /// artist that exists in the grouped artists, else the first non-generic track artist that
    /// exists, else the first non-generic track artist. `None` for unknown tracks or credits that
    /// are only `Various Artists` / `Unknown Artist`.
    pub fn resolve_artist_for_track(&self, track_id: String) -> Option<ArtistLinkInfo> {
        let data = self.library().ok()?;
        let &(album_idx, track_idx) = data.track_index().get(&track_id)?;
        let album = data.albums.get(album_idx)?;
        let track = album.tracks.get(track_idx)?;

        let existing = |raw: &str| -> Option<ArtistLinkInfo> {
            core_split_artists(raw)
                .into_iter()
                .filter(|name| !is_generic(name))
                .find_map(|name| {
                    let key = artist_key(name);
                    data.artist(&key).map(|artist| ArtistLinkInfo {
                        name: artist.name.clone(),
                        key,
                    })
                })
        };
        let first_non_generic = |raw: &str| -> Option<ArtistLinkInfo> {
            core_split_artists(raw)
                .into_iter()
                .find(|name| !is_generic(name))
                .map(|name| ArtistLinkInfo {
                    name: name.to_owned(),
                    key: artist_key(name),
                })
        };

        existing(&album.artist)
            .or_else(|| existing(&track.artist))
            .or_else(|| first_non_generic(&track.artist))
    }
}

#[cfg(test)]
mod tests {
    use azurose_core::testing::{Fixture, TestEnv, write_flac};

    use super::*;
    use crate::dto::ScanRequest;

    fn scan(lib: &AzuroseEngine, env: &TestEnv) {
        let req = ScanRequest {
            dirs: vec![env.music.to_string_lossy().into_owned()],
            ..ScanRequest::default()
        };
        lib.scan_sources(req, None, None).unwrap();
    }

    #[test]
    fn album_details_expose_split_artist_links() {
        let env = TestEnv::new("artist-links");
        let mut duo = Fixture::new("Duet", "Alice", "Together", 1);
        duo.album_artist = Some("Alice; Bob");
        write_flac(&env.music.join("together/01.flac"), &duo);
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        scan(&lib, &env);

        let detail = lib.get_album_detail("Together".into()).unwrap().unwrap();
        assert_eq!(
            detail
                .artist_links
                .iter()
                .map(|l| (l.name.as_str(), l.key.as_str()))
                .collect::<Vec<_>>(),
            [("Alice", "alice"), ("Bob", "bob")]
        );

        // Unsplit / blank credits fall back to the generic artist page.
        assert_eq!(
            artist_links("   "),
            vec![ArtistLinkInfo { name: UNKNOWN_ARTIST.into(), key: artist_key(UNKNOWN_ARTIST) }]
        );
    }

    #[test]
    fn artist_track_ids_cover_every_album_once_in_page_order() {
        let env = TestEnv::new("artist-track-ids");
        let mut first = Fixture::new("One", "Alice", "First", 1);
        first.album_artist = Some("Alice; Bob");
        first.year = 2001;
        write_flac(&env.music.join("first/01.flac"), &first);
        let mut second = Fixture::new("Two", "Alice", "Second", 1);
        second.album_artist = Some("Alice");
        second.year = 2020;
        write_flac(&env.music.join("second/01.flac"), &second);
        let mut duplicate = Fixture::new("Three", "Alice", "Third", 1);
        duplicate.album_artist = Some("Alice; alice");
        duplicate.year = 2010;
        write_flac(&env.music.join("third/01.flac"), &duplicate);
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        scan(&lib, &env);

        let ids = lib.get_artist_track_ids("  ALICE ".into()).unwrap();
        assert_eq!(ids.len(), 3, "each track appears once even with a repeated credit");
        // The artist page orders albums newest first: Second, Third, First.
        let titles: Vec<String> = ids
            .iter()
            .map(|id| lib.get_tracks(vec![id.clone()]).unwrap()[0].title.clone())
            .collect();
        assert_eq!(titles, ["Two", "Three", "One"]);
        assert!(lib.get_artist_track_ids("nobody".into()).unwrap().is_empty());
    }

    #[test]
    fn artist_resolution_prefers_album_credits_then_track_credits() {
        let env = TestEnv::new("artist-resolve");
        let mut mixed = Fixture::new("Guest", "Carol", "Mixed", 1);
        mixed.album_artist = Some("Alice; Bob");
        write_flac(&env.music.join("mixed/01.flac"), &mixed);
        let mut compilation = Fixture::new("Comp", "Bob; Carol", "Compilation", 1);
        compilation.album_artist = Some("Various Artists");
        write_flac(&env.music.join("comp/01.flac"), &compilation);
        let mut loose = Fixture::new("Loose", "Dana", "Loose Album", 1);
        loose.album_artist = Some("Various Artists");
        write_flac(&env.music.join("loose/01.flac"), &loose);
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        scan(&lib, &env);

        let id_of = |title: &str| {
            lib.search_library(title.into())
                .unwrap()
                .tracks
                .into_iter()
                .find(|t| t.title == title)
                .unwrap()
                .id
        };

        // Album artist "Alice; Bob": Alice exists on the artist page, so the album credit wins.
        assert_eq!(
            lib.resolve_artist_for_track(id_of("Guest")),
            Some(ArtistLinkInfo { name: "Alice".into(), key: "alice".into() })
        );
        // Generic album artist: the first track artist that exists is used.
        assert_eq!(
            lib.resolve_artist_for_track(id_of("Comp")),
            Some(ArtistLinkInfo { name: "Bob".into(), key: "bob".into() })
        );
        // Generic album artist, track artist not grouped: the first non-generic split name.
        assert_eq!(
            lib.resolve_artist_for_track(id_of("Loose")),
            Some(ArtistLinkInfo { name: "Dana".into(), key: "dana".into() })
        );
        assert!(lib.resolve_artist_for_track("/not/in/library.flac".into()).is_none());
    }
}
