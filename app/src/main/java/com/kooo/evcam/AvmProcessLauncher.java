package com.kooo.evcam;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 主动拉起原厂 AVM 进程，并在它出现后等待 hook 注入完成。
 *
 * <p>23 款豪越 L 不同批次的 AVM 启动策略不同：有的常驻，有的只在用户打开
 * 360/倒挡时才拉起。常驻批次开机就有进程，hook 的 wrapper 自然生效；
 * 按需启动的批次在 App 启动时进程并不存在，光等永远等不到。
 *
 * <p>本类解决的就是后者：主动发出原厂 AVM 的启动意图，然后短轮询确认进程
 * 是否真的起来，起来之后再等 {@code @evcam_avm} socket 就绪。
 *
 * <p>安全约束：只在识别为 AVM_HOOK 的批次上工作；原厂 360 正在前台时不重复拉起，
 * 避免和用户操作打架。
 */
final class AvmProcessLauncher {

    private static final String TAG = "AvmProcessLauncher";

    /** 拉起后等进程出现的总时长。 */
    private static final long WAIT_PROCESS_MS = 8000;
    /** 进程出现后等 socket 就绪的总时长。 */
    private static final long WAIT_SOCKET_MS = 8000;
    private static final long POLL_MS = 400;

    private static final AtomicBoolean sLaunching = new AtomicBoolean(false);

    private AvmProcessLauncher() {
    }

    /** 拉起结果，供界面显示具体卡在哪一步。 */
    static final class LaunchResult {
        final boolean ok;
        final String detail;
        /** 拉起过程中原厂 AVM 进程是否出现过 */
        final boolean processSeen;

        LaunchResult(boolean ok, boolean processSeen, String detail) {
            this.ok = ok;
            this.processSeen = processSeen;
            this.detail = detail;
        }

        @Override
        public String toString() {
            return (ok ? "ok: " : "fail: ") + detail;
        }
    }

    /**
     * 主动拉起原厂 AVM 并等待 hook 就绪。会阻塞，必须在后台线程调用。
     *
     * @param context 任意 Context
     * @return 结果；{@code ok=false} 时 {@code detail} 说明卡在哪一步
     */
    static LaunchResult launchAndWait(Context context) {
        if (context == null) {
            return new LaunchResult(false, false, "context null");
        }
        if (!AppConfig.isAvmHookDevice()) {
            return new LaunchResult(false, false, "not a VF11 unit");
        }
        // 已经在出流就不用折腾原厂进程
        if (EvsCaptureStarter.isSocketAvailable()) {
            return new LaunchResult(true, true, "hook already listening");
        }
        // 同一时刻只允许一次拉起，避免看门狗和界面同时发指令
        if (!sLaunching.compareAndSet(false, true)) {
            return new LaunchResult(false, false, "launch already in progress");
        }
        try {
            return doLaunch(context);
        } finally {
            sLaunching.set(false);
        }
    }

