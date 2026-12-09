use super::*;

use std::fs::File;
use std::os::fd::IntoRawFd;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::Mutex;
use std::sync::mpsc;

use azurose_core::testing::{Fixture, TestEnv, write_flac};
use azurose_core::{CollectionsData, CollectionsStore, CoverPaths, PlayStats};
use serde_json::Value;

use crate::error::EngineError;

#[derive(Default)]
struct Events(Mutex<Vec<(String, u32, u32)>>);

impl ScanProgressListener for Events {
    fn on_progress(&self, e: ScanProgressEvent) {
        self.0.lock().unwrap().push((e.phase, e.scanned, e.total));
    }
}

fn dir_request(env: &TestEnv) -> ScanRequest {
    ScanRequest { dirs: vec![env.music.to_string_lossy().into_owned()], ..ScanRequest::default() }
}

fn seed(env: &TestEnv) {
    write_flac(&env.music.join("Alpha/01.flac"), &Fixture::new("One", "Artist X", "Alpha", 1).with_cover());
    write_flac(&env.music.join("Alpha/02.flac"), &Fixture::new("Two", "Artist X", "Alpha", 2));
    write_flac(&env.music.join("Beta/01.flac"), &Fixture::new("Solo", "Artist Y", "Beta", 1));
}

#[test]
fn scan_then_browse_snapshots() {
    let env = TestEnv::new("engine-browse");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());

    let events = Arc::new(Events::default());
    let summary = engine.scan_sources(dir_request(&env), Some(events.clone()), None).unwrap();
    assert_eq!((summary.added_tracks, summary.new_albums, summary.covers), (3, 2, 1));
    assert!(!summary.cancelled);
    assert!(!engine.is_scanning());
    assert!(events.0.lock().unwrap().iter().any(|(p, s, t)| p == "scanning" && s == t && *t == 3));

    assert!(env.app_dir.join("library.json").exists());

    let snap = engine.load_library_snapshot("name_asc".into()).unwrap();
    assert_eq!(snap.track_count, 3);
    assert_eq!(snap.albums.iter().map(|a| a.name.as_str()).collect::<Vec<_>>(), ["Alpha", "Beta"]);
    assert_eq!(snap.artists.len(), 2);
    assert_eq!(snap.sort, "name_asc");
    let alpha_thumb = snap.albums[0].thumb_path.as_deref().expect("Alpha thumb");
    assert!(std::path::Path::new(alpha_thumb).exists());
    assert!(CoverPaths::is_content_cover_file(std::path::Path::new(alpha_thumb)));
    assert!(snap.albums[1].thumb_path.is_none());
    assert_eq!(snap.albums[0].quality_label.as_deref(), Some("FLAC · 16-bit · 44.1 kHz"));
    // Unknown sort keys fall back to the default instead of failing.
    assert_eq!(engine.load_library_snapshot("bogus".into()).unwrap().sort, "added_desc");

    let detail = engine.get_album_detail("Alpha".into()).unwrap().unwrap();
    assert_eq!(detail.tracks.len(), 2);
    assert_eq!(detail.tracks[1].title, "Two");
    assert!(detail.tracks[0].play_uri.starts_with("file://"));
    assert!(engine.get_album_detail("Nope".into()).unwrap().is_none());

    let artist = engine.get_artist_detail("artist x".into()).unwrap().unwrap();
    assert_eq!(artist.artist.track_count, 2);
    assert_eq!(artist.albums[0].name, "Alpha");

    let hits = engine.search_library("SOLO".into()).unwrap();
    assert_eq!(hits.tracks.len(), 1);
    assert!(engine.search_library("   ".into()).unwrap().albums.is_empty());
    let by_artist = engine.search_library("artist y".into()).unwrap();
    assert_eq!(by_artist.artists.len(), 1);

    let ids = vec![detail.tracks[1].id.clone(), "missing".into(), detail.tracks[0].id.clone()];
    let got = engine.get_tracks(ids).unwrap();
    assert_eq!(got.iter().map(|t| t.title.as_str()).collect::<Vec<_>>(), ["Two", "One"]);

    assert_eq!(engine.delete_albums(vec!["Beta".into(), "Nope".into()]).unwrap(), 1);
    assert_eq!(engine.load_library_snapshot("name_asc".into()).unwrap().albums.len(), 1);
}

