package com.kooo.evcam;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * App 自己启动 EVS 采集链路。
 *
 * 步骤：
 *   1. 把 assets 里的 libevs_hook.so 复制到 App 外部目录；
 *   2. 写一个启动脚本；
 *   3. 通过本地 ADB（127.0.0.1:5555）以 shell 用户执行 su 0 sh 脚本；
 *   4. 脚本重启带 LD_PRELOAD 的 evsrenderengine / evsapp。
 *
 * 首次使用需要把 App 的 adbkey.pub 加入车机 /data/misc/adb/adb_keys。
 */
public class EvsCaptureStarter {

    private static final String TAG = "EvsCaptureStarter";

    /**
     * 串行化 daemon 启停。
     *
     * <p>watchdog（stall / coexist）与 AVM 恢复是两个不同线程，过去会同时执行
     * restart 脚本：一个脚本刚把 daemon 起来，另一个脚本又在 {@code cp} 覆盖正在执行的
     * 二进制（实测 "Text file busy"）并重新 stop/start。轻则日志噪声，重则把刚起来的
     * daemon 打掉、直到下一轮才恢复录制。
     */
    private static final Object DAEMON_LOCK = new Object();

    /** 刚成功重启过这么久之内，忽略重复 restart 请求（socket 仍可用时）。 */
    private static final long MIN_RESTART_INTERVAL_MS = 3_000L;
    /** 上一次 restart 成功的时间（uptimeMillis）。 */
    private static long sLastRestartAt;

    public static class Result {
        public final boolean ok;
        public final String message;

        public Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    /**
     * 直接 su 是否可用。
     *
     * 普通 App 走本地 ADB；如果 App 是平台签名 + sharedUserId=android.uid.shell，
     * 它本身就属于 shell 组，可以直接执行 /system/xbin/su，不需要 adb key。
     */
    private static volatile int sDirectSu = -1;
    private static volatile String sSuPath;
    private static volatile String sSuError = "";
    private static volatile String sLastStatus = "none";

    /** 平台版/本地 root 是否可直接执行特权命令。 */
    public static boolean isDirectRootAvailable() {
        return canExecuteSu() || canRunAsSystem();
    }

    /** 供实验性 hook 控制器执行特权脚本；调用前先检查 isDirectRootAvailable()。 */
    public static String runRootCommand(String command, long timeoutMs) throws Exception {
        if (canExecuteSu()) return runDirectSu(command, timeoutMs);
        if (canRunAsSystem()) return runDirectShell(command, timeoutMs);
        throw new IllegalStateException("no privileged backend");
    }

    /** system uid 变体：直接以 uid 1000 执行特权命令。 */
    public static boolean canRunAsSystem() {
        return android.os.Process.myUid() == 1000;
    }

    /**
     * 特权二进制的运行时目录。
     * shell/ADB 路径用 /data/local/tmp；system uid 进程不能写 /data/local/tmp，
     * 但 system_app 可以写 /data/system，因此使用独立子目录。
     */
    public static String getRuntimeDir() {
        return canRunAsSystem() ? "/data/system/evcam" : "/data/local/tmp";
    }

    /** 把 APK 内 assets 复制到应用可读文件，供 root 脚本再复制到 /data/local/tmp。 */
    public static void copyAssetTo(Context context, String asset, File target) throws Exception {
        copyAsset(context, asset, target);
    }

    public static String getLastStatus() {
        return sLastStatus;
    }

    public static String diagnoseSu() {
        boolean ok = canExecuteSu();
        String err = sSuError == null ? "" : sSuError.trim();
        if (err.length() > 300) err = err.substring(0, 300) + "…";
        return "available=" + ok + " path=" + sSuPath
                + " uid=" + android.os.Process.myUid()
                + (err.isEmpty() ? "" : " error=" + err);
    }

    /** 扫描 /proc 找 evs_camera_daemon 的 pid。 */
    public static String findDaemonPid() {
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return "unknown";
            for (File p : procs) {
                if (!p.getName().matches("\\d+")) continue;
                String cmdline = readText(new File(p, "cmdline"));
                if (cmdline != null && cmdline.contains("evs_camera_daemon")) {
                    return p.getName();
                }
            }
            return "not running";
        } catch (Throwable t) {
            return "scan failed: " + t;
        }
    }

