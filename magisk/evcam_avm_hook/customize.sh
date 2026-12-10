#!/system/bin/sh
# Magisk module installer for EVCam AVM hook.
#
# 自动适配所有 23 款豪越 L 批次：
#   1. 只校验平台代号（IHU518* / VF11* / Haoyue*），不比较固件版本号
#   2. 安装时探测真实 AVM 进程名，把它的原厂二进制备份成 <name>.real
#   3. 只给真正存在的那一个路径设权限，未使用的 wrapper 不影响系统
SKIPUNZIP=0

# ---- 平台校验 ----
FP=$(getprop ro.build.fingerprint)
PROD=$(getprop ro.product.name)
DEV=$(getprop ro.product.device)
MODEL=$(getprop ro.product.model)
BOARD=$(getprop ro.board.platform)
HW=$(getprop ro.hardware)
ALL="$FP|$PROD|$DEV|$MODEL|$BOARD|$HW"
SUPPORTED=0
case "$ALL" in *[Ii][Hh][Uu]518*) SUPPORTED=1 ;; esac
case "$ALL" in *[Vv][Ff]11*) SUPPORTED=1 ;; esac
case "$ALL" in *[Hh][Aa][Oo][Yy][Uu][Ee]*) SUPPORTED=1 ;; esac
if [ "$SUPPORTED" != 1 ]; then
    abort "- This module is for Geely Haoyue L (IHU518/VF11), current: $FP"
fi

ui_print "- Installing EVCam AVM hook"
ui_print "- Device: $FP"

# ---- 探测真实 AVM 进程名 ----
# 与 service.sh、App 侧 CarFirmwareAdapter 使用同一份候选表。
CANDIDATES="ecarx_avm ecarx_avm_service ecarx_avm_svc ecarx_avm_daemon \
ecarx_avm_server ecarx_surround ecarx_surround_view ecarx_surround_service \
ecarx_panorama ecarx_panorama_view ecarx_adas_avm avm_service avm_server \
amvview ecarx_360 ecarx_360view"

DETECTED=""
for name in $CANDIDATES; do
    if [ -x "/vendor/bin/$name" ] || [ -f "/vendor/bin/$name" ]; then
        DETECTED="$name"
        break
    fi
done
# 候选表没命中：扫 /vendor/bin 里名字像 AVM 的可执行文件
if [ -z "$DETECTED" ]; then
    for f in /vendor/bin/*; do
        base=${f##*/}
        case "$base" in
            *avm*|*surround*|*panorama*|*AVM*) ;;
            *) continue ;;
        esac
        case "$base" in
            *.real|*kooo*|*evcam*) continue ;;
        esac
        DETECTED="$base"
        break
    done
fi

if [ -z "$DETECTED" ]; then
    ui_print "! Could not detect the stock AVM binary; using ecarx_avm default"
    DETECTED="ecarx_avm"
fi
ui_print "- Stock AVM binary: /vendor/bin/$DETECTED"

# ---- 备份原厂二进制 ----
# 模块包里只有 ecarx_avm.real。其它批次必须从系统分区现取。
# 关键：Magisk 此时还没挂载 overlay，所以 /vendor/bin/<name> 仍是原厂文件。
REAL="$MODPATH/system/vendor/bin/${DETECTED}.real"
if [ "$DETECTED" = "ecarx_avm" ]; then
    # 226 批次：模块自带的那份就是原厂二进制，直接用
    ui_print "- Using bundled stock backup for ecarx_avm"
else
    if [ -f "/vendor/bin/$DETECTED" ]; then
        cp -f "/vendor/bin/$DETECTED" "$REAL" || {
            abort "- Failed to back up /vendor/bin/$DETECTED"
        }
        ui_print "- Backed up $DETECTED -> ${DETECTED}.real"
    else
        abort "- /vendor/bin/$DETECTED not found; cannot back up"
    fi
fi

# ---- 权限 ----
# wrapper 全部 0755（未使用的只是多几个文件，不影响系统）
for f in "$MODPATH"/system/vendor/bin/*; do
    case "$f" in
        *.real) set_perm "$f" 0 0 0755 ;;
        *) set_perm "$f" 0 0 0755 ;;
    esac
done
set_perm "$MODPATH/system/vendor/lib64/evcam_avm_hook.so" 0 0 0644
set_perm "$MODPATH/service.sh" 0 0 0755

# ---- 记录探测结果，供 App 读取 ----
echo "$DETECTED" > "$MODPATH/detected_avm.txt"
set_perm "$MODPATH/detected_avm.txt" 0 0 0644

ui_print "- Wrapper preset for $DETECTED"
ui_print "- Done. Reboot to load the hook."
