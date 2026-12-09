# Azurose for Android — Architecture

> Scope: Azurose for Android 1.0.0 (`dev.okarin.azurose`). Update this document in the same change
> as any edit to module boundaries, the Kotlin ↔ Rust surface, the playback pipeline or stored data.
> Feature parity with the Linux build is tracked in [`LINUX_PARITY.md`](LINUX_PARITY.md).

---

## 1. Overview

Azurose for Android is a Kotlin / Jetpack Compose app on top of a Rust core. Kotlin owns the
Android-facing parts (UI, Media3 playback, storage permissions, network I/O); Rust owns the music
library, collections, the play queue, settings, DSP math, DSD decoding and the USB audio driver.

```text
┌──────────────────────────── android/app (Kotlin) ────────────────────────────┐
│  MainActivity ─► AzuroseShell (Compose)          AzuroseMediaService          │
│    ViewModels: Library/Collections/Stats/TagEditor MediaLibrarySession        │
│    ui/screens, ui/components, ui/player            PlaybackCoordinator        │
│    storage/ (MediaStore, SAF, online lookups)       ExoPlayer ×2 (crossfade)  │
│                     │                               UsbDirectAudioSink, DSD   │
│                     ▼  UniFFI (JNA)                        │                  │
└─────────────────────┼──────────────────────────────────────┼──────────────────┘
                      ▼                                      ▼
┌────────────────────────────── rust/ (Cargo workspace) ────────────────────────┐
│  azurose-ffi   AzuroseEngine · PlayerEngine · UsbAudioDriver · pure helpers    │
│  azurose-core  library, scanner, covers, collections, smart, backup, settings, │
│                stats, listens, lyrics, tags, PEQ, R128, DSD, playlist import,  │
│                ui_scheme                                                       │
│  azurose-usb   userspace UAC1/UAC2 driver over usbdevfs                        │
└────────────────────────────────────────────────────────────────────────────────┘
```

| Module | Responsibility |
|---|---|
| `android/app` | Compose UI, Media3 service and players, audio processors, USB DAC control, MediaStore/SAF access, permissions, HTTP for online lookups. |
| `rust/azurose-core` | Pure library logic; no Android types, no HTTP. Stores data under the app dir set at startup (`Context.filesDir`). |
| `rust/azurose-ffi` | The UniFFI surface (`cdylib` `libazurose_ffi.so`); namespace `azurose_ffi`. Coarse-grained by design. |
| `rust/azurose-usb` | Bit-perfect USB Audio Class 1.0/2.0 streaming over `usbdevfs`: descriptors, clock control, isochronous URBs, feedback, DoP/native DSD. |
| `rust/uniffi-bindgen` | Local UniFFI Kotlin binding generator (used by the CI build-rust action and local builds). |

---

## 2. Process and threading

| Component | Thread / lifetime |
|---|---|
| `AzuroseApp` | Creates one `AzuroseEngine(filesDir)` and one `PlayerEngine(engine)` lazily; warms them up on a background thread at process start; sweeps stale temp files (> 24 h). |
| `MainActivity` | Reads the cached color scheme (`ThemePrefs`) so frame 1 has the right polarity, then sets `AzuroseShell`. |
| Compose | Main thread. Engine calls are blocking FFI calls: screens run them through `UiEnv.io`, never in composition. |
| `AzuroseMediaService` | Foreground `MediaLibraryService` (type `mediaPlayback`). Owns the players and `PlaybackCoordinator`; a single-thread executor runs disk/FFI work in order. |
| `PlaybackCoordinator` | Main thread only. |
| USB | `UsbDacController` has a serial executor for EP0 control transfers (volume, ReplayGain, rate); `azurose-usb` runs a real-time isochronous thread fed by a lock-free SPSC ring. |
| Scans | Blocking Rust scan on a worker thread; progress via the `ScanProgressListener` callback. |
| `StatsViewModel` | Recap summaries, imports, exports and clears run on `Dispatchers.IO`, one data task at a time; the selected period's summary survives rotation. Whether a recap is due is checked on every resume. |
| Listening history | One Rust worker thread (`azurose-listens`, `listens::ListenHistory`) owns every write to `listens/` in order: appends, imports, clears, backup merges. Readers take an `Arc` snapshot. The UI and the media service share the same `AzuroseEngine`, so there is one writer per process. |

