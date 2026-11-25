#!/usr/bin/env bash
set -euo pipefail
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
CXX="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android30-clang++"
cd "$(dirname "$0")"
"$CXX" -O2 -fPIE -pie -Wall -Wextra -o vision_probe vision_probe.cpp -llog -ldl
echo "built: $(pwd)/vision_probe"
"$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf" -h vision_probe | head -12
