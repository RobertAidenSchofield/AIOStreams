# AIOStreams with Onda Engine

This branch links an external Onda-Player checkout. It contains the integration code and no private Onda implementation, native libraries, tokens or signing keys. The adapter targets the Onda-Player Android module and AIOStreams revision 02fe7e49b8d917934e3c99035c3d3bfc8977ee1d.

## Build a local Android TV debug APK

Use JDK 21 for Onda, Android SDK 37.2, the Android NDK and the Rust tools listed in README.md. Follow Onda-Player's toolchain setup for its Swift Android SDK and FFmpeg. Use a separate checkout outside this repository. The Swift package on its own is insufficient. The wrapper under android/engine links to the shared Swift code through JNI.

Set ONDA_ROOT to the absolute path of the Onda-Player checkout. From the AIOStreams repository root, after installing the project dependencies, run the following. The FFmpeg step can be skipped if matching FFmpeg builds exist for both ARM targets.

```sh
set -eu
: "${ONDA_ROOT:?Set ONDA_ROOT to the Onda-Player checkout}"
(
  cd "$ONDA_ROOT"
  bash android/ffmpeg/build-ffmpeg-android.sh armeabi-v7a
  bash android/ffmpeg/build-ffmpeg-android.sh arm64-v8a
  bash android/scripts/build-native.sh release
)
test -s "$ONDA_ROOT/android/app/src/main/jniLibs/arm64-v8a/libAetherNative.so"
LEAVE_OUT=webgpu-player,wasm pnpm -F @aiostreams/web build:standalone
cd packages/android
./gradlew -PondaRoot="$ONDA_ROOT" :app:assembleDebug
abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')
adb install -r "app/build/outputs/apk/debug/app-$abi-debug.apk"
```

The Onda configuration targets armeabi-v7a (32-bit ARM with NEON) and arm64-v8a, on Android 9 or newer. Without the property, the standard app keeps its original targets. If the native library lacks engine symbols, the app hides Onda and uses the original players. Check the Engine setting and the statistics overlay to confirm which path actually handles a file.

## Playback behavior

Automatic tries Onda first. Onda handles its own reconnects and Media3 fallback. An unsupported format or busy decoder after that can move playback to ExoPlayer and then mpv. Network failures are reported by Onda. Manual selection fixes the engine except when adding external subtitle files, which switches the current file to ExoPlayer. The next file starts with the saved preference.

The adapter passes headers, live mode and start position, attaches Media3 video and embedded captions, and reports tracks, progress, buffering, decoder names, frame counters and recovery counts. It supports pause, seek, speed, volume, mute, aspect ratio and background transitions. Onda does not implement the host's custom audio processing, subtitle delay and full styling, Dolby Vision override, custom cache size, chapter extraction or upscaling in this adapter. Use the original engines for those options.

## Verification

From packages/android, run the standalone routing check with Kotlin installed.

```sh
kotlinc app/src/main/kotlin/io/github/viren070/aiostreams/EngineOrder.kt checks/EngineOrderCheck.kt -include-runtime -d /tmp/engine-order.jar
java -jar /tmp/engine-order.jar
```

Before release, build both configurations. On both 32-bit and 64-bit TVs test authenticated VOD and live streams, switching tracks, sidecar subtitles, seek and resume, Home and Back, live reconnect, unsupported formats, and repeated player changes. Confirm the statistics label distinguishes native Onda from its Media3 fallback. Verify native dependency packaging and licensing before redistribution.
