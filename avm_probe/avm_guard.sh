#!/system/bin/sh
# Read-only health check for the 23-model AVM/LiteCamera path.
# Run: adb shell 'su -c "sh /data/local/tmp/avm_guard.sh"'
#
# It never stops, starts or kills anything; use restart_avm_safe.sh for that.

echo "== AVM process =="
pids="$(pidof ecarx_avm 2>/dev/null) $(pidof ecarx_avm.real 2>/dev/null)"
pids=$(echo "$pids" | tr ' ' '\n' | grep -v '^$' | sort -u)
echo "pids=${pids:-none}"
count=0
for p in $pids; do
    count=$((count+1))
    echo "pid=$p exe=$(readlink /proc/$p/exe 2>/dev/null)"
done
[ "$count" -gt 1 ] && echo "WARNING: multiple ecarx_avm instances ($count); do not start another"

echo "== AVM service =="
dumpsys ecarx_avm 2>/dev/null | grep -E 'isAVMShowIng|isCameraOpen|CamerSignal|accState|register client'

echo "== control socket =="
cat /proc/net/unix 2>/dev/null | grep -E 'ecarx_avm|evcam_avm' | head -5

echo "== module log =="
tail -20 /data/local/tmp/evcam_avm_module.log 2>/dev/null || echo "(no module log)"

echo "== recent hook frames =="
logcat -d -s AvmHook LiteCameraFrame 2>/dev/null | tail -5
