//! Listening history, Stats and recaps: one coarse call per screen action.
//!
//! The history itself lives in `azurose_core::listens` (store, aggregation, importers) and is
//! written by one worker ([`azurose_core::listens::ListenHistory`]); local listens are recorded
//! by `PlayerEngine`. A Stats screen asks for a whole [`RecapSummaryDto`] per period, already
//! sorted, with library covers resolved, so Compose never crosses the FFI per row.

use std::collections::HashMap;
use std::io::{BufWriter, Write};
use std::path::Path;
use std::time::Duration;

use azurose_core::listens::import::{self, ParsedFile};
use azurose_core::listens::recap::{self, Bucket, Persona, RankedAlbum, RankedArtist, RankedTrack, RecapPeriod};
use azurose_core::listens::time::{month_key, to_local};
use azurose_core::listens::{Listen, ListenSource, ListenStore, RecapSummary, norm_key};
use azurose_core::playlist_import::{LocalTrackRef, RemoteTrack, match_remote_tracks_many};
use azurose_core::{AppSettings, TrackLookup, now_ms};

use crate::engine::{AzuroseEngine, LibraryData};
use crate::error::EngineError;

/// Most files one import call takes (each is parsed whole into memory).
const MAX_IMPORT_FILES: usize = 64;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RecapPeriodDto {
    Month { year: i32, month: u32 },
    Year { year: i32 },
    Last4Weeks,
    Last6Months,
    Lifetime,
}

impl From<RecapPeriodDto> for RecapPeriod {
    fn from(p: RecapPeriodDto) -> Self {
        match p {
            RecapPeriodDto::Month { year, month } => RecapPeriod::Month { year, month: month.clamp(1, 12) },
            RecapPeriodDto::Year { year } => RecapPeriod::Year(year),
            RecapPeriodDto::Last4Weeks => RecapPeriod::Last4Weeks,
            RecapPeriodDto::Last6Months => RecapPeriod::Last6Months,
            RecapPeriodDto::Lifetime => RecapPeriod::Lifetime,
        }
    }
}

