#!/usr/bin/env bash
# Build ScarletNX Android native libraries (.so) and SDL Java bindings into a stage directory.
#
# Usage:
#   scripts/build-native.sh [OUT_DIR] [ABI] [-- extra cmake args]
#
# Environment:
#   ANDROID_NDK_ROOT  Path to Android NDK (auto-detected under ANDROID_HOME/ndk if unset)
#   ANDROID_API       Android API level (default: 24)
#   SNX_LTO           Enable ThinLTO (ON/OFF, default: OFF)
set -euo pipefail

ROOT_DIR=$(cd "$(dirname "$0")/.." && pwd)
SRC_DIR="$ROOT_DIR/ScarletNX"
OUT_DIR=${1:-"$ROOT_DIR/build/native"}
ABI=${2:-"arm64-v8a"}
shift $(($# >= 2 ? 2 : $#))
if [ "${1:-}" = "--" ]; then
  shift
fi

if [ ! -f "$SRC_DIR/CMakeLists.txt" ]; then
  echo "[ERROR] ScarletNX submodule not found at $SRC_DIR. Run: git submodule update --init --recursive" >&2
  exit 1
fi

NDK_DIR=${ANDROID_NDK_ROOT:-$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)}
if [ -z "$NDK_DIR" ] || [ ! -f "$NDK_DIR/build/cmake/android.toolchain.cmake" ]; then
  echo "[ERROR] Android NDK not found. Set ANDROID_NDK_ROOT or install NDK under ANDROID_HOME/ndk." >&2
  exit 1
fi

API=${ANDROID_API:-24}
LTO=${SNX_LTO:-OFF}
BUILD_DIR="$OUT_DIR/$ABI"
STAGE_DIR="$OUT_DIR/stage"
JOBS=$(getconf _NPROCESSORS_ONLN 2>/dev/null || nproc 2>/dev/null || echo 4)

CMAKE_EXTRA=()
if command -v ccache >/dev/null 2>&1; then
  CMAKE_EXTRA+=(-DCMAKE_C_COMPILER_LAUNCHER=ccache -DCMAKE_CXX_COMPILER_LAUNCHER=ccache)
fi

echo "[1/3] Configuring ScarletNX ($ABI, android-$API)..."
cmake -S "$SRC_DIR" -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK_DIR/build/cmake/android.toolchain.cmake" \
  -DCMAKE_BUILD_TYPE=RelWithDebInfo \
  -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM="android-$API" \
  -DSNX_DEPLOY=OFF \
  -DSNX_BUILD_GNUABI=OFF \
  -DBUILD_TESTING=OFF \
  -DSNX_LTO="$LTO" \
  "${CMAKE_EXTRA[@]}" \
  "$@"

echo "[2/3] Building ScarletNX native libraries..."
cmake --build "$BUILD_DIR" --parallel "$JOBS"

echo "[3/3] Installing into $STAGE_DIR..."
cmake --install "$BUILD_DIR" --prefix "$STAGE_DIR" --strip

echo "[OK] Stage ready at: $STAGE_DIR"
