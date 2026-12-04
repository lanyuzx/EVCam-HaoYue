#!/system/bin/sh
# VF11-A2 workshop build: follow the stock AVM process and attach a hook to a
# fresh, idle one without a boot window. The AVM start time varies by tens of
# minutes on this firmware, so a single after-boot attempt cannot cover it.
MOD=${0%/*}
LOG=/data/adb/evcam_avm_boot.log
TARGET=ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys
POLL_SECONDS=5
# Follow for the whole power-on session. The AVM may start tens of minutes
# after boot (observed ~31 min once), so a boot window cannot cover it.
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

hook_listening() {
    # /proc/net/unix contains both the listener and established sockets.
    awk '$4=="00010000" && $5=="0001" && $6=="01" && $8=="@evcam_avm" { ok=1 }
        END { exit !ok }' /proc/net/unix
}

parked_sample() {
    pid=$1
    status=$(timeout 3 dumpsys -t 2 ecarx_avm) || return 1
    printf '%s\n' "$status" | awk '
        /^AVM isAVMShowIng:/ { hidden=($3=="0") }
        /^AVM isCameraOpen:/ { closed=($3=="0") }
        /^AVM isFactoryMode:/ { normal=($3=="0") }
        END { exit !(hidden && closed && normal) }
    ' || return 1
    # Only accept fresh entries from this AVM PID, not cached boot/previous state.
    snapshot=$(timeout 2 logcat -d -v epoch --pid="$pid" -s ecarx_avm_state) || return 1
    now=$(date +%s) || return 1
    printf '%s\n' "$snapshot" | awk -v now="$now" '
        $1 ~ /^[0-9]+\.?[0-9]*$/ && now-$1 <= 30 && $1-now < 1 {
            if (/VehId=Vehicle_Gear value=/) park=($NF=="value=0x05")
            if (/VehId=Vehicle_IPK_Speed value=/) stopped=($NF=="value=0x00")
            if (/isReverseState=/) reverseOff=($NF ~ /,isReverseState=0$/)
            if (/mCurAvmState->isSoftAvmState/ && /isSoftAvmState=/) softOff=($NF ~ /,isSoftAvmState=0$/)
        }
        END { exit !(park && stopped && reverseOff && softOff) }
    ' || return 1
    [ "$(getprop ecarx.camera.openstate)" = 0 ] &&
        case "$(getprop ecarx.avm.display)" in ''|0) true;; *) false;; esac
}

overlay_ready() {
    [ ! -e "$MOD/disable" ] && [ ! -e "$MOD/remove" ] || return 1
    for file in bin/ecarx_avm bin/ecarx_avm.real lib64/evcam_avm_hook.so; do
        cmp -s "/vendor/$file" "$MOD/system/vendor/$file" || return 1
    done
}

# The wrapper (same inode as overlay) proves the process was started after the
# holder's namespace picked up the module; a stock binary that started before
# the overlay would show as .real next to the overlay entry. An existing
# listener means it is already attached.
stock_ready() {
    [ "$(getprop init.svc.ecarx_avm)" = running ] &&
        [ "$(avm_pids)" = "$1" ] &&
        [ "$(readlink "/proc/$1/exe")" = /vendor/bin/ecarx_avm ] &&
        ! hook_listening
}

# Only request init stop/start after an unremounted mapping is confirmed. This
# never kills the process directly; init handles the restart.
follow() {
    pid=$1
    parked_sample "$pid" || { log "KEEP pid=$pid: parked sample not confirmed"; return 0; }
    sleep 1
    parked_sample "$pid" && stock_ready "$pid" || { log "KEEP pid=$pid: state changed"; return 0; }
    log "RESTART: requesting init stop pid=$pid"
    stop ecarx_avm || { log 'FAIL: init stop rejected'; return 1; }
    attempt=0
    while [ "$(getprop init.svc.ecarx_avm)" != stopped ] || [ -n "$(avm_pids)" ]; do
        [ "$attempt" -lt 10 ] || { log 'FAIL: AVM stop timeout; no start'; return 1; }
        sleep 1
        attempt=$((attempt+1))
    done
    start ecarx_avm || { log 'FAIL: init start rejected'; return 1; }
    attempt=0
    while [ "$attempt" -lt 12 ]; do
        hooked=$(avm_pids)
        case "$hooked" in
            ''|*[!0-9]*) ;;
            *) if [ "$(getprop init.svc.ecarx_avm)" = running ] &&
                   [ "$(readlink "/proc/$hooked/exe")" = /vendor/bin/ecarx_avm.real ] &&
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

    wait_auth=0
    unknown_checks=0
    last_note=''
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
            *\ *)\ ;;
            *)
                unknown_checks=0
                wait_auth=0
                if hook_listening; then
                    log "DONE: hook listening pid=$pids"; exit 0
                fi
                if ! stock_ready "$pids"; then
                    note="WAIT pid=$pids: not a fresh stock start"
                else
                    note="WAIT pid=$pids: fresh stock start"
                    follow "$pids"
                    case $? in
                        0) if hook_listening; then exit 0; fi ;;
                        *) exit 1 ;;
                    esac
                fi
                ;;
        esac
        # Log state changes only, so the file stays short across a long session.
        [ "$note" = "$last_note" ] || log "$note"
        last_note=$note
        sleep "$POLL_SECONDS"
    done
}

main
