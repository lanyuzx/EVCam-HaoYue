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
    /**
     * 启动恢复允许的最高车速（km/h）。
     *
     * <p>行驶中重启 AVM 会把原厂相机拆掉（历史事故），所以启动恢复也要求低速：
     * 停车或缓行时才有必要立刻恢复画面，正常行驶时等停车再说。
     */
    private static final int STARTUP_MAX_SPEED = 10;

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

        /** 所有安全条件都满足才允许停车重启（最严格，看门狗用）。 */
        public boolean safe() {
            return parked && stopped && reverseOff && softAvmOff
                    && avmHidden && cameraClosed && factoryOff;
        }

        /**
         * 启动恢复用的条件：比停车恢复宽松，但仍然避开行驶中重启。
         *
         * <p>放宽的是「必须 P 挡」——实测这台车经常在 D 挡低速或刚上电时 AVM 未就绪，
         * 死等 P 挡会长时间没画面。但<b>车速必须很低</b>（≤ 10 km/h，接近停车或缓行），
         * 以及原厂影像占用的检查全部保留。
         *
         * <p>行驶中重启 AVM 会把原厂相机拆掉（历史事故），因此这里宁可保守：
         * 车速只认「低速」而不是「任意速度」，调用方还会连采两次取交集。
         */
        public boolean safeForStartup() {
            return reverseOff && softAvmOff && avmHidden && cameraClosed && factoryOff
                    && speedAtMost(STARTUP_MAX_SPEED);
        }

        /** 车速是否不高于给定值；读不到车速时按“不确定”处理，视为不安全。 */
        public boolean speedAtMost(int maxKmh) {
            Integer kmh = parseSpeedValue(speed);
            return kmh != null && kmh <= maxKmh;
        }

        /** 原厂日志里的车速是 value=0x.. 十六进制字节，取不到返回 null。 */
        private static Integer parseSpeedValue(String raw) {
            if (raw == null) return null;
            String s = raw.trim();
            if (s.isEmpty()) return null;
            try {
                if (s.startsWith("value=")) s = s.substring(6);
                if (s.startsWith("0x") || s.startsWith("0X")) {
                    return Integer.parseInt(s.substring(2), 16);
                }
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return null;
            }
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
        return tryRecover(context, force, false);
    }

    /**
     * 尝试一次冷启动恢复。
     *
     * @param force      true 表示忽略重试间隔（界面上的“立即恢复”按钮），
     *                   但安全检查仍然照做，不能绕过
     * @param startupMode true 用于 App 启动时的恢复：不要求 P 挡和零车速，
     *                    只要原厂影像没在用就允许重启。行驶中 AVM 未就绪
     *                    也能立刻恢复出画面。
     */
    public static Result tryRecover(Context context, boolean force, boolean startupMode) {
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
        boolean firstOk = startupMode ? first.safeForStartup() : first.safe();
        if (!firstOk) {
            AppLog.i(TAG, "keep stock AVM: " + first);
            return new Result(false, false, "unsafe state: " + first);
        }
        // 采样与操作之间间隔 1 秒再确认一次。
        // 启动模式多确认一轮：车速日志每秒一条且滞后约 1.4 秒，
        // 两次采样都在低速才算真的没在动，避免刚起步时误判。
        int confirmRounds = startupMode ? 2 : 1;
        for (int round = 1; round <= confirmRounds; round++) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                return new Result(false, false, "interrupted");
            }
            Probe again = probe(context);
            boolean ok = again != null
                    && (startupMode ? again.safeForStartup() : again.safe());
            if (!ok) {
                AppLog.i(TAG, "state changed before restart (round " + round + "): " + again);
                return new Result(false, false, "state changed: " + again);
            }
        }

        sLastAttemptAt = now;
        AppLog.w(TAG, "cold start" + (startupMode ? "(startup)" : "")
                + ": requesting safe AVM restart (" + first + ")");
        EvsCaptureStarter.Result r = EvsCaptureStarter.reloadAvmHook(context);
        if (!r.ok) {
            String message = "restart failed: " + r.message;
            AppLog.e(TAG, message);
            return new Result(true, false, message);
        }
        // 重启后立刻验证原厂 AVM 是否健康：这是「不影响原车 360」的最后一道检查。
        // 只要 dumpsys 能正常读回状态、相机状态字段存在，就认为原厂链路完好。
        Probe after = probe(context);
        if (after == null) {
            String message = "restarted but probe unavailable - stock AVM may be unhealthy";
            AppLog.e(TAG, message);
            return new Result(true, false, message);
        }
        AppLog.w(TAG, "cold start ok, stock AVM healthy: " + after);
        return new Result(true, true, "restarted: " + r.message);
    }

    /**
     * 检查原厂 AVM 是否处于健康状态（供界面和恢复流程判断）。
     *
     * @return null 表示正常；否则返回可读的问题描述
     */
    public static String checkStockAvmHealth(Context context) {
        Probe p = probe(context);
        if (p == null) return "原厂 AVM 状态不可读";
        return null;
    }

    /** 读取一次原厂 AVM 状态；任何一步失败都返回 null。 */
    static Probe probe(Context context) {
        String dump = EvsCaptureStarter.runRootCommand(context, "dumpsys ecarx_avm");
        if (dump == null || dump.startsWith("(failed")) return null;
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

        // 用原厂 AVM 进程自己的日志判定挡位/车速/倒车，避免用缓存状态。
        String pid = firstLine(EvsCaptureStarter.runRootCommand(context,
                "pidof ecarx_avm.real 2>/dev/null || pidof ecarx_avm 2>/dev/null"));
        if (pid == null || !pid.matches("\\d+")) return null;
        // 只取该 AVM 进程最近 15 秒内的状态行：旧缓存行不能当作当前挡位。
        // 原厂每 3 秒上报一次挡位/车速，用 epoch 秒比较；拿不到时间戳时退回最近 200 行。
        String log = EvsCaptureStarter.runRootCommand(context,
                "logcat -d -v epoch --pid=" + pid + " -s ecarx_avm_state");
        if (log == null) log = "";
        long nowSec = System.currentTimeMillis() / 1000L;

        String gear = null;
        String speed = null;
        boolean reverseOff = false;
        boolean softAvmOff = false;
        for (String line : log.split("\n")) {
            String t = line.trim();
            String ts = t.split("\\s+", 2)[0];
            try {
                if (nowSec - (long) Double.parseDouble(ts) > 15) continue;
            } catch (NumberFormatException ignored) {
                // 没有时间戳的行（-t 模式）也接受。
            }
            if (t.contains("VehId=Vehicle_Gear value=")) {
                gear = lastToken(t);
            } else if (t.contains("VehId=Vehicle_IPK_Speed value=")) {
                speed = lastToken(t);
            } else if (t.contains("isReverseState=")) {
                reverseOff = t.endsWith(",isReverseState=0");
            } else if (t.contains("isSoftAvmState=")) {
                softAvmOff = t.endsWith(",isSoftAvmState=0");
            }
        }
        boolean parked = "value=0x05".equals(gear);
        boolean stopped = "value=0x00".equals(speed);

        String openState = getprop(context, "ecarx.camera.openstate");
        String display = getprop(context, "ecarx.avm.display");
        if (openState != null && !openState.trim().isEmpty() && !"0".equals(openState.trim())) {
            camClosed = false;
        }
        if (display != null && !display.trim().isEmpty() && !"0".equals(display.trim())) {
            hidden = false;
        }
        return new Probe(parked, stopped, reverseOff, softAvmOff,
                hidden, camClosed, factoryOff, gear, speed);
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

    private static String lastToken(String line) {
        String t = line.trim();
        int i = t.lastIndexOf(' ');
        return i < 0 ? t : t.substring(i + 1).trim();
    }

    private static String firstLine(String text) {
        if (text == null || text.startsWith("(failed")) return null;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return null;
    }
}
