package com.kooo.evcam;

import android.content.Context;

import java.util.Locale;

/**
 * 23 款 VF11-A2（IHU518G）冷启动恢复。
 *
 * <p><b>问题</b>：原厂 {@code ecarx_avm} 由 init 在开机约 1.5 秒时启动，早于
 * Magisk 挂载模块 overlay（约 11 秒），所以第一个 AVM 进程跑的是原厂二进制，
 * 不带 hook，{@code @evcam_avm} 不会监听。实车上还可能长时间不重启 AVM，
 * 只靠模块的 stop/start 会漏补。
 *
 * <p><b>原则</b>（与 {@code magisk/evcam_avm_hook/service.sh} 一致）：
 * <ul>
 *   <li>只通过 init {@code stop}/{@code start} 重启，绝不 {@code kill -9}；</li>
 *   <li>只在“停车且原厂影像未在使用”时执行，行驶中一律拒绝；</li>
 *   <li>重启前两次采样都必须满足条件，避免采样与操作之间状态突变；</li>
 *   <li>有超时不强杀、不起第二个实例，失败就放弃等下次机会。</li>
 * </ul>
 *
 * <p>本类只负责“判定 + 调用已有的 {@link EvsCaptureStarter#reloadAvmHook(Context)}”，
 * 不做 UI，也不改变冷启动以外任何录制行为。
 */
public final class AvmColdStartRecovery {

    private static final String TAG = "AvmColdStart";
    private static final String MODULE_LOG = "/data/adb/evcam_avm_boot.log";

    /** 只在这台车机的固件上动作，避免误伤其他车型。 */
    private static final String FIRMWARE_FINGERPRINT =
            "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys";

    /** 上次尝试时间，避免重复触发把 AVM 反复重启。 */
    private static volatile long sLastAttemptAt;
    private static final long MIN_RETRY_GAP_MS = 10 * 60 * 1000L;

    public static final class Probe {
        public final boolean parked;
        public final boolean stopped;
        public final boolean reverseOff;
        public final boolean softAvmOff;
        public final boolean avmHidden;
        public final boolean cameraClosed;
        public final boolean factoryOff;
        public final String gear;
        public final String speed;

        Probe(boolean parked, boolean stopped, boolean reverseOff, boolean softAvmOff,
              boolean avmHidden, boolean cameraClosed, boolean factoryOff,
              String gear, String speed) {
            this.parked = parked;
            this.stopped = stopped;
            this.reverseOff = reverseOff;
            this.softAvmOff = softAvmOff;
            this.avmHidden = avmHidden;
            this.cameraClosed = cameraClosed;
            this.factoryOff = factoryOff;
            this.gear = gear;
            this.speed = speed;
        }

        /** 所有安全条件都满足才允许停车重启。 */
        public boolean safe() {
            return parked && stopped && reverseOff && softAvmOff
                    && avmHidden && cameraClosed && factoryOff;
        }

        @Override
        public String toString() {
            return String.format(Locale.US,
                    "parked=%s stopped=%s reverseOff=%s softAvmOff=%s hidden=%s"
                            + " camClosed=%s factoryOff=%s gear=%s speed=%s",
                    parked, stopped, reverseOff, softAvmOff,
                    avmHidden, cameraClosed, factoryOff, gear, speed);
        }
    }

    public static final class Result {
        public final boolean performed;
        public final boolean ok;
        public final String message;

        Result(boolean performed, boolean ok, String message) {
            this.performed = performed;
            this.ok = ok;
            this.message = message;
        }

        @Override
        public String toString() {
            return "performed=" + performed + " ok=" + ok + " " + message;
        }
    }

    private AvmColdStartRecovery() {
    }