    private static LaunchResult doLaunch(Context context) {
        // 关键顺序：先用 init 服务重启（stop/start），这条路才会经过模块 wrapper。
        // 广播/startService 拉起的是原厂后端，绕过了 wrapper，hook 永远注入不进去。
        // 日志里反复出现的 "stock AVM process is up, waiting for hook socket"
        // 之后没有下文，就是走了广播这条路。
        EvsCaptureStarter.Result reload = EvsCaptureStarter.reloadAvmHook(context);
        AppLog.i(TAG, "reloadAvmHook -> ok=" + reload.ok + " msg=" + reload.message);
        if (reload.ok) {
            return new LaunchResult(true, true, "init 服务重启成功，" + reload.message);
        }

        boolean processSeen = isProcessRunning(context);
        if (!processSeen) {
            // init 服务不可用时才退回广播；此时进程基本不可能加载 hook，
            // 但至少能把原厂 AVM 叫起来，保证原车 360 可用。
            int attempts = sendLaunchIntents(context);
            AppLog.i(TAG, "init reload failed, sent AVM launch intents: " + attempts);
        } else {
            AppLog.i(TAG, "stock AVM already running, skip launch intents");
        }

        long deadline = SystemClock.elapsedRealtime() + WAIT_PROCESS_MS;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isProcessRunning(context)) {
                processSeen = true;
                break;
            }
            sleep(POLL_MS);
        }
        if (!processSeen) {
            return new LaunchResult(false, false,
                    "原厂 AVM 进程没有启动（已发送广播和服务启动指令，等待 "
                            + (WAIT_PROCESS_MS / 1000) + " 秒）");
        }
        AppLog.i(TAG, "stock AVM process is up, waiting for hook socket");

        long socketDeadline = SystemClock.elapsedRealtime() + WAIT_SOCKET_MS;
        while (SystemClock.elapsedRealtime() < socketDeadline) {
            if (EvsCaptureStarter.isSocketAvailable()) {
                return new LaunchResult(true, true, "hook listening after launch");
            }
            sleep(POLL_MS);
        }
        // socket 没起来：定位到底是哪一环断了，而不是笼统报一句“未生效”。
        // 三种情况处置完全不同，写清楚能省掉一轮实车排查：
        //   A. 进程不是 wrapper 启动的 → 只能重启车机
        //   B. wrapper 起了但 LD_PRELOAD 没加载 → 重装模块
        //   C. 都正常但没 socket → 符号/内部逻辑问题，看 hook 日志
        String real = CarProfileStore.effectiveAvmProcess(context);
        if (!real.endsWith(".real")) real = real + ".real";
        String probe = EvsCaptureStarter.runRootCommand(context,
                "for p in $(pidof " + real + " 2>/dev/null); do "
                        + "echo EXE=$(readlink /proc/$p/exe 2>/dev/null); "
                        + "echo PRELOAD=$(tr '\\0' '\\n' < /proc/$p/environ 2>/dev/null "
                        + "| grep -c 'LD_PRELOAD=.*evcam_avm_hook'); "
                        + "done");
        boolean viaWrapper = probe != null && probe.contains("/" + real);
        boolean preloaded = probe != null && !probe.contains("PRELOAD=0");

        if (!viaWrapper) {
            return new LaunchResult(false, true,
                    "原厂 AVM 已运行，但它不是由模块 wrapper 启动的，hook 无法注入。\n"
                            + "请重启车机（重启 App 无效）：开机时 init 才会走 wrapper。");
        }
        if (!preloaded) {
            return new LaunchResult(false, true,
                    "原厂 AVM 由 wrapper 启动，但 LD_PRELOAD 没生效：\n"
                            + "/vendor/lib64/evcam_avm_hook.so 缺失或加载失败。\n"
                            + "请重新安装模块并重启车机。");
        }
        // 库加载了但没 socket：直接问 hook 自己卡在哪一步。
        String hookErr = AvmColdStartRecovery.readHookFailure(context);
        if (hookErr != null) {
            return new LaunchResult(false, true, hookErr);
        }
        return new LaunchResult(false, true,
                "原厂 AVM 已由 wrapper 启动且 hook 库已加载，但没有建立采集通道。\n"
                        + "hook 未记录具体原因，请导出日志。");
    }

    /**
     * 原厂 AVM 进程是否在运行。
     *
     * <p>用 cmdline 精确比对，不用 {@code pidof}：Android 的 pidof 是模糊匹配，
     * {@code pidof ecarx_avm} 会顺带命中 {@code ecarx_avm.real}，导致把
     * “只剩原厂进程、wrapper 没生效”误判成“一切正常”。
     */
    static boolean isProcessRunning(Context context) {
        String svc = CarProfileStore.effectiveAvmProcess(context);
        if (svc.endsWith(".real")) svc = svc.substring(0, svc.length() - 5);
        String out = EvsCaptureStarter.runRootCommand(context,
                "for p in /proc/[0-9]*; do "
                        + "c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null); "
                        + "set -- $c; "
                        + "[ \"$1\" = \"" + svc + "\" ] || [ \"${1##*/}\" = \"" + svc + "\" ] "
                        + "&& echo $p; "
                        + "done");
        if (out == null) return false;
        String t = out.trim();
        if (!t.isEmpty() && !t.startsWith("(failed") && t.contains("/proc/")) return true;
        // 平台版 shell 身份通常读不到别的进程的 cmdline，上面的扫描会空手而归。
        // 退一步用 pidof 兜底：它能列出同 uid 可见的进程，失败也不会误报。
        String pid = EvsCaptureStarter.runRootCommand(context,
                "pidof " + svc + " 2>/dev/null; pidof " + svc + ".real 2>/dev/null");
        if (pid == null) return false;
        String p = pid.trim();
        if (p.isEmpty() || p.startsWith("(failed")) return false;
        // pidof 正常输出是纯数字（可带空格），出现其它内容说明是错误信息
        return p.matches("[0-9\\s]+");
    }

    /** 发原厂 AVM 的启动意图。返回发出的条数。 */
    /**
     * 请求原厂 360 开始采集。
     *
     * <p>hook 已经在监听、但 ecarx_avm 只是空转（read_bytes 为 0）时调用：
     * 原厂 360 不被唤起就不会去拿摄像头，我们也就永远收不到帧。
     *
     * <p>注意包名不是通用的 com.ecarx.parking —— 这台车（23 款 VF11-A2 / 226）
     * 的实际服务是 com.ecarx.cameraservice，action 为
     * com.ecarx.camera.intent.action.EAS_SUPPORT_SERVICE。两个都试一遍，
     * 失败的静默忽略，不影响主流程。
     *
     * @return 是否至少成功发出一次请求
     */
    static boolean requestStockAvm(Context context) {
        boolean sent = false;
        // 1) 这台车的真实入口
        for (String action : new String[]{
                "com.ecarx.camera.intent.action.EAS_SUPPORT_SERVICE",
                "com.ecarx.eas.core.intent.action.SUPPORT_SERVICE"}) {
            try {
                Intent b = new Intent(action);
                b.setPackage("com.ecarx.cameraservice");
                b.putExtra("START_SOURCE", 1);
                context.sendBroadcast(b);
                sent = true;
                AppLog.i(TAG, "requested stock 360 via " + action);
            } catch (Throwable t) {
                AppLog.w(TAG, "send " + action + " failed: " + t.getMessage());
            }
        }
        // 2) 其它批次可能用 com.ecarx.parking，保留兜底
        try {
            String pkg = CarProfileStore.factoryPackage(context);
            if (pkg == null || pkg.isEmpty()) pkg = "com.ecarx.parking";
            Intent b = new Intent("com.jsbd.avm.OPEN");
            b.setComponent(new ComponentName(pkg, pkg + ".AvmEnterService"));
            b.putExtra("START_SOURCE", 1);
            context.sendBroadcast(b);
            sent = true;
        } catch (Throwable t) {
            AppLog.w(TAG, "fallback avm broadcast failed: " + t.getMessage());
        }
        return sent;
    }

    private static int sendLaunchIntents(Context context) {
        String pkg = CarProfileStore.factoryPackage(context);
        if (pkg == null || pkg.isEmpty()) pkg = "com.ecarx.parking";
        int sent = 0;
        // 1) 广播：让 AVM 后端服务起来（不带 START，不抢屏幕）
        try {
            Intent b = new Intent("com.jsbd.avm.OPEN");
            b.setComponent(new ComponentName(pkg, pkg + ".AvmEnterService"));
            b.putExtra("START_SOURCE", 1);
            context.sendBroadcast(b);
            sent++;
        } catch (Throwable t) {
            AppLog.w(TAG, "send com.jsbd.avm.OPEN failed: " + t.getMessage());
        }
        // 2) 显式启动服务：广播被系统拦截时的兜底
        try {
            Intent s = new Intent();
            s.setComponent(new ComponentName(pkg, pkg + ".AvmEnterService"));
            context.startService(s);
            sent++;
        } catch (Throwable t) {
            AppLog.w(TAG, "start AvmEnterService failed: " + t.getMessage());
        }
        return sent;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