---

## 3. Kotlin ↔ Rust surface (`rust/azurose-ffi`)

Compose never crosses the FFI per row: every call returns a whole, already sorted/filtered
snapshot (`dto.rs`).

| Object / module | Covers |
|---|---|
| `AzuroseEngine` (`engine/`) | Library snapshot and details, search, scanning (`scan_sources`, `cancel_scan`), album deletion, cover dedup, collections, settings, stats. Opens SAF documents through the Kotlin `UriOpener` callback. |
| `PlayerEngine` (`player.rs`) | The play queue (order, library-wide shuffle, hand-queued line, repeat), play counting, listen recording, session save/restore. Returns `PlayerState` after every call. |
| `collections_api.rs` | Playlists, favorites, smart playlists (live preview), cover palettes. Every write is a locked read-modify-write of `native-collections.json`, so the UI and the service never lose each other's edits. |
| `backup_api.rs` | Backup ZIP export/import (merge / replace, incl. listening history), single-playlist ZIP, M3U/M3U8. |
| `listens_api.rs` | Listening history: one `RecapSummaryDto` per period (overview, top lists, charts, recent listens), history info, import (Spotify, Apple Music, Last.fm, ListenBrainz, YouTube Music; matched to the library), JSONL/CSV export, clear (all or by source), recap due / seen. |
| `appearance_api.rs` | Material 3 scheme for a cover accent, theme settings, artist-picture store. |
| `artist_api.rs` | Multi-artist credit splitting and artist-page resolution. |
| `artwork_api.rs` | Applying online covers, clearing stale cover caches, tiny blurred backdrops for Android < 12. |
| `lyrics_api.rs` | Lyrics: online cache → sidecar `.lrc` → embedded tag. |
| `tags_api.rs` | Tag (and cover/lyrics) writing into a temp copy that Kotlin writes back. |
| `replay_gain_api.rs` | Streaming EBU R128 analyzer and ReplayGain persistence. |
| `audio_fx.rs` | PEQ coefficients/curves/APO text, equal-power crossfade gains, ReplayGain factor/dB. |
| `dsd_api.rs` | Streaming DSD → PCM decimator. |
| `playlist_import_api.rs` | Spotify / YouTube Music URL parsing, response parsers, fuzzy matching (Kotlin does the HTTP). |
| `usb_audio.rs` | `UsbAudioDriver`: `UsbDeviceControl` (EP0, descriptors) and `UsbStreamControl` (ring, iso thread). |

Generated bindings (`android/app/src/main/java/uniffi/`) and `jniLibs/` are build outputs and are
not committed. The generated Kotlin loads the library through JNA.

---

## 4. UI layer (`android/app/src/main/kotlin/dev/okarin/azurose/ui`)

- **Shell** (`AzuroseShell.kt`): bottom navigation with five tabs — Library, Playlists, Search,
  Stats, Settings (Stats only while "Track listening history" is on) — plus a stack of routes per tab (`ui/nav/Nav.kt`: Album, Artist, Playlist,
  SmartEditor, TagEditor). Selecting a tab resets its stack. The mini bar and the full-screen
  player (`NowPlayingScreen`) sit above the tabs. The recap overlay (`ui/stats/Recap.kt`: the
  card of a finished month, the slide story of a year) opens on top once per finished period.
- **State:** `LibraryViewModel`, `CollectionsViewModel`, `StatsViewModel`, `TagEditorViewModel` hold screen state
  across configuration changes. `UiEnv` (one composition local) gives screens the engine,
  view models, navigation, scan actions and an `io` runner. `Locals.kt` provides the playing
  track id, favorites and playing state once, so list rows don't each collect them.
