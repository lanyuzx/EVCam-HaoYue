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
    private static final String TMP_SO = "/data/local/tmp/libevs_hook.so";
    private static final String SOCKET = EvsRawClient.HOOK_SOCKET_NAME;
    private static final long WATCHDOG_INTERVAL_MS = 5000;

    private final Context context;
    private final AppConfig config;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile boolean failed;
    /** 是否已经停掉 stock 服务、需要恢复。 */
    private volatile boolean needsRestore;
    private volatile Thread watchdog;

    public EvsHookShareController(Context context) {
        this.context = context.getApplicationContext();
        this.config = new AppConfig(this.context);
    }

    public boolean isRunning() {
        return running;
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
                String socket = EvsCaptureStarter.runRootCommand(
                        "grep -c '@" + SOCKET + "' /proc/net/unix 2>/dev/null || true",
                        5000).trim();
                String init = EvsCaptureStarter.runRootCommand(
                        "getprop init.svc.evsrenderengine", 5000).trim();
                if ((!socket.isEmpty() && !"0".equals(socket))
                        || "stopped".equals(init)) {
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
            if (!EvsCaptureStarter.isDirectRootAvailable()) {
                AppLog.w(TAG, "hook share requires direct su");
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
                String out = EvsCaptureStarter.runRootCommand(
                        "sh " + writeStartScript(so), 35000);
                if (!out.contains("HOOK_STARTED") || !isHealthyLocked()) {
                    AppLog.w(TAG, "hook start failed: " + out.trim());
                    restoreStockLocked();
                    failed = true;
                    running = false;
                    return false;
                }
                failed = false;
                running = true;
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
            stopWatchdogLocked();
            if (needsRestore) restoreStockLocked();
        }
    }

    private boolean isHealthyLocked() {
        try {
            String engine = EvsCaptureStarter.runRootCommand(
                    "pidof evsrenderengine 2>/dev/null || true", 5000).trim();
            String app = EvsCaptureStarter.runRootCommand(
                    "pidof evsapp 2>/dev/null || true", 5000).trim();
            String socket = EvsCaptureStarter.runRootCommand(
                    "grep -c '@" + SOCKET + "' /proc/net/unix 2>/dev/null || true",
                    5000).trim();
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
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
                if (!running) return;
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
            String out = EvsCaptureStarter.runRootCommand(
                    "sh " + writeStopScript(), 25000);
            AppLog.i(TAG, "stock restore: " + out.trim());
            needsRestore = false;
        } catch (Throwable t) {
            AppLog.w(TAG, "stock restore failed: " + t.getMessage());
        }
    }

    private File writeStartScript(File localSo) throws Exception {
        File script = new File(context.getCacheDir(), "evs_hook_start.sh");
        String text =
                "#!/system/bin/sh\n" +
                "stop evsapp 2>/dev/null || true\n" +
                "stop evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "killall evsapp evsrenderengine 2>/dev/null || true\n" +
                "sleep 1\n" +
                "cp " + localSo.getAbsolutePath() + " " + TMP_SO + "\n" +
                "chmod 755 " + TMP_SO + "\n" +
                "cd /data/local/tmp\n" +
                "setsid env LD_PRELOAD=" + TMP_SO
                + " EVCAM_HOOK_SOCKET=" + SOCKET
                + " EVCAM_HOOK_INTERVAL_MS=100 EVCAM_HOOK_MAX_FRAMES=0"
                + " /system/bin/evsrenderengine"
                + " >/data/local/tmp/evs_engine_hook.log 2>&1 </dev/null &\n" +
                "sleep 2\n" +
                "setsid /system/bin/evsapp"
                + " >/data/local/tmp/evsapp_hook.log 2>&1 </dev/null &\n" +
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