#[test]
fn saf_scan_through_foreign_style_fd_opener() {
    struct Opener(PathBuf);
    impl UriOpener for Opener {
        fn open_fd(&self, uri: String) -> Option<i32> {
            let name = uri.strip_prefix("test://")?;
            File::open(self.0.join(name)).ok().map(|f| f.into_raw_fd())
        }
    }
    let env = TestEnv::new("engine-saf");
    write_flac(&env.music.join("s1.flac"), &Fixture::new("S One", "Z", "Saf", 1).with_cover());
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let req = ScanRequest {
        saf_files: vec![SafDocument {
            document_id: "primary:Music/Saf/01.flac".into(),
            uri: "test://s1.flac".into(),
            mtime_ms: 1,
            size: 1,
        }],
        saf_roots: vec!["primary:Music".into()],
        ..ScanRequest::default()
    };
    let s = engine.scan_sources(req, None, Some(Arc::new(Opener(env.music.clone())))).unwrap();
    assert_eq!((s.added_tracks, s.covers), (1, 1));
    let t = &engine.get_album_detail("Saf".into()).unwrap().unwrap().tracks[0];
    assert_eq!(t.id, "/saf/primary:Music/Saf/01.flac");
    assert_eq!(t.play_uri, "test://s1.flac");
}

#[test]
fn a_negative_or_missing_fd_from_the_opener_skips_the_file() {
    struct Broken(Option<i32>);
    impl UriOpener for Broken {
        fn open_fd(&self, _uri: String) -> Option<i32> {
            self.0
        }
    }
    let env = TestEnv::new("engine-bad-fd");
    write_flac(&env.music.join("s1.flac"), &Fixture::new("S One", "Z", "Saf", 1));
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let req = || ScanRequest {
        saf_files: vec![SafDocument {
            document_id: "primary:Music/01.flac".into(),
            uri: "test://s1.flac".into(),
            mtime_ms: 1,
            size: 1,
        }],
        saf_roots: vec!["primary:Music".into()],
        ..ScanRequest::default()
    };
    // Negative fds and the process's own stdin/stdout/stderr are never a document.
    for fd in [Some(-1), Some(0), Some(1), Some(2), None] {
        let s = engine.scan_sources(req(), None, Some(Arc::new(Broken(fd)))).unwrap();
        assert_eq!(s.added_tracks, 0, "fd {fd:?} must be treated as 'could not open'");
    }
}

#[test]
fn second_scan_while_running_is_rejected() {
    struct Gate(Mutex<Option<mpsc::Sender<()>>>, Mutex<mpsc::Receiver<()>>);
    impl ScanProgressListener for Gate {
        fn on_progress(&self, _: ScanProgressEvent) {
            if let Some(tx) = self.0.lock().unwrap().take() {
                tx.send(()).unwrap(); // tell the test the scan is in flight...
                let _ = self.1.lock().unwrap().recv(); // ...and hold it there
            }
        }
    }
    let env = TestEnv::new("engine-busy");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let (started_tx, started_rx) = mpsc::channel();
    let (release_tx, release_rx) = mpsc::channel();
    let gate = Arc::new(Gate(Mutex::new(Some(started_tx)), Mutex::new(release_rx)));

    std::thread::scope(|s| {
        let first = s.spawn(|| engine.scan_sources(dir_request(&env), Some(gate.clone()), None));
        started_rx.recv().unwrap();
        assert!(engine.is_scanning());
        let second = engine.scan_sources(dir_request(&env), None, None);
        assert!(matches!(second, Err(EngineError::ScanInProgress)));
        release_tx.send(()).unwrap();
        assert_eq!(first.join().unwrap().unwrap().added_tracks, 3);
    });
    assert!(!engine.is_scanning());
}

