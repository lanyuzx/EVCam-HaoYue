#!/usr/bin/env bash
# 恢复 VX11-A5 原生 EVS/AVM 服务（撤销 start_evs9_capture.sh）
set -uo pipefail
adb root || true
adb wait-for-device

echo "== kill hooked processes =="
adb shell 'killall evsengine evsapp 2>/dev/null' || true
sleep 1

echo "== start stock services =="
adb shell 'start evsapp; start evsengine'
sleep 2
adb shell 'pidof evsengine evsapp' || true
echo "已恢复"
