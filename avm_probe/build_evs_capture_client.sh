#!/usr/bin/env bash
# Build evs_capture_client with the NDK clang. No HIDL/AOSP deps.
set -euo pipefail

NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
ABI="${1:-arm64}"

case "$ABI" in
  arm64)   TRIPLE=aarch64-linux-android30 ;;
  x86_64)  TRIPLE=x86_64-linux-android30 ;;
  *) echo "unknown abi: $ABI (use arm64|x86_64)" >&2; exit 1 ;;
esac

case "$(uname -s)" in
  Darwin*)  HOST=darwin-x86_64 ;;
  Linux*)   HOST=linux-x86_64 ;;
  MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64 ;;
  *) echo "unknown host: $(uname -s)" >&2; exit 1 ;;
esac

CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/$TRIPLE-clang"
HERE="$(cd "$(dirname "$0")" && pwd)"

"$CC" -std=c11 -O2 -Wall -Wextra -fPIE -pie \
  "$HERE/evs_capture_client.c" \
  -o "$HERE/evs_capture_client.$ABI" \
  -llog

echo "built: $HERE/evs_capture_client.$ABI"
