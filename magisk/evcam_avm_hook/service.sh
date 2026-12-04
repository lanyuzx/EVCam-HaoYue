#!/system/bin/sh
# VF11-A2 workshop build: follow the stock AVM process and attach a hook to a
# fresh, idle one without a boot window. The AVM start time varies by tens of
# minutes on this firmware, so a single after-boot attempt cannot cover it.
#
# v5: the overlay is ready only after boot, so the first AVM process of every
# power-on is always the stock binary. When it is still the stock process well
# after boot, v4 gave up after one minute of follow; v5 keeps retrying at a
# slow interval for the whole power-on session, so a locked car that wakes up
# hours later still gets its hook. Every retry repeats the full parked/idle
# check and only uses init /system/bin tools, so one broken applet cannot
# silently disable the guard.
MOD=${0%/*}
LOG=/data/adb/evcam_avm_boot.log
TARGET=ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys
POLL_SECONDS=5
# Retry cadence once the first follow attempt has happened. The stock process is
# checked every RETRY_SECONDS; the full parked/idle sample only runs when the
# retry is actually due, so normal driving costs one cheap loop per 5s.
RETRY_SECONDS=600
# Give up only when the vehicle state is unknown for this long without AVM.
MAX_UNKNOWN_CHECKS=12

log() {
    echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
}

avm_pids() {
    pids=''
    for candidate in $(pidof ecarx_avm 2>/dev/null) $(pidof ecarx_avm.real 2>/dev/null); do
        case " $pids " in *" $candidate "*) ;; *) pids="${pids:+$pids }$candidate";; esac
    done
    printf '%s\n' "$pids"
}

# 1 = hook 已在目标进程里跑过，0 = 进程继承了 wrapper 的环境但 hook 没生效。
# 用于区分“库缺失/架构不符”和“库加载了但没装上符号”。
hook_loaded() {
    tr '\0' '\n' < "/proc/$1/environ" 2>/dev/null | grep -qx 'EVCAM_AVM_HOOK_LOADED=1'
}

# 与 avm_probe/avm_litecam_hook.cpp 的 kEnvHookLoaded 对应：hook 的构造函数会把
# wrapper 导出的 EVCAM_AVM_HOOK_LOADED=0 覆写为 1；仍是 0 说明 LD_PRELOAD 没生效。
hook_listening() {
    # /proc/net/unix contains both the listener and established sockets.
    /system/bin/awk '$4=="00010000" && $5=="0001" && $6=="01" && $8=="@evcam_avm" { ok=1 }
        END { if (ok) exit 0; exit 1 }' /proc/net/unix
}

parked_sample() {
    pid=$1
    status=$(/system/bin/timeout 3 /system/bin/dumpsys -t 2 ecarx_avm) || return 1
    printf '%s\n' "$status" | /system/bin/awk '
        /^AVM isAVMShowIng:/ { hidden=($3=="0") }
        /^AVM isCameraOpen:/ { closed=($3=="0") }
        /^AVM isFactoryMode:/ { normal=($3=="0") }
        END { if (hidden && closed && normal) exit 0; exit 1 }
    ' || return 1
    # Only accept fresh entries from this AVM PID, not cached boot/previous state.
    snapshot=$(/system/bin/timeout 3 /system/bin/logcat -d -v epoch --pid="$pid" -s ecarx_avm_state) || return 1
    now=$(date +%s) || return 1
    printf '%s\n' "$snapshot" | /system/bin/awk -v now="$now" '
        $1 ~ /^[0-9]+\.?[0-9]*$/ && now-$1 <= 30 && $1-now < 1 {
            if (/VehId=Vehicle_Gear value=/) park=($NF=="value=0x05")
            if (/VehId=Vehicle_IPK_Speed value=/) stopped=($NF=="value=0x00")
            if (/isReverseState=/) reverseOff=($NF ~ /,isReverseState=0$/)
            if (/mCurAvmState->isSoftAvmState/ && /isSoftAvmState=/) softOff=($NF ~ /,isSoftAvmState=0$/)
        }
        END { if (park && stopped && reverseOff && softOff) exit 0; exit 1 }
    ' || return 1
    [ "$(getprop ecarx.camera.openstate)" = 0 ] &&
        case "$(getprop ecarx.avm.display)" in ''|0) true;; *) false;; esac
}

# Use the system compare; a busybox/toybox mismatch here silently blocked every
# attempt on the vehicle, so treat "no difference reported" as ready only when
# the tool itself ran.
overlay_ready() {
    [ ! -e "$MOD/disable" ] && [ ! -e "$MOD/remove" ] || return 1
    for file in bin/ecarx_avm bin/ecarx_avm.real lib64/evcam_avm_hook.so; do
        [ -f "$MOD/system/vendor/$file" ] || return 1
        [ "$(/system/bin/cksum < "/vendor/$file")" = "$(/system/bin/cksum < "$MOD/system/vendor/$file")" ] || return 1
    done
}

# The wrapper (same inode as overlay) proves the process was started after the
# holder's namespace picked up the module; a stock binary that started before
# the overlay would show as .real next to the overlay entry. An existing
# listener means it is already attached.
stock_ready() {
    [ "$(getprop init.svc.ecarx_avm)" = running ] &&
        [ "$(avm_pids)" = "$1" ] &&
        [ "$(/system/bin/readlink "/proc/$1/exe")" = /vendor/bin/ecarx_avm ] &&
        ! hook_listening
}

# Only request init stop/start after an unremounted mapping is confirmed. This
# never kills the process directly; init handles the restart. Returns 0 when a
# restart was performed (success or not), 2 when the state was unsafe.
follow() {
    pid=$1
    parked_sample "$pid" || { log "KEEP pid=$pid: parked sample not confirmed"; return 2; }
    sleep 1
    parked_sample "$pid" && stock_ready "$pid" || { log "KEEP pid=$pid: state changed"; return 2; }
    log "RESTART: requesting init stop pid=$pid"
    /system/bin/stop ecarx_avm || { log 'FAIL: init stop rejected'; return 1; }
    attempt=0
    while [ "$(getprop init.svc.ecarx_avm)" != stopped ] || [ -n "$(avm_pids)" ]; do
        [ "$attempt" -lt 10 ] || { log 'FAIL: AVM stop timeout; no start'; return 1; }
        sleep 1
        attempt=$((attempt+1))
    done
    /system/bin/start ecarx_avm || { log 'FAIL: init start rejected'; return 1; }
    attempt=0
    while [ "$attempt" -lt 12 ]; do
        hooked=$(avm_pids)
        case "$hooked" in
            ''|*[!0-9]*) ;;
            *) if [ "$(getprop init.svc.ecarx_avm)" = running ] &&
                   [ "$(/system/bin/readlink "/proc/$hooked/exe")" = /vendor/bin/ecarx_avm.real ] &&
                   hook_listening; then
                   log "OK: hook listening pid=$hooked"; return 0
               fi ;;
        esac
        sleep 1
        attempt=$((attempt+1))
    done
    log 'FAIL: hooked AVM listener not confirmed; no extra restart'
    return 1
}

main() {
    umask 077
    [ "$(getprop ro.build.fingerprint)" = "$TARGET" ] || exit 0
    mkdir /dev/.evcam_avm_boot_once 2>/dev/null || exit 0
    : > "$LOG" || exit 1
    attempt=0
    while [ "$(getprop sys.boot_completed)" != 1 ]; do
        [ "$attempt" -lt 45 ] || { log 'SKIP: boot timeout'; exit 0; }
        sleep 2
        attempt=$((attempt+1))
    done
    overlay_ready || { log 'SKIP: module overlay unavailable'; exit 0; }
    log 'START: following stock AVM'

    next_try=$(date +%s)
    wait_auth=0
    last_note=''
    unknown_checks=0
    while :; do
        pids=$(avm_pids)
        case "$pids" in
            ''|*[!0-9]*)
                # AVM is expected in this session; keep watching instead of giving up.
                unknown_checks=$((unknown_checks+1))
                if [ "$unknown_checks" -ge "$MAX_UNKNOWN_CHECKS" ] && [ "$wait_auth" != 1 ]; then
                    log 'END: AVM absent for too long'
                    exit 0
                fi
                wait_auth=1
                note='WAIT: AVM not present'
                ;;
            *\ *)\ note='WAIT: multiple AVM processes';;
            *)
                unknown_checks=0
                wait_auth=0
                if hook_listening; then
                    log "DONE: hook listening pid=$pids"; exit 0
                fi
                now=$(date +%s)
                if [ "$now" -ge "$next_try" ]; then
                    next_try=$((now + RETRY_SECONDS))
                    if ! stock_ready "$pids"; then
                        note="WAIT pid=$pids: not a fresh stock start"
                    else
                        follow "$pids"
                        case $? in
                            0) hook_listening && { log 'DONE: restart complete'; exit 0; } ;;
                            1) exit 1 ;;
                            *) note="WAIT pid=$pids: retry scheduled" ;;
                        esac
                    fi
                else
                    note="WAIT pid=$pids: retry in $((next_try - now))s"
                fi
                ;;
        esac
        # Log state changes and the countdown sparsely, so the file stays small.
        if [ "$note" != "$last_note" ]; then log "$note"; fi
        last_note=$note
        sleep "$POLL_SECONDS"
    done
}

main
