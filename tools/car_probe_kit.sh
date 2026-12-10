#!/system/bin/sh
# EVCam car probe kit (调研方案 W5)
# 一键取证：静态快照 + （repro 模式）复现期间的全量 logcat / 引擎 PID 跟踪。
# 产出：/sdcard/EVCam_probe_<ts>.tgz（tar 失败则保留目录）
#
# 用法（车机上）：
#   sh /data/local/tmp/car_probe_kit.sh quick            # 只拍快照，约 20 秒
#   sh /data/local/tmp/car_probe_kit.sh repro -d 120     # 清 logcat → 记录 120 秒
#                                                        # 期间做一次 360 进出 + 一次转向灯
# 推荐 root 执行（tombstones / AppLog 需要）：
#   su 0 sh /data/local/tmp/car_probe_kit.sh repro -d 120
# 无 root 时照常运行，受限项会记录失败原因，不中断。

MODE=quick
DUR=120

while [ $# -gt 0 ]; do
    case "$1" in
        quick) MODE=quick ;;
        repro) MODE=repro ;;
        -d) shift; DUR="$1" ;;
    esac
    shift
done

TS=$(date +%Y%m%d_%H%M%S)
OUT=/sdcard/EVCam_probe_$TS
mkdir -p "$OUT"

# root 探测：有则用 su 0 前缀，没有则直接执行（受限项记错误）。
if su 0 id >/dev/null 2>&1; then
    R="su 0"
    echo "[kit] root: yes (su 0)"
else
    R=""
    echo "[kit] root: NO (tombstones/app-internal-logs will fail)"
fi

log() { echo "[$(date +%H:%M:%S)] $1"; }

# ---------- 00 环境 ----------
{
    date
    id
    uname -a
    getprop ro.build.version.release
    getprop ro.build.version.sdk
    getprop ro.product.model
    getprop ro.build.type
    getprop ro.build.tags
    getprop ro.boot.verifiedbootstate
    getprop | grep -iE 'evs|avm|ecarx|video.request|svm'
} > "$OUT/00_env.txt" 2>&1
log "00 env done"

# ---------- 01 进程 ----------
{
    ps -A | grep -iE 'evs|evcam|kooo|parking|avm'
    echo "--- pidof ---"
    echo "evsrenderengine: $(pidof evsrenderengine)"
    echo "evsapp:          $(pidof evsapp)"
    echo "evs_camera_daemon: $(pidof evs_camera_daemon)"
    echo "kooo app:        $(pidof com.kooo.evcam)"
} > "$OUT/01_procs.txt" 2>&1
log "01 procs done"

# ---------- 02 init 服务状态 ----------
{
    echo "init.svc.evsrenderengine: $(getprop init.svc.evsrenderengine)"
    echo "init.svc.evsapp:          $(getprop init.svc.evsapp)"
    echo "init.svc.adbd:            $(getprop init.svc.adbd)"
    echo "service.adb.tcp.port:     $(getprop service.adb.tcp.port)"
    echo "VIDEO_REQUEST_AVM:        $(getprop VIDEO_REQUEST_AVM)"
} > "$OUT/02_init_svc.txt" 2>&1
log "02 init svc done"

# ---------- 03 root / 权限探测 ----------
{
    which su
    ls -l /system/xbin/su /system/bin/su /vendor/bin/su 2>&1
    echo "--- su 0 id ---"
    su 0 id 2>&1
    echo "--- adb keys ---"
    ls -l /data/misc/adb/adb_keys 2>&1
    [ -n "$R" ] && $R cat /data/misc/adb/adb_keys 2>&1 | sed 's/^/key: /'
} > "$OUT/03_root.txt" 2>&1
log "03 root done"

# ---------- 04 引擎 fd（M1/M2 判定的关键证据） ----------
EPID=$(pidof evsrenderengine)
{
    echo "evsrenderengine pid: $EPID"
    if [ -n "$EPID" ]; then
        echo "--- cmdline ---"
        cat /proc/$EPID/cmdline 2>&1 | tr '\0' ' '; echo
        echo "--- video fd count ---"
        [ -n "$R" ] && $R ls -l /proc/$EPID/fd 2>&1 | grep -c -E 'video|v4l'
        echo "--- fd listing (first 60) ---"
        [ -n "$R" ] && $R ls -l /proc/$EPID/fd 2>&1 | head -60
        echo "--- LD_PRELOAD in environ ---"
        [ -n "$R" ] && $R cat /proc/$EPID/environ 2>&1 | tr '\0' '\n' | grep -iE 'preload|evcam'
        echo "--- wchan/stat ---"
        cat /proc/$EPID/stat 2>&1 | head -1
    fi
} > "$OUT/04_engine_fd.txt" 2>&1
log "04 engine fd done"

# ---------- 05 抽象 socket ----------
{
    grep -E 'evcam_evs' /proc/net/unix 2>&1
    echo "--- unix sockets (evs related) ---"
    grep -iE 'evs|evcam' /proc/net/unix 2>&1 | head -20
} > "$OUT/05_sockets.txt" 2>&1
log "05 sockets done"

# ---------- 06 崩溃证据 ----------
{
    echo "--- tombstone list ---"
    if [ -n "$R" ]; then
        $R ls -lt /data/tombstones 2>&1 | head -10
        LATEST=$($R ls -t /data/tombstones/tombstone_* 2>/dev/null | head -1)
        echo "--- latest tombstone: $LATEST ---"
        [ -n "$LATEST" ] && $R head -300 "$LATEST" 2>&1
    else
        echo "no root: tombstones skipped"
    fi
    echo "--- dropbox data_app_crash (tail 150) ---"
    dumpsys dropbox --print data_app_crash 2>&1 | tail -150
    echo "--- dropbox system_app_crash (tail 60) ---"
    dumpsys dropbox --print system_app_crash 2>&1 | tail -60
} > "$OUT/06_crash.txt" 2>&1
log "06 crash done"

