#!/system/bin/sh
# Collect everything needed to work on the 23-model AVM hook from real data.
#
# Run this ON THE CAR with root. It writes a single tarball so one `adb pull`
# gets everything:
#
#   adb push tools/pull_23_model_facts.sh /data/local/tmp/
#   adb shell "su -c 'sh /data/local/tmp/pull_23_model_facts.sh'"
#   adb pull /sdcard/evcam_dump evcam_dump
#
# Nothing here modifies the car. It is read-only: copy files, dump props,
# capture logs. The vendor library is firmware and must never be pushed back
# to /vendor or bundled into the APK.

set -u

OUT_DIR="${1:-/sdcard/evcam_dump}"
D="$OUT_DIR/facts"
LIB_NAME="liblitecamdev.so"

echo "=== EVCam 23-model fact collection ==="
rm -rf "$D"
mkdir -p "$D" || { echo "ERR: cannot create $D"; exit 1; }
chmod -R 777 "$OUT_DIR" 2>/dev/null

# ---------- 1. 设备与固件 ----------
{
    echo "## identity"
    id
    echo "## uname"
    uname -a
    echo "## getprop"
    getprop
} > "$D/device.txt" 2>&1

# ---------- 2. 车型相关属性 ----------
{
    for k in ro.product.model ro.product.device ro.product.name ro.product.board \
             ro.product.brand ro.product.manufacturer ro.hardware ro.board.platform \
             ro.build.fingerprint ro.build.display.id ro.build.version.release \
             ro.build.version.sdk ro.build.tags ro.build.type; do
        echo "$k=$(getprop $k)"
    done
} > "$D/car_model.txt" 2>&1

# ---------- 3. LiteCamera 库（hook 的目标）----------
FOUND_LIB=""
for src in \
    "/vendor/lib64/$LIB_NAME" \
    "/vendor/lib/$LIB_NAME" \
    "/system/lib64/$LIB_NAME" \
    "/system/lib/$LIB_NAME" \
    "/system_ext/lib64/$LIB_NAME" \
    "/odm/lib64/$LIB_NAME"
do
    if [ -f "$src" ]; then
        echo "found: $src" >&2
        cp -f "$src" "$D/$LIB_NAME" 2>/dev/null && FOUND_LIB="$src" && break
    fi
done
if [ -n "$FOUND_LIB" ]; then
    echo "lib_path=$FOUND_LIB" > "$D/lib_location.txt"
    ls -l "$FOUND_LIB" >> "$D/lib_location.txt" 2>&1
else
    # 没找到也要留证据：列出所有名字里带 litec / camera 的 vendor 库
    echo "lib_path=NOT_FOUND" > "$D/lib_location.txt"
fi

# ---------- 4. vendor 下所有库清单（判断到底走哪条采集路径）----------
{
    echo "## /vendor/lib64"
    ls -l /vendor/lib64 2>/dev/null
    echo
    echo "## /vendor/bin"
    ls -l /vendor/bin 2>/dev/null
} > "$D/vendor_listing.txt" 2>&1

# ---------- 5. 模块安装情况 ----------
{
    echo "## module dir"
    ls -l /data/adb/modules/evcam_avm_hook 2>&1
    echo
    echo "## module.prop"
    cat /data/adb/modules/evcam_avm_hook/module.prop 2>&1
    echo
    echo "## wrapper dir"
    ls -l /data/adb/modules/evcam_avm_hook/system/vendor/bin 2>&1
    echo
    echo "## hook so"
    ls -l /data/adb/modules/evcam_avm_hook/system/vendor/lib64 2>&1
    echo
    echo "## flags"
    [ -f /data/adb/modules/evcam_avm_hook/disable ] && echo DISABLED
    [ -f /data/adb/modules/evcam_avm_hook/remove ] && echo TO_REMOVE
    echo "## magisk"
    magisk -V 2>&1
} > "$D/module.txt" 2>&1

# ---------- 6. 运行时进程与 socket ----------
{
    echo "## ps avm"
    ps -A 2>/dev/null | grep -iE 'avm|ecarx|litecam'
    echo
    echo "## pidof"
    for n in ecarx_avm ecarx_avm.real evs_camera_daemon evsrenderengine evsapp; do
        echo "$n=$(pidof $n 2>/dev/null)"
    done
    echo
    echo "## abstract sockets"
    cat /proc/net/unix 2>/dev/null | grep -iE 'evcam|ecarx|avm'
} > "$D/runtime.txt" 2>&1

