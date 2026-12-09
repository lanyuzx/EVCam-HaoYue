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
    /** 上次 su 检测时间（elapsedRealtime），用于让失败结果过期重试。 */
    private static volatile long sSuCheckedAt = 0;
    /**
     * su 检测结果的缓存时间。
     *
     * <p>成功结果一直有效；但 <b>失败必须能重试</b>：
     * Magisk 的授权弹窗是异步的，App 首次启动时往往还没点"允许"，
     * 如果失败结果被永久缓存，整个进程生命周期就再也拿不到 root。
     */
    private static final long SU_FAILURE_RETRY_MS = 15_000L;
    private static volatile String sSuPath;
    private static volatile String sSuError = "";
    private static volatile String sLastStatus = "none";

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

    /** 读取 daemon 日志尾部，供诊断报告使用。 */
    public static String readDaemonLog(Context context) {
        String direct = readText(new File("/data/local/tmp/evs_camera_daemon.log"));
        if (direct != null && !direct.trim().isEmpty()) {
            return tail(direct, 6000);
        }
        try {
            String cmd = "tail -n 60 /data/local/tmp/evs_camera_daemon.log 2>/dev/null";
            String out = runRootCommand(context, cmd);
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
        if (cached == 1) return true;
        // 失败结果会过期：Magisk 授权弹窗是异步的，首次检测失败很常见，
        // 过一会儿应重试，而不是永久判定"没有 root"。
        if (cached == 0) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - sSuCheckedAt < SU_FAILURE_RETRY_MS) return false;
            AppLog.i(TAG, "su re-check after " + (now - sSuCheckedAt) + "ms (previous failed)");
        }
        String[] candidates = {
                "su", "/system/xbin/su", "/system/bin/su", "/sbin/su",
                "/su/bin/su", "/debug_ramdisk/su"
        };
        boolean ok = false;
        StringBuilder errors = new StringBuilder();
        for (String su : candidates) {
            try {
                Process p = new ProcessBuilder(su, "0", "id")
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
        sSuCheckedAt = android.os.SystemClock.elapsedRealtime();
        AppLog.i(TAG, "direct su available=" + ok + " path=" + sSuPath
                + " error=" + sSuError + " " + describeSuFailure(errors.toString()));
        return ok;
    }

    /** 给界面用的一行 root 状态：直接 shell / 直接 su / 本地 ADB。 */
    public static String describeRootAccess(Context context) {
        if (canRunDaemonDirectly()) {
            // 平台版：本进程就是 shell，先看能不能直接跑
            String direct = runShellDirect("id -u", 3000);
            if (direct != null && direct.trim().startsWith("2000")) {
                return "direct shell (platform)";
            }
        }
        if (canExecuteSu()) return "direct su";
        // 本地 ADB 用 su 0 执行时，uid 是 0 但固件标识仍在输出里。
        // 只有 su 被拒或 key 未授权时，才会出现 shell uid(2000) 或认证字样。
        String adb = runRootCommand(context, "id -u; getprop ro.build.fingerprint");
        String text = adb == null ? "" : adb.trim();
        String lower = text.toLowerCase(java.util.Locale.US);
        // ADB 成功：能看到 uid=0，或能读到完整的固件指纹。
        // 不再写死某个具体机型字符串，避免其它批次/固件被误判成未授权。
        if (text.contains("uid=0") || lower.contains("ecarx/")) {
            return "local adb root";
        }
        if (text.contains("2000")) return "local adb shell (su denied): " + tail(text, 80);
        if (lower.contains("authentication") || lower.contains("unauthorized")) {
            return "local adb unauthorized";
        }
        return "no root channel: " + tail(text, 80);
    }

    /** App 作为 untrusted_app 被 Magisk 拒绝时给出明确提示，而不是空的 stderr。 */
    private static String describeSuFailure(String errors) {
        String text = String.valueOf(errors).toLowerCase(java.util.Locale.US);
        // Magisk 的 su 走非标准标签（如 su_exec / su_client），App 直接 exec 会被拒绝。
        if (text.contains("permission denied") || text.contains("selinux")) {
            return "reason=su blocked for app uid (SELinux)";
        }
        if (text.contains("cannot run program \"/sbin/su\"")) {
            return "reason=/sbin/su not executable by app uid";
        }
        return "reason=su unavailable";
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
        if (AppConfig.isAvmHookDevice()) {
            sLastStatus = "hook: keep running";
            return new Result(true, "AVM hook untouched");
        }
        sLastStatus = "stop: starting";
        try {
            String command = "killall evs_camera_daemon 2>/dev/null; echo DAEMON_STOPPED";
            String output = runRootWithTimeout(context, command, 12000);
            AppLog.i(TAG, "daemon stop output: " + output);
            sLastStatus = "stop: " + output.trim();
            return new Result(output.contains("DAEMON_STOPPED"), output.trim());
        } catch (Throwable t) {
            sLastStatus = "stop: error " + t;
            AppLog.e(TAG, "stopDaemon failed", t);
            return new Result(false, t.toString());
        }
    }

    /** 检查当前数据源 socket 是否已在监听（EVS daemon 或 23 款 AVM hook）。 */
    public static boolean isSocketAvailable() {
        if (!AppConfig.isAvmHookDevice()) {
            return isSocketAvailable(EvsRawClient.SOCKET_EVS);
        }
        // 23 款：优先尝试所有候选 socket 名，兼容不同批次。
        for (String name : CarFirmwareAdapter.avmSocketCandidates()) {
            if (isSocketAvailable(name)) return true;
        }
        return false;
    }

    private static boolean isSocketAvailable(String name) {
        return canConnectAbstract(name);
    }

    /** 判断任意抽象 socket 能否连接（供环境探测使用）。 */
    public static boolean canConnectAbstract(String name) {
        android.net.LocalSocket socket = new android.net.LocalSocket();
        try {
            socket.connect(new android.net.LocalSocketAddress(
                    name, android.net.LocalSocketAddress.Namespace.ABSTRACT));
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
        // 23 款：AVM hook 由外部加载，App 不启动/重启任何采集进程。
        if (AppConfig.isAvmHookDevice()) {
            boolean ok = isSocketAvailable();
            sLastStatus = ok ? "hook: running" : "hook: waiting";
            return new Result(ok, ok ? "AVM hook running" : "AVM hook not running");
        }
        // 360/倒车已经确认在前台时绝不启动 daemon，避免和原车引擎抢 avm 摄像头。
        if (AvmForegroundMonitor.isAvmConfirmed(context)) {
            sLastStatus = "ensure: AVM active, skipped";
            AppLog.w(TAG, "skip EVS daemon start: AVM active");
            return new Result(false, "AVM active");
        }
        Result normal = ensureInternal(context, false);
        if (normal.ok) return normal;
        if (isSocketAvailable()) return new Result(true, "daemon already running");

        AppLog.w(TAG, "normal ensure failed, try force: " + normal.message);
        Result force = ensureInternal(context, true);
        if (force.ok) {
            sForceUsed = true;
            sLastStatus = "ensure: force ok " + force.message;
        }
        return force;
    }

    /** Reload the Magisk-wrapped AVM service without ever force-killing its process. */
    public static Result reloadAvmHook(Context context) {
        if (!AppConfig.isAvmHookDevice()) {
            return new Result(false, "AVM hook recovery is only available on hook devices");
        }
        if (isSocketAvailable()) {
            return new Result(true, "AVM hook already running");
        }
        // 进程名不写死：不同批次的 23 款原厂 AVM 进程名可能不同，
        // 用实测值优先，否则用候选表里第一个。
        final String proc = CarProfileStore.effectiveAvmProcess(context);
        final String real = proc.endsWith(".real") ? proc : proc + ".real";
        final String svc = proc.endsWith(".real") ? proc.substring(0, proc.length() - 5) : proc;
        // 先确认这个 svc 是有效的 init 服务名，否则 stop/start 会静默失败。
        String check = runRootCommand(context, "service check " + svc + " 2>/dev/null");
        if (!serviceExists(check)) {
            AppLog.w(TAG, "reloadAvmHook: '" + svc + "' is not a known init service, trying candidates");
            String fallback = findInitService(context);
            if (fallback != null && !fallback.equals(svc)) {
                appLogFallback(svc, fallback);
                return reloadWithService(context, fallback);
            }
            return new Result(false, "no valid AVM init service found (tried " + svc + ")");
        }
        return reloadWithService(context, svc);
    }

    /**
     * 用指定的 init 服务名重启 AVM 并等待 hook 生效。
     *
     * @param svc 必须是有效的 init 服务名（已由 {@link #reloadAvmHook} 校验过）
     */
    private static Result reloadWithService(Context context, final String svc) {
        final String real = svc + ".real";
        String script = "MOD=/data/adb/modules/evcam_avm_hook\n"
                + "LOG=/data/local/tmp/evcam_avm_module.log\n"
                + "if [ ! -d \"$MOD\" ] || [ -e \"$MOD/disable\" ] || [ ! -f /vendor/lib64/evcam_avm_hook.so ]; then echo HOOK_MODULE_UNAVAILABLE; exit 2; fi\n"
                + "pids=\"$(pidof " + svc + " 2>/dev/null) $(pidof " + real + " 2>/dev/null)\"; set -- $pids\n"
                + "if [ $# -gt 1 ]; then echo MULTIPLE_AVM_INSTANCES:$pids; exit 3; fi\n"
                + "stop " + svc + "\n"
                + "i=0; while { pidof " + svc + " >/dev/null 2>&1 || pidof " + real + " >/dev/null 2>&1; } && [ $i -lt 10 ]; do sleep 1; i=$((i+1)); done\n"
                + "if pidof " + svc + " >/dev/null 2>&1 || pidof " + real + " >/dev/null 2>&1; then echo AVM_STOP_TIMEOUT; exit 4; fi\n"
                + "start " + svc + "\n"
                + "i=0; while [ $i -lt 12 ]; do p=\"$(pidof " + real + " 2>/dev/null)\"; "
                + "if [ -n \"$p\" ] && grep -q 'evcam_avm_hook.so' /proc/$p/environ 2>/dev/null; then echo AVM_HOOK_PROCESS:$p; exit 0; fi; "
                + "sleep 1; i=$((i+1)); done\n"
                // hook 没起来也要保证原厂 AVM 在跑，否则原车 360/倒车影像就没了。
                + "echo AVM_HOOK_NOT_CONFIRMED\n"
                + "if ! pidof " + svc + " >/dev/null 2>&1 && ! pidof " + real + " >/dev/null 2>&1; then "
                + "echo ENSURE_STOCK_START; start " + svc + "; fi\n"
                + "tail -20 \"$LOG\" 2>/dev/null; exit 5\n";
        AppLog.i(TAG, "reloadAvmHook using service=" + svc + " real=" + real);
        try {
            // 统一走 runRootWithTimeout：平台版会直接用 shell 执行，不再依赖 ADB。
            String output = runRootWithTimeout(context, script, 25000);
            if (output.contains("AVM_HOOK_PROCESS:") && waitSocket(12000)) {
                sLastStatus = "hook: reloaded " + output.trim();
                return new Result(true, output.trim());
            }
            sLastStatus = "hook: reload failed " + output.trim();
            return new Result(false, output.trim());
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.toString() : t.getMessage();
            if (message.contains("AuthenticationFailed")
                    || message.toLowerCase(java.util.Locale.US).contains("authentication")) {
                message = "本地 ADB 未授权：请先执行一次性授权命令";
            }
            sLastStatus = "hook: reload error " + message;
            AppLog.e(TAG, "reloadAvmHook failed", t);
            return new Result(false, message);
        }
    }

    /**
     * 从 `service list` 输出里挑出像 AVM 的服务名（纯字符串，便于单测）。
     *
     * <p>输出格式示例：
     * <pre>
     * Found 180 services:
     *    0 cycle: [android.hardware.cycleservice.ICycle]
     *   12 ecarx_avm: [vendor.ecarx.avm.IAvm]
     * </pre>
     *
     * @return 第一个匹配的服务名；没有返回 null
     */
    static String pickAvmServiceName(String serviceList) {
        if (serviceList == null || serviceList.startsWith("(failed")) return null;
        for (String line : serviceList.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("Found")) continue;
            String name = t;
            int colon = name.indexOf(':');
            if (colon > 0) name = name.substring(0, colon);
            String[] parts = name.trim().split("\\s+");
            if (parts.length == 0) continue;
            name = parts[parts.length - 1];
            String lower = name.toLowerCase(java.util.Locale.US);
            boolean looksAvm = lower.contains("avm") || lower.contains("surround")
                    || lower.contains("panorama");
            if (looksAvm && !lower.contains("kooo")
                    && !lower.contains("evcam") && !lower.endsWith(".real")) {
                return name;
            }
        }
        return null;
    }

    /**
     * `service check` 的输出是否说明服务真实存在（纯逻辑，便于单测）。
     *
     * <p>Android 的 service check 输出形如：
     * <ul>
     *   <li>存在：{@code Service ecarx_avm: found}</li>
     *   <li>不存在：{@code Service ecarx_avm: not found}</li>
     * </ul>
     * 关键是<b>命令执行失败</b>时 {@link #runRootCommand} 返回 {@code "(failed: ...)"}，
     * 它不含 "not found"，不能当成存在，必须显式排除。
     */
    static boolean serviceExists(String checkOutput) {
        if (checkOutput == null) return false;
        String s = checkOutput.trim();
        if (s.isEmpty()) return false;
        String lower = s.toLowerCase(java.util.Locale.US);
        // 执行失败一律视为不存在
        if (lower.startsWith("(failed")) return false;
        if (lower.contains("not found")) return false;
        if (lower.contains("could not find")) return false;
        // 必须明确说 found，避免任何异常输出被当成存在
        return lower.contains("found");
    }

    /**
     * 在候选表和服务列表里找真正存在的 AVM init 服务名。
     *
     * <p>兜底用：万一探测到的进程名不是 init 服务，直接问 init 有哪些服务，
     * 从中挑名字像 AVM 的。这样即使某个批次的命名完全没被候选表覆盖也能恢复。
     *
     * @return 找到的服务名；找不到返回 null
     */
    static String findInitService(Context context) {
        // 1. 候选表里第一个 service check 通过的就是它
        for (String name : CarFirmwareAdapter.avmProcessCandidates()) {
            if (name.endsWith(".real")) continue;  // .real 不是服务名
            String r = runRootCommand(context, "service check " + name + " 2>/dev/null");
            if (serviceExists(r)) return name;
        }
        // 2. 枚举 init 服务，找名字像 AVM 的
        String list = runRootCommand(context, "service list 2>/dev/null");
        String name = pickAvmServiceName(list);
        if (name != null) {
            String r = runRootCommand(context, "service check " + name + " 2>/dev/null");
            if (serviceExists(r)) {
                AppLog.i(TAG, "findInitService: discovered " + name);
                return name;
            }
        }
        return null;
    }

    private static void appLogFallback(String from, String to) {
        AppLog.w(TAG, "AVM init service '" + from + "' invalid, falling back to '" + to + "'");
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
        if (AppConfig.isAvmHookDevice()) {
            boolean ok = isSocketAvailable();
            sLastStatus = ok ? "hook: running" : "hook: waiting";
            return new Result(ok, ok ? "AVM hook running" : "AVM hook not running");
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
                writeForceScript(script, dir.getAbsolutePath());
            } else {
                writeScript(script, dir.getAbsolutePath());
            }

            String output;
            if (canExecuteSu()) {
                AppLog.i(TAG, "starting capture via direct su (force=" + force + ")");
                output = runDirectRoot(script.getAbsolutePath());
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

    /** 等待 AVM 采集端就绪，供“打开 App 自动恢复”确认结果。 */
    public static boolean waitHookSocket(long timeoutMs) {
        return waitSocket(timeoutMs);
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
     * 执行一条 root 命令，按可用性依次尝试：
     * <ol>
     *   <li>uid=2000（平台版）→ 本进程就是 shell，直接执行，不需要 su/ADB</li>
     *   <li>直接 su</li>
     *   <li>本地 ADB（普通版）</li>
     * </ol>
     *
     * <p>平台版最关键的一条是第 1 条：以前漏了它，导致平台版即使已经是 shell uid，
     * 只要 su 不被 Magisk 放行就退到 ADB；而平台版根本不该依赖 ADB。
     */
    /**
     * 以 root 身份执行命令，带超时与来源选择（平台版 shell → su → 本地 ADB）。
     *
     * <p>与 {@link #runRootCommand} 相同，但允许指定超时（重启 AVM 这类长操作需要）。
     * 所有需要 root 的路径都应走这里，避免漏掉平台版的 direct shell。
     */
    public static String runRootWithTimeout(Context context, String command, long timeoutMs) {
        try {
            if (canRunDaemonDirectly()) {
                String direct = runShellDirect(command, timeoutMs);
                if (direct != null && !direct.startsWith("(failed")) {
                    return direct;
                }
                AppLog.w(TAG, "shell direct exec failed, fallback: "
                        + (direct == null ? "null" : direct));
            }
            if (canExecuteSu()) {
                return runDirectSu(command, timeoutMs);
            }
            if (context == null) {
                return "(failed: no root channel and no context for adb)";
            }
            return AdbLocalShell.runRoot(context, "su 0 sh -c '" + command + "'");
        } catch (Throwable t) {
            return "(failed: " + t + ")";
        }
    }

    public static String runRootCommand(Context context, String command) {
        return runRootWithTimeout(context, command, 8000);
    }

    /**
     * 以当前进程身份直接跑一条 shell 命令（不经过 su）。
     * 仅对 shell uid(2000) 有意义：shell 组本身就有相当权限。
     *
     * @return 输出；失败返回 null（调用方据此回退）
     */
    static String runShellDirect(String command, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("sh", "-c", command)
                    .redirectErrorStream(true).start();
            String out = readProcess(p, timeoutMs);
            // 命令不存在/被拒时常见输出，视为失败以便回退
            String lower = out == null ? "" : out.toLowerCase(java.util.Locale.US);
            if (lower.contains("permission denied") || lower.contains("not found")) {
                return "(failed: direct exec: " + out.trim() + ")";
            }
            return out;
        } catch (Throwable t) {
            return "(failed: direct exec: " + t + ")";
        }
    }

    private static boolean canRunDaemonDirectly() {
        // 只有平台签名 + sharedUserId=shell 的包才有 shell uid
        return android.os.Process.myUid() == 2000;
    }

    /**
     * 不经过 su、不经过 adb，直接以 App 自己的 shell uid 启动 daemon。
     * 适用于 su 被 SELinux 拒绝、但 SELinux 允许 shell 打开 EVS 的车机。
     */
    private static Result ensureDirectExec(Context context) {
        try {
            File tmp = new File("/data/local/tmp/evs_camera_daemon");
            copyAsset(context, "evs_hook/evs_camera_daemon", tmp);
            tmp.setExecutable(true, false);

            String cmd = "killall evs_camera_daemon 2>/dev/null; sleep 1; "
                    + "cd /data/local/tmp; "
                    + "setsid /data/local/tmp/evs_camera_daemon "
                    + ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &";
            Process p = new ProcessBuilder("sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            String out = readProcess(p, 5000);
            AppLog.i(TAG, "direct exec output: " + out);

            if (!waitSocket(15000)) {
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
        if (AppConfig.isAvmHookDevice()) {
            boolean ok = isSocketAvailable();
            sLastStatus = ok ? "hook: running" : "hook: waiting";
            return new Result(ok, ok ? "AVM hook running" : "AVM hook not running");
        }
        sLastStatus = "restart: starting";
        // 看门狗/恢复流程也不能在 360 活跃时重启 daemon。
        if (AvmForegroundMonitor.isAvmConfirmed(context)) {
            sLastStatus = "restart: AVM active, skipped";
            AppLog.w(TAG, "skip EVS daemon restart: AVM active");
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
            writeRestartScript(script, dir.getAbsolutePath());

            String output;
            if (canExecuteSu()) {
                AppLog.i(TAG, "restarting daemon via direct su: " + script);
                output = runDirectRoot(script.getAbsolutePath());
            } else {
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

    private static void writeScript(File script, String dir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "cp $D/evs_camera_daemon /data/local/tmp/evs_camera_daemon\n" +
                "chmod 755 /data/local/tmp/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "sleep 1\n" +
                // 不再 stop/start stock evsapp/evsrenderengine：
                // 直连 EVS daemon 不需要它们让路，动它们反而会影响原生 360。
                "cd /data/local/tmp\n" +
                "setsid /data/local/tmp/evs_camera_daemon " +
                ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript();
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    /** 脚本末尾的 daemon 存活检查，输出 DAEMON_OK / DAEMON_FAIL。 */
    private static String daemonCheckScript() {
        return "sleep 2\n" +
                "if ps -A | grep -q evs_camera_daemon; then echo DAEMON_OK; " +
                "else echo DAEMON_FAIL; tail -20 /data/local/tmp/evs_camera_daemon.log 2>/dev/null; fi\n";
    }

    /**
     * 强制启动：临时停掉 stock evsapp / evsrenderengine，
     * 把 EVS camera 让出来给 daemon。原生 360 会暂停，重启车机后恢复。
     */
    private static void writeForceScript(File script, String dir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "cp $D/evs_camera_daemon /data/local/tmp/evs_camera_daemon\n" +
                "chmod 755 /data/local/tmp/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "stop evsapp\n" +
                "stop evsrenderengine\n" +
                "sleep 2\n" +
                "killall evsapp evsrenderengine 2>/dev/null\n" +
                "sleep 1\n" +
                "cd /data/local/tmp\n" +
                "setsid /data/local/tmp/evs_camera_daemon " +
                ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript();
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }

    /** 轻量重启脚本：只杀/拉起 daemon，不打断 stock EVS 服务。 */
    private static void writeRestartScript(File script, String dir) throws Exception {
        String text =
                "#!/system/bin/sh\n" +
                "D=" + dir + "\n" +
                "cp $D/evs_camera_daemon /data/local/tmp/evs_camera_daemon\n" +
                "chmod 755 /data/local/tmp/evs_camera_daemon\n" +
                "killall evs_camera_daemon 2>/dev/null\n" +
                "sleep 1\n" +
                "cd /data/local/tmp\n" +
                "setsid /data/local/tmp/evs_camera_daemon " +
                ">/data/local/tmp/evs_camera_daemon.log 2>&1 </dev/null &\n" +
                daemonCheckScript();
        try (FileOutputStream out = new FileOutputStream(script)) {
            out.write(text.getBytes("UTF-8"));
        }
    }
}
