#!/usr/bin/env bash
set -euo pipefail
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
CC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android30-clang"
cd "$(dirname "$0")"
"$CC" -O2 -Wall -o hook_reader hook_reader.c
echo "built: $(pwd)/hook_reader"
