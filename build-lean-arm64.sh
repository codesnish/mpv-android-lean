#!/bin/bash
set -euo pipefail

# Reproducible ARM64 build & < 1 MB size-gate verifier for mpv-android lean patch.
# Run on Ubuntu/Debian Linux (x86_64) or GitHub Actions ubuntu-latest.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR/buildscripts"

if [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME" && ! -e sdk/android-sdk-linux ]]; then
    mkdir -p sdk
    ln -sv "$ANDROID_HOME" sdk/android-sdk-linux
fi

echo "==> 1/4 Downloading pinned SDK & NDK..."
IN_CI=1 ./include/download-sdk.sh

echo "==> 2/4 Building native ARM64 libraries (ffmpeg, libmpv, libchromaprint.a)..."
if [[ ! -f prefix/arm64/lib/libmpv.so || ! -f prefix/arm64/lib/libchromaprint.a ]]; then
    echo "    Cache miss: downloading native dependency sources..."
    IN_CI=1 ./include/download-deps.sh
fi
if [[ ! -f prefix/arm64/lib/libmpv.so ]]; then
    ./buildall.sh --arch arm64 mpv
else
    echo "    Using cached arm64 libmpv prefix."
fi
if [[ ! -f prefix/arm64/lib/libchromaprint.a ]]; then
    ./buildall.sh --arch arm64 -n chromaprint
else
    echo "    Using cached arm64 libchromaprint.a."
fi

echo "==> 3/4 Building ARM64 libplayer.so and assembling release APKs..."
./buildall.sh --arch arm64 -n mpv-android

cd "$ROOT_DIR"

LEAN_APK="$(find app/build/outputs/apk/lean/release -name '*arm64-v8a*.apk' | head -n 1)"
DEF_APK="$(find app/build/outputs/apk/default/release -name '*arm64-v8a*.apk' | head -n 1)"

if [[ -z "$LEAN_APK" || -z "$DEF_APK" ]]; then
    echo "ERROR: Expected arm64-v8a APKs not found." >&2
    exit 1
fi

LEAN_BYTES=$(stat -c%s "$LEAN_APK")
DEF_BYTES=$(stat -c%s "$DEF_APK")
DELTA_BYTES=$((LEAN_BYTES - DEF_BYTES))

echo "=========================================="
echo "Default ARM64 APK : $DEF_APK ($DEF_BYTES bytes)"
echo "Lean ARM64 APK    : $LEAN_APK ($LEAN_BYTES bytes)"
echo "Delta             : $DELTA_BYTES bytes"
echo "Budget            : < 1,000,000 bytes"
echo "=========================================="

if [[ -n "${GITHUB_ENV:-}" ]]; then
    echo "LEAN_APK=$LEAN_APK" >> "$GITHUB_ENV"
    echo "DEF_BYTES=$DEF_BYTES" >> "$GITHUB_ENV"
    echo "LEAN_BYTES=$LEAN_BYTES" >> "$GITHUB_ENV"
    echo "DELTA_BYTES=$DELTA_BYTES" >> "$GITHUB_ENV"
fi

if (( DELTA_BYTES >= 1000000 )); then
    echo "FAIL: APK growth ($DELTA_BYTES bytes) exceeded 1,000,000 byte budget!" >&2
    exit 1
fi

echo "PASS: Lean ARM64 APK built within size budget."