    /**
     * 尝试一次冷启动恢复。
     *
     * @param force true 表示忽略重试间隔（界面上的“立即恢复”按钮），
     *              但停车/影像检查仍然照做，不能绕过。
     */
    public static Result tryRecover(Context context, boolean force) {
        if (!AppConfig.isAvmHookDevice()) {
            return new Result(false, false, "not a VF11 unit");
        }
        // 已经能取流就不用动原厂进程。
        if (EvsCaptureStarter.isSocketAvailable()) {
            return new Result(false, true, "hook already listening");
        }
        // 原厂进程先于模块覆盖启动时，进程里既没有 wrapper 也没有 hook；
        // 这种情况下重启一次会走 wrapper，所以这里只拦“wrapper 已生效但 hook 没加载”。
        if (isHookLoadedButBroken(context)) {
            return new Result(false, false,
                    "模块已生效但 hook 未加载，请重新安装模块并重启");
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && sLastAttemptAt != 0 && now - sLastAttemptAt < MIN_RETRY_GAP_MS) {
            return new Result(false, false, "retry gap");
        }

        String fingerprint = getprop(context, "ro.build.fingerprint");
        if (fingerprint == null) {
            // 读不到固件标识：区分“本机不支持”和“没有 root 通道可读”。
            String root = EvsCaptureStarter.describeRootAccess(context);
            if (root.startsWith("local adb")) {
                // 本地 ADB 能拿到 root，但命令执行仍失败，需要单独定位，不能当成无 root。
                return new Result(false, false, "root command failed (" + root + ")");
            }
            return new Result(false, false, "root unavailable (" + root + ")");
        }
        if (!FIRMWARE_FINGERPRINT.equals(fingerprint)) {
            return new Result(false, false, "unsupported firmware: " + fingerprint);
        }

        Probe first = probe(context);
        if (first == null) {
            return new Result(false, false, "probe unavailable");
        }
        if (!first.safe()) {
            AppLog.i(TAG, "keep stock AVM: " + first);
            return new Result(false, false, "unsafe state: " + first);
        }
        // 采样与操作之间间隔 1 秒再确认一次，避免采样和操作之间状态突变。
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ie) {
            return new Result(false, false, "interrupted");
        }
        Probe second = probe(context, 5);
        if (second == null || !second.safe()) {
            AppLog.i(TAG, "state changed before restart: " + second);
            return new Result(false, false, "state changed: " + second);
        }

