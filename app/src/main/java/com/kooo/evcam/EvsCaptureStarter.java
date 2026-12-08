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

    private static volatile boolean sForceUsed = false;

    public static boolean wasForceUsed() {
        return sForceUsed;
    }

    /**
     * 先正常启动；如果 EVS camera 被原生 360 占用导致失败，
     * 自动“强制启动”：临时停掉 evsapp/evsrenderengine，把摄像头让出来。
     * 代价是原生 360 会暂停，重启车机后恢复。
     */
    public static Result ensure(Context context) {
        sForceUsed = false;
        // 360/倒车（含退出静默期）都不启动 daemon，避免和原车引擎抢 avm 摄像头。
        if (AvmForegroundMonitor.isAvmActive(context)) {
            sLastStatus = "ensure: AVM active/settling, skipped";
            AppLog.w(TAG, "skip EVS daemon start: AVM active or settling");
            return new Result(false, "AVM active");
        }
        Result normal = ensureInternal(context, false);
        if (normal.ok) return normal;
        if (isSocketAvailable()) return new Result(true, "daemon already running");

        // 强制路径会停 stock 服务；360/倒车已经出现时绝不能再做。
        if (AvmForegroundMonitor.isAvmActive(context)) {
            sLastStatus = "ensure: AVM active before force, skipped";
            AppLog.w(TAG, "skip force ensure: AVM active/settling");
            return new Result(false, "AVM active");
        }

        AppLog.w(TAG, "normal ensure failed, try force: " + normal.message);
        Result force = ensureInternal(context, true);
        if (force.ok) {
            sForceUsed = true;
            sLastStatus = "ensure: force ok " + force.message;
        }
        return force;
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
        if (AvmForegroundMonitor.isAvmActive(context)) {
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
        Result result = restartDaemon(context);
        if (result.ok) {
            context.getSharedPreferences(PREF_DAEMON, Context.MODE_PRIVATE)
                    .edit().putString(KEY_DAEMON_VERSION, DAEMON_VERSION).apply();
        }
        return result;
    }

    private static Result ensureInternal(Context context, boolean force) {
        sLastStatus = force ? "ensure(force): starting" : "ensure: starting";
        try {
            if (isSocketAvailable()) {
                sLastStatus = "ensure: already running";
                return new Result(true, "daemon already running");
            }
            File dir = new File(context.getExternalFilesDir(null), "evs_hook");
            if (!dir.exists() && !dir.mkdirs()) {
                return new Result(false, "无法创建 evs_hook 目录");
            }

            File daemon = new File(dir, "evs_camera_daemon");
            File script = new File(dir, force ? "force_evs_daemon.sh" : "start_evs_daemon.sh");
            copyAsset(context, "evs_hook/evs_camera_daemon", daemon);
            if (force) {
                writeForceScript(script, dir.getAbsolutePath(), getRuntimeDir());
            } else {
                writeScript(script, dir.getAbsolutePath(), getRuntimeDir());
            }

            String output;
            if (canExecuteSu()) {
                AppLog.i(TAG, "starting capture via direct su (force=" + force + ")");
                output = runDirectRoot(script.getAbsolutePath());
            } else if (canRunAsSystem()) {
                // system uid 变体：直接跑脚本，停 stock/起 daemon 都不需要 ADB。
                AppLog.i(TAG, "starting capture via system uid (force=" + force + ")");
                output = runDirectShell("sh " + script.getAbsolutePath(), 25000);
            } else {
                // 平台签名 + shell uid 的包，即使 su 不可用，也可以直接以
                // shell 身份启动 daemon（不经过 adb，也不需要 adb key）。
                if (!force && canRunDaemonDirectly()) {
                    AppLog.i(TAG, "direct su unavailable, try direct exec as shell uid");
                    Result direct = ensureDirectExec(context);
                    if (direct.ok) {
                        sLastStatus = "ensure: direct exec ok";
                        return direct;
                    }
                    AppLog.w(TAG, "direct exec failed: " + direct.message);
                }
                String command = "su 0 sh " + script.getAbsolutePath();
                AppLog.i(TAG, "starting capture via local adb (force=" + force + "): " + command);
                output = AdbLocalShell.runRoot(context, command);
            }
            AppLog.i(TAG, "capture start output (force=" + force + "): " + output);

            if (output.contains("DAEMON_FAIL")
                    || output.contains("Permission denied")
                    || output.contains("not found")
                    || output.trim().isEmpty()) {
                sLastStatus = (force ? "ensure(force): fail " : "ensure: fail ") + output.trim();
                return new Result(false, output.trim());
            }
            // daemon 只有在 openCamera 成功后才会 listen。
            // 等 socket 真正可连，才能确认摄像头确实打开了。
            if (!waitSocket(15000)) {
                sLastStatus = (force ? "ensure(force): socket timeout " : "ensure: socket timeout ")
                        + output.trim();
                return new Result(false, "daemon started but socket not ready: " + output.trim());
            }
            sLastStatus = (force ? "ensure(force): ok " : "ensure: ok ") + output.trim();
            return new Result(true, output.trim());
        } catch (Throwable t) {
            sLastStatus = (force ? "ensure(force): error " : "ensure: error ") + t;
            AppLog.e(TAG, "ensure failed (force=" + force + ")", t);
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
            return AdbLocalShell.runRoot(context, "su 0 sh -c '" + command + "'");
        } catch (Throwable t) {
            return "(failed: " + t + ")";
        }
    }

    /** 强制走本地 ADB 的 root shell；system uid 下 hook 引擎仍需要 root。 */
    public static String runRootCommandAdb(Context context, String command) {
        try {
            return AdbLocalShell.runRoot(context, "su 0 sh -c '" + command + "'");
        } catch (Throwable t) {
            return "(failed: " + t + ")";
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
            if (AvmForegroundMonitor.isAvmActive(context) || !stopDirectDaemon()) {
                return new Result(false, "AVM active or previous daemon still running");
            }
            File tmp = new File("/data/local/tmp/evs_camera_daemon");
            copyAsset(context, "evs_hook/evs_camera_daemon", tmp);
            tmp.setExecutable(true, false);

            if (AvmForegroundMonitor.isAvmActive(context)) return new Result(false, "AVM active");
            String cmd = "cd /data/local/tmp; "
                    + "setsid /data/local/tmp/evs_camera_daemon "
                    + ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &";
            Process p = new ProcessBuilder("sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            String out = readProcess(p, 5000);
            AppLog.i(TAG, "direct exec output: " + out);

            long deadline = android.os.SystemClock.uptimeMillis() + 5000;
            while (!isSocketAvailable() && android.os.SystemClock.uptimeMillis() < deadline
                    && !AvmForegroundMonitor.isAvmActive(context)) {
                Thread.sleep(200);
            }
            if (AvmForegroundMonitor.isAvmActive(context)) {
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
        sLastStatus = "restart: starting";
        // 看门狗/恢复流程在 360 活跃或退出静默期内都不能重启 daemon。
        if (AvmForegroundMonitor.isAvmActive(context)) {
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
                if (AvmForegroundMonitor.isAvmActive(context)) {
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
     * 强制启动：临时停掉 stock evsapp / evsrenderengine，
     * 把 EVS camera 让出来给 daemon。原生 360 会暂停，重启车机后恢复。
     */
    private static void writeForceScript(File script, String dir, String runtimeDir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "T=" + runtimeDir + "\n" +
                "mkdir -p $T\n" +
                "cp $D/evs_camera_daemon $T/evs_camera_daemon\n" +
                "chmod 755 $T/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "stop evsapp\n" +
                "stop evsrenderengine\n" +
                "sleep 2\n" +
                "killall evsapp evsrenderengine 2>/dev/null\n" +
                "sleep 1\n" +
                "cd $T\n" +
                "setsid $T/evs_camera_daemon " +
                ">$T/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript(runtimeDir);
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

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