impl From<RecapPeriod> for RecapPeriodDto {
    fn from(p: RecapPeriod) -> Self {
        match p {
            RecapPeriod::Month { year, month } => RecapPeriodDto::Month { year, month },
            RecapPeriod::Year(year) => RecapPeriodDto::Year { year },
            RecapPeriod::Last4Weeks => RecapPeriodDto::Last4Weeks,
            RecapPeriod::Last6Months => RecapPeriodDto::Last6Months,
            RecapPeriod::Lifetime => RecapPeriodDto::Lifetime,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ListenSourceDto {
    Local,
    Spotify,
    AppleMusic,
    LastFm,
    ListenBrainz,
    YouTubeMusic,
}

impl From<ListenSource> for ListenSourceDto {
    fn from(s: ListenSource) -> Self {
        match s {
            ListenSource::Local => Self::Local,
            ListenSource::Spotify => Self::Spotify,
            ListenSource::AppleMusic => Self::AppleMusic,
            ListenSource::LastFm => Self::LastFm,
            ListenSource::ListenBrainz => Self::ListenBrainz,
            ListenSource::YouTubeMusic => Self::YouTubeMusic,
        }
    }
}

impl From<ListenSourceDto> for ListenSource {
    fn from(s: ListenSourceDto) -> Self {
        match s {
            ListenSourceDto::Local => Self::Local,
            ListenSourceDto::Spotify => Self::Spotify,
            ListenSourceDto::AppleMusic => Self::AppleMusic,
            ListenSourceDto::LastFm => Self::LastFm,
            ListenSourceDto::ListenBrainz => Self::ListenBrainz,
            ListenSourceDto::YouTubeMusic => Self::YouTubeMusic,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PersonaDto {
    NightOwl,
    EarlyBird,
    Loyalist,
    Explorer,
    Marathoner,
    Eclectic,
}

impl From<Persona> for PersonaDto {
    fn from(p: Persona) -> Self {
        match p {
            Persona::NightOwl => Self::NightOwl,
            Persona::EarlyBird => Self::EarlyBird,
            Persona::Loyalist => Self::Loyalist,
            Persona::Explorer => Self::Explorer,
            Persona::Marathoner => Self::Marathoner,
            Persona::Eclectic => Self::Eclectic,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RankedTrackDto {
    pub title: String,
    pub artist: String,
    pub album: String,
    /// The library track id when the listen maps to one (playable).
    pub id: Option<String>,
    pub plays: u32,
    pub ms: u64,
    /// Library cover thumbnail of that track, when it has one.
    pub cover: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RankedArtistDto {
    pub name: String,
    pub plays: u32,
    pub ms: u64,
    /// This artist's most-played track (cover fallback / online lookups).
    pub sample_id: Option<String>,
    pub sample_title: String,
    pub sample_album: String,
    pub cover: Option<String>,
    /// Key of the artist's online/custom picture (same as `ArtistInfo::picture_key`).
    pub picture_key: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RankedAlbumDto {
    pub title: String,
    pub artist: String,
    pub id: Option<String>,
    pub plays: u32,
    pub ms: u64,
    pub cover: Option<String>,
    /// The library album key, when the album is in the library (to open it).
    pub album_key: Option<String>,
}

#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct ListenBucketDto {
    pub start_ms: i64,
    pub ms: u64,
    pub plays: u32,
}

impl From<Bucket> for ListenBucketDto {
    fn from(b: Bucket) -> Self {
        Self { start_ms: b.start_ms, ms: b.ms, plays: b.plays }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MonthTopDto {
    /// 1..=12.
    pub month: u32,
    pub track: RankedTrackDto,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SourceCountDto {
    pub source: ListenSourceDto,
    pub listens: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ListenDto {
    pub ts: i64,
    /// Milliseconds this listen counts for.
    pub ms: u64,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub id: Option<String>,
    pub source: ListenSourceDto,
    pub cover: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RecapSummaryDto {
    pub period: RecapPeriodDto,
    /// `March 2026`, `2026`, `Last 4 weeks`, …
    pub label: String,
    pub from_ms: i64,
    pub to_ms: i64,
    pub listens: u32,
    pub total_ms: u64,
    pub distinct_tracks: u32,
    pub distinct_artists: u32,
    pub distinct_albums: u32,
    pub top_tracks: Vec<RankedTrackDto>,
    pub top_artists: Vec<RankedArtistDto>,
    pub top_albums: Vec<RankedAlbumDto>,
    /// Milliseconds per local hour of day (24).
    pub hours: Vec<u64>,
    /// Milliseconds per weekday, Monday first (7).
    pub weekdays: Vec<u64>,
    /// Zero-filled chart buckets (days, months or years, by period length).
    pub buckets: Vec<ListenBucketDto>,
    pub busiest_day: Option<ListenBucketDto>,
    pub active_days: u32,
    pub longest_streak_days: u32,
    pub new_artists: u32,
    pub first_listen: Option<RankedTrackDto>,
    pub first_listen_ts: Option<i64>,
    pub monthly_top: Vec<MonthTopDto>,
    /// Listening time of the period before (months and years only).
    pub prev_total_ms: Option<u64>,
    pub persona: PersonaDto,
    pub sources: Vec<SourceCountDto>,
    /// Latest listens of the period, newest first.
    pub recent: Vec<ListenDto>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ListensInfoDto {
    /// "Track listening history" (`ListeningStats`).
    pub enabled: bool,
    /// "Show recaps" (`RecapPopups`).
    pub recap_popups: bool,
    pub count: u64,
    /// Changes whenever the history changes: a summary computed under another revision is stale.
    pub revision: u64,
    pub first_ts: Option<i64>,
    pub last_ts: Option<i64>,
    /// Listens per source over the whole history (for "clear imported from …").
    pub sources: Vec<SourceCountDto>,
}

/// One file picked for import, already copied to a local path by Kotlin.
#[derive(Debug, Clone, uniffi::Record)]
pub struct ListenImportFile {
    /// Display name (reports only; detection is by content).
    pub name: String,
    pub path: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ListenImportFileReport {
    pub name: String,
    /// Detected format, e.g. `Spotify extended streaming history`; `None` when unreadable.
    pub format: Option<String>,
    pub listens: u32,
    pub skipped: u32,
    pub error: Option<String>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ListenImportReportDto {
    pub files: Vec<ListenImportFileReport>,
    pub added: u32,
    pub duplicates: u32,
    /// Imported listens linked to a library track.
    pub matched: u32,
    /// The history was cleared while the import ran: nothing was added.
    pub discarded: bool,
}

// ---- conversions --------------------------------------------------------------------------

struct Covers<'a> {
    lookup: TrackLookup<'a>,
}

impl Covers<'_> {
    /// `id` only while it names a track in the library (deleted or unmatched ids are not playable).
    fn live(&self, id: Option<String>) -> Option<String> {
        id.filter(|i| self.lookup.contains(i))
    }

    fn of(&self, id: Option<&str>) -> Option<String> {
        let t = self.lookup.get(id?)?;
        t.cover_thumb_path.as_deref().map(|p| p.to_string_lossy().into_owned())
    }

    fn album_key(&self, id: Option<&str>) -> Option<String> {
        self.lookup.album_of(id?).map(|a| a.name.clone())
    }

    fn track(&self, t: RankedTrack) -> RankedTrackDto {
        let cover = self.of(t.id.as_deref());
        RankedTrackDto { title: t.title, artist: t.artist, album: t.album, id: self.live(t.id), plays: t.plays, ms: t.ms, cover }
    }

    fn artist(&self, a: RankedArtist) -> RankedArtistDto {
        let cover = self.of(a.sample_id.as_deref());
        RankedArtistDto {
            picture_key: azurose_core::artist_key(&a.name),
            name: a.name,
            plays: a.plays,
            ms: a.ms,
            sample_id: self.live(a.sample_id),
            sample_title: a.sample_title,
            sample_album: a.sample_album,
            cover,
        }
    }

    fn album(&self, a: RankedAlbum) -> RankedAlbumDto {
        let cover = self.of(a.id.as_deref());
        let album_key = self.album_key(a.id.as_deref());
        RankedAlbumDto { title: a.title, artist: a.artist, id: self.live(a.id), plays: a.plays, ms: a.ms, cover, album_key }
    }

    fn listen(&self, l: Listen) -> ListenDto {
        let ms = l.effective_ms();
        let cover = self.of(l.id.as_deref());
        ListenDto {
            ts: l.ts,
            ms,
            title: l.title,
            artist: l.artist,
            album: l.album,
            id: self.live(l.id),
            source: l.src.into(),
            cover,
        }
    }
}

fn summary_dto(s: RecapSummary, period: RecapPeriod, covers: &Covers<'_>) -> RecapSummaryDto {
    RecapSummaryDto {
        period: period.into(),
        label: period.label(),
        from_ms: s.from_ms,
        to_ms: s.to_ms,
        listens: s.listens,
        total_ms: s.total_ms,
        distinct_tracks: s.distinct_tracks,
        distinct_artists: s.distinct_artists,
        distinct_albums: s.distinct_albums,
        top_tracks: s.top_tracks.into_iter().map(|t| covers.track(t)).collect(),
        top_artists: s.top_artists.into_iter().map(|a| covers.artist(a)).collect(),
        top_albums: s.top_albums.into_iter().map(|a| covers.album(a)).collect(),
        hours: s.hours.to_vec(),
        weekdays: s.weekdays.to_vec(),
        buckets: s.buckets.into_iter().map(Into::into).collect(),
        busiest_day: s.busiest_day.map(Into::into),
        active_days: s.active_days,
        longest_streak_days: s.longest_streak_days,
        new_artists: s.new_artists,
        first_listen: s.first_listen.map(|t| covers.track(t)),
        first_listen_ts: s.first_listen_ts,
        monthly_top: s
            .monthly_top
            .into_iter()
            .map(|(month, t)| MonthTopDto { month, track: covers.track(t) })
            .collect(),
        prev_total_ms: s.prev_total_ms,
        persona: s.persona.into(),
        sources: s
            .sources
            .into_iter()
            .map(|(src, n)| SourceCountDto { source: src.into(), listens: n })
            .collect(),
        recent: s.recent.into_iter().map(|l| covers.listen(l)).collect(),
    }
}

// ---- helpers ported from the desktop controller -------------------------------------------

fn parse_files(files: &[ListenImportFile]) -> (Vec<ListenImportFileReport>, Vec<Listen>) {
    let mut reports = Vec::new();
    let mut all = Vec::new();
    for f in files {
        match import::parse_path(Path::new(&f.path)) {
            Ok(ParsedFile { format, listens, skipped }) => {
                reports.push(ListenImportFileReport {
                    name: f.name.clone(),
                    format: Some(format.label().to_owned()),
                    listens: listens.len() as u32,
                    skipped: skipped as u32,
                    error: None,
                });
                all.extend(listens);
            }
            Err(e) => reports.push(ListenImportFileReport {
                name: f.name.clone(),
                format: None,
                listens: 0,
                skipped: 0,
                error: Some(e.to_string()),
            }),
        }
    }
    (reports, all)
}

/// Sets `id` on listens that match a library track; returns how many were newly linked.
pub(crate) fn link_to_library(listens: &mut [Listen], local: &[LocalTrackRef]) -> usize {
    if local.is_empty() {
        return 0;
    }
    let mut keys: HashMap<(String, String, String), usize> = HashMap::new();
    let mut remote: Vec<RemoteTrack> = Vec::new();
    let mut slot: Vec<Option<usize>> = Vec::with_capacity(listens.len());
    for l in listens.iter() {
        if l.id.is_some() {
            slot.push(None);
            continue;
        }
        let key = (norm_key(&l.artist), norm_key(&l.title), norm_key(&l.album));
        let idx = *keys.entry(key).or_insert_with(|| {
            remote.push(RemoteTrack {
                title: l.title.clone(),
                artist: l.artist.clone(),
                album: l.album.clone(),
                duration_s: (l.dur > 0).then(|| f64::from(l.dur) / 1000.0),
            });
            remote.len() - 1
        });
        slot.push(Some(idx));
    }
    let hits = match_remote_tracks_many(&remote, local);
    let mut linked = 0;
    for (l, s) in listens.iter_mut().zip(slot) {
        if let Some(id) = s.and_then(|i| hits[i].as_ref()) {
            l.id = Some(id.clone());
            linked += 1;
        }
    }
    linked
}

fn local_refs(data: &LibraryData) -> Vec<LocalTrackRef> {
    data.albums
        .iter()
        .flat_map(|a| {
            a.tracks.iter().map(|t| LocalTrackRef {
                id: t.id.clone(),
                title: t.title.clone(),
                artist: t.artist.clone(),
                album: t.album.clone(),
                duration_s: t.duration,
            })
        })
        .collect()
}

/// Advances the seen-markers for a finished month/year; periods that have not ended yet (a
/// manual look at the current month) must not hide the real recap. Returns whether it changed.
fn apply_recap_seen(settings: &mut AppSettings, period: RecapPeriod, now: i64) -> bool {
    if period.bounds(now, None).1 > now {
        return false;
    }
    match period {
        RecapPeriod::Month { year, month } if month_key(year, month) > settings.recap_seen_month => {
            settings.recap_seen_month = month_key(year, month);
            true
        }
        RecapPeriod::Year(y) if y > settings.recap_seen_year => {
            settings.recap_seen_year = y;
            true
        }
        _ => false,
    }
}

fn source_counts(store: &ListenStore) -> Vec<SourceCountDto> {
    let mut counts: Vec<(ListenSource, u32)> = Vec::new();
    for l in store.iter() {
        match counts.iter_mut().find(|(s, _)| *s == l.src) {
            Some((_, n)) => *n += 1,
            None => counts.push((l.src, 1)),
        }
    }
    counts.sort_by_key(|c| std::cmp::Reverse(c.1));
    counts.into_iter().map(|(s, n)| SourceCountDto { source: s.into(), listens: n }).collect()
}

fn write_export(store: &ListenStore, dest: &Path, csv: bool) -> std::io::Result<usize> {
    let tmp = azurose_core::fsutil::unique_sibling(dest);
    let res = (|| -> std::io::Result<usize> {
        let mut w = BufWriter::new(std::fs::File::create(&tmp)?);
        let n = if csv { import::export_csv(store.iter(), &mut w)? } else { import::export_jsonl(store.iter(), &mut w)? };
        w.flush()?;
        drop(w);
        std::fs::rename(&tmp, dest)?;
        Ok(n)
    })();
    if res.is_err() {
        let _ = std::fs::remove_file(&tmp);
    }
    res
}

fn io_err(e: std::io::Error) -> EngineError {
    EngineError::Library(e.to_string())
}

#[uniffi::export]
impl AzuroseEngine {
    /// Settings and size of the history (loads it on first use).
    pub fn listens_info(&self) -> ListensInfoDto {
        let store = self.history.snapshot();
        let (enabled, recap_popups) = {
            let _guard = self.settings_lock.lock().unwrap_or_else(|p| p.into_inner());
            let s = AppSettings::load();
            (s.listening_stats, s.recap_popups)
        };
        ListensInfoDto {
            enabled,
            recap_popups,
            count: store.len() as u64,
            revision: self.history.revision(),
            first_ts: store.first_ts(),
            last_ts: store.last_ts(),
            sources: source_counts(&store),
        }
    }

    /// Everything the Stats screen and the recaps show for `period`, in one call.
    pub fn listens_recap(&self, period: RecapPeriodDto) -> Result<RecapSummaryDto, EngineError> {
        let store = self.history.snapshot();
        let period = RecapPeriod::from(period);
        let summary = recap::summarize(&store, period, now_ms());
        drop(store);
        let data = self.library()?;
        let covers = Covers { lookup: data.lookup() };
        Ok(summary_dto(summary, period, &covers))
    }

    /// Imports downloaded history files (Spotify, Apple Music, Last.fm, ListenBrainz, YouTube
    /// Music, an Azurose export). Detection is by content. Imported listens are matched to
    /// library tracks and never change play counts.
    pub fn listens_import(&self, files: Vec<ListenImportFile>) -> Result<ListenImportReportDto, EngineError> {
        if files.len() > MAX_IMPORT_FILES {
            return Err(EngineError::InvalidArgument(format!("at most {MAX_IMPORT_FILES} files per import")));
        }
        let epoch = self.history.epoch();
        let (reports, mut listens) = parse_files(&files);
        let matched = {
            let data = self.library()?;
            link_to_library(&mut listens, &local_refs(&data))
        };
        let outcome = self.history.merge(listens, epoch).map_err(io_err)?;
        Ok(match outcome {
            Some(r) => ListenImportReportDto {
                files: reports,
                added: r.added as u32,
                duplicates: r.duplicates as u32,
                matched: matched as u32,
                discarded: false,
            },
            None => ListenImportReportDto { files: reports, added: 0, duplicates: 0, matched: 0, discarded: true },
        })
    }

    /// Writes the whole history to `path` as JSONL (our own format, re-importable on any
    /// platform) or CSV. Returns the number of listens written.
    pub fn listens_export(&self, path: String, csv: bool) -> Result<u32, EngineError> {
        // Changes sent before the export (a listen that just finished) are included.
        self.history.flush(Duration::from_secs(5));
        let store = self.history.snapshot();
        write_export(&store, Path::new(&path), csv).map(|n| n as u32).map_err(io_err)
    }

    /// Deletes the whole history, or only the listens imported from `source`.
    pub fn listens_clear(&self, source: Option<ListenSourceDto>) -> Result<(), EngineError> {
        self.history.clear(source.map(Into::into)).map_err(io_err)
    }

    /// The monthly / yearly recap to offer now, if any (the year wins). `None` while history
    /// tracking or recap pop-ups are off.
    pub fn listens_recap_due(&self) -> Option<RecapPeriodDto> {
        let settings = {
            let _guard = self.settings_lock.lock().unwrap_or_else(|p| p.into_inner());
            AppSettings::load()
        };
        if !(settings.listening_stats && settings.recap_popups) {
            return None;
        }
        let store = self.history.snapshot();
        recap::recap_due(&store, now_ms(), &settings.recap_seen_month, settings.recap_seen_year).map(Into::into)
    }

    /// Marks a finished month/year recap as seen so it is not offered again. A period that has
    /// not ended yet changes nothing. Returns whether the setting changed.
    pub fn listens_mark_recap_seen(&self, period: RecapPeriodDto) -> bool {
        let mut changed = false;
        self.update_settings_field(|s| changed = apply_recap_seen(s, period.into(), now_ms()));
        changed
    }

    /// "Track listening history". Turning it off keeps the existing history.
    pub fn set_listening_stats(&self, enabled: bool) {
        self.update_settings_field(|s| s.listening_stats = enabled);
        self.history.set_enabled(enabled);
    }

    /// "Show recaps": offer the monthly card / yearly story automatically.
    pub fn set_recap_popups(&self, enabled: bool) {
        self.update_settings_field(|s| s.recap_popups = enabled);
    }

    /// Waits up to `timeout_ms` for pending history writes (service shutdown).
    pub fn listens_flush(&self, timeout_ms: u32) -> bool {
        self.history.flush(Duration::from_millis(u64::from(timeout_ms)))
    }

    /// Label of a period (`March 2026`, `2026`, `Lifetime`, …), for pickers.
    pub fn recap_period_label(&self, period: RecapPeriodDto) -> String {
        RecapPeriod::from(period).label()
    }

    /// The local calendar month and year now (`[year, month]`), for period pickers.
    pub fn listens_today(&self) -> Vec<i32> {
        let n = to_local(now_ms());
        vec![n.year, n.month as i32]
    }
}

#[cfg(test)]
mod tests {
    use azurose_core::listens::time::local_midnight_ms;
    use azurose_core::testing::{Fixture, TestEnv, write_flac};

    use super::*;
    use crate::dto::ScanRequest;
    use crate::player::PlayerEngine;

    fn engine(env: &TestEnv) -> std::sync::Arc<AzuroseEngine> {
        write_flac(&env.music.join("A/01.flac"), &Fixture::new("Song", "Artist", "Album", 1));
        write_flac(&env.music.join("A/02.flac"), &Fixture::new("Other", "Artist", "Album", 2));
        let lib = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
        let req = ScanRequest { dirs: vec![env.music.to_string_lossy().into_owned()], ..ScanRequest::default() };
        lib.scan_sources(req, None, None).unwrap();
        lib
    }

    #[test]
    fn recap_seen_ignores_unfinished_periods() {
        let now = local_midnight_ms(2026, 12, 6);
        let mut st = AppSettings::default();
        assert!(!apply_recap_seen(&mut st, RecapPeriod::Month { year: 2026, month: 12 }, now));
        assert!(!apply_recap_seen(&mut st, RecapPeriod::Year(2026), now));
        assert!(apply_recap_seen(&mut st, RecapPeriod::Month { year: 2026, month: 11 }, now));
        assert_eq!(st.recap_seen_month, month_key(2026, 11));
        assert!(!apply_recap_seen(&mut st, RecapPeriod::Month { year: 2026, month: 10 }, now));
        assert!(apply_recap_seen(&mut st, RecapPeriod::Year(2025), now));
        assert_eq!(st.recap_seen_year, 2025);
    }

    #[test]
    fn links_listens_to_library_many_to_one() {
        let local = vec![LocalTrackRef {
            id: "/m/song.flac".into(),
            title: "Song".into(),
            artist: "Artist".into(),
            album: "Album".into(),
            duration_s: 200.0,
        }];
        let mk = |ts, title: &str| Listen { ts, title: title.into(), artist: "Artist".into(), ..Default::default() };
        let mut v = vec![mk(1, "Song"), mk(2, "Song"), mk(3, "Else")];
        assert_eq!(link_to_library(&mut v, &local), 2);
        assert_eq!(v[0].id.as_deref(), Some("/m/song.flac"));
        assert_eq!(v[1].id.as_deref(), Some("/m/song.flac"));
        assert!(v[2].id.is_none());
    }

    #[test]
    fn a_counted_play_becomes_one_listen_with_a_metadata_snapshot() {
        let env = TestEnv::new("listens-player");
        let lib = engine(&env);
        let p = PlayerEngine::new(lib.clone());
        p.play_album("Album".into(), Some(0)).unwrap();
        // Heard in full (one-second fixture): counted at ~0.5 s, still timed afterwards.
        for pos in [0.0, 0.3, 0.6, 0.9] {
            p.on_position(pos, 1.0, true).unwrap();
        }
        // Still playing: only a checkpoint, no listen yet.
        p.save_session(0.9).unwrap();
        assert!(lib.listens_flush(5000));
        assert_eq!(lib.listens_info().count, 0);
        assert!(env.app_dir.join("listens/pending.json").exists());

        // The track changes: the listen is finished and the checkpoint removed.
        p.step_next(false).unwrap();
        assert!(lib.listens_flush(5000));
        let info = lib.listens_info();
        assert_eq!(info.count, 1);
        assert!(!env.app_dir.join("listens/pending.json").exists());
        // Periods end at "now" (exclusive): a listen that started this very millisecond is not in yet.
        std::thread::sleep(std::time::Duration::from_millis(3));
        let s = lib.listens_recap(RecapPeriodDto::Lifetime).unwrap();
        let l = &s.recent[0];
        assert_eq!((l.title.as_str(), l.artist.as_str(), l.album.as_str()), ("Song", "Artist", "Album"));
        assert_eq!(l.source, ListenSourceDto::Local);
        assert!(l.id.is_some());
        assert!((800..=1000).contains(&l.ms), "heard time includes the time after the count: {}", l.ms);
        assert_eq!(s.top_tracks[0].plays, 1);
        // Play counts are untouched by the history.
        assert_eq!(lib.load_stats().tracks.values().map(|t| t.count).sum::<i32>(), 1);

        // A skipped track is not a listen; finishing twice records once.
        p.on_position(0.1, 1.0, true).unwrap();
        p.finish_listen().unwrap();
        p.note_track_started().unwrap();
        assert!(lib.listens_flush(5000));
        assert_eq!(lib.listens_info().count, 1);
    }

    #[test]
    fn disabled_tracking_records_nothing_and_due_respects_settings() {
        let env = TestEnv::new("listens-off");
        let lib = engine(&env);
        lib.set_listening_stats(false);
        let p = PlayerEngine::new(lib.clone());
        p.play_album("Album".into(), Some(0)).unwrap();
        for pos in [0.0, 0.3, 0.6, 0.9] {
            p.on_position(pos, 1.0, true).unwrap();
        }
        p.step_next(false).unwrap();
        assert!(lib.listens_flush(5000));
        let info = lib.listens_info();
        assert!(!info.enabled);
        assert_eq!(info.count, 0);
        assert!(lib.listens_recap_due().is_none());
        assert_eq!(lib.load_stats().tracks.values().map(|t| t.count).sum::<i32>(), 1, "play counts still work");
    }

    #[test]
    fn import_links_to_the_library_and_export_round_trips() {
        let env = TestEnv::new("listens-import");
        let lib = engine(&env);
        let file = env.root.join("lastfm.csv");
        std::fs::write(&file, "Artist,Album,Track,Date\nArtist,Album,Song,01 Mar 2025 10:00\nNobody,X,Unknown,02 Mar 2025 10:00\n").unwrap();
        let r = lib
            .listens_import(vec![ListenImportFile { name: "lastfm.csv".into(), path: file.to_string_lossy().into_owned() }])
            .unwrap();
        assert_eq!(r.files[0].error, None, "{:?}", r.files[0]);
        assert_eq!((r.added, r.duplicates, r.matched), (2, 0, 1));
        let again = lib
            .listens_import(vec![ListenImportFile { name: "lastfm.csv".into(), path: file.to_string_lossy().into_owned() }])
            .unwrap();
        assert_eq!((again.added, again.duplicates), (0, 2));

        let info = lib.listens_info();
        assert_eq!(info.count, 2);
        assert_eq!(info.sources[0].source, ListenSourceDto::LastFm);
        let s = lib.listens_recap(RecapPeriodDto::Year { year: 2025 }).unwrap();
        let song = s.top_tracks.iter().find(|t| t.title == "Song").unwrap();
        assert!(song.id.is_some(), "matched to the library track");

        let out = env.root.join("export.jsonl");
        assert_eq!(lib.listens_export(out.to_string_lossy().into_owned(), false).unwrap(), 2);
        lib.listens_clear(None).unwrap();
        assert_eq!(lib.listens_info().count, 0);
        let back = lib
            .listens_import(vec![ListenImportFile { name: "export.jsonl".into(), path: out.to_string_lossy().into_owned() }])
            .unwrap();
        assert_eq!(back.added, 2);
        assert_eq!(back.files[0].format.as_deref(), Some("Azurose export"));

        lib.listens_clear(Some(ListenSourceDto::LastFm)).unwrap();
        assert_eq!(lib.listens_info().count, 0);

        let bad = lib
            .listens_import(vec![ListenImportFile { name: "missing".into(), path: "/nope/missing.json".into() }])
            .unwrap();
        assert!(bad.files[0].error.is_some());
    }

    #[test]
    fn mark_seen_only_for_finished_periods() {
        let env = TestEnv::new("listens-seen");
        let lib = engine(&env);
        let today = lib.listens_today();
        assert!(!lib.listens_mark_recap_seen(RecapPeriodDto::Month { year: today[0], month: today[1] as u32 }));
        assert!(lib.listens_mark_recap_seen(RecapPeriodDto::Year { year: today[0] - 1 }));
        assert!(!lib.listens_mark_recap_seen(RecapPeriodDto::Year { year: today[0] - 1 }), "already seen");
        assert_eq!(AppSettings::load().recap_seen_year, today[0] - 1);
    }
}
