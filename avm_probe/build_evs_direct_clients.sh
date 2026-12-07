#!/usr/bin/env bash
# Build the direct EVS HAL probe and daemon.
#
# Required env:
#   AOSP_ROOT : extracted AOSP header roots (libhidl, libhwbinder, libutils,
#               libcutils, liblog, libbase, libcxx, include)
#   HIDL_OUT  : output dir of `hidl-gen -L c++-headers` (EVS + base + manager)
#   EVS_LIBS  : dir containing device libs pulled from /system/lib64:
#               android.hardware.automotive.evs@1.0.so, libhidlbase.so,
#               libhidltransport.so, libutils.so, libcutils.so, libbase.so,
#               liblog.so, libvndksupport.so, libc++.so
#
# The device libs can be pulled with:
#   for f in android.hardware.automotive.evs@1.0.so libhidlbase.so \
#            libhidltransport.so libutils.so libcutils.so libbase.so \
#            liblog.so libvndksupport.so libc++.so; do
#     adb pull /system/lib64/$f "$EVS_LIBS/"
#   done
#
# See docs/EVS_HAL_CLIENT_PROBE.md for the full toolchain notes.

set -euo pipefail

NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
CXX="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android30-clang++"
HERE="$(cd "$(dirname "$0")" && pwd)"

: "${AOSP_ROOT:?set AOSP_ROOT}"
: "${HIDL_OUT:?set HIDL_OUT}"
: "${EVS_LIBS:?set EVS_LIBS}"

COMMON=(
  -std=c++17 -nostdinc++ "-I$AOSP_ROOT/libcxx/include"
  -fPIE -pie -O2 -fno-rtti -w
  "-I$HIDL_OUT"
  "-I$AOSP_ROOT/libhidl/base/include"
  "-I$AOSP_ROOT/libhidl/transport/include"
  "-I$AOSP_ROOT/libhwbinder/include"
  "-I$AOSP_ROOT/libutils/include"
  "-I$AOSP_ROOT/libcutils/include"
  "-I$AOSP_ROOT/liblog/include"
  "-I$AOSP_ROOT/include"
)

LIBS=(
  "$EVS_LIBS/android.hardware.automotive.evs@1.0.so"
  "-L$EVS_LIBS"
  -lhidlbase -lhidltransport -lutils -lcutils -lbase -llog -lvndksupport
  -lc++ -ldl -lm -nostdlib++
)

"$CXX" "${COMMON[@]}" "$HERE/evs_client_probe.cpp" "${LIBS[@]}" \
  -o "$HERE/evs_client_probe"
"$CXX" "${COMMON[@]}" "$HERE/evs_camera_daemon.cpp" "${LIBS[@]}" \
  -o "$HERE/evs_camera_daemon"

echo "built: $HERE/evs_client_probe"
echo "built: $HERE/evs_camera_daemon"