# ---------- 07 AppLog 持久日志（Java 闪退落盘处） ----------
if [ -n "$R" ]; then
    for f in /data/user/0/com.kooo.evcam/files/logs/*; do
        [ -f "$f" ] && $R cat "$f" > "$OUT/07_applog_$(basename "$f").txt" 2>&1
    done
else
    echo "no root: app internal logs skipped" > "$OUT/07_applog_skipped.txt"
fi
log "07 applog done"

# ---------- 08 daemon 日志 ----------
{
    tail -n 200 /data/local/tmp/evs_camera_daemon.log 2>&1
    echo "--- runtime dir variant ---"
    tail -n 100 /data/system/evcam/evs_camera_daemon.log 2>&1
} > "$OUT/08_daemon_log.txt" 2>&1
log "08 daemon log done"

# ---------- 08b hook 每帧驻留计时（共存掉帧的唯一硬指标） ----------
{
    echo "--- libevs_hook.so on device ---"
    $R ls -l /data/local/tmp/libevs_hook.so 2>&1
    $R md5sum /data/local/tmp/libevs_hook.so 2>&1
    echo "--- timing lines (last 40) ---"
    $R grep 'timing' /data/local/tmp/hook_trace.log 2>/dev/null | tail -n 40
    echo "--- hook_trace.log tail 200 ---"
    $R tail -n 200 /data/local/tmp/hook_trace.log 2>&1
} > "$OUT/08b_hook_timing.txt" 2>&1
log "08b hook timing done"

# ---------- 09/10 init 触发器 ----------
{
    echo "--- vendor/etc/init ---"
    [ -n "$R" ] && $R grep -rn evsrenderengine /vendor/etc/init 2>&1
    echo "--- system/etc/init ---"
    [ -n "$R" ] && $R grep -rn evsrenderengine /system/etc/init 2>&1
    echo "--- odm/etc/init ---"
    [ -n "$R" ] && $R grep -rn evsrenderengine /odm/etc/init 2>&1
    echo "--- rc files mentioning evsapp ---"
    [ -n "$R" ] && $R grep -rln evsapp /vendor/etc/init /system/etc/init 2>&1
} > "$OUT/09_init_triggers.txt" 2>&1
log "09 init triggers done"

# ---------- repro：复现记录 ----------
if [ "$MODE" = "repro" ]; then
    log "repro: clearing logcat, recording $DUR s"
    log ">>> NOW: enter 360 once (R gear or turn signal), then exit <<<"
    logcat -c 2>/dev/null
    logcat -v time > "$OUT/10_logcat.txt" 2>&1 &
    LOGPID=$!

    i=0
    while [ $i -lt "$DUR" ]; do
        echo "$(date +%H:%M:%S) eng=$(pidof evsrenderengine) app=$(pidof evsapp) daemon=$(pidof evs_camera_daemon) svc=$(getprop init.svc.evsrenderengine) avm=$(getprop VIDEO_REQUEST_AVM)"
        sleep 1
        i=$((i + 1))
    done > "$OUT/11_pidtrack.txt" 2>&1

    kill $LOGPID 2>/dev/null
    log "repro: recording done"

    # crash buffer 单独存一份（logcat -v time 不一定带全）
    logcat -b crash -d > "$OUT/12_crash_buffer.txt" 2>&1

    # ---------- 摘要（现场直接可读） ----------
    {
        echo "=== key line counts ==="
        echo "pause EVS recording:   $(grep -c 'AVM foreground, pause EVS recording' "$OUT/10_logcat.txt")"
        echo "hook engine stopped:   $(grep -c 'hook engine stopped for AVM' "$OUT/10_logcat.txt")"
        echo "killall (from app):    $(grep -c 'killall' "$OUT/10_logcat.txt")"
        echo "watchdog restart:      $(grep -c 'watchdog restart' "$OUT/10_logcat.txt")"
        echo "hook share start/stop: $(grep -c 'hook share' "$OUT/10_logcat.txt")"
        echo "AVM left/resume:       $(grep -c 'AVM left' "$OUT/10_logcat.txt")"
        echo "stock restore exec:    $(grep -c 'stock restore' "$OUT/10_logcat.txt")"
        echo "stock restore defer:   $(grep -c 'deferred stock restore' "$OUT/10_logcat.txt")"
        echo "killall evsapp(app):   $(grep -c 'killall evsapp' "$OUT/10_logcat.txt")"
        echo "Text file busy:        $(grep -c 'Text file busy' "$OUT/10_logcat.txt")"
        echo "=== hook frame timing (last 3 flushes) ==="
        $R grep 'timing' /data/local/tmp/hook_trace.log 2>/dev/null | tail -n 3
        echo "=== engine pid changes ==="
        awk '{print $2}' "$OUT/11_pidtrack.txt" | sort -u | grep -v '^$' | sed 's/^/pid: /'
    } > "$OUT/13_summary.txt" 2>&1
    cat "$OUT/13_summary.txt"
else
    logcat -d -v time > "$OUT/10_logcat.txt" 2>&1
    logcat -b crash -d > "$OUT/12_crash_buffer.txt" 2>&1
fi

# ---------- 打包 ----------
cd /sdcard
if tar -czf "EVCam_probe_$TS.tgz" "EVCam_probe_$TS" 2>/dev/null; then
    rm -rf "$OUT"
    echo "RESULT: /sdcard/EVCam_probe_$TS.tgz"
else
    echo "RESULT: $OUT (tar failed, directory kept)"
fi
