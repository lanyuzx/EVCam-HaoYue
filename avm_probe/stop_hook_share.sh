#!/usr/bin/env bash
# Stop the experimental hook and restore stock vendor services.
set -euo pipefail
SERIAL="${ADB_SERIAL:-}"
ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

echo "== stopping hooked processes =="
"${ADB[@]}" shell 'su 0 pkill -x evsapp; su 0 pkill -x evsrenderengine; sleep 2'
echo "== starting stock services =="
"${ADB[@]}" shell 'su 0 start evsrenderengine; su 0 start evsapp; sleep 3'
echo "== state =="
"${ADB[@]}" shell 'getprop init.svc.evsrenderengine; getprop init.svc.evsapp; pidof evsrenderengine evsapp 2>/dev/null || true'