- **Playback state** comes from `PlaybackHub` (StateFlows written by the service). Commands go the
  other way through `PlaybackClient` (`MediaController` + custom session commands), never
  through the hub.
- **Theme** (`ui/theme/`): Material 3 Expressive (`MaterialExpressiveTheme` + `MotionScheme.expressive()`).
  `ThemeResolver` turns the color-scheme setting (System / Dark / Light) and the playing cover's
  accent into matching chrome and `OverArtwork` Material 3 `ColorScheme`s via the Rust
  `ui_scheme` (Tonal Spot), cross-fading scheme changes over 400 ms (`Motion.ThemeFadeMs`) while
  ambient glow and UI transitions use `MaterialTheme.motionScheme`.
  `Tokens` holds the 4 dp spacing grid, unified icon/thumbnail dimensions and backdrop alpha levels;
  `Theme` defines `AzuroseTypography` (with `.tabular()` / `MonoStyle`) and `AzuroseShapes`;
  `Motion` defines `SnapMotionScheme` for reduced motion. Icons are Material Symbols Rounded
  (`ui/icons/AppIcons.kt`).
- **Motion** (`ui/motion/`): unified around `MaterialTheme.motionScheme` (spatial springs for
  movement/sizing, effect springs for opacity/color) and `SnapMotionScheme` when
  `LocalMotionEnabled` is false (Battery Saver or system animations disabled). Includes
  once-per-screen entrance cascades, pulse indicator, tab/route/player transitions and M3
  Expressive wavy progress/loading indicators. Marquees, wavy seek-bar phase animation, AGSL
  backdrop glow (Android 13+) and lyric polling stop when paused, backgrounded or obscured.
- **Stats** (`ui/stats/`): `StatsScreen` (period `FilterChip`s with a month / year stepper, sections
  Overview / Tracks / Artists / Albums / History), plain Canvas bar charts (`StatsCharts.kt`: no
  track behind the bars, tick labels allowed to overflow into blank slots, spring growth via
  `MotionScheme`), `StatsFormat` for numbers and dates, and the recaps (`Recap.kt`). The result
  of an import, export or clear shows directly above the "Your history" panel the user acted from;
  the top of the list only carries it when that panel is not shown. Destructive actions among
  outlined buttons use `DangerOutlinedButton`; `DangerButton` (filled `errorContainer`) is used for
  primary destructive actions.
- **Player** (`ui/player/`): vertical sheet open/dismiss transition (`MotionScheme`) with interactive
  drag-down dismissal on the header bar, morphing `PlayPauseButton` (`FilledIconToggleButton`
  circle-to-squircle shape), Material 3 wavy `SeekBar` that flattens when paused or scrubbing,
  floating card `MiniBar`, blurred cover backdrop (live blur on 12+, pre-blurred image from Rust on
  9–11), queue with long-press drag reorder, synced lyrics with a gliding highlight, and the
  volume/EQ sheet. The full PEQ editor is in Settings → Equalizer (`PeqPanel.kt`).

---

## 5. Playback pipeline (`media/`)

```text
UI ─PlaybackClient─► MediaController ─► AzuroseMediaService ─► AzurosePlayer (session player)
                                                                   │ skip / shuffle / repeat
                                                                   ▼
                                    PlayerEngine (Rust queue) ◄─ PlaybackCoordinator ─► PlaybackHub ─► UI
                                                                   │ WindowReconciler
                                                                   ▼
                                       ExoPlayer [previous, current, next]  (+ spare for crossfade)
                                         renderers: MediaCodec audio, DsdPcmAudioRenderer
                                         processors: ParametricEq, ReplayGain   │ sink
                                                       AudioTrack ◄─────────────┤
                                                       UsbDirectAudioSink ◄─────┘ (Direct USB)
```

- **Rust owns the queue.** ExoPlayer only holds a three-item window, enough for gapless playback
  and for lockscreen/Bluetooth previous/next. After every Rust call `WindowReconciler` edits the
  window with as few changes as possible and never touches the playing item. `mediaId` is the
  track's `file_path`, which Rust matches when ExoPlayer advances by itself.
