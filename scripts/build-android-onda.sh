#!/usr/bin/env bash
set -euo pipefail

# Build the AIOStreams Android / Android TV APK with native IPTV + Onda Engine.
# Usage:
#   ONDA_ROOT=/path/to/Onda-Player ./scripts/build-android-onda.sh [debug|release] [--skip-ffmpeg] [--skip-native]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_TYPE="debug"
SKIP_FFMPEG=0
SKIP_NATIVE=0

for arg in "$@"; do
  case "$arg" in
    debug|release) BUILD_TYPE="$arg" ;;
    --skip-ffmpeg) SKIP_FFMPEG=1 ;;
    --skip-native) SKIP_NATIVE=1 ;;
    *)
      echo "Unknown argument: $arg" >&2
      echo "Usage: ONDA_ROOT=/path/to/Onda-Player $0 [debug|release] [--skip-ffmpeg] [--skip-native]" >&2
      exit 1
      ;;
  esac
done

: "${ONDA_ROOT:?Set ONDA_ROOT to the absolute path of your Onda-Player checkout}"

if [ ! -f "$ONDA_ROOT/android/engine/build.gradle.kts" ]; then
  echo "Invalid ONDA_ROOT: missing $ONDA_ROOT/android/engine/build.gradle.kts" >&2
  exit 1
fi

if [ "$SKIP_NATIVE" -eq 0 ]; then
  echo "==> Building Onda native libraries in $ONDA_ROOT"
  (
    cd "$ONDA_ROOT"
    if [ "$SKIP_FFMPEG" -eq 0 ]; then
      bash android/ffmpeg/build-ffmpeg-android.sh armeabi-v7a
      bash android/ffmpeg/build-ffmpeg-android.sh arm64-v8a
    fi
    bash android/scripts/build-native.sh release
  )
fi

for abi in armeabi-v7a arm64-v8a; do
  for lib in libAetherNative.so libc++_shared.so; do
    if [ ! -s "$ONDA_ROOT/android/app/src/main/jniLibs/$abi/$lib" ]; then
      echo "Missing native library: $ONDA_ROOT/android/app/src/main/jniLibs/$abi/$lib" >&2
      exit 1
    fi
  done
done

echo "==> Building standalone web app"
cd "$ROOT_DIR"
LEAVE_OUT=webgpu-player,wasm pnpm -F @aiostreams/web build:standalone

echo "==> Building Android APK ($BUILD_TYPE) with Onda Engine"
cd "$ROOT_DIR/packages/android"
if [ "$BUILD_TYPE" = "release" ]; then
  ./gradlew -PondaRoot="$ONDA_ROOT" :app:assembleRelease
  echo "Release APKs written to packages/android/app/build/outputs/apk/release/"
else
  ./gradlew -PondaRoot="$ONDA_ROOT" :app:assembleDebug
  echo "Debug APKs written to packages/android/app/build/outputs/apk/debug/"
fi
