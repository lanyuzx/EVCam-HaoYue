#!/usr/bin/env bash
# 启动原始四路 EVS 采集（需要 root ADB）
# 用法：车机 ADB 连上后，在 GREEY_HAOYUE 根目录执行：
#   ./avm_probe/start_evs_capture.sh
set -uo pipefail
cd "$(dirname "$0")"

echo "== adb root =="
adb root || true
sleep 1
adb wait-for-device
adb shell 'id' || { echo "没有 root，退出"; exit 1; }

echo "== push hook =="
adb push libevs_hook.so /data/local/tmp/ >/dev/null
adb shell 'chmod 755 /data/local/tmp/libevs_hook.so'

echo "== stop stock services =="
adb shell 'stop evsapp; stop evsrenderengine; sleep 1'

echo "== start hooked evsrenderengine =="
# setsid 脱离 adb shell 会话,避免脚本退出后进程被带走
adb shell 'cd /data/local/tmp && setsid env LD_PRELOAD=/data/local/tmp/libevs_hook.so /system/bin/evsrenderengine >/data/local/tmp/evs_engine_hook.log 2>&1 </dev/null &'
sleep 2
ENGINE_PID=$(adb shell 'pidof evsrenderengine' | tr -d '\r')
echo "evsrenderengine pid=${ENGINE_PID:-NOT_RUNNING}"

echo "== start hooked evsapp =="
adb shell 'cd /data/local/tmp && setsid env LD_PRELOAD=/data/local/tmp/libevs_hook.so /system/bin/evsapp >/data/local/tmp/evsapp_hook.log 2>&1 </dev/null &'
sleep 2
EVSAPP_PID=$(adb shell 'pidof evsapp' | tr -d '\r')
echo "evsapp pid=${EVSAPP_PID:-NOT_RUNNING}"

echo "== trigger 360 =="
adb shell 'am broadcast -a com.jsbd.avm.OPEN -n com.ecarx.parking/.AvmEnterService --ei START_SOURCE 1' >/dev/null 2>&1 || true
sleep 2

echo
echo "== EvsHook log (last 30) =="
adb logcat -d -s EvsHook | tail -30
echo
echo "== hook process log =="
adb shell 'tail -30 /data/local/tmp/evs_engine_hook.log 2>/dev/null' || true
echo
echo "如果上面没有 'hook installed'，把 evs_engine_hook.log 和 logcat 发回来。"
echo "App 里打开「原始四路测试」，会自动连接 @evcam_evs。"
echo "恢复系统服务：./avm_probe/stop_evs_capture.sh"
