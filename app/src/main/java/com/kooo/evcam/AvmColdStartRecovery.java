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

    /**
     * 固件是否属于 23 款豪越 L 平台，忽略版本号后缀。
     *
     * <p>委托给 {@link CarEnvironmentProbe#isSupportedFirmware}，
     * 由它按平台代号（IHU518G / VF11 / VF11-A2 …）归类，不再比较具体版本号。
     *
     * <p><b>注意</b>：这只是诊断/展示用途。是否允许恢复由
     * {@link CarEnvironmentProbe#mayTouchStockAvm} 决定，不再用固件号拦截，
     * 否则版本号认不出的合法批次会被误拒。
     */
    static boolean isSupportedFirmware(String fingerprint) {
        return CarEnvironmentProbe.isSupportedFirmware(fingerprint);
    }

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
        // 24 款等「靠 EVS 取流」的批次不该走 AVM hook 恢复流程：
        // 它们没有 ecarx_avm hook，去拉起原厂 AVM 只会干扰 EVS。
        //
        // 判断必须非常严格，不能让 23 款误跳过：
        // 只有「AVM hook socket 没在跑」且「EVS socket 确实在跑」才说明这是 EVS 车。
        // 23 款刚开机两者都没有时不算，继续走原逻辑恢复 hook。
        if (!EvsCaptureStarter.isAvmSocketAvailable()
                && EvsCaptureStarter.isEvsSocketAvailable()) {
            return new Result(false, true, "EVS channel active, AVM hook recovery not applicable");
        }
        // 已经能取流就不用动原厂进程——这一步放在 profile 检查之前：
        // 型号认不出但 hook 已在跑的批次，这边直接判定"已就绪"，不需要重启。
        if (EvsCaptureStarter.isSocketAvailable()) {
            return new Result(false, true, "hook already listening");
        }
        // 安全护栏：只有识别为 AVM_HOOK 才允许动原厂进程。
        // UNKNOWN / EVS 一律拒绝，避免误伤其它车型导致原厂 360 或倒车影像出问题。
        CarEnvironmentProbe.Profile profile = CarProfileStore.ensureDetected(context);
        if (!CarEnvironmentProbe.mayTouchStockAvm(profile)) {
            return new Result(false, false, "profile " + profile + " not allowed to touch stock AVM");
        }
        // 原厂进程先于模块覆盖启动时，进程里既没有 wrapper 也没有 hook；
        // 这种情况下重启一次会走 wrapper，所以这里不拦，继续往下恢复。
        // 以前这里直接 return "请重新安装模块"，导致用户卡死、只能手动操作；
        // 现在模块会自动安装/更新，重启 AVM 就能让 wrapper 重新加载 hook。
        if (isHookLoadedButBroken(context)) {
            AppLog.w(TAG, "hook loaded but broken, will restart AVM to re-run wrapper");
        }
        // 符号兼容性预检：本批次 AVM 若没有 hook 需要的符号（换过采集接口），
        // 重启多少次都抓不到帧。这里直接返回明确结论，不再反复重启原厂进程。
        SymbolSupport sym = probeSymbolSupport(context);
        if (sym.state == SymbolSupport.SymbolState.MISSING) {
            sLastAttemptAt = android.os.SystemClock.elapsedRealtime();
            AppLog.w(TAG, "hook symbols missing: " + sym.detail);
            return new Result(false, false,
                    "本批次 AVM 与采集 hook 不兼容（" + sym.detail + "），重启无效");
        }
        // NO_PROCESS：进程没在跑，不能当成不兼容。主动把原厂 AVM 拉起来，
        // 起来之后 wrapper 才会注入 hook。按需启动的批次全靠这一步。
        // UNREADABLE：读不到进程信息（权限不足或进程刚退出），同样先尝试拉起，
        // 拉起后再探测一次，能读就继续正常流程。
        if (sym.state == SymbolSupport.SymbolState.NO_PROCESS
                || sym.state == SymbolSupport.SymbolState.UNREADABLE) {
            AppLog.i(TAG, "stock AVM state=" + sym.state + ", launching it: " + sym.detail);
            sLastAttemptAt = android.os.SystemClock.elapsedRealtime();
            AvmProcessLauncher.LaunchResult launch = AvmProcessLauncher.launchAndWait(context);
            if (launch.ok) {
                return new Result(true, false, "拉起原厂 AVM 成功，" + launch.detail);
            }
            return new Result(false, false, launch.detail);
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && sLastAttemptAt != 0 && now - sLastAttemptAt < MIN_RETRY_GAP_MS) {
            return new Result(false, false, "retry gap");
        }

        // 模块缺失/版本旧：先自动安装，再继续重启 AVM。
        // 以前这一步只能靠用户手动在 Magisk 里刷，装完 APK 不刷模块就永远起不来。
        String moduleFix = ensureModuleInstalled(context);
        if (moduleFix != null) {
            // 无论安装成功还是失败都记一次时间，避免模块装不上时每分钟重试解压+写盘。
            sLastAttemptAt = now;
            AppLog.i(TAG, "module installed/updated: " + moduleFix);
            if (moduleFix.startsWith("自动安装失败")) {
                return new Result(false, false, moduleFix);
            }
            // 刚写入的模块要下一次开机才会被 Magisk 挂到 /vendor。
            // 此时重启 AVM 也只会跑原厂二进制，白费一次恢复机会，直接提示重启。
            if (!isOverlayActive(context)) {
                return new Result(false, false,
                        "已自动安装 AVM 采集模块，需要重启车机一次才能生效");
            }
        }
        // 模块装了但 overlay 没生效（例如刚装完还没重启），重启 AVM 无效。
        if (!isOverlayActive(context)) {
            sLastAttemptAt = now;
            return new Result(false, false,
                    "AVM 采集模块未生效（/vendor 里还是原厂程序），请重启车机一次");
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
        // 固件号只记录不放行判断：profile 已由 CarEnvironmentProbe 按平台代号确认，
        // 不同批次的版本号（226/218/230…）不应影响能否恢复。
        AppLog.i(TAG, "tryRecover fingerprint=" + fingerprint + " profile=" + profile);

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

    /**
     * 读取原厂 AVM 的 dumpsys。服务名在不同固件上可能不同，
     * 依次尝试实测进程名和常见变体，返回第一个有内容的。
     */
    static String dumpsysAvm(Context context) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        names.add(CarProfileStore.effectiveAvmProcess(context));
        names.add("ecarx_avm");
        names.add("ecarx_avm.real");
        names.add("avm");
        for (String n : names) {
            String out = EvsCaptureStarter.runRootCommand(context, "dumpsys " + n + " 2>/dev/null");
            if (out != null && !out.startsWith("(failed")
                    && out.contains("AVM") && out.contains(":")) {
                return out;
            }
        }
        return evsDumpsysFallback(context);
    }

    private static String evsDumpsysFallback(Context context) {
        return EvsCaptureStarter.runRootCommand(context, "dumpsys ecarx_avm 2>/dev/null");
    }

    /**
     * 模块 overlay 是否已经生效。
     *
     * <p>Magisk 只在<b>下一次开机</b>把模块文件挂到 /vendor。
     * 判断依据：/vendor/bin/ecarx_avm 是不是 wrapper 脚本（首行 #!），
     * 而不是原厂 ELF 二进制（开头 \x7fELF）。
     *
     * <p>只认 {@code #!}：以前还检查 {@code contains("sh")}，
     * 但 ELF 前 20 字节里可能碰巧出现 "sh"，会误判成已生效。
     */
    public static boolean isOverlayActive(Context context) {
        // 同一次恢复流程里会查多次，缓存 3 秒避免重复跑 root 命令。
        long now = android.os.SystemClock.elapsedRealtime();
        if (sOverlayCheckedAt != 0 && now - sOverlayCheckedAt < OVERLAY_CACHE_MS) {
            return sOverlayActive;
        }
        // 检查模块是否真的挂到了 /vendor：看任一候选 wrapper 是否变成了脚本。
        // 以前只查 /vendor/bin/ecarx_avm，但这台车实际进程名可能不是它
        // （模块预置了 17 个候选），会导致“其实生效了却判定为没生效”，
        // 于是反复提示重启、反复重装。
        StringBuilder probe = new StringBuilder();
        probe.append("for f in");
        java.util.List<String> candidates = CarFirmwareAdapter.avmProcessCandidates();
        for (String c : candidates) {
            probe.append(" /vendor/bin/").append(c);
        }
        probe.append("; do [ -f \"$f\" ] && head -c 2 \"$f\" 2>/dev/null | grep -q '#!' "
                + "&& { echo OVERLAY_OK:$f; break; }; done");
        String out = EvsCaptureStarter.runRootCommand(context, probe.toString());
        if (out == null || out.startsWith("(failed")) {
            sOverlayActive = false;
        } else {
            sOverlayActive = out.contains("OVERLAY_OK:");
        }
        sOverlayCheckedAt = now;
        return sOverlayActive;
    }

    private static volatile boolean sOverlayActive = false;
    private static volatile long sOverlayCheckedAt = 0;
    private static final long OVERLAY_CACHE_MS = 3000;

    /**
     * 确保内置模块已装到设备且版本与 APK 一致；不一致就自动重装。
     *
     * @return null 表示无需动作；否则返回动作说明（用于日志/界面）
     */
    static String ensureModuleInstalled(Context context) {
        String installed = readInstalledModuleVersion(context);
        boolean missing = installed.isEmpty();
        boolean outdated = !missing && !BUNDLED_MODULE_VERSION.equals(installed);
        if (!missing && !outdated) return null;

        String reason = missing
                ? "模块缺失，自动安装"
                : "模块版本 " + installed + " → " + BUNDLED_MODULE_VERSION;
        AvmModuleInstaller.Result r = AvmModuleInstaller.install(context, true);
        AppLog.i(TAG, "ensureModuleInstalled (" + reason + "): " + r);
        if (!r.ok) {
            return "自动安装失败：" + r.message;
        }
        // 自动安装成功后同样要置标记：否则界面一直认为“模块未安装”，
        // 每次启动都重新弹安装框、重新解压一遍。
        try {
            AvmHookInstaller.markInstalled(context, true);
        } catch (Throwable ignored) {
        }
        return reason + "，已写入模块";
    }

    /** 读取一次原厂 AVM 状态；任何一步失败都返回 null。 */
    static Probe probe(Context context) {
        String dump = dumpsysAvm(context);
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
                "pidof " + realName(context) + " 2>/dev/null || pidof "
                        + serviceName(context) + " 2>/dev/null"));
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

    /**
     * 检查原厂 AVM 进程里有没有 hook 依赖的符号。
     *
     * <p>hook 是<b>符号级注入</b>：靠 {@code dlsym(RTLD_NEXT, ...)} 拦截
     * {@code vc_avm_set_input_buffers_camid_*} 和 {@code vc_bp_get_buffer}。
     * 如果某个批次的原厂 AVM 没有这些符号（换了一套采集接口），
     * LD_PRELOAD 即使加载成功也抓不到帧——这与"进程名不同"是两回事，
     * 重启多少次都没用，只能换方案。
     *
     * @return 人类可读的结论
     */
    public static String describeSymbolSupport(Context context) {
        return runSymbolProbe(context).detail;
    }

    /** 符号兼容性结论。 */
    static final class SymbolSupport {
        enum SymbolState {
            /** 符号齐全，可以注入 */
            OK,
            /** 进程在跑，但缺 hook 目标符号：本批次架构不兼容，重启无效 */
            MISSING,
            /** 原厂 AVM 进程当前没在运行：不能判为不兼容，只需等它启动或主动拉起 */
            NO_PROCESS,
            /** 进程信息读不到（root 权限不足 / maps 不可读）：无法下结论，不能当作不兼容 */
            UNREADABLE,
            /** 无法下结论（没有 root 通道、输出无法解析等） */
            UNKNOWN
        }

        final SymbolState state;
        final String detail;

        SymbolSupport(SymbolState state, String detail) {
            this.state = state;
            this.detail = detail;
        }
    }

    /**
     * 用结构化结果描述符号兼容性，供 {@link #tryRecover} 判断是否还有必要重启。
     */
    static SymbolSupport probeSymbolSupport(Context context) {
        // 内部直接产出结构，不再靠中文前缀猜状态
        return runSymbolProbe(context);
    }

    /**
     * 符号兼容性探测主体，返回结构化结果。
     *
     * <p>与 {@link #describeSymbolSupport} 共用同一段 shell。
     */
    static SymbolSupport runSymbolProbe(Context context) {
        String[] symbols = HOOK_SYMBOLS;
        // 直接找 liblitecamdev.so 在进程里映射的绝对路径，再查符号表。
        // 这不是"猜"：符号存在与否是 ELF 里的客观事实，缺就是缺。
        StringBuilder cmd = new StringBuilder();
        // pidof 在 Android 上会模糊匹配：pidof ecarx_avm 也会命中 ecarx_avm.real，
        // 于是 wrapper 没起来、只剩 .real 时，也会被当成"进程在跑，但没有目标库"，
        // 从而错误地判成"本批次不兼容"。这里改成按 cmdline 精确比对。
        String svc = serviceName(context);
        String real = realName(context);
        cmd.append("PIDS=''; ")
                .append("for p in /proc/[0-9]*; do ")
                .append("c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null); ")
                .append("set -- $c; ")
                .append("[ \"$1\" = \"").append(svc).append("\" ] || [ \"$1\" = \"").append(real).append("\" ] ")
                .append("|| [ \"${1##*/}\" = \"").append(svc).append("\" ] ")
                .append("|| [ \"${1##*/}\" = \"").append(real).append("\" ] ")
                .append("&& PIDS=\"$PIDS ${p##*/}\"; ")
                .append("done; ")
                .append("[ -z \"$PIDS\" ] && { echo NO_PROCESS; exit 0; }; ")
                .append("PID=$(echo $PIDS | cut -d' ' -f1); ")
                // /proc/<pid>/maps 需要足够的权限。读不到时必须报 UNREADABLE，
                // 绝不能当成“进程里没有这个库”——那是两条完全不同的结论，
                // 混在一起会让现场误以为“本批次不兼容”，直接放弃恢复。
                .append("MAPS=$(cat /proc/$PID/maps 2>/dev/null); ")
                .append("[ -z \"$MAPS\" ] && { echo UNREADABLE; exit 0; }; ")
                .append("LIB=$(echo \"$MAPS\" | grep -o '/[^ ]*")
                .append(HOOK_TARGET_LIB)
                .append("' | head -1); ")
                // 同样地：库没被映射是“没有”，映射了但文件取不到才是“读不了”。
                .append("[ -z \"$LIB\" ] && { echo NO_TARGET_LIB; exit 0; }; ")
                .append("[ -f \"$LIB\" ] || { echo LIB_UNREADABLE; exit 0; }; ")
                .append("HIT=0; MISS=''; ");
        for (String s : symbols) {
            cmd.append("if strings \"$LIB\" 2>/dev/null | grep -qx '").append(s).append("'; ")
                    .append("then HIT=$((HIT+1)); else MISS=\"$MISS ").append(s).append("\"; fi; ");
        }
        cmd.append("echo \"$HIT ").append(symbols.length).append("$MISS\"");
        String out = EvsCaptureStarter.runRootWithTimeout(context, cmd.toString(), 20000);
        if (out == null) {
            return new SymbolSupport(SymbolSupport.SymbolState.UNKNOWN, "无法检测（root 命令无输出）");
        }
        String t = out.trim();
        if (t.contains("NO_PROCESS")) {
            return new SymbolSupport(SymbolSupport.SymbolState.NO_PROCESS,
                    "原厂 AVM 进程没在运行（本批次按需启动，不是常驻）");
        }
        // 库已映射但文件读不到：同样是权限问题，不是架构问题。
        // 必须先于 UNREADABLE 判断，因为 "LIB_UNREADABLE" 也包含 "UNREADABLE"。
        if (t.contains("LIB_UNREADABLE")) {
            return new SymbolSupport(SymbolSupport.SymbolState.UNREADABLE,
                    "找得到 " + HOOK_TARGET_LIB + " 但读不了文件内容（权限不足）");
        }
        // 读不到 /proc/<pid>/maps：权限不足，不能据此判断兼容性。
        // 以前这里会掉进 NO_TARGET_LIB，报成「本批次不兼容」并停止恢复。
        if (t.contains("UNREADABLE")) {
            return new SymbolSupport(SymbolSupport.SymbolState.UNREADABLE,
                    "读不到原厂 AVM 的 /proc 映射表（root 权限不足或进程刚退出）");
        }
        if (t.contains("NO_TARGET_LIB")) {
            // 进程确实在跑但没有目标库：这是确定的「不兼容」，不是未知。
            // 给出可查的方向，避免用户只看到一句结论无从下手。
            return new SymbolSupport(SymbolSupport.SymbolState.MISSING,
                    "原厂 AVM 进程里没有 " + HOOK_TARGET_LIB
                            + "。本批次的取流接口不是 LiteCamera，现有的 hook 方式无法抓帧，"
                            + "需要改用该批次的采集接口（导出诊断包可看到实际加载的库列表）");
        }
        String[] parts = t.split(" ", 3);
        if (parts.length < 2) {
            return new SymbolSupport(SymbolSupport.SymbolState.UNKNOWN, "检测结果无法解析：" + t);
        }
        try {
            int hit = Integer.parseInt(parts[0].trim());
            int total = Integer.parseInt(parts[1].trim());
            if (hit == total) {
                return new SymbolSupport(SymbolSupport.SymbolState.OK,
                        "完整（" + hit + "/" + total + "），本批次可正常注入");
            }
            String miss = parts.length > 2 ? parts[2].trim() : "";
            return new SymbolSupport(SymbolSupport.SymbolState.MISSING,
                    "不完整（" + hit + "/" + total + "），本批次 " + HOOK_TARGET_LIB
                            + " 缺少 hook 目标，无法抓帧。缺失：" + (miss.isEmpty() ? "未知" : miss));
        } catch (NumberFormatException e) {
            return new SymbolSupport(SymbolSupport.SymbolState.UNKNOWN, "检测结果无法解析：" + t);
        }
    }

    /** hook 真正依赖的符号（与 avm_probe/avm_hook_points.h 保持一致）。 */
    private static final String[] HOOK_SYMBOLS = {
            "_ZTVN3Mtk15LiteCameraFrameE",            // LiteCameraFrame vtable
            "_ZN3Mtk15LiteCameraFrame12getImgBufferEv" // getImgBuffer()
    };

    /** hook 挂在哪个库里。 */
    private static final String HOOK_TARGET_LIB = "liblitecamdev.so";

    /** 构建期符号比对结果（由 probeLiteCamDevSymbols 任务写入 assets）。 */
    private static final String LITECAM_PROBE_ASSET = "avm/litecamdev_probe.txt";

    /**
     * 说明构建时是否拿车机上的 liblitecamdev.so 做过符号比对。
     *
     * <p>库文件本身不进包（厂商固件，且 hook 运行时用系统那份），
     * 这里只回放构建期算好的结论，便于现场判断“是不是换了采集实现”。
     *
     * @return null 表示没有比对记录（没放库就打包），诊断里不显示这一行
     */
    static String describeKnownLiteCam(Context context) {
        if (context == null) return null;
        String text;
        try (java.io.InputStream in = context.getAssets().open(LITECAM_PROBE_ASSET)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            text = new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        }
        String compatible = field(text, "compatible");
        String present = field(text, "symbols_present");
        String required = field(text, "symbols_required");
        String missing = field(text, "missing");
        if (compatible == null) return null;
        if ("true".equals(compatible)) {
            return "构建时比对通过（" + present + "/" + required + " 符号齐全）";
        }
        return "构建时比对不通过（" + present + "/" + required + "，缺 "
                + (missing == null || missing.isEmpty() ? "未知" : missing)
                + "）——本批次采集实现已变，hook 需要适配";
    }

    /** 从 key=value 文本里取一个字段。 */
    private static String field(String text, String key) {
        if (text == null) return null;
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).trim().equals(key)) {
                return line.substring(eq + 1).trim();
            }
        }
        return null;
    }

    /**
     * 采集链路完整自检，逐项给出「是/否」，用于界面直接展示。
     *
     * <p>用户看到"采集端没启动"时，这一行行能立刻指出卡在哪：
     * 模块没装 / hook 没加载 / 原厂进程没跑 / socket 没监听。
     * 全部只读，不会动原厂进程。
     */
    public static String describeChain(Context context) {
        StringBuilder sb = new StringBuilder();
        // 1. 身份
        int uid = android.os.Process.myUid();
        sb.append("身份：uid=").append(uid)
                .append(uid == 2000 ? "（平台版 shell）" : "（普通 App）").append('\n');
        // 2. root 通道
        sb.append("root：").append(EvsCaptureStarter.describeRootAccess(context)).append('\n');
        // 3. 模块
        String installed = readInstalledModuleVersion(context);
        sb.append("模块：").append(installed.isEmpty() ? "未安装" : installed);
        if (!installed.isEmpty() && isModuleOutdated(context)) {
            sb.append("（版本旧，建议更新）");
        }
        sb.append('\n');
        // 4. 原厂 AVM 进程
        String svc = serviceName(context);
        String pid = EvsCaptureStarter.runRootCommand(context,
                "pidof " + svc + " 2>/dev/null; pidof " + realName(context) + " 2>/dev/null");
        boolean running = pid != null && !pid.startsWith("(failed)") && !pid.trim().isEmpty();
        sb.append("原厂 AVM 进程：").append(running ? "在运行" : "没在运行").append('\n');
        // 5. hook 是否注入
        boolean wrapper = isWrapperProcess(context);
        boolean broken = isHookLoadedButBroken(context);
        sb.append("hook 注入：").append(broken ? "模块生效但 hook 未加载（需重装模块并重启）"
                : (wrapper ? "已加载" : "未加载（原厂进程不是 wrapper 启动）")).append('\n');
        // 6. 符号兼容性：hook 是符号级注入，缺符号时重启也没用
        sb.append("符号兼容：").append(describeSymbolSupport(context)).append('\n');
        // 6b. 构建期是否比对过这台车的库（来自 tools/pull_litecamdev.sh 拉回的库）
        String known = describeKnownLiteCam(context);
        if (known != null) {
            sb.append("已知库比对：").append(known).append('\n');
        }
        // 7. 采集 socket
        sb.append("采集 socket：").append(EvsCaptureStarter.isSocketAvailable() ? "已监听" : "未监听")
                .append('\n');
        // 8. 模块日志尾部
        String log = readModuleLog(context, 300);
        if (!log.isEmpty()) {
            sb.append("模块日志：\n").append(log).append('\n');
        }
        return sb.toString().trim();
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

    /** 原厂 AVM 的真实进程名（wrapper 启动后的 user 进程）。 */
    private static String realName(Context context) {
        String p = CarProfileStore.effectiveAvmProcess(context);
        return p.endsWith(".real") ? p : p + ".real";
    }

    /** 原厂 AVM 的 init 服务名（去掉 .real 后缀）。 */
    private static String serviceName(Context context) {
        String p = CarProfileStore.effectiveAvmProcess(context);
        return p.endsWith(".real") ? p.substring(0, p.length() - 5) : p;
    }

    /** 进程是否已由 wrapper 启动（`/proc/<pid>/exe` 指向 `<avm>.real`）。 */
    public static boolean isWrapperProcess(Context context) {
        String real = realName(context);
        String out = EvsCaptureStarter.runRootCommand(context,
                "for p in $(pidof " + real + " 2>/dev/null); do readlink /proc/$p/exe; done");
        return out != null && !out.startsWith("(failed") && out.contains("/" + real);
    }

    /**
     * wrapper 已起进程，但 hook 没有成功安装（构造函数没跑到或 `.so` 加载失败）。
     *
     * <p>hook 的构造函数会把 wrapper 导出的 `EVCAM_AVM_HOOK_LOADED=0`
     * 覆写为 `1`；仍是 `0` 就说明 `LD_PRELOAD` 没生效。这种情况重启 AVM 也没用，
     * 必须重新刷模块，界面应直接提示而不是让用户反复点恢复。
     */
    public static boolean isHookLoadedButBroken(Context context) {
        String real = realName(context);
        String out = EvsCaptureStarter.runRootCommand(context,
                "for p in $(pidof " + real + " 2>/dev/null); do "
                        + "tr '\\0' '\\n' < /proc/$p/environ | grep -qx 'EVCAM_AVM_HOOK_LOADED=1' "
                        + "&& echo LOADED && exit 0; done; echo NOT_LOADED");
        if (out == null || out.startsWith("(failed")) return false;
        return out.contains("NOT_LOADED") && isWrapperProcess(context);
    }

    /**
     * 读取 hook 库自己 PLOG 的失败原因。
     *
     * <p>hook 在 dexe_ 里的每个失败点（dlopen 失败、符号缺失、vtable 不匹配、
     * mprotect 失败）都只写了一次 logcat，App 之前完全不看，导致界面只能笼统
     * 报“hook 没建立采集通道”。把它们读出来就能直接说出卡在哪一步。
     *
     * @return 一行可读结论；没有记录时返回 null
     */
    public static String readHookFailure(Context context) {
        String out = EvsCaptureStarter.runRootCommand(context,
                "logcat -d -t 300 -s AvmHook 2>/dev/null | tail -20");
        if (out == null || out.startsWith("(failed")) return null;
        String t = out.trim();
        if (t.isEmpty()) return null;
        if (t.contains("dlopen liblitecamdev.so failed"))
            return "hook 无法加载 liblitecamdev.so（本批次可能没有该库）";
        if (t.contains("hook symbol missing"))
            return "hook 目标符号缺失（本批次 LiteCamera 实现不同）";
        if (t.contains("getImgBuffer not found in vtable"))
            return "getImgBuffer 不在 vtable 里（本批次 vtable 布局不同）";
        if (t.contains("mprotect RW failed"))
            return "无法修改 vtable 内存保护（SELinux 限制）";
        if (t.contains("patched LiteCameraFrame vtable slot"))
            return "hook 已成功挂载，等待出帧";
        return null;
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
