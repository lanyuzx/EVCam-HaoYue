#!/usr/bin/env bash
# Safe AVM restart for the 23-model unit (works with the Magisk module).
#
# Why not killall:
#   manually killing ecarx_avm can leave the MTK ISP pipe in a bad state
#   (configPipe fail / attach IRQ failed) and requires a head-unit reboot.
#   This script only uses init stop/start and refuses to start a duplicate.
#
# Usage:
#   ADB=/path/to/adb ./avm_probe/restart_avm_safe.sh
set -uo pipefail
ADB=${ADB:-adb}
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# The hooked process is named ecarx_avm.real after the wrapper execs it.
avm_pids() {
    { "$ADB" shell 'pidof ecarx_avm'; "$ADB" shell 'pidof ecarx_avm.real'; } 2>/dev/null \
        | tr -d '\r' | tr ' ' '\n' | grep -v '^$' | sort -u | tr '\n' ' '
}

"$ADB" root >/dev/null 2>&1 || true
"$ADB" wait-for-device
"$ADB" push "$SCRIPT_DIR/avm_guard.sh" /data/local/tmp/avm_guard.sh >/dev/null 2>&1 || true

pids=$(avm_pids)
count=$(echo "$pids" | wc -w | tr -d ' ')
if [ "$count" -gt 1 ]; then
    echo "multiple ecarx_avm instances already running: $pids"
    echo "refuse to start another; inspect avm_guard.sh, then reboot if needed"
    exit 1
fi

echo "== stop ecarx_avm via init =="
"$ADB" shell 'su -c "stop ecarx_avm"'
i=0
while [ -n "$(avm_pids)" ] && [ $i -lt 10 ]; do
    sleep 1
    i=$((i+1))
done
pids=$(avm_pids)
if [ -n "$pids" ]; then
    echo "AVM still alive after stop: $pids"
    echo "do not kill -9; reboot the head unit to recover"
    exit 1
fi

echo "== start ecarx_avm via init =="
"$ADB" shell 'su -c "start ecarx_avm"'
sleep 2
pids=$(avm_pids)
if [ -z "$pids" ]; then
    echo "AVM not running after start; retry once"
    "$ADB" shell 'su -c "start ecarx_avm"'
    sleep 2
    pids=$(avm_pids)
fi
if [ -z "$pids" ]; then
    echo "AVM failed to start; reboot the head unit (do not kill anything)"
    exit 1
fi
echo "AVM pid=$pids"
"$ADB" logcat -d -s AvmHook | tail -6
"$ADB" shell 'su -c "sh /data/local/tmp/avm_guard.sh"' 2>/dev/null || true
