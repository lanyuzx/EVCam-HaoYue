#!/system/bin/sh
# ecarx_avm starts before Magisk mounts the module overlay on this unit.
# Restart it once after boot so the overlaid wrapper + LD_PRELOAD hook is used.
#
# Safety rules:
#  - never kill -9 (can wedge the MTK ISP pipe);
#  - never start a second instance when one is still alive;
#  - if the running AVM is already the hooked .real binary, do nothing.
#
# Note: after the wrapper execs /vendor/bin/ecarx_avm.real the process name is
# "ecarx_avm.real", so pidof ecarx_avm alone is not enough.
LOG=/data/local/tmp/evcam_avm_module.log
log() {
    echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
}

avm_all_pids() {
    echo "$(pidof ecarx_avm 2>/dev/null) $(pidof ecarx_avm.real 2>/dev/null)" \
        | tr ' ' '\n' | grep -v '^$' | sort -u | tr '\n' ' '
}

avm_pid() {
    p=$(pidof ecarx_avm.real 2>/dev/null)
    if [ -n "$p" ]; then
        echo "$p"
    else
        pidof ecarx_avm 2>/dev/null
    fi
}

while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 3

all=$(avm_all_pids)
count=$(echo "$all" | wc -w | tr -d ' ')
if [ "$count" -gt 1 ]; then
    log "multiple AVM instances already running: $all; refuse to start"
    exit 1
fi

pid=$(avm_pid)
if [ -n "$pid" ]; then
    exe=$(readlink /proc/$pid/exe 2>/dev/null)
    if [ "$exe" = "/vendor/bin/ecarx_avm.real" ]; then
        log "already hooked pid=$pid, skip restart"
        exit 0
    fi
fi

# Stop only through init. Wait for the process to exit; do not force-kill.
stop ecarx_avm
i=0
while [ -n "$(avm_all_pids)" ] && [ $i -lt 10 ]; do
    sleep 1
    i=$((i+1))
done
all=$(avm_all_pids)
if [ -n "$all" ]; then
    log "stop timeout, refuse duplicate start: $all"
    exit 1
fi

start ecarx_avm
sleep 2
if [ -z "$(avm_pid)" ]; then
    log "start attempt 1 failed, retry once"
    start ecarx_avm
    sleep 2
fi

pid=$(avm_pid)
if [ -z "$pid" ]; then
    log "AVM failed to start; do not kill anything, reboot to recover"
    exit 1
fi
log "AVM restarted pid=$pid exe=$(readlink /proc/$pid/exe 2>/dev/null)"
