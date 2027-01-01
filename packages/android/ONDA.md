# AIOStreams with Onda Engine & Native IPTV

This branch integrates **Onda Engine** and **Native IPTV** directly into the main AIOStreams Android / Android TV app (`MainActivity` + `packages/web` standalone UI). It links an external `Onda-Player` checkout and keeps no private Onda implementation, native libraries, tokens, or signing keys in this repository.

## What is built in

- **Unified Main App & Local-Only Mode**: Launches straight into AIOStreams (`MainActivity`) with full remote/touch UI. Users can stream native IPTV alongside their AIOStreams server under **Live TV / IPTV**, or open **Local IPTV · Onda** directly from the server picker with no remote server configured.
- **Native On-Device IPTV Engine (`packages/android/.../iptv/`)**:
  - Multiple encrypted sources stored in Android Keystore AES-256-GCM SQLite (`native-iptv.db`).
  - **M3U / M3U8 playlists** (URL or local `content://` file picker), auto-discovered `url-tvg` / `x-tvg-url`, `#EXTGRP`, `#EXTVLCOPT` User-Agent/Referer, `#KODIPROP` headers, and Kodi/TiviMate/Flussonic/Xtream catch-up templates.
  - **Xtream Codes** accounts (`player_api.php`, live categories, live streams, `xmltv.php` EPG, and timeshift catch-up URLs).
  - Streaming XMLTV `.xml` / `.xml.gz` EPG parser with channel display-name matching, per-channel guide ID overrides, favourites, channel numbers, and built-in ESPN Match Scores lookup.
- **Sports discovery** uses the same competition catalog and parsers on web and Android. The Android `iptv-sports` bridge fetches ESPN scoreboards, summaries and standings when the server endpoints are unavailable. Only live fixtures offer playback and Multiview. Team and league follows use profile-scoped browser storage.
- **Onda Engine Adapter (`OndaEngineAdapter.kt`)**:
  - Automatic (`Onda → ExoPlayer → mpv`) or manual engine selection in **Settings → Player**.
  - Configurable **Standby live reconnect** and **Live read-ahead buffer** (`4s / 8s / 15s / 30s`).
  - Fast live channel zapping (reuses healthy live `OndaPlayer` session when headers and settings match; recreates on header/mode change for credential isolation).
  - Numeric track IDs (`1..N` per type) for audio and subtitle switching, live-edge Go Live seek, `reconnecting` state reporting, and full codec/HDR/bitrate/buffer/frame/memory/recovery diagnostics.
- **Native Onda Multiview (`NativeMultiview.kt`)**:
  - Renders 2–4 concurrent native `OndaPlayer` sessions (up to 2 on 32-bit/low-RAM devices, 4 on 64-bit; falls back to Media3 ExoPlayer when built without Onda) beneath AIOStreams' transparent web overlay.
  - Supports both local native IPTV channels and server-backed Live TV channels (including streams with custom HTTP headers), with instant audio switching, per-tile retry, expand-to-fullscreen, and live Onda/Media3/reconnecting telemetry.

## Build a local Android / Android TV APK

Use JDK 21, Android SDK 37.2, the pinned Android NDK/CMake, and Rust tools listed in `packages/android/README.md`. Follow `Onda-Player`'s toolchain setup for its Swift Android SDK and FFmpeg.

Set `ONDA_ROOT` to the absolute path of your `Onda-Player` checkout (both `-PondaRoot=...` and `ONDA_ROOT` are picked up automatically by Gradle):

```sh
export ONDA_ROOT=/path/to/Onda-Player
./scripts/build-android-onda.sh debug
```

Pass `--skip-ffmpeg` or `--skip-native` if your `Onda-Player` native libraries are already built:

```sh
ONDA_ROOT=/path/to/Onda-Player ./scripts/build-android-onda.sh debug --skip-native
```

Install the matching ABI APK via ADB:

```sh
abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
adb install -r "packages/android/app/build/outputs/apk/debug/app-$abi-debug.apk"
```

Without `ONDA_ROOT` / `-PondaRoot`, Gradle builds the standard app without Onda while still including Native IPTV and Media3 ExoPlayer Multiview.

## Verification

From `packages/android`, run the standalone Kotlin checks when `kotlinc` is installed:

```sh
kotlinc app/src/main/kotlin/io/github/viren070/aiostreams/EngineOrder.kt checks/EngineOrderCheck.kt -include-runtime -d /tmp/engine-order.jar
java -jar /tmp/engine-order.jar
```

And from the repo root, run the web typecheck and test suite:

```sh
pnpm -F @aiostreams/web typecheck
node --import tsx --test packages/core/src/builtins/m3u/sports.test.ts packages/web/test/*.test.ts
```
