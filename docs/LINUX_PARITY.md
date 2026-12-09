# Feature parity: Android ↔ Linux

Reference points: **Azurose for Android 1.0.0** (this repository) and **Azurose 1.0.0 for Linux**
(`Okarin2507/azurose`, commit `efe02d8`). Last reviewed 2026-12-09.

This file tracks what differs between the two builds. Finished work is not listed here; the
architecture is described in [`ARCHITECTURE.md`](ARCHITECTURE.md).

---

## Parity matrix

| Area | Linux | Android | Status |
|---|---|---|---|
| Gapless playback, crossfade 0–12 s | libmpv, second engine | ExoPlayer window, two players | ✅ Same |
| Parametric EQ (APO / AutoEQ import & export, presets, user profiles) | mpv `af` chain | `ParametricEqAudioProcessor` | ✅ Same math (`azurose-core::peq`) |
| ReplayGain playback (off / track / album) | mpv, or DAC hardware in direct mode | processors / `ExoPlayer.volume`, or DAC Feature Unit in Direct USB | ✅ Same |
| ReplayGain analysis | external `rsgain`, writes tags | in-process R128, stored in `library.json` | ⚠️ Different storage (see backlog) |
| Bit-perfect output | direct ALSA `hw:` + PipeWire bridge | userspace UAC1/UAC2 driver | ✅ Platform-specific |
| DSD (`.dsf` / `.dff`) | — (not scanned) | native DSD, DoP or PCM decimation | ❌ Linux backlog |
| Library scan, multi-disc, compilations, multi-artist credits | ✓ | ✓ | ✅ Same core logic |
| Folder watching | `notify`, 4 s debounce | manual rescan / scan on startup | ❌ Backlog |
| Favorites, playlists, playlist covers, drag reorder | ✓ | ✓ | ✅ Same |
| Smart playlists | ✓ | ✓ (live preview) | ✅ Same rules |
| M3U / M3U8, single-playlist ZIP, backup ZIP (merge / replace) | ✓ | ✓ | ✅ Compatible both ways |
| Public Spotify / YouTube Music playlist import | ✓ | ✓ | ✅ Same parser and matcher |
| Tag editor (track / album, cover, lyrics) | ✓ | ✓ (write requests, SAF) | ✅ Same |
| Synced lyrics, online lyrics (LRCLIB, NetEase, KuGou, Lyrics.ovh), batch fetch | ✓ | ✓ | ✅ Same |
| Online album covers | iTunes, Deezer, MusicBrainz/CAA, **Discogs** | iTunes, Deezer, MusicBrainz/CAA | ⚠️ Discogs missing on Android |
| Artist pictures (5 services, custom pictures, 30-day misses) | ✓ | ✓ | ✅ Same order and storage |
| Material 3 theme from the playing cover | ✓ | ✓ | ✅ Shared `ui_scheme.rs`, M3 Expressive UI & motion |
| Play counts | ✓ | ✓ | ✅ Same `native-stats.json` |
| Listening history, Stats page, monthly/yearly recaps | ✓ | ✓ (Stats tab, recap card / story) | ✅ Same `listens/<year>.jsonl` and recap math |
| History import (Spotify, Apple Music, Last.fm, ListenBrainz, YouTube Music) / export | ✓ | ✓ (SAF, export ZIPs unpacked) | ✅ Same importers; history travels in the backup ZIP |

---

## Backlog

1. **Folder watching.** A `ContentObserver` on MediaStore (and a rescan of changed SAF trees) is
   the native equivalent of the desktop watcher.
2. **Discogs album covers.** Add the Discogs provider (user token) to `OnlineArtworkLookup`; the
   token setting already exists for artist pictures.
3. **DSD on Linux.** The desktop scanner does not index `.dsf` / `.dff`. mpv can decode them; the
   scanner needs the extensions plus `dsd_file`-style probing for tags, and direct ALSA output
   would need DoP or native DSD to stay bit-perfect.
4. **ReplayGain storage.** Android stores scan results only in `library.json`; Linux writes
   ReplayGain 2.0 tags into the files. Decide whether Android should also write tags (through
   `TagFileWriter`) so results survive a rescan and travel with the files.

---

## Platform-specific by design

- **Linux only:** keyboard shortcuts, mini player, system tray, MPRIS, Discord Rich Presence,
  GPU policy, PipeWire bridge, drag-and-drop onto the window.
- **Android only:** `MediaLibraryService` (notification, lockscreen, Bluetooth, Android Auto),
  Storage Access Framework folders, the userspace USB DAC driver and its keep-alive, DSD
  playback, battery-aware animation gating.