        sLastAttemptAt = now;
        AppLog.w(TAG, "cold start: requesting safe AVM restart (" + second + ")");
        EvsCaptureStarter.Result r = EvsCaptureStarter.reloadAvmHook(context);
        String message = r.ok ? "restarted: " + r.message : "restart failed: " + r.message;
        AppLog.w(TAG, message);
        return new Result(true, r.ok, message);
    }

    /** 读取一次原厂 AVM 状态；任何一步失败都返回 null。 */
    static Probe probe(Context context) {
        return probe(context, 15);
    }

    /**
     * 读取一次原厂 AVM 状态。
     *
     * <p>所有字段在**一条** root 命令里取回：早期实现分别调用
     * dumpsys/pidof/logcat/getprop，每次都要新建一个 su 进程（实车 100~250ms），
     * 合计约 1 秒，是停车恢复慢的主要来源。
     *
     * @param logWindowSec 只接受该时长内的挡位/车速行
     */
    static Probe probe(Context context, int logWindowSec) {
        String out = EvsCaptureStarter.runRootCommand(context, buildProbeScript(logWindowSec));
        if (out == null || out.startsWith("(failed")) return null;
        return parseProbe(out, logWindowSec);
    }

    /** 拼一次性读取全部状态的 shell 脚本（供 probe 使用，也便于单测）。 */
    static String buildProbeScript(int logWindowSec) {
        return "echo ===DUMP===\n"
                + "dumpsys ecarx_avm 2>/dev/null"
                + " | grep -E 'AVM isAVMShowIng|AVM isCameraOpen|AVM isFactoryMode'\n"
                + "echo ===PID===\n"
                + "(pidof ecarx_avm.real 2>/dev/null || pidof ecarx_avm 2>/dev/null) | head -n 1\n"
                + "echo ===LOG===\n"
                + "p=$(pidof ecarx_avm.real 2>/dev/null || pidof ecarx_avm 2>/dev/null)\n"
                + "if [ -n \"$p\" ]; then logcat -d -v epoch --pid=$p -s ecarx_avm_state 2>/dev/null"
                + " | tail -n 400; fi\n"
                + "echo ===PROP===\n"
                + "echo \"openstate=$(getprop ecarx.camera.openstate)\"\n"
                + "echo \"display=$(getprop ecarx.avm.display)\"";
    }

    /** 解析 {@link #buildProbeScript} 的输出；关键字段缺失时返回 null。 */
    static Probe parseProbe(String out, int logWindowSec) {
        String dump = section(out, "===DUMP===", "===PID===");
        String log = section(out, "===LOG===", "===PROP===");
        String prop = section(out, "===PROP===", null);

        boolean hidden = false;
        boolean camClosed = false;
        boolean factoryOff = false;
        boolean sawHidden = false;
        for (String line : dump.split("\n")) {
            String t = line.trim();
            if (t.startsWith("AVM isAVMShowIng:")) {
                hidden = valueIsZero(t);
                sawHidden = true;
            } else if (t.startsWith("AVM isCameraOpen:")) {
                camClosed = valueIsZero(t);
            } else if (t.startsWith("AVM isFactoryMode:")) {
                factoryOff = valueIsZero(t);
            }
        }
        if (!sawHidden) return null;

        String gear = null;
        String speed = null;
        boolean reverseOff = false;
        boolean softAvmOff = false;
        // 原厂每 3 秒上报一次挡位/车速，用 epoch 秒比较；拿不到时间戳的行也接受。
        long nowSec = System.currentTimeMillis() / 1000L;
        for (String line : log.split("\n")) {
            String t = line.trim();
            String ts = t.split("\\s+", 2)[0];
            try {
                if (nowSec - (long) Double.parseDouble(ts) > logWindowSec) continue;
            } catch (NumberFormatException ignored) {
                // 没有时间戳的行也接受。
            }
            if (t.contains("VehId=Vehicle_Gear value=")) {
                gear = lastToken(t);
            } else if (t.contains("VehId=Vehicle_IPK_Speed value=")) {
                speed = lastToken(t);
            }
            // 倒车和软开关可能出现在同一行，必须分别判断，不能用 else if 串起来。
            if (t.contains("isReverseState=")) {
                reverseOff = tokenValue(t, "isReverseState=") == 0;
            }
            if (t.contains("isSoftAvmState=")) {
                softAvmOff = tokenValue(t, "isSoftAvmState=") == 0;
            }
        }
        boolean parked = "value=0x05".equals(gear);
        boolean stopped = "value=0x00".equals(speed);

        String openState = propValue(prop, "openstate=");
        String display = propValue(prop, "display=");
        if (openState != null && !openState.isEmpty() && !"0".equals(openState)) {
            camClosed = false;
        }
        if (display != null && !display.isEmpty() && !"0".equals(display)) {
            hidden = false;
        }
        return new Probe(parked, stopped, reverseOff, softAvmOff,
                hidden, camClosed, factoryOff, gear, speed);
    }

    /** 取出标记之间的内容；end 为 null 表示到结尾。 */
    private static String section(String text, String start, String end) {
        int i = text.indexOf(start);
        if (i < 0) return "";
        i += start.length();
        int j = end == null ? text.length() : text.indexOf(end, i);
        if (j < 0) j = text.length();
        return text.substring(i, j).trim();
    }

    private static String propValue(String block, String key) {
        for (String line : block.split("\n")) {
            String t = line.trim();
            if (t.startsWith(key)) return t.substring(key.length()).trim();
        }
        return null;
    }

    /** 模块自身的跟随日志，用于界面/诊断显示“为什么没恢复”。 */
    public static String readModuleLog(Context context, int maxChars) {
        String text = EvsCaptureStarter.runRootCommand(context,
                "tail -n 20 " + MODULE_LOG + " 2>/dev/null");
        if (text == null || text.startsWith("(failed") || text.trim().isEmpty()) return "";
        text = text.trim();
        return text.length() <= maxChars ? text : text.substring(text.length() - maxChars);
    }

    /** 只读预览：调用方用它决定是否显示“可停车恢复”按钮。 */
    public static String describeState(Context context) {
        Probe p = probe(context);
        return p == null ? "probe unavailable" : p.toString();
    }

    /** APK 内置的模块 zip（构建时由 app/build.gradle.kts 从 magisk/ 目录生成）。 */
    public static final String MODULE_ASSET = "avm/evcam_avm_hook_selfheal.zip";

    /** 与 magisk/evcam_avm_hook/module.prop 保持一致，覆盖安装后据此提示用户更新模块。 */
    public static final String BUNDLED_MODULE_VERSION = "v5-self-heal";

    /** 读出 APK 内模块 zip 的 module.prop 版本行；读不到返回空串。 */
    public static String readBundledModuleVersion(Context context) {        try (java.io.InputStream raw = context.getAssets().open(MODULE_ASSET);
             java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(raw)) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!"module.prop".equals(entry.getName())) continue;
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(zip, java.nio.charset.StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("version=")) return line.substring(8).trim();
                }
                return "";
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "bundled module unreadable: " + t);
        }
        return "";
    }

    /** 设备上已安装模块的版本（读 /data/adb/modules/evcam_avm_hook/module.prop）。 */
    public static String readInstalledModuleVersion(Context context) {
        String text = EvsCaptureStarter.runRootCommand(context,
                "cat /data/adb/modules/evcam_avm_hook/module.prop 2>/dev/null");
        if (text == null || text.startsWith("(failed")) return "";
        for (String line : text.split("\n")) {
            if (line.startsWith("version=")) return line.substring(8).trim();
        }
        return "";
    }

    /** 设备模块是否落后于 APK 内置版本（需要重新刷模块）。 */
    public static boolean isModuleOutdated(Context context) {
        String installed = readInstalledModuleVersion(context);
        return !installed.isEmpty() && !BUNDLED_MODULE_VERSION.equals(installed);
    }

    /** 进程是否已由 wrapper 启动（`/proc/<pid>/exe` 指向 `ecarx_avm.real`）。 */
    public static boolean isWrapperProcess(Context context) {
        String out = EvsCaptureStarter.runRootCommand(context,
                "for p in $(pidof ecarx_avm.real 2>/dev/null); do readlink /proc/$p/exe; done");
        return out != null && out.contains("/vendor/bin/ecarx_avm.real");
    }

    /**
     * wrapper 已起进程，但 hook 没有成功安装（构造函数没跑到或 `.so` 加载失败）。
     *
     * <p>hook 的构造函数会把 wrapper 导出的 `EVCAM_AVM_HOOK_LOADED=0`
     * 覆写为 `1`；仍是 `0` 就说明 `LD_PRELOAD` 没生效。这种情况重启 AVM 也没用，
     * 必须重新刷模块，界面应直接提示而不是让用户反复点恢复。
     */
    public static boolean isHookLoadedButBroken(Context context) {
        String out = EvsCaptureStarter.runRootCommand(context,
                "for p in $(pidof ecarx_avm.real 2>/dev/null); do "
                        + "tr '\\0' '\\n' < /proc/$p/environ | grep -qx 'EVCAM_AVM_HOOK_LOADED=1' "
                        + "&& echo LOADED && exit 0; done; echo NOT_LOADED");
        if (out == null || out.startsWith("(failed")) return false;
        return out.contains("NOT_LOADED") && isWrapperProcess(context);
    }

    private static String getprop(Context context, String key) {
        String out = EvsCaptureStarter.runRootCommand(context,
                "getprop " + key + " 2>/dev/null");
        if (out == null || out.startsWith("(failed")) return null;
        return out.trim();
    }

    private static boolean valueIsZero(String line) {
        String v = lastToken(line);
        return "0".equals(v);
    }

    /**
     * 取 {@code key} 后面紧跟的整数值（支持 {@code isReverseState=0,isSoftAvmState=0}
     * 这种同一行多个键值的情况）。取不到返回 -1。
     */
    static int tokenValue(String line, String key) {
        int i = line.indexOf(key);
        if (i < 0) return -1;
        int start = i + key.length();
        int end = start;
        while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
        if (end == start) return -1;
        try {
            return Integer.parseInt(line.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String lastToken(String line) {
        String t = line.trim();
        int i = t.lastIndexOf(' ');
        return i < 0 ? t : t.substring(i + 1).trim();
    }
}