- **Session:** `AzurosePlayer` forwards everything to ExoPlayer except skip, shuffle and repeat,
  which go to the coordinator; reported shuffle/repeat state comes from Rust. The
  `MediaLibrarySession` serves the notification, lockscreen, Bluetooth (AVRCP) and Android Auto.
  `CoverProvider` exposes `filesDir/covers` read-only as `content://` URIs for other processes.
- **Crossfade:** `CrossfadeFsm` runs two ExoPlayers with equal-power gains (0–12 s); the spare
  becomes the main player when the fade ends. Sequential album tracks stay gapless.
- **DSP:** `ParametricEqAudioProcessor` (double-precision TDF-II biquads, coefficients matching
  `azurose-core::peq`) and `ReplayGainAudioProcessor` (boosts only; attenuation goes through
  `ExoPlayer.volume` so it lands exactly at the track boundary). Processors are per player.
- **DSD:** `DsfExtractor` / `DffExtractor` expose `.dsf` / `.dff` as a DSD format. A sink that
  accepts DSD (Direct USB, native or DoP) keeps it bit-exact; otherwise `DsdPcmAudioRenderer`
  decodes it to 32-bit PCM with the Rust multi-stage FIR decimator (`dsd_pcm.rs`).
- **Route changes:** `AudioRouteWatcher` pauses playback when a headphone-class output connects
  or disconnects, instead of moving audio to the new route.

### Direct USB (`UsbDacController`, `UsbDirectAudioSink`, `rust/azurose-usb`)

1. The manifest's `USB_DEVICE_ATTACHED` filter targets the invisible `UsbAttachActivity`, so
   Android can remember the USB permission ("Always open").
2. `UsbDacController` opens the device, claims the AudioControl/AudioStreaming interfaces and
   hands the `usbdevfs` fd plus raw descriptors to `UsbAudioDriver`.
3. `azurose-usb` parses UAC1/UAC2 descriptors, switches the DAC clock to the track's exact rate,
   packs PCM bit-for-bit (S16/S24_3/S32, MSB-aligned) and streams multi-URB isochronous
   transfers with asynchronous feedback (median-filtered), learning the host controller's queue
   limit instead of dropping audio.
4. Volume and ReplayGain go to the DAC's hardware Feature Unit when present
   (`effective_db = user_db + replay_gain_db`), so PCM stays bit-perfect; the session switches to
   `PLAYBACK_TYPE_REMOTE` so the phone's volume keys drive it.
5. Start-of-track protection: warm-up silence, a muted DAC while the rate changes, silence (not a
   stopped bus) while waiting for audio, a 60 s hot standby on pause, seeks that keep the stream
   running. DSD silence is the `0x69` idle pattern.
6. `UsbKeepAlive` plays an inaudible `AudioTrack` heartbeat (AudioFlinger otherwise sees no
   active music and OEM power managers freeze the app); `BatteryOptimization` guides the user to
   exempt the app.

DSD preference (`AndroidUsbDsdMode`): native when available, native only, DoP, or always PCM.

---

## 6. Library and storage (`storage/`, `azurose-core/scanner`)

- **Sources:** MediaStore audio (real paths, `READ_MEDIA_AUDIO` on 33+) and SAF trees picked with
  read + write persisted grants. `SafSource` returns `null` for unreadable trees so their tracks
  are not mistaken for deleted ones. SAF documents get a path-shaped identity (`SafPaths`).
- **Scan:** `LibraryScanner` gathers sources and runs one Rust scan: discovery → metadata (lofty;
  DSF/DFF via `dsd_file` probing) → album grouping → covers (thumb + full, full capped at
  720 px) → prune of missing tracks under readable roots.
- **Tag editing:** Rust cannot open shared files for writing, so `TagFileWriter` copies each file
  to a temp file, edits it there (`edit_tags_in_file`) and writes it back through
  `SafeRewrite` (original restored on failure). API 30+ asks once per batch with
  `createWriteRequest`; the session survives rotation.