#[test]
fn settings_round_trip_keeps_unknown_keys_and_android_fields() {
    let env = TestEnv::new("engine-settings");
    std::fs::write(
        env.app_dir.join("native-settings.json"),
        r#"{"Volume":0.8,"LibrarySort":"name_asc","AudioDevice":"alsa/hw:0","FutureKey":{"keep":true}}"#,
    )
    .unwrap();
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let mut s = engine.load_settings();
    assert_eq!(s.library_sort, "name_asc");
    assert!(s.use_media_store && s.saf_trees.is_empty());
    s.saf_trees = vec!["content://tree/primary%3AMusic".into()];
    s.use_media_store = false;
    s.crossfade_seconds = 99;
    s.lyrics_lrclib = false;
    s.lyrics_netease = true;
    s.lyrics_kugou = false;
    s.lyrics_ovh = true;
    engine.save_settings(s);

    let again = engine.load_settings();
    assert_eq!(again.saf_trees, vec!["content://tree/primary%3AMusic"]);
    assert!(!again.use_media_store);
    assert_eq!(again.crossfade_seconds, 12, "clamped to the 0..=12 range");
    assert_eq!(
        (again.lyrics_lrclib, again.lyrics_netease, again.lyrics_kugou, again.lyrics_ovh),
        (false, true, false, true)
    );
    assert!((again.volume - 0.8).abs() < 1e-9);
    let raw = std::fs::read_to_string(env.app_dir.join("native-settings.json")).unwrap();
    assert!(raw.contains("FutureKey"), "unknown keys survive a save: {raw}");
    assert!(raw.contains("alsa/hw:0"), "desktop-only keys survive a save: {raw}");
}

#[test]
fn field_and_ui_setters_touch_only_their_fields() {
    use crate::audio_fx::{PeqBandDto, PeqFilterTypeDto};

    let env = TestEnv::new("engine-setters");
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.add_saf_tree("content://tree/1".into());
    engine.set_peq(
        true,
        -4.5,
        false,
        "HD600".into(),
        vec![PeqBandDto {
            enabled: true,
            filter_type: PeqFilterTypeDto::Ls,
            freq_hz: 105.0,
            gain_db: 4.5,
            q: 0.71,
        }],
    );
    engine.set_replay_gain("album".into());
    engine.set_usb_bit_perfect(true);
    engine.set_library_sort("year_desc".into());
    engine.set_library_view("artists".into());
    engine.set_accent_from_cover(false);
    engine.set_use_media_store(false);
    engine.set_library_view("whatever".into());
    let s = engine.load_settings();
    assert!(s.peq_enabled && !s.peq_auto_preamp && s.usb_bit_perfect);
    assert_eq!((s.peq_active_profile.as_str(), s.peq_bands.len(), s.replay_gain.as_str()), ("HD600", 1, "album"));
    assert_eq!(s.peq_preamp_db, -4.5);
    assert_eq!((s.library_sort.as_str(), s.library_view.as_str()), ("year_desc", "albums"));
    assert!(!s.accent_from_cover && !s.use_media_store);
    assert_eq!(s.saf_trees, vec!["content://tree/1"], "other fields survive");
    engine.set_replay_gain("loudest".into());
    assert_eq!(engine.load_settings().replay_gain, "no");

    // Saving, overwriting case-insensitively, rejecting blank names, and deleting profiles.
    assert!(engine.save_peq_profile("   ".into(), 0.0, vec![]).is_err());
    engine
        .save_peq_profile(
            "HD600".into(),
            -5.0,
            vec![PeqBandDto {
                enabled: true,
                filter_type: PeqFilterTypeDto::Pk,
                freq_hz: 3000.0,
                gain_db: -2.0,
                q: 1.5,
            }],
        )
        .unwrap();
    engine
        .save_peq_profile("hd600".into(), -6.0, vec![])
        .unwrap();
    let s = engine.load_settings();
    assert_eq!(s.peq_profiles.len(), 1);
    assert_eq!(s.peq_profiles[0].name, "hd600");
    assert_eq!(s.peq_profiles[0].preamp_db, -6.0);
    assert_eq!(s.peq_active_profile, "hd600");
    engine.delete_peq_profile("HD600".into());
    let s = engine.load_settings();
    assert!(s.peq_profiles.is_empty());
    assert!(s.peq_active_profile.is_empty());
}

