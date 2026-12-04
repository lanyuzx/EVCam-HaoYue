#!/system/bin/sh
# VF11-A2 module: attach the capture hook at boot without ever restarting the
# stock AVM service.
#
# 2026-12-05: on this firmware an `init stop/start ecarx_avm` at runtime tears
# down the stock camera pipeline (Cam@LiteDevDeq / Isp* threads never come back)
# and leaves the stock 360 and reverse view black until the head unit reboots.
# It was reproduced three times. The module therefore never calls stop/start:
#   - init starts ecarx_avm with the overlay (and LD_PRELOAD) already in place,
#     so the hook attaches by itself;
#   - if the AVM process predates the overlay, it is left untouched and the app
#     reports "connected, no frames" instead of a hung restart.
# Only /system/bin tools are used so a broken applet cannot silently disable the
# checks (and cksum replaces cmp, which crashed in the Magisk environment).
MOD=${0%/*}
LOG=/data/adb/evcam_avm_boot.log
TARGET=ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys
POLL_SECONDS=5
# How long after boot the module waits for the hooked AVM process to appear.
BOOT_ATTACH_SECONDS=600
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
    # SAFETY (2026-12-05): restarting ecarx_avm at runtime tears down the stock
    # camera pipeline (Cam@LiteDevDeq / Isp* threads never come back), which
    # breaks the stock 360 and reverse view until the head unit reboots. This was
    # observed three times on VF11-A2. Automatic restarts are therefore disabled;
    # the module only attaches during the boot window (see main()).
    log "REFUSE pid=$pid: runtime AVM restart disabled (breaks stock camera)"
    return 2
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
    log 'START: boot attach only (runtime AVM restart disabled)'

    # 2026-12-05: a runtime restart of ecarx_avm destroys the stock camera
    # pipeline (Cam@LiteDevDeq / Isp* never return) and leaves the stock 360 and
    # reverse view black until the head unit reboots. The module therefore never
    # touches the AVM service. It only waits, during the boot window, for an AVM
    # that was started after the overlay was mounted: such a process is started
    # by init with LD_PRELOAD already in place, so the hook attaches by itself.
    # Anything else is left alone and reported.
    deadline=$(( $(date +%s) + BOOT_ATTACH_SECONDS ))
    last_note=''
    while :; do
        pids=$(avm_pids)
        case "$pids" in
            ''|*[!0-9]*)
                note='WAIT: AVM not present'
                ;;
            *\ *)\ note='WAIT: multiple AVM processes';;
            *)
                if hook_listening; then
                    log "DONE: hook listening pid=$pids"; exit 0
                fi
                exe=$(/system/bin/readlink "/proc/$pids/exe" 2>/dev/null)
                if [ "$exe" = /vendor/bin/ecarx_avm.real ]; then
                    log "DONE: hooked AVM running pid=$pids (listener pending)"; exit 0
                fi
                note="WAIT pid=$pids: stock AVM started before overlay, not restarting"
                ;;
        esac
        [ "$note" != "$last_note" ] && log "$note"
        last_note=$note
        [ "$(date +%s)" -ge "$deadline" ] && { log 'END: boot window closed'; exit 0; }
        sleep "$POLL_SECONDS"
    done
}

main