- **ReplayGain scan:** `ReplayGainScanner` decodes with `MediaExtractor` + `MediaCodec` and feeds
  PCM to the Rust R128 analyzer (`r128.rs`, BS.1770-4, −18 LUFS); results go into
  `library.json`.
- **Online lookups** (Kotlin HTTP, ported from the Linux build; shared helpers in
  `LookupNormalize.kt`):
  - lyrics — LRCLIB, NetEase, KuGou, Lyrics.ovh (`OnlineLyricsLookup`), cached in `lyrics_cache/`;
  - album covers — iTunes (incl. the JP store for CJK), Deezer, MusicBrainz + Cover Art Archive
    (`OnlineArtworkLookup`);
  - artist pictures — NetEase → TheAudioDB → fanart.tv → Discogs → Deezer
    (`ArtistPictureLookup`, `ArtistPictureManager`: 2 workers, on-screen priority, 3-error
    backoff, 30-day `misses.json`), custom pictures never overwritten;
  - public Spotify / YouTube Music playlists (`RemotePlaylistImport`; parsing and matching in Rust).
- **Listening history** (`StatsViewModel`, `ui/stats/`, `ListenImportFiles`, `ListenArtCache`):
  the Stats tab (period picker, overview, top tracks / artists / albums, history, Canvas charts)
  and the recaps. A listen is recorded when the play counts (half the track or 4 min), with the
  heard time, when the track changes or playback stops; a counted, unfinished listen is
  checkpointed to `listens/pending.json` on every session save, so a crash loses nothing. Import
  copies SAF documents (and unpacks export ZIPs) to the cache before one FFI call. Covers of items
  outside the library come from the enabled online artwork providers into `listen_art/`.
- **Backup** (`BackupArchive.kt`, `backup/`): ZIP with collections, stats, listening history,
  settings and playlist covers; **merge** (add new, keep higher play counts; listens go through
  the import de-duplication: same source and song within 1 s, across sources one-to-one within
  5 min) or **replace**. Entry-count, per-file,
  total and ratio limits; path-traversal cover names rejected; track ids remapped to the local
  library. Device-local settings keys are never overwritten by a backup from another device.

---

## 7. Stored data (`Context.filesDir`)

| Path | Contents |
|---|---|
| `library.json` | Tracks and albums (incl. ReplayGain results) |
| `native-collections.json` | Favorites, playlists, smart playlists |
| `native-settings.json` | Settings (PascalCase). Android-only keys: `AndroidSafTrees`, `AndroidUseMediaStore`, `AndroidUsbBitPerfect`, `AndroidUsbDsdMode`, `AndroidUsbWarmupMs`, `AndroidUsbKeepAlive`, `AndroidBackupSourceRoots`. Shared with desktop: `ListeningStats`, `RecapPopups`, `RecapSeenMonth`, `RecapSeenYear`. Desktop-only keys round-trip untouched. |
| `native-stats.json` | Play counts and last plays |
| `listens/` | Listening history: `<year>.jsonl` (one listen per line, same fields as desktop), `pending.json` (crash checkpoint of the listen in progress) |
| `listen_art/` | Online covers of history items outside the library (`l_<hash>.*`, `misses.json`) |
| `native-session.json`, `native-queue.json`, `native-queue-original.json` | Restored queue and position |
| `covers/` | Album and playlist covers (and blur caches) |
| `artists/` | `a_<hash>.jpg`, `c_<hash>.jpg`, `misses.json` |
| `lyrics_cache/` | Online-fetched lyrics |
| `native-error.log` | Unexpected errors |

Writes are crash-safe (`fsutil::write_atomic` with a one-generation `.bak`). File names and
formats match the desktop build's `~/.azurose`, so a backup moves between the two.

---

## 8. Contracts shared with Azurose for Linux

