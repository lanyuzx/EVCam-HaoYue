#!/usr/bin/env bash
# Build mock_evsource with the NDK clang. No HIDL/AOSP deps needed:
# unlike evs_camera_daemon, this is a plain libc/pthread program, so a single
# compile line works on any NDK install.
#
# Usage:
#   ./build_mock_evsource.sh [arm64|x86_64]      # default arm64
#
# Env:
#   ANDROID_NDK_HOME : NDK root (fallback $HOME/Library/Android/sdk/ndk/28.2.13676358)

set -euo pipefail

NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
ABI="${1:-arm64}"

case "$ABI" in
  arm64)   TRIPLE=aarch64-linux-android30 ;;
  x86_64)  TRIPLE=x86_64-linux-android30 ;;
  *) echo "unknown abi: $ABI (use arm64|x86_64)"; exit 1 ;;
esac

case "$(uname -s)" in
  Darwin*)  HOST=darwin-x86_64 ;;
  Linux*)   HOST=linux-x86_64 ;;
  MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64 ;;
  *) echo "unknown host: $(uname -s)"; exit 1 ;;
esac

CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/$TRIPLE-clang"
HERE="$(cd "$(dirname "$0")" && pwd)"

"$CC" -std=c11 -O2 -Wall -Wextra -fPIE -pie \
  "$HERE/mock_evsource.c" \
  -o "$HERE/mock_evsource.$ABI" \
  -llog

echo "built: $HERE/mock_evsource.$ABI"
