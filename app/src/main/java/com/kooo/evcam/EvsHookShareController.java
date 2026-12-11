package com.kooo.evcam;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/**
 * 实验：接管原厂 360 渲染进程，把四路原始帧旁路到 @evcam_evs_hook。
 *
 * 只在平台版、有直接 su 的车机上启用。启动时停止 stock evsapp/evsrenderengine，
 * 以 LD_PRELOAD 启动 hooked evsrenderengine，再启动 stock evsapp。
 * 失败或引擎退出时恢复 stock 服务；App 服务销毁时也要调用 stop()。
 */
public final class EvsHookShareController {
    private static final String TAG = "EvsHookShare";
    private static final String ASSET = "evs_hook/libevs_hook.so";
    private static String runtimeDir() {
        return EvsCaptureStarter.getRuntimeDir();
    }

    private static final String SOCKET = EvsRawClient.HOOK_SOCKET_NAME;
    private static final long WATCHDOG_INTERVAL_MS = 5000;
    /** 标记“上一次可能接管过 stock 引擎”，用于进程被杀后的恢复判断。 */
    private static final String TAKEOVER_MARKER = "evs_hook_takeover.marker";

    private final Context context;
    private final AppConfig config;
    // 所有实例的接管/恢复共用一把锁，防止旧恢复清掉新接管的状态。
    private static final Object lock = new Object();

    private volatile boolean running;
    /** 非 360 期间降频/跳过 ADB 健康检查，避免每 5 秒拉一次 su/adb。 */
    private volatile boolean quiet;
    private volatile boolean failed;
    /**
     * 恢复状态必须是进程级的：EVS 服务每次重建都会 new 一个 controller，
     * 而设备上 stock 服务只有一套。实例级字段会让每个旧实例各跑一次恢复脚本。
     */
    private static final Object RESTORE_LOCK = new Object();
    /** 是否已经停掉 stock 服务、需要恢复（进程级）。 */
    private static volatile boolean needsRestore;
    private volatile Thread watchdog;
    /** 被推迟的 stock 恢复重试线程（360 期间只等，不动引擎），进程内唯一。 */
    private static volatile Thread restoreRetry;
    /** system uid 下 evsrenderengine 仍需要 root/图形权限，失败后改走本地 ADB。 */
    private volatile boolean preferAdb;