#[test]
fn lyrics_provider_toggles_default_on_and_persist() {
    let env = TestEnv::new("engine-lyrics-providers");
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let s = engine.load_settings();
    assert!(s.lyrics_lrclib && s.lyrics_netease && s.lyrics_kugou && s.lyrics_ovh);

    engine.set_lyrics_providers(false, true, false, true);
    let s = engine.load_settings();
    assert_eq!(
        (s.lyrics_lrclib, s.lyrics_netease, s.lyrics_kugou, s.lyrics_ovh),
        (false, true, false, true)
    );
    // A fresh engine reading the same app dir sees the persisted toggles.
    let again = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let s = again.load_settings();
    assert_eq!(
        (s.lyrics_lrclib, s.lyrics_netease, s.lyrics_kugou, s.lyrics_ovh),
        (false, true, false, true)
    );
}

#[test]
fn delete_albums_prunes_collections_and_stats() {
    let env = TestEnv::new("engine-delete-prune");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    let alpha = engine.get_album_detail("Alpha".into()).unwrap().unwrap().tracks;
    let beta = engine.get_album_detail("Beta".into()).unwrap().unwrap().tracks;
    let (keep, removed) = (alpha[0].id.clone(), beta[0].id.clone());

    engine.set_tracks_liked(vec![keep.clone(), removed.clone()], true).unwrap();
    let playlist = engine.create_playlist_with_tracks("Mix".into(), vec![keep.clone(), removed.clone()]).unwrap();
    PlayStats::update(|stats| stats.record_at(&removed, 100));

    // Warm both caches so the delete has to invalidate them.
    assert_eq!(engine.load_library_snapshot("plays_desc".into()).unwrap().albums.len(), 2);
    engine.load_collections();

    assert_eq!(engine.delete_albums(vec!["Beta".into()]).unwrap(), 1);
    let collections = engine.load_collections();
    assert_eq!(collections.liked, vec![keep.clone()]);
    assert_eq!(
        collections.playlists.iter().find(|p| p.id == playlist.id).unwrap().track_ids,
        vec![keep]
    );
    let stats = engine.load_stats();
    assert!(!stats.tracks.contains_key(&removed) && stats.tracks.is_empty());
    assert_eq!(engine.load_library_snapshot("plays_desc".into()).unwrap().albums.len(), 1);
}

#[test]
fn usb_dsd_warmup_and_keep_alive_settings_default_normalize_and_clamp() {
    let env = TestEnv::new("engine-usb-extras");
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let s = engine.load_settings();
    assert_eq!((s.usb_dsd_mode.as_str(), s.usb_warmup_ms, s.usb_keep_alive), ("auto", 300, true));
    engine.set_usb_dsd_mode("DoP".into());
    engine.set_usb_warmup_ms(99_999);
    engine.set_usb_keep_alive(false);
    let s = engine.load_settings();
    assert_eq!((s.usb_dsd_mode.as_str(), s.usb_warmup_ms, s.usb_keep_alive), ("dop", 2000, false));
    engine.set_usb_dsd_mode("bogus".into());
    engine.set_usb_warmup_ms(-5);
    let s = engine.load_settings();
    assert_eq!((s.usb_dsd_mode.as_str(), s.usb_warmup_ms), ("auto", 0));
}

#[test]
fn saf_tree_add_remove_is_atomic_and_idempotent() {
    let env = TestEnv::new("engine-trees");
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    std::thread::scope(|s| {
        for i in 0..8 {
            let e = &engine;
            s.spawn(move || e.add_saf_tree(format!("content://tree/{i}")));
        }
    });
    engine.add_saf_tree("content://tree/3".into());
    let mut trees = engine.load_settings().saf_trees;
    trees.sort();
    assert_eq!(trees.len(), 8, "no lost updates, no duplicates: {trees:?}");
    engine.remove_saf_tree("content://tree/3".into());
    assert_eq!(engine.load_settings().saf_trees.len(), 7);
}

