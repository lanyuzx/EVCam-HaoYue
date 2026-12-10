#!/usr/bin/env bash
# 编译 libevs_hook.so（aarch64，目标 API 30）。
#
# 用法：
#   ./build_evs_hook.sh
#
# 可用环境变量覆盖：
#   ANDROID_NDK_HOME   指定 NDK 根目录
#   EVS_HOOK_CXX       直接指定 clang++ 可执行文件（Windows 下需指定 .cmd）
#
# Windows（Git Bash / MSYS）示例：
#   EVS_HOOK_CXX="$LOCALAPPDATA/Android/Sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android30-clang++.cmd" \
#     ./build_evs_hook.sh
set -euo pipefail
cd "$(dirname "$0")"

if [ -n "${EVS_HOOK_CXX:-}" ]; then
    CXX="$EVS_HOOK_CXX"
else
    NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
    case "$(uname -s)" in
        Darwin) HOST=darwin-x86_64 ;;
        Linux)  HOST=linux-x86_64 ;;
        *)      HOST=windows-x86_64 ;;
    esac
    CXX="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android30-clang++"
fi

"$CXX" -shared -fPIC -O2 -Wall -Wextra -o libevs_hook.so avm_evs_hook.cpp -llog -ldl
echo "built: $(pwd)/libevs_hook.so"