    public EvsHookShareController(Context context) {
        this.context = context.getApplicationContext();
        this.config = new AppConfig(this.context);
        // system uid 直接起 evsrenderengine 会 EGL_BAD_ALLOC；不要先跑一遍
        // 失败路径，直接使用本地 ADB 的 su 0，减少 360 开始时的空窗。
        // 台架替身（debug.evcam.hook_bench=1）也走本地 ADB，让 restore 能真正执行。
        if (EvsCaptureStarter.canRunAsSystem() || AppConfig.isBenchHookBench()) {
            preferAdb = true;
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** 引擎进程唯一 + socket 在；供 Service 判断是否还能继续用 hook 链路。 */
    public boolean isHealthy() {
        synchronized (lock) {
            return isHealthyLocked();
        }
    }

    /**
     * 非 360 期间设为 true：watchdog 降到 30 秒且跳过 ADB 健康检查。
     * 进入 360 / hook 录制时设回 false，恢复正常监控。
     */
    public void setQuiet(boolean value) {
        quiet = value;
    }

    /** 记录一次 hook 接管，供下次启动判断是否需要恢复 stock。 */
    private void markTakeover() {
        try {
            File marker = takeoverMarker();
            if (marker == null || (!marker.isFile() && !marker.createNewFile())) {
                throw new IllegalStateException("cannot persist hook takeover marker");
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "write hook marker failed: " + t.getMessage());
            throw new IllegalStateException("hook takeover requires durable marker", t);
        }
    }

    private void clearTakeover() {
        try {
            File marker = takeoverMarker();
            if (marker != null && marker.exists()) marker.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 只读本地 marker，不碰 ADB；供启动路径快速判断是否真的需要清理 hook。 */
    public static boolean hasTakeoverMarker(Context context) {
        if (context == null) return false;
        try {
            File dir = context.getCacheDir();
            return dir != null && new File(dir, TAKEOVER_MARKER).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    private File takeoverMarker() {
        try {
            File dir = context.getCacheDir();
            return dir == null ? null : new File(dir, TAKEOVER_MARKER);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 清理上一次运行残留的 hooked 引擎。
     *
     * Plan A：没有 takeover marker 时完全不做任何 ADB/stock 操作，
     * 启动路径与主分支一致。冷启动 init.svc.evsrenderengine=stopped
     * 是正常状态，不能据此启动 stock 抢占 avm。
     *
     * @return true 表示确实恢复了 stock，调用方应等 stock 稳定后再起 daemon。
     */
    public boolean restoreIfHooked() {
        synchronized (lock) {
            if (!hasTakeoverMarker(context)) {
                AppLog.d(TAG, "no hook takeover marker, skip stock restore");
                return false;
            }
            if (!AvmGate.mayOpenCamera(context)) {
                // 2026-12-10 P0：这里以前直接 return false，既不标记也不挂重试。
                // 后果：进程启动时正好在 360 -> stock 一直停着，等用户下次挂 R 挡就是黑屏，
                // 而且整个进程生命周期内没有任何人再来恢复（I3 违反）。
                AppLog.w(TAG, "AVM active, keep hooked engine");
                needsRestore = true;
                scheduleDeferredRestoreLocked();
                return false;
            }
            AppLog.w(TAG, "hook takeover marker found, restoring stock");
            needsRestore = true;
            restoreStockLocked();
            return !needsRestore;
        }
    }

    public boolean hasFailed() {
        return failed;
    }

    /**
     * 启动旁路链路。若原车 360 正在前台则拒绝，避免中途替换引擎把 360 弄黑。
     */
    public boolean start() {
        synchronized (lock) {
            if (!config.isHookShareSupported()) {
                AppLog.w(TAG, "hook share unsupported in this build");
                return false;
            }
            if (!AvmGate.mayTouchEngine(context)) {
                AppLog.w(TAG, "AVM active or not idle long enough, defer hook takeover");
                return false;
            }
            if (isHealthyLocked()) {
                failed = false;
                running = true;
                needsRestore = true;
                markTakeover();
                startWatchdogLocked();
                AppLog.i(TAG, "hook share already running");
                return true;
            }
            try {
                if (needsRestore || hasTakeoverMarker(context)) {
                    needsRestore = true;
                    restoreStockLocked();
                    if (needsRestore) return false;
                }
                EvsCommandResult preflight = runControl(
                        "test \"$(id -u)\" = 0 && echo ROOT_READY");
                if (!preflight.confirms("ROOT_READY")) {
                    failed = true;
                    AppLog.w(TAG, "hook root preflight failed channel=" + preflight.channel
                            + " code=" + preflight.exitCode + " output=" + preflight.output);
                    return false;
                }
                if (!AvmGate.mayTouchEngine(context)) return false;
                File dir = context.getExternalFilesDir(null);
                if (dir == null) dir = context.getCacheDir();
                File so = new File(dir, "libevs_hook.so");
                EvsCaptureStarter.copyAssetTo(context, ASSET, so);
                needsRestore = true;
                // 首次停原厂进程之前落盘；部分执行或进程被杀后仍能恢复。
                markTakeover();
                String out = runPriv(
                        "sh " + writeStartScript(so));
                if (!out.contains("HOOK_STARTED") || !awaitHealthyLocked(3000)) {
                    AppLog.w(TAG, "hook start failed: " + out.trim());
                    restoreStockLocked();
                    failed = true;
                    running = false;
                    return false;
                }
                failed = false;
                running = true;
                markTakeover();
                startWatchdogLocked();
                AppLog.i(TAG, "hook share started");
                return true;
            } catch (Throwable t) {
                AppLog.e(TAG, "hook start exception", t);
                if (needsRestore) restoreStockLocked();
                failed = true;
                running = false;
                return false;
            }
        }
    }

    /** 恢复 stock 服务；服务销毁或用户关闭实验开关时调用。 */
    public void stop() {
        synchronized (lock) {
            running = false;
            quiet = true;
            stopWatchdogLocked();
            if (!needsRestore && !hasTakeoverMarker(context)) return;
            // 360/倒车期间绝不换引擎（铁律 1）：restoreStockLocked 内部会判断，
            // 不满足窗口时只标记并挂一个重试线程，绝不在 360 里硬来。
            restoreStockLocked();
        }
    }

    /**
     * 服务销毁且 360 仍在前台时调用：什么都不做会留下 hooked 引擎一直占着，
     * 等用户下次挂 R 挡就是黑屏（I3 违反）。这里只挂推迟恢复，绝不当场换引擎。
     */
    public void deferRestore() {
        synchronized (lock) {
            if (!hasTakeoverMarker(context)) return;
            needsRestore = true;
            AppLog.w(TAG, "defer stock restore from destroy (AVM active)");
            scheduleDeferredRestoreLocked();
        }
    }

    private String runPriv(String command) {
        EvsCommandResult result = runControl(command);
        if (!result.ok) throw new IllegalStateException("channel=" + result.channel
                + " code=" + result.exitCode + " output=" + result.output);
        return result.output;
    }

    private EvsCommandResult runControl(String command) {
        return EvsCaptureStarter.runControlCommand(context, command, preferAdb);
    }

    private boolean isHealthyLocked() {
        try {
            String engine = runPriv(
                    "pidof evsrenderengine 2>/dev/null || true").trim();
            String app = runPriv(
                    "pidof evsapp 2>/dev/null || true").trim();
            String socket = runPriv(
                    "grep -c '@" + SOCKET + "' /proc/net/unix 2>/dev/null || true").trim();
            int engineCount = engine.isEmpty() ? 0 : engine.split("\\s+").length;
            int appCount = app.isEmpty() ? 0 : app.split("\\s+").length;
            int socketCount = 0;
            try {
                socketCount = Integer.parseInt(socket);
            } catch (Throwable ignored) {
            }
            // /proc/net/unix 里的抽象 socket 会同时列出监听端和每个已连接客户端，
            // 因此有客户端时计数是 2、3……而不是 1（2026-12-11 实车：
            // 严格的 "1".equals 让接管成功后仍判 unhealthy，随后 deferred restore
            // 把刚接管的引擎杀掉）。这里只要求监听/连接存在。
            boolean healthy = EvsHookHealth.isHealthy(engineCount, appCount, socketCount);
            if (!healthy) {
                AppLog.w(TAG, "health check: engine=" + engineCount
                        + " app=" + appCount + " sockets=" + socketCount);
            }
            return healthy;
        } catch (Throwable t) {
            AppLog.w(TAG, "health check failed: " + t.getMessage());
            return false;
        }
    }

    /** 接管脚本刚结束时进程/socket 可能还在收尾，给一个有界等待，避免假失败。 */
    private boolean awaitHealthyLocked(long timeoutMs) {
        long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
        do {
            if (isHealthyLocked()) return true;
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        } while (android.os.SystemClock.uptimeMillis() < deadline);
        return false;
    }

    private int enginePidCount() {
        try {
            String engine = runPriv("pidof evsrenderengine 2>/dev/null || true").trim();
            return engine.isEmpty() ? 0 : engine.split("\\s+").length;
        } catch (Throwable t) {
            return -1;
        }
    }

    private void startWatchdogLocked() {
        if (watchdog != null) return;
        Thread t = new Thread(() -> {
            while (running) {
                long interval = quiet ? 30_000L : WATCHDOG_INTERVAL_MS;
                try {
                    Thread.sleep(interval);
                } catch (InterruptedException e) {
                    return;
                }
                if (!running) return;
                // 非 360 期间不做 ADB 健康检查：避免每 5 秒拉 su/adb、
                // 产生 SELinux 日志和额外 IO；下次 360 会重新 start() 检查。
                if (quiet) continue;

                // B3：引擎进程消失 = 没有 camera owner，立刻救场（这是恢复，
                // 不是换引擎）；360 此时也一起没了，必须尽快拉回。
                int engines = enginePidCount();
                if (engines == 0) {
                    AppLog.w(TAG, "evsrenderengine gone, rescue stock services");
                    rescueStockLocked();
                    return;
                }

                if (isHealthyLocked()) continue;

                // B2：不健康 + 360 活跃 -> 只标记，绝不在 360 前台换引擎。
                if (!AvmGate.mayOpenCamera(context)) {
                    AppLog.w(TAG, "hook unhealthy but AVM active, mark only");
                    failed = true;
                    continue;
                }

                AppLog.w(TAG, "hook engine unhealthy, restoring stock");
                synchronized (lock) {
                    if (!running) return;
                    running = false;
                    failed = true;
                    restoreStockLocked();
                }
                return;
            }
        }, "EvsHookWatch");
        t.setDaemon(true);
        watchdog = t;
        t.start();
    }

    private void stopWatchdogLocked() {
        Thread t = watchdog;
        watchdog = null;
        if (t != null) t.interrupt();
    }

    private void restoreStockLocked() {
        // S-08 / 2026-12-10：恢复 = 把车修回原样，但绝不能落在 360 上。
        // 统一走 EvsStockGuard（空闲 + 稳定 10s）；不满足就推迟，并且必须有重试。
        int state = AvmGate.poll(context);
        long idleMs = AvmGate.getIdleMs(context);
        if (!EvsStockGuard.mayRestoreStock(state, idleMs, AvmGate.hasEverSeenAvm())) {
            AppLog.w(TAG, "defer stock restore: "
                    + EvsStockGuard.whyDeferRestore(state, idleMs));
            needsRestore = true;
            scheduleDeferredRestoreLocked();
            return;
        }
        // 台架实测（2026-12-10）：服务重建时旧实例的推迟线程不会退出，
        // 退出 360 后两个实例各跑一次恢复脚本（"stock restore" 出现 2 次）。
        // 恢复只允许执行一次，否则 evsapp 会被重复拉起/打断。
        synchronized (RESTORE_LOCK) {
            if (!needsRestore && !hasTakeoverMarker(context)) return;
            try {
                if (AppConfig.debugFlag("debug.evcam.restore_fail")) {
                    throw new IllegalStateException("bench: injected restore failure");
                }
                String out = runPriv(
                        "sh " + writeStopScript());
                if (!out.trim().equals("HOOK_STOPPED")) {
                    throw new IllegalStateException("restore not confirmed: " + out.trim());
                }
                AppLog.i(TAG, "stock restore: " + out.trim());
                needsRestore = false;
                clearTakeover();
            } catch (Throwable t) {
                needsRestore = true;
                AppLog.w(TAG, "stock restore failed, will retry: " + t.getMessage());
                scheduleDeferredRestoreLocked();
            }
        }
    }

    /**
     * 被推迟的恢复必须有人执行，否则 stock 一直停着 = 360 永久黑屏。
     *
     * <p>每 2s 复查一次，最多等 5 分钟；期间 360 一直开着就继续等，绝不在 360 内动引擎。
     * 线程在进程内唯一（{@link #RESTORE_LOCK} + {@link #restoreRetry}）。
     */
    private void scheduleDeferredRestoreLocked() {
        synchronized (RESTORE_LOCK) {
            Thread running = restoreRetry;
            if (running != null && running.isAlive()) return;
            final long intervalMs = EvsStockGuard.restoreRetryIntervalMs(
                    AppConfig.debugInt("debug.evcam.restore_retry_ms", 0));
            final int maxAttempts = EvsStockGuard.restoreRetryMaxAttempts(
                    AppConfig.debugInt("debug.evcam.restore_retry_max", 0));
            Thread t = new Thread(() -> {
                try {
                    for (int i = 0; EvsStockGuard.hasRestoreRetryBudget(i, maxAttempts); i++) {
                        if (!needsRestore) return;
                        try {
                            Thread.sleep(intervalMs);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (!needsRestore) return;
                        int state = AvmGate.poll(context);
                        long idleMs = AvmGate.getIdleMs(context);
                        if (!EvsStockGuard.mayRestoreStock(
                                state, idleMs, AvmGate.hasEverSeenAvm())) {
                            continue;
                        }
                        AppLog.i(TAG, "deferred stock restore executing: state=" + state
                                + " idle=" + idleMs + "ms");
                        synchronized (lock) {
                            if (needsRestore) restoreStockLocked();
                        }
                        if (!needsRestore) return;
                    }
                    AppLog.w(TAG, "deferred stock restore timeout after " + maxAttempts
                            + " attempts (" + (maxAttempts * intervalMs / 1000)
                            + "s), marker kept for next boot");
                } finally {
                    synchronized (RESTORE_LOCK) {
                        if (restoreRetry == Thread.currentThread()) restoreRetry = null;
                    }
                }
            }, "EvsStockRestore");
            t.setDaemon(true);
            restoreRetry = t;
            t.start();
        }
    }

    /** 引擎崩溃后的救场：拉起 stock 引擎与 evsapp，不注入 hook。 */
    private void rescueStockLocked() {
        synchronized (lock) {
        if (!AvmGate.mayTouchEngine(context)) {
            needsRestore = true;
            running = false;
            failed = true;
            scheduleDeferredRestoreLocked();
            return;
        }
        try {
            String out = runPriv("start evsrenderengine 2>/dev/null || true; "
                    + "start evsapp 2>/dev/null || true; "
                    + "pidof evsrenderengine >/dev/null && pidof evsapp >/dev/null"
                    + " && echo STOCK_READY");
            if (!out.trim().equals("STOCK_READY")) {
                throw new IllegalStateException("rescue not confirmed: " + out);
            }
            AppLog.i(TAG, "rescue stock: " + out.trim());
            needsRestore = false;
            clearTakeover();
        } catch (Throwable t) {
            needsRestore = true;
            scheduleDeferredRestoreLocked();
            AppLog.w(TAG, "rescue stock failed: " + t.getMessage());
        }
        running = false;
        failed = true;
        }
    }

    private File writeStartScript(File localSo) throws Exception {
        File script = new File(context.getCacheDir(), "evs_hook_start.sh");
        String t = runtimeDir();
        String text =
                "#!/system/bin/sh\n" +
                "T=" + t + "\n" +
                "mkdir -p $T || exit 1\n" +
                "cp " + localSo.getAbsolutePath() + " $T/libevs_hook.so || exit 1\n" +
                "chmod 755 $T/libevs_hook.so || exit 1\n" +
                "stop evsapp 2>/dev/null || true\n" +
                "stop evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "killall evsapp evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "cd $T\n" +
                "setsid env LD_PRELOAD=$T/libevs_hook.so"
                + " EVCAM_HOOK_SOCKET=" + SOCKET
                + " EVCAM_HOOK_INTERVAL_MS=100 EVCAM_HOOK_MAX_FRAMES=0"
                + " /system/bin/evsrenderengine"
                + " >$T/evs_engine_hook.log 2>&1 </dev/null &\n" +
                "sleep 2\n" +
                "setsid /system/bin/evsapp"
                + " >$T/evsapp_hook.log 2>&1 </dev/null &\n" +
                "sleep 2\n" +
                "pidof evsrenderengine >/dev/null && pidof evsapp >/dev/null || exit 1\n" +
                "echo HOOK_STARTED\n";
        writeFile(script, text);
        return script;
    }

    private File writeStopScript() throws Exception {
        File script = new File(context.getCacheDir(), "evs_hook_stop.sh");
        String text =
                "#!/system/bin/sh\n" +
                "killall evsapp evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "start evsrenderengine 2>/dev/null || true\n" +
                "start evsapp 2>/dev/null || true\n" +
                "sleep 2\n" +
                "test \"$(getprop init.svc.evsrenderengine)\" = running || exit 1\n" +
                "test \"$(getprop init.svc.evsapp)\" = running || exit 1\n" +
                "pidof evsrenderengine >/dev/null && pidof evsapp >/dev/null || exit 1\n" +
                "echo HOOK_STOPPED\n";
        writeFile(script, text);
        return script;
    }

    private static void writeFile(File file, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file);
             OutputStreamWriter writer = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
            writer.write(text);
        }
    }
}
