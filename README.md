> [!IMPORTANT]
> **This repository is archived.** Azurose for Android now lives in the
> [Okarin2507/azurose](https://github.com/Okarin2507/azurose) monorepo, under
> [`legacy/android`](https://github.com/Okarin2507/azurose/tree/main/legacy/android), while Azurose is rebuilt as a
> single Rust core + Flutter app. Existing releases stay available below; future updates are published from
> the monorepo with the same app ID and signing key, so installed apps upgrade in place.

<div align="center">

<img src="assets/azurose.png" width="104" alt="Azurose logo">

# Azurose for Android

**A native, bit-perfect local music player for Android.**

[![Version](https://img.shields.io/badge/version-1.0.0-4FD6BE?style=flat-square)](https://github.com/Okarin2507/azurose-android/releases)
[![Android](https://img.shields.io/badge/Android-9%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#requirements)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://developer.android.com/compose)
[![Rust](https://img.shields.io/badge/Rust-core-FF6B35?style=flat-square&logo=rust&logoColor=white)](rust/)
[![License](https://img.shields.io/badge/license-EUPL--1.2-6E7781?style=flat-square)](LICENSE)

Jetpack Compose and Media3 on top of a Rust core · gapless playback, parametric EQ and ReplayGain ·
a userspace USB DAC driver that bypasses Android's mixer for true bit-perfect output.

[Features](#features) · [Screenshots](#screenshots) · [Install](#install) · [Building](#building-from-source) · [Architecture](docs/ARCHITECTURE.md) · [Linux parity](docs/LINUX_PARITY.md)

</div>

---

## Highlights

- **Bit-perfect over USB.** A built-in UAC1/UAC2 driver streams to your DAC at the track's native
  sample rate and bit depth — no AudioFlinger, no resampler, no root.
- **Hi-res and DSD.** FLAC, ALAC, WAV and friends up to the DAC's limits; DSF/DFF (DSD64–DSD512)
  as native DSD, DoP, or high-quality PCM for the speaker and Bluetooth.
- **A real music library.** Fast scanning of MediaStore and picked folders, multi-disc albums,
  per-artist credits, smart playlists and an in-app tag editor.
- **The same Azurose as on the desktop.** One Material 3 Expressive look, one data format, and backups that
  move between Android and Linux.

---

## Screenshots

<p align="center">
  <img src="assets/screenshots/library.webp" width="200" alt="Library">
  <img src="assets/screenshots/now-playing.webp" width="200" alt="Now Playing">
  <img src="assets/screenshots/lyrics.webp" width="200" alt="Synced lyrics">
  <img src="assets/screenshots/equalizer.webp" width="200" alt="Parametric EQ">
  <br>
  <sub>Library · Now Playing · Synced lyrics · Parametric EQ</sub>
</p>

---

## Features

### Playback and sound

| | |
|---|---|
| **Engine** | AndroidX Media3 / ExoPlayer in a foreground media service |
| **Gapless & crossfade** | Album tracks play straight through; optional equal-power crossfade (0–12 s) |
| **Parametric EQ** | Double-precision biquads (peaking, shelf, pass), live response curve, auto preamp, presets, user profiles, AutoEQ / Equalizer APO import and export |
| **ReplayGain** | Off, track or album, with a built-in EBU R128 loudness scanner (−18 LUFS) |
| **Direct USB** | Userspace UAC1/UAC2 driver; volume and ReplayGain applied by the DAC's hardware so PCM stays untouched |
| **DSD** | `.dsf` / `.dff` up to DSD512: native DSD or DoP to capable DACs, otherwise a multi-stage FIR decimator |
| **Reliability** | Warm-up and muted rate switches, a hot standby on pause, a keep-alive against aggressive OEM power managers, pause when headphones connect or disconnect |

### Library

- Scans **MediaStore** and **folders you pick** (with write access for tag editing).
- Album grid, artists with online portraits, sortable views, instant search across albums,
  artists and tracks, multi-select album removal.
- **Tag editor** for one track or a whole album, including cover and lyrics.
- Covers from the files, or searched online (iTunes, Deezer, MusicBrainz / Cover Art Archive),
  one at a time or in batch.

### Playlists and backup

- Favorites, custom playlists with their own covers, and drag-to-reorder.
- **Smart playlists** from rules, with a live preview while you edit them.
- **Import** `.m3u` / `.m3u8`, playlist `.zip`, or a public **Spotify / YouTube Music** link (matched
  against your library).
- **Backup ZIP** with playlists, favorites, smart playlists, covers, play counts, listening history
  and settings — *merge* or *replace* on import, compatible with Azurose for Linux.

### Listening history and stats

- Every play that counts (half the track or 4 minutes) is kept as a listen, on the device only;
  turn it off any time in **Settings**.
- A **Stats** tab with listening time, top tracks, artists and albums, full history and charts by
  day, hour and weekday, for the last 4 weeks, a month, 6 months, a year or all time.
- A **monthly recap** card and a **yearly story** when a period ends.
- **Import** your history from Spotify, Apple Music, Last.fm, ListenBrainz or YouTube Music (JSON,
  CSV or the downloaded ZIP), matched against your library; **export** it as JSONL or CSV. The same
  `listens/<year>.jsonl` format as Azurose for Linux.

### Lyrics and artwork

- Synced lyrics from `.lrc` files or tags, with tap-to-seek and a gliding highlight.
- Online lyrics from LRCLIB, NetEase, KuGou and Lyrics.ovh, per track or in batch.
- Artist pictures from NetEase, TheAudioDB, fanart.tv, Discogs and Deezer, or one you pick yourself.

### Interface and system integration

- Material 3 Expressive in light and dark, colored by the playing cover; portrait and landscape
  player with a morphing play/pause control, wavy progress bar, blurred backdrop, queue and lyrics.
- Notification, lockscreen, Bluetooth controls and **Android Auto** through a media session.
- Battery-aware: animations, marquees and the backdrop glow stop when paused, in the background or
  in Battery Saver.

---

## Install

Download the APK for your device from the [latest release](https://github.com/Okarin2507/azurose-android/releases/latest):

| File | For |
|---|---|
| `azurose-arm64-v8a-release.apk` | Almost every phone and tablet (recommended) |
| `azurose-x86_64-release.apk` | x86_64 devices and emulators |
| `azurose-universal-release.apk` | Any supported device (larger) |

Each release includes `SHA256SUMS.txt` to verify the download.

### Requirements

- Android 9 (API 28) or newer, `arm64-v8a` or `x86_64`.
- For Direct USB: a USB Audio Class 1.0 or 2.0 DAC and USB host (OTG) support. Allow the USB
  permission when asked (tick *Always open* to skip the prompt next time) and exempt Azurose from
  battery optimization for uninterrupted playback.

### Upgrading from an earlier build

Azurose uses the app id `dev.okarin.azurose`. Builds published under an earlier name
(`dev.okarin.rustygrade`, `dev.okarin.retrograde`) are separate apps and cannot be upgraded in
place. To keep your data, export a **Backup ZIP** from the old app (*Playlists → Backup*), install
Azurose, import the ZIP there, then uninstall the old app.

---

## Privacy

Everything stays on your device. Online lookups — lyrics, covers, artist pictures and public
playlists — only contact the services you leave enabled in **Settings**, and only send the names
being looked up. Listening history is kept only on the device (and in backups you make), and can
be turned off. Azurose has no accounts, ads or analytics.

---

## Building from source

### Prerequisites

| Tool | Version |
|---|---|
| Rust | 1.89+ (CI uses 1.99.1) with targets `aarch64-linux-android`, `x86_64-linux-android` |
| `cargo-ndk` | 4.1.2 |
| Android SDK / NDK | compileSdk 37.2, NDK 27.3.13750724 |
| JDK | 17 |

### Commands

```bash
# Rust .so libraries + UniFFI Kotlin bindings (the same steps as the CI build-rust action):
cd rust
cargo ndk -t arm64-v8a -t x86_64 -P 28 -o ../android/app/src/main/jniLibs build -p azurose-ffi --release
cargo build -p azurose-ffi -p uniffi-bindgen
./target/debug/uniffi-bindgen generate --library ./target/debug/libazurose_ffi.so \
  --language kotlin --no-format --out-dir ../android/app/src/main/java
cd ..

cd android && ./gradlew assembleDebug   # debug APK (installs beside a release as "Azurose Dev")
```

On macOS, pass `./target/debug/libazurose_ffi.dylib` to `uniffi-bindgen` instead. Rust tests run on
the host: `cd rust && cargo test --workspace`. GitHub Actions runs the full check suite (clippy,
tests, lint, debug/release builds, R8 and signing). Local convenience scripts are intentionally not
tracked in this repository.

### Release builds

```bash
cd android
./gradlew assembleRelease -PsplitApks=true -PversionName=1.0.0 -PversionCode=1   # per-ABI APKs
./gradlew bundleRelease -PversionName=1.0.0 -PversionCode=1                      # Play Store AAB
```

Split APKs get `versionCode = base × 10 + {universal 0, x86_64 1, arm64-v8a 2}`; the AAB keeps the
base value. Signing reads `AZUROSE_KEYSTORE_PATH`, `AZUROSE_KEYSTORE_PASSWORD`,
`AZUROSE_KEY_ALIAS` and `AZUROSE_KEY_PASSWORD` (all four, otherwise the build stays unsigned).

Pushing a `v*` tag runs the release workflow: it builds and verifies signed APKs and the AAB,
archives the R8 mapping privately, and publishes the GitHub release **Azurose X.Y.Z**
(hyphenated versions such as `1.0.0-rc.1` are marked as pre-releases).

### Project layout

```text
azurose-android/
├── android/              # Kotlin app: Compose UI, Media3 service, USB DAC control, storage
├── rust/
│   ├── azurose-core/     # Library, scanner, covers, collections, smart rules, backup, lyrics,
│   │                     #   tags, PEQ, R128, DSD decoding, playlist import, Material 3 schemes
│   ├── azurose-ffi/      # UniFFI bridge: AzuroseEngine, PlayerEngine, UsbAudioDriver
│   ├── azurose-usb/      # Userspace UAC1/UAC2 driver over usbdevfs
│   └── uniffi-bindgen/   # Kotlin binding generator
├── assets/               # logo and screenshots used by this README
├── docs/                 # ARCHITECTURE.md, LINUX_PARITY.md
└── .github/              # android.yml (CI), release.yml (tagged releases), actions/build-rust
```

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for how the pieces fit together.

---

## License

Azurose is licensed under the [European Union Public Licence v1.2](LICENSE) (EUPL-1.2).
See [`NOTICE.md`](NOTICE.md) for copyright and license notices.