| Contract | Detail |
|---|---|
| `rust/azurose-core/src/ui_scheme.rs` | Identical in both repositories, with the same golden test: one seed gives one scheme everywhere. Change both together. |
| Backup ZIP | `native-collections.json`, `native-stats.json`, `native-settings.json`, `listens/<year>.jsonl` (≤ 32 MiB each, 128 MiB and 200 files in total), playlist covers `covers/native_pl_*` or `covers/c_<24-hex>.*`. Desktop backups may also carry their album-cover cache, which is skipped. Replace mode replaces the history only when the backup has one. |
| Listening history | `listens/<year>.jsonl` lines and the importers / recap math in `azurose-core::listens` match the desktop module. |
| Settings keys | PascalCase; unknown keys preserved. Don't rename. |
| Cover cache names | `CoverPaths::hash_name` (UTF-16 code-unit hash) — existing caches depend on it. |
| Artist pictures | Same file names, crop (square, ≤ 600 px, face-biased) and lookup order. |
| Fallback strings | `UNKNOWN_ARTIST` / `UNKNOWN_ALBUM` / `VARIOUS_ARTISTS` are stored data; smart rules compare them. |

---

## 9. Build and release

| Piece | Detail |
|---|---|
| Toolchains | Rust ≥ 1.89 (CI pins 1.99.1) with `aarch64-linux-android` and `x86_64-linux-android`, `cargo-ndk` 4.1.2; NDK 27.3.13750724; JDK 17; AGP 9.5, Kotlin 2.4, Compose BOM 2026.11, Media3 1.11 |
| SDK levels | `minSdk 28`, `targetSdk 35`, `compileSdk 37.2` |
| ABIs | `arm64-v8a`, `x86_64` |
| Rust release profile | `opt-level "s"`, thin LTO; `azurose-core` and `azurose-usb` at `opt-level 3` |
| `.github/actions/build-rust/action.yml` | cargo-ndk → `jniLibs/<abi>/libazurose_ffi.so`, then host build + `uniffi-bindgen` (library mode) → `java/uniffi/` |
| `.github/workflows/android.yml` | clippy + Rust tests; Rust cross-build; `assembleDebug`, `assembleRelease -PsplitApks=true`, `lintDebug`; APK artifacts |
| `.github/workflows/release.yml` | on `v*` tags: signed split APKs + AAB, checksums, R8 mapping as a private artifact, GitHub release `Azurose X.Y.Z` (hyphenated versions → pre-release) |

**Versioning.** `-PversionName` / `-PversionCode`. With `-PsplitApks=true` each APK gets
`base × 10 + {universal 0, x86_64 1, arm64-v8a 2}`; the AAB keeps the base code. Debug builds use
`applicationIdSuffix ".dev"` so they install beside a release.

A local release that must update a CI-built install needs a base above the last CI run number
(CI passes the run number as the base): e.g. if a CI build used run 18 (`182` on arm64), build
locally with `-PversionCode=19` (`192`).

**Signing.** `AZUROSE_KEYSTORE_PATH`, `AZUROSE_KEYSTORE_PASSWORD`, `AZUROSE_KEY_ALIAS`,
`AZUROSE_KEY_PASSWORD` (all four, or the build stays unsigned). CI reads the matching
`ANDROID_KEYSTORE_*` secrets. The fanart.tv project key is injected at compile time as
`AZUROSE_FANART_KEY`.

---

## 10. Invariants

- Never call the engine from composition or the main thread: use `UiEnv.io` or a view model.
- Rust owns the queue; Kotlin players hold only the `[previous, current, next]` window.
- All collection writes go through the locked read-modify-write helpers in `azurose-ffi`.
- Never report "everything is gone": an unreadable MediaStore query or SAF tree is left out of a
  scan, not treated as deleted.
- Direct USB stays bit-perfect: no PEQ, software ReplayGain or resampling on that path.
- Every write to `listens/` goes through the `ListenHistory` worker (appends, imports, clears,
  backup merges); never write those files directly.
- Keep the on-disk formats and backup entry names compatible with the Linux build.
- Release titles are `Azurose X.Y.Z`.
