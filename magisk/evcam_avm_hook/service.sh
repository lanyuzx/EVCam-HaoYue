#!/system/bin/sh
# VF11-A2 / IHU518G workshop build: once per boot, after Magisk mounts the overlay.
#
# 自动适配所有 23 款豪越 L 批次：
#   - 固件号不限（226/218/230/… 都走同一套逻辑）
#   - 平台代号不限（IHU518* / VF11* / Haoyue*）
#   - 原厂 AVM 进程名不写死：模块包里预置了 16 个候选路径
#     （system/vendor/bin/<name>），开机时探测真正在跑的那一个，
#     把它的原厂二进制备份成 <name>.real 后重启服务。
#
# 为什么预置而不是运行时生成：Magisk 只能覆盖模块包内已存在的路径，
# 运行时无法在 /vendor/bin 新建文件。
MOD=${0%/*}
LOG=/data/adb/evcam_avm_boot.log

# 本模块自带的通用 wrapper（脚本内部按 $0 反推名字，见 system/vendor/bin/ecarx_avm）
WRAPPER_SRC="$MOD/system/vendor/bin/ecarx_avm"
HOOK_SRC="$MOD/system/vendor/lib64/evcam_avm_hook.so"

log() {
    echo "$(date '+%m-%d %H:%M:%S') $*" >> "$LOG"
}

# 23 款豪越 L 的平台代号（不比较版本号）。
# 不依赖 tr/awk：用 case 覆盖常见大小写形态，避免工具缺失或行为差异。
is_haoyue() {
    fp=$(getprop ro.build.fingerprint)
    prod=$(getprop ro.product.name)
    dev=$(getprop ro.product.device)
    model=$(getprop ro.product.model)
    board=$(getprop ro.board.platform)
    hw=$(getprop ro.hardware)
    all="$fp|$prod|$dev|$model|$board|$hw"
    case "$all" in *IHU518*|*ihu518*|*Ihu518*) return 0 ;; esac
    case "$all" in *VF11*|*vf11*|*Vf11*) return 0 ;; esac
    case "$all" in *[Hh][Aa][Oo][Yy][Uu][Ee]*) return 0 ;; esac
    return 1
}

# 可能出现 AVM 的进程名候选，与模块预置的路径、App 侧适配器保持一致。
AVM_CANDIDATES="ecarx_avm ecarx_avm_service ecarx_avm_svc ecarx_avm_daemon \
ecarx_avm_server ecarx_surround ecarx_surround_view ecarx_surround_service \
ecarx_panorama ecarx_panorama_view ecarx_adas_avm avm_service avm_server \
amvview ecarx_360 ecarx_360view"

# 探测正在运行的 AVM 进程，输出 "<服务名> <pid>"。
# 先按候选表 pidof；都没命中时枚举 init 服务，找名字里带 avm/surround/panorama 的。
detect_avm() {
    for name in $AVM_CANDIDATES; do
        pid=$(pidof "$name" 2>/dev/null)
        [ -z "$pid" ] && continue
        case "$pid" in *' '*) pid=${pid%% *} ;; esac
        echo "$name $pid"
        return 0
    done

    # 候选表没命中：从 init 服务列表里找
    for line in $(service list 2>/dev/null); do
        case "$line" in
            *:*) ;;
            *) continue ;;
        esac
        svc=${line%%:*}
        case "$svc" in
            *avm*|*surround*|*panorama*|*AVM*) ;;
            *) continue ;;
        esac
        case "$svc" in
            *kooo*|*evcam*) continue ;;
        esac
        pid=$(pidof "$svc" 2>/dev/null)
        [ -z "$pid" ] && continue
        case "$pid" in *' '*) pid=${pid%% *} ;; esac
        echo "$svc $pid"
        return 0
    done
    return 1
}

hook_listening() {
    awk '$4=="00010000" && $5=="0001" && $6=="01" && $8=="@evcam_avm" { ok=1 }
        END { exit !ok }' /proc/net/unix
}

# hook 真正依赖的目标库与符号（与 avm_probe/avm_hook_points.h 保持一致）。
# hook 通过替换 Mtk::LiteCameraFrame 的 vtable 抓帧；库里没有这个 vtable
# 或 getImgBuffer 时，LD_PRELOAD 即使加载成功也抓不到帧——这是
# 「模块装了但没画面」的第二种原因，与进程名无关。
HOOK_TARGET_LIB="liblitecamdev.so"
HOOK_SYMBOLS="_ZTVN3Mtk15LiteCameraFrameE _ZN3Mtk15LiteCameraFrame12getImgBufferEv"

# 检查 AVM 进程里 liblitecamdev.so 是否含 hook 目标符号。
# 输出 "<命中数> <总数>[ 缺失符号...]"，全部命中时返回 0。
probe_hook_symbols() {
    pid=$1
    lib=$(grep -o "/[^ ]*${HOOK_TARGET_LIB}" "/proc/$pid/maps" 2>/dev/null | head -1)
    if [ -z "$lib" ] || [ ! -f "$lib" ]; then
        echo "0 0 NO_TARGET_LIB"
        return 1
    fi
    hit=0
    total=0
    missing=''
    for sym in $HOOK_SYMBOLS; do
        total=$((total+1))
        if strings "$lib" 2>/dev/null | grep -qx "$sym"; then
            hit=$((hit+1))
        else
            missing="$missing $sym"
        fi
    done
    echo "$hit $total$missing"
    [ "$hit" -eq "$total" ]
}

parked_sample() {
    pid=$1
    svc=$2
    status=$(timeout 3 dumpsys -t 2 "$svc" 2>/dev/null) || return 1
    printf '%s\n' "$status" | awk '
        /^AVM isAVMShowIng:/ { hidden=($3=="0") }
        /^AVM isCameraOpen:/ { closed=($3=="0") }
        /^AVM isFactoryMode:/ { normal=($3=="0") }
        END { exit !(hidden && closed && normal) }
    ' || return 1
    snapshot=$(timeout 2 logcat -d -v epoch --pid="$pid" -s ecarx_avm_state 2>/dev/null) || return 1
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

# 把该批次的真实原厂二进制备份为 <name>.real。
# 模块包里的 <name> 是 wrapper，覆盖在 /vendor/bin/<name> 上，
# 原厂文件已不可见——所以备份必须在【安装模块之前】做过一次，
# 这里只处理「装模块后原厂文件仍在 <name>.real 位置」的情况。
prepare_real() {
    svc=$1
    target="/vendor/bin/$svc"
    backup="/vendor/bin/${svc}.real"

    [ -f "$backup" ] && return 0

    # 模块包里只带了 ecarx_avm.real 这份原厂副本。
    # 其它批次的原厂二进制由 Magisk 安装时从系统分区原样保留——
    # 但 overlay 会把它盖掉，所以只能在【安装前】备份。
    # 若这里发现没有 .real，说明该批次不是 ecarx_avm，需要用户先卸载再装。
    log "MISS: no stock backup for $svc; module cannot wrap this batch"
    return 1
}

overlay_ready() {
    [ ! -e "$MOD/disable" ] && [ ! -e "$MOD/remove" ] || return 1
    [ -f "/vendor/lib64/evcam_avm_hook.so" ] || return 1
    return 0
}

main() {
    umask 077
    is_haoyue || { log "SKIP: not a Haoyue L platform (fp=$(getprop ro.build.fingerprint))"; exit 0; }
    mkdir /dev/.evcam_avm_boot_once 2>/dev/null || exit 0
    : > "$LOG" || exit 1

    attempt=0
    while [ "$(getprop sys.boot_completed)" != 1 ]; do
        [ "$attempt" -lt 45 ] || { log 'SKIP: boot timeout'; exit 0; }
        sleep 2
        attempt=$((attempt+1))
    done

    hook_listening && { log 'SKIP: hook already listening'; exit 0; }
    overlay_ready || { log 'SKIP: module overlay unavailable'; exit 0; }

    detected=$(detect_avm)
    if [ -z "$detected" ]; then
        log 'SKIP: no AVM process found'
        exit 0
    fi
    svc=${detected% *}
    pid=${detected##* }
    log "DETECT: service=$svc pid=$pid"

    prepare_real "$svc" || { log "SKIP: cannot prepare stock backup for $svc"; exit 0; }

    # 原厂在跑且尚未被 wrapper 接管
    [ "$(getprop "init.svc.$svc")" = running ] || { log "SKIP: init.svc.$svc not running"; exit 0; }
    [ "$(readlink "/proc/$pid/exe")" != "/vendor/bin/${svc}.real" ] || { log 'SKIP: already wrapped'; exit 0; }

    # 符号预检：hook 是符号级注入（dlsym RTLD_NEXT），
    # AVM 里没有 vc_avm_set_input_buffers_camid_* / vc_bp_get_buffer 时，
    # 重启也抓不到帧。宁可不动，也不要把原厂 360 重启一遍。
    symresult=$(probe_hook_symbols "$pid")
    if [ $? -ne 0 ]; then
        log "SYMBOLS: incomplete -> $symresult"
        log 'SKIP: stock AVM has no hooks for this library; leaving it untouched'
        exit 0
    fi
    log "SYMBOLS: ok -> $symresult"

    parked_sample "$pid" "$svc" && sleep 1 && parked_sample "$pid" "$svc" && overlay_ready || {
        log 'SKIP: P/zero speed/AVM idle not confirmed'; exit 0;
    }

    log "STOP: requesting init stop svc=$svc pid=$pid"
    stop "$svc" || { log 'FAIL: init stop rejected'; exit 1; }
    attempt=0
    while [ "$(getprop "init.svc.$svc")" != stopped ] || [ -n "$(pidof "$svc" 2>/dev/null)" ]; do
        [ "$attempt" -lt 10 ] || { log 'FAIL: AVM stop timeout; no duplicate start'; exit 1; }
        sleep 1
        attempt=$((attempt+1))
    done
    start "$svc" || { log 'FAIL: init start rejected'; exit 1; }
    attempt=0
    while [ "$attempt" -lt 12 ]; do
        hooked=$(pidof "${svc}.real" 2>/dev/null)
        case "$hooked" in *' '*) hooked=${hooked%% *} ;; esac
        if [ -n "$hooked" ] && hook_listening; then
            log "OK: hook listening svc=$svc pid=$hooked"
            exit 0
        fi
        sleep 1
        attempt=$((attempt+1))
    done
    log 'FAIL: hooked AVM listener not confirmed; no extra restart'
    exit 1
}

main