#[test]
fn cancelled_scan_is_reported_and_non_finite_volume_is_sanitised() {
    let env = TestEnv::new("engine-cancel");
    seed(&env);
    struct CancelOnFirst(Arc<AzuroseEngine>);
    impl ScanProgressListener for CancelOnFirst {
        fn on_progress(&self, _: ScanProgressEvent) {
            self.0.cancel_scan();
        }
    }
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    let s = engine
        .scan_sources(dir_request(&env), Some(Arc::new(CancelOnFirst(engine.clone()))), None)
        .unwrap();
    assert!(s.cancelled);
    assert_eq!(s.added_tracks, 0);
    assert!(!env.app_dir.join("library.json").exists());
    // A later scan starts with a fresh cancel flag.
    assert_eq!(engine.scan_sources(dir_request(&env), None, None).unwrap().added_tracks, 3);

    let mut st = engine.load_settings();
    st.volume = f64::NAN;
    engine.save_settings(st);
    assert!((engine.load_settings().volume - 0.5).abs() < 1e-9);
}

#[test]
fn peq_params_and_enum_settings_are_sanitised_on_save() {
    use crate::audio_fx::{PeqBandDto, PeqFilterTypeDto};

    let env = TestEnv::new("engine-sanitise");
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.set_peq(
        true,
        f64::NAN,
        false,
        " CUSTOM ".into(),
        vec![
            PeqBandDto {
                enabled: true,
                filter_type: PeqFilterTypeDto::Pk,
                freq_hz: 5.0,
                gain_db: 99.0,
                q: f64::INFINITY,
            },
            PeqBandDto {
                enabled: true,
                filter_type: PeqFilterTypeDto::Lp,
                freq_hz: 50_000.0,
                gain_db: 12.0,
                q: 0.01,
            },
        ],
    );
    let s = engine.load_settings();
    assert_eq!(s.peq_preamp_db, 0.0);
    assert_eq!(s.peq_active_profile, "CUSTOM");
    assert_eq!(s.peq_bands.len(), 2);
    assert_eq!(s.peq_bands[0].freq_hz, 20.0);
    assert_eq!(s.peq_bands[0].gain_db, 24.0);
    assert_eq!(s.peq_bands[0].q, 1.0);
    assert_eq!(s.peq_bands[1].freq_hz, 20_000.0);
    assert_eq!(s.peq_bands[1].gain_db, 0.0);
    assert_eq!(s.peq_bands[1].q, 0.1);
    // The stored file stays strictly parseable (a NaN would have been written as `null`).
    let raw = std::fs::read_to_string(env.app_dir.join("native-settings.json")).unwrap();
    let json: Value = serde_json::from_str(&raw).unwrap();
    assert!(json["PeqPreampDb"].is_number(), "{raw}");
    assert!(serde_json::from_str::<azurose_core::AppSettings>(&raw).is_ok());

    let mut snapshot = engine.load_settings();
    snapshot.peq_preamp_db = f64::NEG_INFINITY;
    snapshot.replay_gain = "loudest".into();
    snapshot.library_view = "grid".into();
    engine.save_settings(snapshot);
    let s = engine.load_settings();
    assert_eq!(s.peq_preamp_db, 0.0);
    assert_eq!((s.replay_gain.as_str(), s.library_view.as_str()), ("no", "albums"));
    let mut snapshot = engine.load_settings();
    snapshot.replay_gain = "album".into();
    snapshot.library_view = "artists".into();
    engine.save_settings(snapshot);
    let s = engine.load_settings();
    assert_eq!((s.replay_gain.as_str(), s.library_view.as_str()), ("album", "artists"));
}

#[test]
fn search_and_lookup_handle_non_ascii_libraries() {
    let env = TestEnv::new("engine-unicode");
    write_flac(&env.music.join("jp/01.flac"), &Fixture::new("残夢", "Ado あど", "狂言", 1));
    write_flac(&env.music.join("fr/01.flac"), &Fixture::new("Élan Vital", "Café Tacvba", "Éléphant", 1));
    write_flac(&env.music.join("en/01.flac"), &Fixture::new("Plain Song", "Plain Artist", "Plain", 1));
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    assert_eq!(engine.search_library("残".into()).unwrap().tracks.len(), 1);
    assert_eq!(engine.search_library("ÉLAN".into()).unwrap().tracks.len(), 1);
    assert_eq!(engine.search_library("café".into()).unwrap().tracks.len(), 1);
    assert_eq!(engine.search_library("plain SONG".into()).unwrap().tracks.len(), 1);
    assert_eq!(engine.search_library("あど".into()).unwrap().artists.len(), 1);
    // Smart playlist and codec filters with non-ASCII text must not panic either.
    let ids: Vec<String> = engine.search_library("a".into()).unwrap().tracks.into_iter().map(|t| t.id).collect();
    assert!(!ids.is_empty());
    assert_eq!(engine.get_tracks(ids.iter().rev().cloned().collect()).unwrap().len(), ids.len());
}

