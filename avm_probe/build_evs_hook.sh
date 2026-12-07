#!/usr/bin/env bash
set -euo pipefail
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
CXX="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android30-clang++"
cd "$(dirname "$0")"
"$CXX" -shared -fPIC -O2 -Wall -Wextra -o libevs_hook.so avm_evs_hook.cpp -llog -ldl
echo "built: $(pwd)/libevs_hook.so"
