//! Spotify / YouTube Music playlist import (URL parsing, response parsers and fuzzy local
//! matching). Everything is pure Rust here: Kotlin performs the HTTP requests and hands the
//! response bodies over, so parsing and matching stay offline-testable.

use azurose_core::playlist_import::{
    self as core, LocalTrackRef, MatchedRemoteTrack as CoreMatched, PlaylistImportError, RemoteMatchReport as CoreReport,
    RemotePlaylist as CorePlaylist, RemotePlaylistPage as CorePage, RemotePlaylistSource as CoreSource,
    RemoteTrack as CoreTrack,
};

use crate::engine::AzuroseEngine;
use crate::error::EngineError;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RemotePlaylistSourceDto {
    Spotify,
    YouTubeMusic,
}

impl From<CoreSource> for RemotePlaylistSourceDto {
    fn from(source: CoreSource) -> Self {
        match source {
            CoreSource::Spotify => Self::Spotify,
            CoreSource::YouTubeMusic => Self::YouTubeMusic,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RemotePlaylistRefDto {
    pub source: RemotePlaylistSourceDto,
    pub id: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemoteTrackDto {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration_s: Option<f64>,
}

impl From<CoreTrack> for RemoteTrackDto {
    fn from(track: CoreTrack) -> Self {
        Self {
            title: track.title,
            artist: track.artist,
            album: track.album,
            duration_s: track.duration_s,
        }
    }
}

impl From<RemoteTrackDto> for CoreTrack {
    fn from(track: RemoteTrackDto) -> Self {
        Self {
            title: track.title,
            artist: track.artist,
            album: track.album,
            duration_s: track.duration_s,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemotePlaylistDto {
    pub title: String,
    pub tracks: Vec<RemoteTrackDto>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemotePlaylistPageDto {
    /// Present on the first page only.
    pub title: Option<String>,
    pub tracks: Vec<RemoteTrackDto>,
    /// Token to request the next page, when the response had one.
    pub continuation: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct MatchedRemoteTrackDto {
    pub remote_title: String,
    pub remote_artist: String,
    pub local_track_id: String,
    pub local_title: String,
    pub local_artist: String,
}

impl From<CoreMatched> for MatchedRemoteTrackDto {
    fn from(matched: CoreMatched) -> Self {
        Self {
            remote_title: matched.remote_title,
            remote_artist: matched.remote_artist,
            local_track_id: matched.local_track_id,
            local_title: matched.local_title,
            local_artist: matched.local_artist,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct RemoteMatchReportDto {
    pub matched: Vec<MatchedRemoteTrackDto>,
    pub unmatched: Vec<RemoteTrackDto>,
}

impl From<CoreReport> for RemoteMatchReportDto {
    fn from(report: CoreReport) -> Self {
        Self {
            matched: report.matched.into_iter().map(MatchedRemoteTrackDto::from).collect(),
            unmatched: report.unmatched.into_iter().map(RemoteTrackDto::from).collect(),
        }
    }
}

fn import_error(error: PlaylistImportError) -> EngineError {
    EngineError::InvalidArgument(error.to_string())
}

fn parse_error(message: String) -> EngineError {
    EngineError::InvalidArgument(message)
}

/// Parses a public Spotify or YouTube / YouTube Music playlist URL (or `spotify:playlist:<id>`).
#[uniffi::export]
pub fn parse_remote_playlist_url(url: String) -> Result<RemotePlaylistRefDto, EngineError> {
    let parsed = core::parse_playlist_url(&url).map_err(import_error)?;
    Ok(RemotePlaylistRefDto {
        source: parsed.source.into(),
        id: parsed.id,
    })
}

/// Parses the `__NEXT_DATA__` JSON of a Spotify playlist embed page.
#[uniffi::export]
pub fn parse_spotify_embed_html(html: String) -> Result<RemotePlaylistDto, EngineError> {
    let playlist: CorePlaylist = core::parse_spotify_embed_html(&html).map_err(parse_error)?;
    Ok(RemotePlaylistDto {
        title: playlist.name,
        tracks: playlist.tracks.into_iter().map(RemoteTrackDto::from).collect(),
    })
}

/// Parses one YouTube Music (`WEB_REMIX`) playlist browse JSON page.
#[uniffi::export]
pub fn parse_ytm_browse_json(body: String) -> Result<RemotePlaylistPageDto, EngineError> {
    page_to_dto(core::parse_ytm_browse_response(&body).map_err(parse_error)?)
}

/// Parses one standard YouTube (`WEB`) playlist browse JSON page.
#[uniffi::export]
pub fn parse_yt_web_browse_json(body: String) -> Result<RemotePlaylistPageDto, EngineError> {
    page_to_dto(core::parse_yt_web_browse_response(&body).map_err(parse_error)?)
}

fn page_to_dto(page: CorePage) -> Result<RemotePlaylistPageDto, EngineError> {
    Ok(RemotePlaylistPageDto {
        title: page.title,
        tracks: page.tracks.into_iter().map(RemoteTrackDto::from).collect(),
        continuation: page.continuation,
    })
}

#[uniffi::export]
impl AzuroseEngine {
    /// Fuzzy-matches remote playlist tracks against the cached local library, one local track per
    /// remote entry. `unmatched` keeps the remote records the caller may let the user fix up.
    pub fn match_remote_tracks(&self, remote: Vec<RemoteTrackDto>) -> Result<RemoteMatchReportDto, EngineError> {
        let data = self.library()?;
        let local: Vec<LocalTrackRef> = data
            .albums
            .iter()
            .flat_map(|album| album.tracks.iter())
            .map(|track| LocalTrackRef {
                id: track.id.clone(),
                title: track.title.clone(),
                artist: track.artist.clone(),
                album: track.album.clone(),
                duration_s: track.duration,
            })
            .collect();
        let remote: Vec<CoreTrack> = remote.into_iter().map(CoreTrack::from).collect();
        Ok(core::match_remote_tracks(&remote, &local).into())
    }
}

#[cfg(test)]
mod tests {
    use azurose_core::testing::{Fixture, TestEnv, write_flac};

    use super::*;
    use crate::dto::ScanRequest;

    #[test]
    fn parses_supported_urls_and_rejects_other_hosts() {
        let spotify = parse_remote_playlist_url(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc".into(),
        )
        .unwrap();
        assert_eq!(
            spotify,
            RemotePlaylistRefDto {
                source: RemotePlaylistSourceDto::Spotify,
                id: "37i9dQZF1DXcBWIGoYBM5M".into(),
            }
        );
        let youtube = parse_remote_playlist_url(
            "https://music.youtube.com/playlist?list=PL4fGSI1pDJn6puJdseH2Rt9sMvt9E2M4i".into(),
        )
        .unwrap();
        assert_eq!(youtube.source, RemotePlaylistSourceDto::YouTubeMusic);
        assert_eq!(youtube.id, "PL4fGSI1pDJn6puJdseH2Rt9sMvt9E2M4i");
        assert!(parse_remote_playlist_url("https://example.com/playlist/abc".into()).is_err());
        assert!(parse_remote_playlist_url("not a url".into()).is_err());
    }

    #[test]
    fn engine_matches_remote_tracks_against_the_scanned_library() {
        let env = TestEnv::new("playlist-import-match");
        write_flac(
            &env.music.join("p5/01.flac"),
            &Fixture::new("Last Surprise", "Lyn", "Persona 5 OST", 1),
        );
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        let req = ScanRequest {
            dirs: vec![env.music.to_string_lossy().into_owned()],
            ..ScanRequest::default()
        };
        lib.scan_sources(req, None, None).unwrap();
        let local_id = lib.get_album_detail("Persona 5 OST".into()).unwrap().unwrap().tracks[0].id.clone();

        let report = lib
            .match_remote_tracks(vec![
                RemoteTrackDto {
                    title: "Last Surprise (Official Audio)".into(),
                    artist: "Lyn".into(),
                    album: String::new(),
                    duration_s: Some(1.0),
                },
                RemoteTrackDto {
                    title: "Nonexistent Track".into(),
                    artist: "Nobody".into(),
                    album: String::new(),
                    duration_s: Some(180.0),
                },
            ])
            .unwrap();
        assert_eq!(report.matched.len(), 1);
        assert_eq!(report.matched[0].local_track_id, local_id);
        assert_eq!(report.matched[0].local_title, "Last Surprise");
        assert_eq!(report.unmatched.len(), 1);
        assert_eq!(report.unmatched[0].title, "Nonexistent Track");
    }
}