#[test]
fn get_tracks_on_a_big_single_album_library_is_fast_and_ordered() {
    // One album with many tracks used to blow up the track index (every track cloned its album).
    let env = TestEnv::new("engine-big-album");
    for i in 1..=60 {
        write_flac(&env.music.join(format!("big/{i:02}.flac")), &Fixture::new(&format!("t{i}"), "VA", "Big", i));
    }
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    let detail = engine.get_album_detail("Big".into()).unwrap().unwrap();
    let mut ids: Vec<String> = detail.tracks.iter().map(|t| t.id.clone()).collect();
    ids.reverse();
    ids.push("missing".into());
    let got = engine.get_tracks(ids).unwrap();
    assert_eq!(got.len(), 60);
    assert_eq!(got[0].title, "t60");
    let artist = engine.get_artist_detail("va".into()).unwrap().unwrap();
    assert_eq!((artist.artist.track_count, artist.albums.len()), (60, 1));
}

#[test]
fn library_snapshot_sorts_by_plays_with_one_stats_pass() {
    let env = TestEnv::new("engine-plays-sort");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    let beta = engine.get_album_detail("Beta".into()).unwrap().unwrap();
    PlayStats::update(|s| {
        s.record_at(&beta.tracks[0].id.to_uppercase(), 100);
        s.record_at(&beta.tracks[0].id, 200);
    });
    let snap = engine.load_library_snapshot("plays_desc".into()).unwrap();
    assert_eq!(snap.albums[0].name, "Beta");
    assert_eq!(snap.artists[0].name, "Artist Y");
    let snap = engine.load_library_snapshot("played_desc".into()).unwrap();
    assert_eq!((snap.albums[0].name.as_str(), snap.artists[0].name.as_str()), ("Beta", "Artist Y"));
}

#[test]
fn search_library_returns_matching_playlists_and_smart_playlists() {
    let env = TestEnv::new("engine-search-playlists");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    engine.create_playlist("Night Drive Mix".into());
    engine.create_playlist("Workout".into());

    let mix = engine.search_library("drive".into()).unwrap();
    assert_eq!(mix.playlists.len(), 1);
    assert_eq!(mix.playlists[0].name, "Night Drive Mix");

    let smart = engine.search_library("favorite".into()).unwrap();
    assert!(smart.smart_playlists.iter().any(|s| s.name == "Forgotten Favorites"));
}

#[test]
fn deduplicate_and_sweep_covers_migrates_legacy_files_and_cleans_orphans() {
    let env = TestEnv::new("engine-dedup-sweep");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();

    std::fs::create_dir_all(CoverPaths::cover_dir()).unwrap();
    let legacy_pl = CoverPaths::cover_dir().join("native_pl_9_1_full.jpg");
    let orphan = CoverPaths::cover_dir().join("c_000000000000000000000000.jpg");
    azurose_core::testing::write_png(&legacy_pl, [120, 40, 200]);
    azurose_core::testing::write_png(&orphan, [10, 10, 10]);
    std::fs::OpenOptions::new()
        .write(true)
        .open(&orphan)
        .unwrap()
        .set_modified(std::time::SystemTime::now() - std::time::Duration::from_secs(60))
        .unwrap();

    let p = engine.create_playlist("Legacy".into());
    CollectionsStore::save(&CollectionsData {
        playlists: vec![azurose_core::PlaylistData {
            id: p.id,
            name: p.name,
            cover_art: Some(CoverPaths::to_file_url(&legacy_pl)),
            ..Default::default()
        }],
        ..Default::default()
    });
    // The test bypassed the engine's write path, so drop its cached collections.
    engine.invalidate_collections_cache();

    let summary = engine.deduplicate_and_sweep_covers().unwrap();
    assert_eq!(summary.migrated_playlists, 1);
    assert!(summary.removed_files >= 2);
    assert!(!orphan.exists());
    assert!(!legacy_pl.exists());
    let updated = engine.playlist(p.id).unwrap();
    assert!(
        updated
            .cover_path
            .as_deref()
            .is_some_and(|path| CoverPaths::is_content_cover_file(std::path::Path::new(path)))
    );
}