    private static boolean isDaemonAlive() {
        String pid = findDaemonPid();
        return pid != null && pid.matches("\\d+");
    }

    /** 读取 daemon 日志尾部，供诊断报告使用。 */
    public static String readDaemonLog(Context context) {
        String direct = readText(new File(getRuntimeDir(), "evs_camera_daemon.log"));
        if (direct != null && !direct.trim().isEmpty()) {
            return tail(direct, 6000);
        }
        try {
            String cmd = "tail -n 60 " + getRuntimeDir() + "/evs_camera_daemon.log 2>/dev/null";
            String out = canExecuteSu()
                    ? runDirectSu(cmd, 8000)
                    : AdbLocalShell.runRoot(context, "su 0 sh -c '" + cmd + "'");
            if (out == null || out.trim().isEmpty()) {
                return "(empty or not readable)";
            }
            return tail(out, 6000);
        } catch (Throwable t) {
            return "(read failed: " + t + ")";
        }
    }

    private static String readText(File file) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 256 * 1024) break;
            }
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String tail(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(text.length() - maxChars);
    }

    private static boolean canExecuteSu() {
        int cached = sDirectSu;
        if (cached != -1) return cached == 1;
        String[] candidates = {
                "su", "/system/xbin/su", "/system/bin/su", "/sbin/su",
                "/su/bin/su", "/debug_ramdisk/su"
        };
        boolean ok = false;
        StringBuilder errors = new StringBuilder();
        for (String su : candidates) {
            try {
                // 平台版 App 运行在 zygote 域，直接 exec su 可能被 SELinux 拒绝；
                // 通过 /system/bin/sh 再执行 su 可以正常拿到 root（实车验证）。
                Process p = new ProcessBuilder("sh", "-c", su + " 0 id")
                        .redirectErrorStream(true).start();
                String out = readProcess(p, 3000);
                if (out.contains("uid=0")) {
                    sSuPath = su;
                    ok = true;
                    break;
                }
                errors.append(su).append(": ").append(out.trim()).append("; ");
            } catch (Throwable t) {
                errors.append(su).append(": ").append(t.getMessage()).append("; ");
            }
        }
        sSuError = errors.toString();
        sDirectSu = ok ? 1 : 0;
        AppLog.i(TAG, "direct su available=" + ok + " path=" + sSuPath
                + " error=" + sSuError);
        return ok;
    }

    private static String readProcess(Process p, long timeoutMs) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[1024];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            } catch (Throwable ignored) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroy();
            }
            reader.join(500);
        } catch (Throwable ignored) {
            p.destroy();
        }
        try {
            return buf.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String runDirectRoot(String script) throws Exception {
        return runDirectSu("sh " + script, 25000);
    }

    private static String runDirectSu(String command, long timeoutMs) throws Exception {
        String su = sSuPath != null ? sSuPath : "su";
        Process p = new ProcessBuilder("sh", "-c", su + " 0 " + command)
                .redirectErrorStream(true).start();
        return readProcess(p, timeoutMs);
    }

    /**
     * 停止 daemon 并释放 EVS 摄像头。
     * 供 360/倒车避让时调用，避免原生 AVM 打开同一个摄像头时卡死。
     */
    public static Result stopDaemon(Context context) {
        sLastStatus = "stop: starting";
        try {
            // 先 SIGTERM，让 daemon 自己关掉 /dev/video 和 socket，不直接 -9。
            String command = "killall evs_camera_daemon 2>/dev/null; echo DAEMON_STOPPED";
            String output;
            boolean directSu = canExecuteSu();
            if (directSu) {
                AppLog.i(TAG, "stopping daemon via direct su");
                output = runDirectSu(command, 12000);
            } else {
                if (canRunDaemonDirectly() && stopDirectDaemon()) {
                    sLastStatus = "stop: direct exec ok";
                    return new Result(true, "daemon stopped without adb");
                }
                AppLog.i(TAG, "stopping daemon via local adb");
                output = AdbLocalShell.runRoot(context,
                        "su 0 sh -c '" + command + "'");
            }
            AppLog.i(TAG, "daemon stop output: " + output);

            // killall 返回不代表进程已经退出。给 daemon 最多 800ms 优雅退出；
            // 还占着 /dev/video 时再 SIGKILL，避免原车 360 打开 avm 卡死。
            for (int i = 0; i < 8 && isDaemonAlive(); i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
            }
            boolean kill9 = false;
            if (isDaemonAlive()) {
                String kill9Cmd = "killall -9 evs_camera_daemon 2>/dev/null; "
                        + "echo DAEMON_KILLED9";
                try {
                    if (canExecuteSu()) {
                        runDirectSu(kill9Cmd, 5000);
                    } else if (canRunAsSystem()) {
                        runDirectShell(kill9Cmd, 5000);
                    } else {
                        AdbLocalShell.runRoot(context,
                                "su 0 sh -c '" + kill9Cmd + "'");
                    }
                    kill9 = true;
                    AppLog.w(TAG, "daemon still alive after SIGTERM, sent SIGKILL");
                } catch (Throwable t) {
                    AppLog.w(TAG, "SIGKILL daemon failed: " + t.getMessage());
                }
                for (int i = 0; i < 5 && isDaemonAlive(); i++) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                    }
                }
            }

            boolean dead = !isDaemonAlive();
            sLastStatus = "stop: dead=" + dead + " kill9=" + kill9
                    + " pid=" + findDaemonPid();
            if (!dead) {
                // 摄像头没释放，调用方（360 避让）必须知道，不能当成功。
                AppLog.w(TAG, "daemon still alive: " + sLastStatus);
                return new Result(false, sLastStatus);
            }
            return new Result(true, "daemon stopped" + (kill9 ? " (SIGKILL)" : ""));
        } catch (Throwable t) {
            sLastStatus = "stop: error " + t;
            AppLog.e(TAG, "stopDaemon failed", t);
            return new Result(false, t.toString());
        }
    }

    /** 检查 @evcam_evs 是否已有 daemon 在监听；有就不要再重启。 */
    public static boolean isSocketAvailable() {
        android.net.LocalSocket socket = new android.net.LocalSocket();
        try {
            socket.connect(new android.net.LocalSocketAddress(
                    "evcam_evs", android.net.LocalSocketAddress.Namespace.ABSTRACT));
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    /** 检查 hook 链路是否已在监听（引擎已接管/上次进程残留）。 */
    public static boolean isHookSocketAvailable() {
        android.net.LocalSocket socket = new android.net.LocalSocket();
        try {
            socket.connect(new android.net.LocalSocketAddress(
                    EvsRawClient.HOOK_SOCKET_NAME,
                    android.net.LocalSocketAddress.Namespace.ABSTRACT));
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static volatile boolean sForceUsed = false;

    /**
     * 恒 false，保留仅为通知栏/日志 API 兼容。
     *
     * <p>2026-12-10 P0：force 兜底已永久删除，见 {@link EvsStockGuard#mayStopStock}。
     */
    public static boolean wasForceUsed() {
        return sForceUsed;
    }

    /**
     * 正常启动 daemon（只在 AVM 空闲时）。
     *
     * <p><b>不再有 force 兜底。</b>旧实现在这里失败后会停掉原厂 evsapp / evsrenderengine
     * 并 killall（具体命令见 git 历史），且没有任何路径恢复 —— 用户下一次挂 R 挡/打转向灯时
     * 原厂 360 就是黑屏，只能重启车机（v163 实车现场）。现在拿不到相机就如实失败，交给上层走
     * "暂停/无画面"分支，绝不拿 360 换录像。
     */
    public static Result ensure(Context context) {
        synchronized (DAEMON_LOCK) {
            return ensureLocked(context);
        }
    }

    private static Result ensureLocked(Context context) {
        sForceUsed = false;
        // 360/倒车（含退出静默期）都不启动 daemon，避免和原车引擎抢 avm 摄像头。
        // AvmGate 是粘滞判断，比瞬间检测更保守（PENDING 也算占用）。
        if (!AvmGate.mayOpenCamera(context)) {
            sLastStatus = "ensure: AVM active/settling, skipped";
            AppLog.w(TAG, "skip EVS daemon start: AVM active or settling");
            return new Result(false, "AVM active");
        }
        Result normal = ensureInternal(context);
        if (normal.ok) return normal;
        if (isSocketAvailable()) return new Result(true, "daemon already running");

        sLastStatus = "ensure: failed, force path disabled (" + normal.message + ")";
        AppLog.w(TAG, "normal ensure failed, force path disabled by design: "
                + normal.message + " (stopping stock would black out the native 360)");
        return normal;
    }

    /**
     * daemon 二进制版本标记。每次替换 assets/evs_hook/evs_camera_daemon 时递增，
     * App 启动时发现设备上运行的是旧版本会自动重启 daemon。
     */
    public static final String DAEMON_VERSION = "v113-10fps";
    private static final String PREF_DAEMON = "evs_daemon";
    private static final String KEY_DAEMON_VERSION = "daemon_version";

    /**
     * 确保设备上运行的是当前 APK 自带的 daemon 版本。
     * 用于覆盖安装后旧 daemon 仍在运行、socket 仍可连的情况。
     */
    public static Result ensureOrUpgrade(Context context) {
        synchronized (DAEMON_LOCK) {
            return ensureOrUpgradeLocked(context);
        }
    }

    private static Result ensureOrUpgradeLocked(Context context) {
        if (!AvmGate.mayOpenCamera(context)) {
            sLastStatus = "ensureOrUpgrade: AVM active/settling, skipped";
            return new Result(false, "AVM active");
        }
        String installed = context.getSharedPreferences(PREF_DAEMON, Context.MODE_PRIVATE)
                .getString(KEY_DAEMON_VERSION, "");
        if (DAEMON_VERSION.equals(installed) && isSocketAvailable()) {
            sLastStatus = "daemon up to date " + DAEMON_VERSION;
            return new Result(true, "daemon up to date");
        }
        AppLog.i(TAG, "daemon version changed/missing: installed=" + installed
                + " expected=" + DAEMON_VERSION);
        // 版本升级必须真的重启，不能被"刚重启过"去重掉。
        Result result = restartDaemon(context, false);
        if (result.ok) {
            context.getSharedPreferences(PREF_DAEMON, Context.MODE_PRIVATE)
                    .edit().putString(KEY_DAEMON_VERSION, DAEMON_VERSION).apply();
        }
        return result;
    }

    private static Result ensureInternal(Context context) {
        sLastStatus = "ensure: starting";
        try {
            // 最后一道闸：任何 openCamera 都必须发生在 AVM 空闲。
            if (!AvmGate.mayOpenCamera(context)) {
                sLastStatus = "ensure: AVM active, skipped";
                return new Result(false, "AVM active");
            }
            if (isSocketAvailable()) {
                sLastStatus = "ensure: already running";
                return new Result(true, "daemon already running");
            }
            File dir = new File(context.getExternalFilesDir(null), "evs_hook");
            if (!dir.exists() && !dir.mkdirs()) {
                return new Result(false, "无法创建 evs_hook 目录");
            }

            File daemon = new File(dir, "evs_camera_daemon");
            File script = new File(dir, "start_evs_daemon.sh");
            copyAsset(context, "evs_hook/evs_camera_daemon", daemon);
            writeScript(script, dir.getAbsolutePath(), getRuntimeDir());

            String output;
            if (canExecuteSu()) {
                AppLog.i(TAG, "starting capture via direct su");
                output = runDirectRoot(script.getAbsolutePath());
            } else if (canRunAsSystem()) {
                // system uid 变体：直接跑脚本、起 daemon 都不需要 ADB。
                AppLog.i(TAG, "starting capture via system uid");
                output = runDirectShell("sh " + script.getAbsolutePath(), 25000);
            } else {
                // 平台签名 + shell uid 的包，即使 su 不可用，也可以直接以
                // shell 身份启动 daemon（不经过 adb，也不需要 adb key）。
                if (canRunDaemonDirectly()) {
                    AppLog.i(TAG, "direct su unavailable, try direct exec as shell uid");
                    Result direct = ensureDirectExec(context);
                    if (direct.ok) {
                        sLastStatus = "ensure: direct exec ok";
                        return direct;
                    }
                    AppLog.w(TAG, "direct exec failed: " + direct.message);
                }
                String command = "su 0 sh " + script.getAbsolutePath();
                AppLog.i(TAG, "starting capture via local adb: " + command);
                output = AdbLocalShell.runRoot(context, command);
            }
            AppLog.i(TAG, "capture start output: " + output);

            if (output.contains("DAEMON_FAIL")
                    || output.contains("Permission denied")
                    || output.contains("not found")
                    || output.trim().isEmpty()) {
                sLastStatus = "ensure: fail " + output.trim();
                return new Result(false, output.trim());
            }
            // daemon 只有在 openCamera 成功后才会 listen。
            // 等 socket 真正可连，才能确认摄像头确实打开了。
            if (!waitSocket(15000)) {
                sLastStatus = "ensure: socket timeout " 
                        + output.trim();
                return new Result(false, "daemon started but socket not ready: " + output.trim());
            }
            sLastStatus = "ensure: ok " + output.trim();
            return new Result(true, output.trim());
        } catch (Throwable t) {
            sLastStatus = "ensure: error " + t;
            AppLog.e(TAG, "ensure failed", t);
            return new Result(false, t.toString());
        }
    }

    private static boolean waitSocket(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (isSocketAvailable()) return true;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return isSocketAvailable();
    }

    /**
     * 执行一条 root 命令（优先直接 su，否则本地 ADB）。
     * 供诊断报告读取 lshal / ps 使用。
     */
    public static String runRootCommand(Context context, String command) {
        try {
            if (canExecuteSu()) {
                return runDirectSu(command, 8000);
            }
            if (canRunAsSystem()) {
                return runDirectShell(command, 12000);
            }
            // 平台 shell uid 的 zygote 进程 CapBnd=0，su 会报 setgid failed；
            // 因此 hook/stock 控制仍走本地 ADB（或者后续的特权 helper）。
            return AdbLocalShell.runRoot(context, "su 0 sh -c " + EvsCommandResult.shellQuote(command));
        } catch (Throwable t) {
            return "(failed: " + t + ")";
        }
    }

    /** 强制走本地 ADB 的 root shell；system uid 下 hook 引擎仍需要 root。 */
    public static String runRootCommandAdb(Context context, String command) {
        try {
            return AdbLocalShell.runRoot(context, "su 0 sh -c " + EvsCommandResult.shellQuote(command));
        } catch (Throwable t) {
            return "(failed: " + t + ")";
        }
    }

    /** 控制路径不能用 runRootCommand 的诊断字符串判断成功。 */
    public static EvsCommandResult runControlCommand(Context context, String command,
                                                      boolean forceAdb) {
        String token = "EVCAM_RC_" + java.util.UUID.randomUUID().toString().replace("-", "");
        String wrapped = EvsCommandResult.wrap(command, token);
        String channel = forceAdb ? "adb-root" : "direct-root";
        try {
            // debug 台架复现实车的断桥返回，不执行任何控制命令；release 恒关闭。
            if (AppConfig.debugFlag("debug.evcam.control_fail")) {
                return EvsCommandResult.failure(channel,
                        new java.net.ConnectException("bench: ECONNREFUSED"));
            }
            String out;
            if (!forceAdb && canExecuteSu()) {
                out = runDirectSu(wrapped, 15000);
            } else {
                channel = "adb-root";
                out = AdbLocalShell.runRoot(context,
                        "su 0 sh -c " + EvsCommandResult.shellQuote(wrapped));
            }
            return EvsCommandResult.parse(channel, out, token);
        } catch (Throwable t) {
            return EvsCommandResult.failure(channel, t);
        }
    }

    private static boolean canRunShellDirectly() {
        return android.os.Process.myUid() == 2000;
    }

    private static String runDirectShell(String command, long timeoutMs) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true).start();
        return readProcess(p, timeoutMs);
    }

    private static boolean canRunDaemonDirectly() {
        // 平台签名 + sharedUserId=shell（2000）或 system（1000）
        int uid = android.os.Process.myUid();
        return uid == 2000 || uid == 1000;
    }

    private static boolean stopDirectDaemon() {
        try {
            Process process = new ProcessBuilder("killall", "evs_camera_daemon")
                    .redirectErrorStream(true).start();
            readProcess(process, 1000);
            for (int i = 0; i < 8 && (isDaemonAlive() || isSocketAvailable()); i++) {
                Thread.sleep(100);
            }
            return !isDaemonAlive() && !isSocketAvailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            AppLog.w(TAG, "direct daemon stop failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * 不经过 su、不经过 adb，直接以 App 自己的 shell uid 启动 daemon。
     * 适用于 su 被 SELinux 拒绝、但 SELinux 允许 shell 打开 EVS 的车机。
     */
    private static Result ensureDirectExec(Context context) {
        try {
            if (!AvmGate.mayOpenCamera(context) || !stopDirectDaemon()) {
                return new Result(false, "AVM active or previous daemon still running");
            }
            File tmp = new File("/data/local/tmp/evs_camera_daemon");
            copyAsset(context, "evs_hook/evs_camera_daemon", tmp);
            tmp.setExecutable(true, false);

            if (!AvmGate.mayOpenCamera(context)) return new Result(false, "AVM active");
            String cmd = "cd /data/local/tmp; "
                    + "setsid /data/local/tmp/evs_camera_daemon "
                    + ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &";
            Process p = new ProcessBuilder("sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            String out = readProcess(p, 5000);
            AppLog.i(TAG, "direct exec output: " + out);

            long deadline = android.os.SystemClock.uptimeMillis() + 5000;
            while (!isSocketAvailable() && android.os.SystemClock.uptimeMillis() < deadline
                    && AvmGate.mayOpenCamera(context)) {
                Thread.sleep(200);
            }
            if (!AvmGate.mayOpenCamera(context)) {
                stopDirectDaemon();
                return new Result(false, "AVM active during direct start");
            }
            if (!isSocketAvailable()) {
                sLastStatus = "ensure: direct exec socket timeout";
                return new Result(false, "direct exec socket timeout " + out.trim());
            }
            sLastStatus = "ensure: direct exec ok";
            return new Result(true, "direct exec ok " + out.trim());
        } catch (Throwable t) {
            sLastStatus = "ensure: direct exec error " + t;
            AppLog.e(TAG, "direct exec failed", t);
            return new Result(false, "direct exec error " + t);
        }
    }

    /**
     * 只重启 daemon 进程，不动 stock evsapp / evsrenderengine。
     * 供录制服务看门狗在 daemon 崩溃或断流时调用。
     */
    public static Result restartDaemon(Context context) {
        return restartDaemon(context, true);
    }

    /**
     * @param dedupe true 时，若 3s 内刚成功重启过且 socket 仍可用，直接返回成功
     *               （避免 watchdog 与 AVM 恢复同时跑两遍脚本）。
     */
    static Result restartDaemon(Context context, boolean dedupe) {
        synchronized (DAEMON_LOCK) {
            long now = android.os.SystemClock.uptimeMillis();
            if (shouldSkipDuplicateRestart(now, sLastRestartAt,
                    isSocketAvailable(), dedupe)) {
                sLastStatus = "restart: skipped duplicate ("
                        + (now - sLastRestartAt) + "ms ago)";
                AppLog.i(TAG, "skip duplicate EVS daemon restart: last success "
                        + (now - sLastRestartAt) + "ms ago, socket alive");
                return new Result(true, "recently restarted");
            }
            Result r = restartDaemonLocked(context);
            if (r.ok) sLastRestartAt = android.os.SystemClock.uptimeMillis();
            return r;
        }
    }

    /**
     * 纯函数：这次 restart 是否应被"刚重启过"去重。
     *
     * <p>必须同时满足：调用方允许去重、socket 仍活着、3s 内成功重启过。
     * 版本升级（dedupe=false）永远不跳过；socket 已死也不跳过（那是真故障）。
     */
    static boolean shouldSkipDuplicateRestart(long now, long lastSuccessAt,
                                              boolean socketAlive, boolean dedupe) {
        return dedupe && socketAlive && lastSuccessAt > 0
                && now >= lastSuccessAt
                && now - lastSuccessAt < MIN_RESTART_INTERVAL_MS;
    }

    private static Result restartDaemonLocked(Context context) {
        sLastStatus = "restart: starting";
        // 看门狗/恢复流程在 360 活跃或退出静默期内都不能重启 daemon。
        if (!AvmGate.mayOpenCamera(context)) {
            sLastStatus = "restart: AVM active/settling, skipped";
            AppLog.w(TAG, "skip EVS daemon restart: AVM active or settling");
            return new Result(false, "AVM active");
        }
        try {
            File dir = new File(context.getExternalFilesDir(null), "evs_hook");
            if (!dir.exists() && !dir.mkdirs()) {
                return new Result(false, "无法创建 evs_hook 目录");
            }
            File daemon = new File(dir, "evs_camera_daemon");
            File script = new File(dir, "restart_evs_daemon.sh");
            copyAsset(context, "evs_hook/evs_camera_daemon", daemon);
            writeRestartScript(script, dir.getAbsolutePath(), getRuntimeDir());

            String output;
            if (canExecuteSu()) {
                AppLog.i(TAG, "restarting daemon via direct su: " + script);
                output = runDirectRoot(script.getAbsolutePath());
            } else if (canRunAsSystem()) {
                AppLog.i(TAG, "restarting daemon via system uid: " + script);
                output = runDirectShell("sh " + script.getAbsolutePath(), 25000);
            } else {
                if (canRunDaemonDirectly()) {
                    Result direct = ensureDirectExec(context);
                    if (direct.ok) return direct;
                    AppLog.w(TAG, "restart direct exec failed: " + direct.message);
                }
                if (!AvmGate.mayOpenCamera(context)) {
                    return new Result(false, "AVM active");
                }
                String command = "su 0 sh " + script.getAbsolutePath();
                AppLog.i(TAG, "restarting daemon via local adb: " + command);
                output = AdbLocalShell.runRoot(context, command);
            }
            AppLog.i(TAG, "daemon restart output: " + output);

            if (output.contains("DAEMON_FAIL")
                    || output.contains("Permission denied")
                    || output.contains("not found")
                    || output.trim().isEmpty()) {
                sLastStatus = "restart: fail " + output.trim();
                return new Result(false, output.trim());
            }
            if (!output.contains("DAEMON_OK")) {
                sLastStatus = "restart: no DAEMON_OK " + output.trim();
                return new Result(false, output.trim());
            }
            // 脚本说起来了，再确认 socket 真的能连上。
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
            }
            if (!isSocketAvailable()) {
                sLastStatus = "restart: socket not ready";
                return new Result(false, "daemon started but socket not ready");
            }
            sLastStatus = "restart: ok " + output.trim();
            return new Result(true, output.trim());
        } catch (Throwable t) {
            sLastStatus = "restart: error " + t;
            AppLog.e(TAG, "restartDaemon failed", t);
            return new Result(false, t.toString());
        }
    }

    private static void copyAsset(Context context, String asset, File target)
            throws Exception {
        if (target.exists()) {
            // Always overwrite so APK updates ship the new daemon binary.
            target.delete();
        }
        try (InputStream in = context.getAssets().open(asset);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        AppLog.i(TAG, "asset copied: " + target.getAbsolutePath()
                + " size=" + target.length());
    }

    private static void writeScript(File script, String dir, String runtimeDir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "T=" + runtimeDir + "\n" +
                "mkdir -p $T\n" +
                "cp $D/evs_camera_daemon $T/evs_camera_daemon\n" +
                "chmod 755 $T/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "sleep 1\n" +
                // 不再 stop/start stock evsapp/evsrenderengine：
                // 直连 EVS daemon 不需要它们让路，动它们反而会影响原生 360。
                "cd $T\n" +
                "setsid $T/evs_camera_daemon " +
                ">$T/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript(runtimeDir);
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    /** 脚本末尾的 daemon 存活检查，输出 DAEMON_OK / DAEMON_FAIL。 */
    private static String daemonCheckScript(String runtimeDir) {
        return "sleep 2\n" +
                "if ps -A | grep -q evs_camera_daemon; then echo DAEMON_OK; " +
                "else echo DAEMON_FAIL; tail -20 " + runtimeDir
                + "/evs_camera_daemon.log 2>/dev/null; fi\n";
    }

    /**
     * 2026-12-10 P0：强制启动脚本的生成方法已整体删除（见 git 历史）。
     *
     * <p>它生成的是"停原厂服务 + killall"，且调用方没有任何恢复路径 ——
     * 用户随后挂 R 挡就是 360 黑屏，只能重启车机。
     * 需要让出相机时只能"不 openCamera"，不能停原厂服务（见 {@link EvsStockGuard}）。
     */

    /** 轻量重启脚本：只杀/拉起 daemon，不打断 stock EVS 服务。 */
    private static void writeRestartScript(File script, String dir, String runtimeDir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "T=" + runtimeDir + "\n" +
                "mkdir -p $T\n" +
                "cp $D/evs_camera_daemon $T/evs_camera_daemon\n" +
                "chmod 755 $T/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "sleep 1\n" +
                "cd $T\n" +
                "setsid $T/evs_camera_daemon " +
                ">$T/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript(runtimeDir);
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

}
