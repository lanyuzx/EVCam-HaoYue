#!/usr/bin/env bash
# Deploy EVCam EVS recording on another VX11_A3 / Haoyue L.
#
# Usage:
#   ./tools/deploy_haoyue.sh [APK] [--serial <serial>] [--reboot]
#
# What it does:
#   1. installs the APK
#   2. launches it once so it generates its local ADB key
#   3. adb root, appends the app key to /data/misc/adb/adb_keys
#   4. sets persist.adb.tcp.port=5555
#   5. optionally reboots and verifies daemon/recording
#
# If you are on Wi-Fi ADB, prefer --reboot (adbd restart can drop 5555).

set -euo pipefail

APK="${1:-EVCam-evsrec-v1.7.3-20261114-release.apk}"
shift || true
SERIAL=""
REBOOT=0
while [ $# -gt 0 ]; do
  case "$1" in
    --serial) SERIAL="${2:-}"; shift 2 ;;
    --reboot) REBOOT=1; shift ;;
    *) echo "unknown arg: $1"; exit 2 ;;
  esac
done

ADB=(adb)
if [ -n "$SERIAL" ]; then
  ADB=(adb -s "$SERIAL")
fi

echo "== check device =="
"${ADB[@]}" get-state
APK_DIR="$(cd "$(dirname "$APK")" && pwd)"
APK="$APK_DIR/$(basename "$APK")"
[ -f "$APK" ] || { echo "APK not found: $APK"; exit 1; }

echo "== install =="
if ! "${ADB[@]}" install -r -d "$APK"; then
  echo "install failed. If it is a signature conflict:"
  echo "  ${ADB[*]} uninstall com.kooo.evcam"
  echo "  ${ADB[*]} install -d \"$APK\""
  exit 1
fi

echo "== launch once to generate key =="
"${ADB[@]}" shell am force-stop com.kooo.evcam || true
"${ADB[@]}" shell am start -n com.kooo.evcam/.MainActivity >/dev/null
sleep 8

echo "== adb root =="
"${ADB[@]}" root || true
sleep 2
"${ADB[@]}" wait-for-device
if ! "${ADB[@]}" shell id | grep -q "uid=0"; then
  echo "adb root failed; this car is not userdebug/root. Abort."
  exit 1
fi

echo "== read app key =="
KEY="$("${ADB[@]}" shell 'cat /data/data/com.kooo.evcam/files/adb/adbkey.pub' | tr -d '\r')"
if [ -z "$KEY" ]; then
  echo "app key not generated. Open the app once and retry."
  exit 1
fi
echo "key length: ${#KEY}"

echo "== authorize key =="
"${ADB[@]}" shell "grep -qF '$KEY' /data/misc/adb/adb_keys 2>/dev/null || echo '$KEY' >> /data/misc/adb/adb_keys"
"${ADB[@]}" shell 'setprop persist.adb.tcp.port 5555'
echo -n "persist.adb.tcp.port="
"${ADB[@]}" shell getprop persist.adb.tcp.port

if [ "$REBOOT" -eq 1 ]; then
  echo "== reboot =="
  "${ADB[@]}" reboot || true
  sleep 10
  "${ADB[@]}" wait-for-device
  sleep 15
else
  echo
  echo "Key written. Now restart adbd so it reloads adb_keys:"
  echo "  ${ADB[*]} shell 'stop adbd; start adbd'"
  echo "  # USB will reconnect; Wi-Fi may drop 5555."
  echo "  # If Wi-Fi drops, use USB and run: adb tcpip 5555"
  echo "Or rerun this script with --reboot."
  exit 0
fi

echo "== launch app =="
"${ADB[@]}" shell am force-stop com.kooo.evcam || true
"${ADB[@]}" shell am start -n com.kooo.evcam/.MainActivity >/dev/null
sleep 12

echo "== verify =="
"${ADB[@]}" shell 'pidof evs_camera_daemon com.kooo.evcam' || true
"${ADB[@]}" shell 'ss -xlnp 2>/dev/null | grep evcam' || true
"${ADB[@]}" shell 'uiautomator dump /sdcard/window.xml >/dev/null 2>&1; cat /sdcard/window.xml 2>/dev/null | grep -oE "text=\"[^\"]+\"" | grep EVS' || true
"${ADB[@]}" shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail' || true

echo
echo "Expected: EVS 出流中 帧=...; daemon pid; @evcam_evs listening."