#[test]
fn concurrent_cache_misses_share_one_library_load() {
    let env = TestEnv::new("engine-load-lock");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();
    engine.invalidate_cache();
    let loaded: Vec<_> = std::thread::scope(|scope| {
        let handles: Vec<_> = (0..8).map(|_| scope.spawn(|| engine.library().unwrap())).collect();
        handles.into_iter().map(|h| h.join().unwrap()).collect()
    });
    // Every caller got the same cached allocation: the file was parsed once.
    assert!(loaded.windows(2).all(|w| Arc::ptr_eq(&w[0], &w[1])));
}

#[test]
fn delete_albums_prunes_only_deleted_tracks_and_preserves_unmatched_backup_ids() {
    let env = TestEnv::new("engine-delete-prune");
    seed(&env);
    let engine = AzuroseEngine::new(env.app_dir.to_string_lossy().into_owned());
    engine.scan_sources(dir_request(&env), None, None).unwrap();

    let snap = engine.load_library_snapshot("name_asc".into()).unwrap();
    assert!(snap.albums.len() >= 2);
    let victim = &snap.albums[0];
    let survivor = &snap.albums[1];
    let victim_tracks = engine.get_album_detail(victim.key.clone()).unwrap().unwrap().tracks;
    let survivor_tracks = engine.get_album_detail(survivor.key.clone()).unwrap().unwrap().tracks;
    let victim_id = victim_tracks[0].id.clone();
    let survivor_id = survivor_tracks[0].id.clone();
    let foreign_backup_id = "/desktop/music/Unscanned/01.flac".to_owned();

    // Seed favorites, a playlist and play stats with:
    // 1. a track from the deleted album (must be pruned, including case-variant stats),
    // 2. a surviving track (must stay, including case-variant stats),
    // 3. an unmatched desktop-backup ID awaiting a later scan (must NOT be wiped).
    let pl = engine.create_playlist("Mix".into());
    CollectionsStore::save(&CollectionsData {
        liked: vec![victim_id.clone(), survivor_id.clone(), foreign_backup_id.clone()],
        playlists: vec![azurose_core::PlaylistData {
            id: pl.id,
            name: pl.name,
            track_ids: vec![victim_id.clone(), survivor_id.clone(), foreign_backup_id.clone()],
            ..Default::default()
        }],
        ..Default::default()
    });
    engine.invalidate_collections_cache();

    PlayStats::update(|stats| {
        stats.record_at(&victim_id.to_ascii_uppercase(), 1_000);
        stats.record_at(&survivor_id.to_ascii_uppercase(), 2_000);
        stats.record_at(&foreign_backup_id, 3_000);
    });
    engine.invalidate_stats_cache();

    assert_eq!(engine.delete_albums(vec![victim.key.clone()]).unwrap(), 1);

    let col = engine.load_collections();
    assert!(!col.liked.contains(&victim_id));
    assert!(col.liked.contains(&survivor_id));
    assert!(col.liked.contains(&foreign_backup_id));
    let pl_after = engine.playlist(pl.id).unwrap();
    assert!(!pl_after.track_ids.contains(&victim_id));
    assert!(pl_after.track_ids.contains(&survivor_id));
    assert!(pl_after.track_ids.contains(&foreign_backup_id));

    let stats = PlayStats::load_locked();
    assert!(stats.get(&victim_id).is_none());
    assert!(stats.get(&survivor_id).is_some());
    assert!(stats.get(&foreign_backup_id).is_some());
}
