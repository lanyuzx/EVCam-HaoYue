#!/usr/bin/env bash
# 恢复车机原生 EVS/AVM 服务
set -uo pipefail
cd "$(dirname "$0")"

adb root || true
adb wait-for-device

echo "== kill hooked processes =="
adb shell 'killall evsapp evsrenderengine 2>/dev/null' || true
sleep 1

echo "== start stock services =="
adb shell 'start evsapp; start evsrenderengine'
sleep 2
adb shell 'pidof evsapp evsrenderengine' || true
echo "已恢复。"