# ---------- 7. AVM 进程加载的库（判断 hook 该挂谁）----------
{
    PIDS=""
    for p in /proc/[0-9]*; do
        c=$(tr '\0' ' ' < "$p/cmdline" 2>/dev/null)
        set -- $c
        case "${1##*/}" in
            ecarx_avm|ecarx_avm.real|*avm*|*Avm*) PIDS="$PIDS ${p##*/}" ;;
        esac
    done
    echo "## candidate pids:$PIDS"
    for pid in $PIDS; do
        echo
        echo "### pid $pid cmdline"
        tr '\0' ' ' < /proc/$pid/cmdline 2>/dev/null
        echo
        echo "### pid $pid maps (libs only)"
        cat /proc/$pid/maps 2>/dev/null | awk '{print $6}' | grep -E '\.so$' | sort -u
        echo "### pid $pid environ (hook loaded?)"
        tr '\0' '\n' < /proc/$pid/environ 2>/dev/null | grep -i ld_preload
    done
} > "$D/avm_process.txt" 2>&1

# ---------- 8. 符号检查（客观事实，不靠猜）----------
{
    LIB="$D/$LIB_NAME"
    if [ -f "$LIB" ]; then
        echo "## file"
        file "$LIB" 2>/dev/null || echo "(no file cmd)"
        echo
        echo "## hook symbols"
        # 车上不一定有 strings；没有就用 grep -a 直接扫二进制，
        # 对“符号名是否出现在库里”这个判断等价。
        if command -v strings >/dev/null 2>&1; then
            SCAN() { strings "$LIB" 2>/dev/null; }
        else
            # 车上没有 strings 时退回 tr + grep。
            # 注意必须先把 NUL 换成换行：ELF 里的符号名以 \0 结尾，
            # 直接 grep -a -o 会被 NUL 截断，导致全部误报 MISSING。
            SCAN() { tr '\0' '\n' < "$LIB" 2>/dev/null; }
        fi
        for s in _ZTVN3Mtk15LiteCameraFrameE \
                 _ZN3Mtk15LiteCameraFrame12getImgBufferEv \
                 _ZN3Mtk15LiteCameraMgr10openCameraEi; do
            if SCAN | grep -qx "$s"; then
                echo "PRESENT $s"
            else
                echo "MISSING $s"
            fi
        done
        echo
        echo "## all Mtk::LiteCamera symbols"
        SCAN | grep -E '^_ZN3Mtk' | sort -u | head -80
    else
        echo "library not found on this unit"
    fi
} > "$D/symbols.txt" 2>&1

# ---------- 9. 最近的 AVM / LiteCamera 日志 ----------
{
    logcat -d -v time 2>/dev/null | grep -iE 'litecam|ecarx_avm|AvmHook|evcam' | tail -400
} > "$D/logcat_avm.txt" 2>&1

# ---------- 10. EVCam 自己的模块日志 ----------
{
    cat /data/local/tmp/evcam_avm_module.log 2>&1
    echo "---- boot log ----"
    cat /data/adb/evcam_avm_boot.log 2>&1
} > "$D/ecam_logs.txt" 2>&1

# ---------- 打包 ----------
chmod -R 777 "$D" 2>/dev/null
TAR="$OUT_DIR/evcam_23_facts.tar"
if command -v tar >/dev/null 2>&1; then
    ( cd "$OUT_DIR" && tar -cf "$TAR" facts ) 2>/dev/null && chmod 666 "$TAR" 2>/dev/null
else
    echo "note: no tar on device, pull the directory instead"
fi

echo
echo "=== done ==="
echo "dir:  $D"
[ -f "$TAR" ] && echo "tar:  $TAR ($(ls -l "$TAR" | awk '{print $4}') bytes)"
[ -n "$FOUND_LIB" ] && echo "lib:  $FOUND_LIB"
echo
echo "Files collected:"
ls -l "$D" 2>/dev/null | awk '{print "  " $5 "  " $9}'
echo
echo "Pull with:"
echo "  adb pull $OUT_DIR evcam_dump"
exit 0
