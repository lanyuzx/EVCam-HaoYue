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
    private final Object lock = new Object();

    private volatile boolean running;
    /** 非 360 期间降频/跳过 ADB 健康检查，避免每 5 秒拉一次 su/adb。 */
    private volatile boolean quiet;
    private volatile boolean failed;
    /** 是否已经停掉 stock 服务、需要恢复。 */
    private volatile boolean needsRestore;
    private volatile Thread watchdog;
    /** system uid 下 evsrenderengine 仍需要 root/图形权限，失败后改走本地 ADB。 */
    private volatile boolean preferAdb;

    public EvsHookShareController(Context context) {
        this.context = context.getApplicationContext();
        this.config = new AppConfig(this.context);
        // system uid 直接起 evsrenderengine 会 EGL_BAD_ALLOC；不要先跑一遍
        // 失败路径，直接使用本地 ADB 的 su 0，减少 360 开始时的空窗。
        if (EvsCaptureStarter.canRunAsSystem()) {
            preferAdb = true;
        }
    }

    public boolean isRunning() {
        return running;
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
            if (marker != null) marker.createNewFile();
        } catch (Throwable t) {
            AppLog.w(TAG, "write hook marker failed: " + t.getMessage());
        }
    }

    private void clearTakeover() {
        try {
            File marker = takeoverMarker();
            if (marker != null && marker.exists()) marker.delete();
        } catch (Throwable ignored) {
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
     * 清理上一次运行残留的 hooked 引擎（例如用户关闭实验开关后重启服务）。
     * 360 正在前台时不动，避免把倒车影像停掉。
     */
    public void restoreIfHooked() {
        synchronized (lock) {
            if (AvmForegroundMonitor.isAvmActive(context)) {
                AppLog.w(TAG, "AVM active, keep hooked engine");
                return;
            }
            try {
                File marker = takeoverMarker();
                boolean marked = marker != null && marker.isFile();
                String socket = runPriv(
                        "grep -c '@" + SOCKET + "' /proc/net/unix 2>/dev/null || true").trim();
                String init = runPriv(
                        "getprop init.svc.evsrenderengine").trim();
                // 只有“确实接管过”或 hook socket 还在时才恢复 stock。
                // 冷启动时 init.svc.evsrenderengine=stopped 是正常状态，
                // 不能据此启动 stock，否则会抢占 avm 摄像头，导致 daemon 永远打不开。
                if (marked || (!socket.isEmpty() && !"0".equals(socket))) {
                    AppLog.w(TAG, "stale hook takeover detected (marker=" + marked
                            + ", socket=" + socket + ", init=" + init + "), restoring stock");
                    needsRestore = true;
                    restoreStockLocked();
                }
            } catch (Throwable t) {
                AppLog.w(TAG, "stale hook check failed: " + t.getMessage());
            }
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
            if (AvmForegroundMonitor.isAvmActive(context)) {
                AppLog.w(TAG, "AVM active, defer hook takeover");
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
                File dir = context.getExternalFilesDir(null);
                if (dir == null) dir = context.getCacheDir();
                File so = new File(dir, "libevs_hook.so");
                EvsCaptureStarter.copyAssetTo(context, ASSET, so);
                needsRestore = true;
                String out = runPriv(
                        "sh " + writeStartScript(so));
                if ((!out.contains("HOOK_STARTED") || !isHealthyLocked())
                        && !preferAdb && EvsCaptureStarter.canRunAsSystem()) {
                    // system uid 能写 /data/system、能起 daemon，但 evsrenderengine
                    // 的 EGL 仍需要 root；失败后改用本地 ADB 的 su 0。
                    AppLog.w(TAG, "system uid hook failed, retry via local adb");
                    preferAdb = true;
                    restoreStockLocked();
                    out = runPriv("sh " + writeStartScript(so));
                }
                if (!out.contains("HOOK_STARTED") || !isHealthyLocked()) {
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
            if (needsRestore) restoreStockLocked();
        }
    }

    private String runPriv(String command) {
        if (preferAdb) {
            return EvsCaptureStarter.runRootCommandAdb(context, command);
        }
        return EvsCaptureStarter.runRootCommand(context, command);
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
            return engineCount == 1 && appCount == 1 && !"0".equals(socket);
        } catch (Throwable t) {
            AppLog.w(TAG, "health check failed: " + t.getMessage());
            return false;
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
                if (isHealthyLocked()) continue;
                AppLog.w(TAG, "hook engine unhealthy, restoring stock");
                synchronized (lock) {
                    if (!running) return;
                    running = false;
                    failed = true;
                    restoreStockLocked();
                }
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
        try {
            String out = runPriv(
                    "sh " + writeStopScript());
            AppLog.i(TAG, "stock restore: " + out.trim());
            needsRestore = false;
            clearTakeover();
        } catch (Throwable t) {
            AppLog.w(TAG, "stock restore failed: " + t.getMessage());
        }
    }

    private File writeStartScript(File localSo) throws Exception {
        File script = new File(context.getCacheDir(), "evs_hook_start.sh");
        String t = runtimeDir();
        String text =
                "#!/system/bin/sh\n" +
                "T=" + t + "\n" +
                "mkdir -p $T\n" +
                "stop evsapp 2>/dev/null || true\n" +
                "stop evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "killall evsapp evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "cp " + localSo.getAbsolutePath() + " $T/libevs_hook.so\n" +
                "chmod 755 $T/libevs_hook.so\n" +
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
