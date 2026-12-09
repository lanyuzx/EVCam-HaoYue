#!/system/bin/sh
# Magisk module installer: make sure the wrapper / real binary / hook are
# executable regardless of zip permission bits.
SKIPUNZIP=0

# 23 款豪越 L 平台校验：只看平台代号，不比较版本号。
# 以前写死 226，其它批次（218/230…）会在这里 abort 导致装不上。
# 不依赖 tr：用 case 覆盖常见大小写形态。
FP=$(getprop ro.build.fingerprint)
PROD=$(getprop ro.product.name)
DEV=$(getprop ro.product.device)
MODEL=$(getprop ro.product.model)
ALL="$FP|$PROD|$DEV|$MODEL"
SUPPORTED=0
case "$ALL" in *[Ii][Hh][Uu]518*) SUPPORTED=1 ;; esac
case "$ALL" in *[Vv][Ff]11*) SUPPORTED=1 ;; esac
case "$ALL" in *[Hh][Aa][Oo][Yy][Uu][Ee]*) SUPPORTED=1 ;; esac
if [ "$SUPPORTED" != 1 ]; then
    abort "- This module is for Geely Haoyue L (IHU518/VF11), current: $FP"
fi

ui_print "- Installing EVCam AVM hook"
ui_print "- Device: $FP"
set_perm "$MODPATH/system/vendor/bin/ecarx_avm" 0 0 0755
set_perm "$MODPATH/system/vendor/bin/ecarx_avm.real" 0 0 0755
set_perm "$MODPATH/system/vendor/lib64/evcam_avm_hook.so" 0 0 0644
set_perm "$MODPATH/service.sh" 0 0 0755
ui_print "- Done. Reboot to load the hook."
