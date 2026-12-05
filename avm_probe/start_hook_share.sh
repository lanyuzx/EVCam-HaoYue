#!/usr/bin/env bash
# Start the experimental frame-tap pipeline for 360 coexistence.
#
# Requires: rooted car, platform build / local ADB access.
# This script stops the stock evsapp/evsrenderengine, starts a hooked
# evsrenderengine, then starts the stock evsapp against it.
#
# Usage:
#   ADB_SERIAL=172.20.10.2:5555 ./start_hook_share.sh
#   EVCAM_HOOK_INTERVAL_MS=100 EVCAM_HOOK_SOCKET=evcam_evs_hook ...
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SERIAL="${ADB_SERIAL:-}"
ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

SOCKET="${EVCAM_HOOK_SOCKET:-evcam_evs_hook}"
INTERVAL="${EVCAM_HOOK_INTERVAL_MS:-100}"
MAX_FRAMES="${EVCAM_HOOK_MAX_FRAMES:-0}"

if [[ ! "$SOCKET" =~ ^[A-Za-z0-9_]+$ ]]; then
  echo "invalid EVCAM_HOOK_SOCKET: $SOCKET" >&2
  exit 2
fi
if [[ ! "$INTERVAL" =~ ^[0-9]+$ ]] || (( INTERVAL < 20 || INTERVAL > 1000 )); then
  echo "EVCAM_HOOK_INTERVAL_MS must be 20..1000" >&2
  exit 2
fi
if [[ ! "$MAX_FRAMES" =~ ^[0-9]+$ ]]; then
  echo "EVCAM_HOOK_MAX_FRAMES must be >= 0" >&2
  exit 2
fi

restore_stock() {
  echo "!! restoring stock evsrenderengine/evsapp" >&2
  "${HERE}/stop_hook_share.sh" || true
}
trap restore_stock ERR

echo "== checking root =="
"${ADB[@]}" shell 'su 0 id' | grep -q 'uid=0' || {
  echo "root via su is required" >&2
  exit 3
}

echo "== pushing hook =="
"${ADB[@]}" push "${HERE}/libevs_hook.so" /data/local/tmp/libevs_hook.so >/dev/null
"${ADB[@]}" shell 'su 0 chmod 755 /data/local/tmp/libevs_hook.so'

echo "== stopping stock services =="
"${ADB[@]}" shell 'su 0 stop evsapp; su 0 stop evsrenderengine; sleep 2'
LEFT="$("${ADB[@]}" shell 'pidof evsapp evsrenderengine 2>/dev/null || true' | tr -d '\r')"
if [[ -n "$LEFT" ]]; then
  echo "leftover processes: $LEFT; killing" >&2
  "${ADB[@]}" shell 'su 0 pkill -x evsapp; su 0 pkill -x evsrenderengine; sleep 1'
fi
if [[ -n "$("${ADB[@]}" shell 'pidof evsapp evsrenderengine 2>/dev/null || true' | tr -d '\r')" ]]; then
  echo "could not stop stock services" >&2
  exit 4
fi

echo "== starting hooked evsrenderengine (@${SOCKET}, ${INTERVAL}ms) =="
"${ADB[@]}" shell "su 0 sh -c 'cd /data/local/tmp && setsid env LD_PRELOAD=/data/local/tmp/libevs_hook.so EVCAM_HOOK_SOCKET=${SOCKET} EVCAM_HOOK_INTERVAL_MS=${INTERVAL} EVCAM_HOOK_MAX_FRAMES=${MAX_FRAMES} /system/bin/evsrenderengine >/data/local/tmp/evs_engine_hook.log 2>&1 </dev/null &'"
sleep 3
ENGINE_PID="$("${ADB[@]}" shell 'pidof evsrenderengine 2>/dev/null || true' | tr -d '\r')"
if [[ -z "$ENGINE_PID" || "$ENGINE_PID" == *" "* ]]; then
  echo "hooked evsrenderengine failed to start: '${ENGINE_PID}'" >&2
  exit 5
fi

echo "== starting stock evsapp =="
"${ADB[@]}" shell "su 0 sh -c 'cd /data/local/tmp && setsid /system/bin/evsapp >/data/local/tmp/evsapp_hook.log 2>&1 </dev/null &'"
sleep 3
APP_PID="$("${ADB[@]}" shell 'pidof evsapp 2>/dev/null || true' | tr -d '\r')"
if [[ -z "$APP_PID" || "$APP_PID" == *" "* ]]; then
  echo "evsapp failed to start: '${APP_PID}'" >&2
  exit 6
fi

if ! "${ADB[@]}" shell "grep -q '@${SOCKET}' /proc/net/unix"; then
  echo "hook socket @${SOCKET} not found" >&2
  exit 7
fi

echo "== hook config =="
"${ADB[@]}" logcat -d -s EvsHook | grep -E 'hook config|socket listening|got slots patched' | tail -5 || true
echo
echo "engine pid=${ENGINE_PID} app pid=${APP_PID} socket=@${SOCKET}"
echo "test: adb shell /data/local/tmp/hook_reader 20 ${SOCKET}"
echo "restore: ${HERE}/stop_hook_share.sh"
