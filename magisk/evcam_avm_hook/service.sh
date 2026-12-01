#!/system/bin/sh
# VF11-A2 workshop build: once per boot, after Magisk mounts the overlay.
MOD=${0%/*}
LOG=/data/adb/evcam_avm_boot.log
TARGET=ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys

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
        $1 ~ /^[0-9]+\.[0-9]+$/ && now-$1 <= 3 && $1-now < 1 {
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

stock_ready() {
    [ "$(getprop init.svc.ecarx_avm)" = running ] &&
        [ "$(avm_pids)" = "$1" ] &&
        [ "$(readlink "/proc/$1/exe")" = /vendor/bin/ecarx_avm ] &&
        ! hook_listening
}

main() {
    umask 077
    [ "$(getprop ro.build.fingerprint)" = "$TARGET" ] || exit 0
    # /dev is recreated at boot. Leave the marker even when this run skips.
    mkdir /dev/.evcam_avm_boot_once 2>/dev/null || exit 0
    : > "$LOG" || exit 1
    attempt=0
    while [ "$(getprop sys.boot_completed)" != 1 ]; do
        [ "$attempt" -lt 45 ] || { log 'SKIP: boot timeout'; exit 0; }
        sleep 2
        attempt=$((attempt+1))
    done
    read -r uptime _ < /proc/uptime || exit 1
    case "${uptime%%.*}" in ''|*[!0-9]*) log 'SKIP: invalid uptime'; exit 0;; esac
    [ "${uptime%%.*}" -le 120 ] || { log 'SKIP: outside boot window'; exit 0; }
    hook_listening && { log 'SKIP: hook already listening'; exit 0; }
    overlay_ready || { log 'SKIP: module overlay unavailable'; exit 0; }
    stock=$(avm_pids)
    case "$stock" in ''|*[!0-9]*) log 'SKIP: expected exactly one AVM process'; exit 0;; esac
    stock_ready "$stock" || { log 'SKIP: not running stock AVM'; exit 0; }

    # No delayed/background retry after boot, and no restart if any guard fails.
    parked_sample "$stock" && sleep 1 && parked_sample "$stock" && overlay_ready && stock_ready "$stock" || {
        log 'SKIP: P/zero speed/AVM idle not confirmed'; exit 0;
    }
    log "STOP: requesting init stop pid=$stock"
    stop ecarx_avm || { log 'FAIL: init stop rejected'; exit 1; }
    attempt=0
    while [ "$(getprop init.svc.ecarx_avm)" != stopped ] || [ -n "$(avm_pids)" ]; do
        [ "$attempt" -lt 10 ] || { log 'FAIL: AVM stop timeout; no duplicate start'; exit 1; }
        sleep 1
        attempt=$((attempt+1))
    done
    start ecarx_avm || { log 'FAIL: init start rejected'; exit 1; }
    attempt=0
    while [ "$attempt" -lt 12 ]; do
        hooked=$(avm_pids)
        case "$hooked" in
            ''|*[!0-9]*) ;;
            *) if [ "$(getprop init.svc.ecarx_avm)" = running ] &&
                   [ "$(readlink "/proc/$hooked/exe")" = /vendor/bin/ecarx_avm.real ] && hook_listening; then
                   log "OK: hook listening pid=$hooked"; exit 0
               fi ;;
        esac
        sleep 1
        attempt=$((attempt+1))
    done
    log 'FAIL: hooked AVM listener not confirmed; no extra restart'
    exit 1
}

main
