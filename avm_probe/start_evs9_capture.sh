#!/usr/bin/env bash
# VX11-A5 (Android 9) EVS 镜像 hook 启动脚本。
# 重启 evsengine（带 LD_PRELOAD=evs9_hook.so），镜像 5120x800 横幅到 @evcam_evs，
# 不影响原生 360 输出（hook 只复制帧）。需要 root adb。
# 回滚：./stop_evs9_capture.sh
set -uo pipefail
cd "$(dirname "$0")"

adb root || true
sleep 1
adb wait-for-device

echo "== push hook =="
adb push evs9_hook.so /data/local/tmp/ >/dev/null
adb shell 'chmod 755 /data/local/tmp/evs9_hook.so'

echo "== stop native evs =="
adb shell 'stop evsapp; stop evsengine; sleep 1'

echo "== start hooked evsengine =="
adb shell 'cd /data/local/tmp && setsid env LD_PRELOAD=/data/local/tmp/evs9_hook.so /system/bin/evsengine >/data/local/tmp/evs9_engine.log 2>&1 </dev/null &'
sleep 2
echo "evsengine pid=$(adb shell pidof evsengine | tr -d '\r')"

echo "== start evsapp =="
adb shell 'start evsapp'
sleep 2
echo "evsapp pid=$(adb shell pidof evsapp | tr -d '\r')"

echo "== trigger 360 =="
adb shell 'am broadcast -a com.jsbd.avm.OPEN -n com.ecarx.parking/.AvmEnterService --ei START_SOURCE 1' >/dev/null 2>&1 || true
sleep 2

echo "== EvsHook log =="
adb logcat -d -s EvsHook | tail -30
echo "== engine log =="
adb shell 'tail -20 /data/local/tmp/evs9_engine.log 2>/dev/null'
echo "如果 logcat 里出现 'got slots patched=1+'，说明 hook 已生效。App 用「原始四路测试」连接 @evcam_evs。"
