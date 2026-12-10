package com.kooo.evcam;

import android.os.SystemClock;

import java.util.Locale;

/**
 * 补盲诊断日志总入口（一次转向只会在日志里留下一条完整链路）。
 *
 * 为什么单独一个类，而不是各处零散 AppLog：
 * 1) 补盲故障的典型表现是"打转向完全没反应"，单点日志看不出断在哪一段，
 *    这里用固定 tag + S0~S9 阶段号，车机上一条 `adb logcat -s BlindSpotDiag`
 *    就能从"服务起没起"顺着看到"帧到没到"。
 * 2) 预览帧是 10fps 的高频路径，必须限流，否则日志反而把现场淹掉。
 * 3) 上机取证的可能是非开发同学，日志必须能直接看懂，所以全部带中文说明。
 *
 * 阶段约定：
 *   S0 周期汇总   S1 服务生命周期   S2 配置/自检   S3 信号源状态
 *   S4 信号命中   S5 决策拦截       S6 EVS 预览/帧 S7 悬浮窗
 *   S8 360 避让   S9 异常/诊断结论
 */
public final class BlindSpotDiag {

    public static final String TAG = "BlindSpotDiag";

    /** 预览帧统计的最小间隔：3 秒一条，避免 10fps 刷屏。 */
    private static final long FRAME_LOG_INTERVAL_MS = 3_000L;
    /** 超过该时间没有任何信号命中，打一次"三种源都没拿到信号"的结论。 */
    private static final long NO_SIGNAL_WARN_MS = 30_000L;
    /** 窗口已显示但超过该时间没有帧，打一次"取流断了"的结论。 */
    private static final long NO_FRAME_WARN_MS = 3_000L;

    private static volatile long startElapsed;
    private static volatile long lastSignalElapsed;
    private static volatile long lastFrameElapsed;
    private static volatile long frameTotal;
    private static volatile long framesSinceLog;
    private static volatile long lastFrameLogElapsed;
    private static volatile long lastNoFrameWarnAt;

    private static volatile String lastSignalSource = "-";
    private static volatile String lastSignalRaw = "-";
    private static volatile String targetCamera = "-";
    private static volatile String previewState = "unknown";
    private static volatile String windowState = "none";
    private static volatile String avmState = "idle";

    private static volatile boolean noSignalWarned;
    private static volatile boolean noFrameWarned;

    /**
     * 信号源状态去重：VHAL 重连循环在模拟器/部分车机上会 2s 一次，
     * 内容完全相同的 CONNECTED 反复打会把 AppLog 的 5000 行缓冲冲掉。
     * 按 (source,state) 分别做 15s 固定窗口：窗口内只留一条并标注省略次数。
     */
    private static final java.util.HashMap<String, long[]> SOURCE_WINDOW = new java.util.HashMap<>();
    private static final long SOURCE_WINDOW_MS = 15_000L;

    private BlindSpotDiag() {
    }

    // ==================== S1 生命周期 ====================

    /** 服务启动：detail 里应包含配置与权限快照，第一屏就能判断是否被开关/权限挡住。 */
    public static void serviceStart(String detail) {
        startElapsed = now();
        lastSignalElapsed = 0;
        lastFrameElapsed = 0;
        frameTotal = 0;
        framesSinceLog = 0;
        lastFrameLogElapsed = 0;
        lastNoFrameWarnAt = 0;
        lastSignalSource = "-";
        lastSignalRaw = "-";
        targetCamera = "-";
        previewState = "unknown";
        windowState = "none";
        noSignalWarned = false;
        noFrameWarned = false;
        synchronized (SOURCE_WINDOW) {
            SOURCE_WINDOW.clear();
        }
        AppLog.i(TAG, "S1 服务启动 | " + detail);
    }

    public static void serviceStop(String reason) {
        AppLog.i(TAG, "S1 服务停止 | " + reason + " | " + snapshot());
    }

    // ==================== S2 配置 / 自检 ====================

    /** 单项自检结果（权限、依赖服务、授权状态等）。 */
    public static void check(String name, boolean ok, String detail) {
        AppLog.i(TAG, "S2 自检 " + name + "=" + (ok ? "OK" : "FAIL") + " | " + detail);
    }

    /** 配置快照（开关组合、触发模式、机位 mask 等）。 */
    public static void config(String detail) {
        AppLog.i(TAG, "S2 配置 | " + detail);
    }

    // ==================== S3 信号源 ====================

    /** 信号源开始初始化。 */
    public static void sourceInit(String source, String detail) {
        AppLog.i(TAG, "S3 信号源 " + source + " 初始化 | " + detail);
    }

    /** 信号源连接状态变化（CONNECTED / DISCONNECTED / DEAD）。 */
    public static void sourceState(String source, String state, String detail) {
        long t = now();
        String key = source + "=" + state;
        int repeat;
        synchronized (SOURCE_WINDOW) {
            long[] slot = SOURCE_WINDOW.get(key);
            if (slot == null) {
                slot = new long[]{t, 0L};
                SOURCE_WINDOW.put(key, slot);
                repeat = 0;
            } else if (t - slot[0] < SOURCE_WINDOW_MS) {
                slot[1]++;
                return;
            } else {
                repeat = (int) slot[1];
                slot[0] = t;
                slot[1] = 0;
            }
        }
        String repeatNote = repeat > 0 ? (" | 期间同类重复 " + repeat + " 次已省略") : "";
        AppLog.i(TAG, "S3 信号源 " + source + "=" + state + " | " + detail + repeatNote);
    }

    // ==================== S4 信号命中 ====================

    /**
     * 收到原始转向灯信号。这是唯一能证明"信号确实到了 App"的日志；
     * raw 保留原始值/原文，方便反推本车真实的信号格式。
     */
    public static void signal(String source, String raw, String camera, String action) {
        lastSignalElapsed = now();
        lastSignalSource = source;
        lastSignalRaw = raw;
        if (camera != null && !camera.isEmpty()) {
            targetCamera = camera;
        }
        AppLog.i(TAG, "S4 信号 source=" + source + " raw=" + raw
                + " -> camera=" + camera + " action=" + action);
    }

    // ==================== S5 决策拦截 ====================

    /** 有信号但没继续往下走，必须留下原因（开关关、避让中、同机位重复等）。 */
    public static void skip(String stage, String why) {
        AppLog.i(TAG, "S5 拦截 " + stage + " | " + why);
    }

    // ==================== S6 EVS 预览 ====================

    /** 预览链路状态：starting / connected / disconnected / disabled / mask。 */
    public static void preview(String state, String detail) {
        previewState = state;
        AppLog.i(TAG, "S6 预览 " + state + " | " + detail);
    }

    /** 预览帧到达统计（内部限流 3s 一条）。 */
    public static void frame(String pos, int cameraId) {
        long t = now();
        frameTotal++;
        framesSinceLog++;
        lastFrameElapsed = t;
        if (lastFrameLogElapsed == 0 || t - lastFrameLogElapsed >= FRAME_LOG_INTERVAL_MS) {
            long window = Math.max(1L, t - lastFrameLogElapsed);
            double fps = framesSinceLog * 1000.0 / window;
            AppLog.i(TAG, "S6 预览帧 pos=" + pos + " cam=" + cameraId
                    + " fps=" + String.format(Locale.US, "%.1f", fps)
                    + " total=" + frameTotal);
            framesSinceLog = 0;
            lastFrameLogElapsed = t;
            // 又有帧了，允许下一次断流再报一次
            noFrameWarned = false;
        }
    }

    // ==================== S7 悬浮窗 ====================

    /** 悬浮窗动作：shown / failed / hidden / hide-timer。 */
    public static void window(String action, String detail) {
        windowState = action;
        AppLog.i(TAG, "S7 窗口 " + action + " | " + detail);
    }

    // ==================== S8 360 避让 ====================

    public static void avm(boolean active, String detail) {
        avmState = active ? "active" : "idle";
        AppLog.i(TAG, "S8 360 " + avmState + " | " + detail);
    }

    // ==================== S0 周期汇总 / S9 诊断 ====================

    /** 由服务每 30s 调用一次；一条日志横向对比五个环节，定位断点最快。 */
    public static void tick(String extra) {
        long t = now();
        String signal = lastSignalElapsed == 0
                ? "从未命中"
                : (lastSignalSource + "/" + lastSignalRaw + ", " + (t - lastSignalElapsed) + "ms前");
        String frame = lastFrameElapsed == 0
                ? (frameTotal + " 帧(无)")
                : (frameTotal + " 帧(最近 " + (t - lastFrameElapsed) + "ms前)");
        AppLog.i(TAG, "S0 汇总 " + uptime()
                + " | 信号=" + signal
                + " | 预览=" + previewState
                + " | 取帧=" + frame
                + " | 窗口=" + windowState + "/" + targetCamera
                + " | 360=" + avmState
                + (extra == null || extra.isEmpty() ? "" : " | " + extra));

        if (!noSignalWarned && lastSignalElapsed == 0 && t - startElapsed >= NO_SIGNAL_WARN_MS) {
            noSignalWarned = true;
            AppLog.w(TAG, "S9 诊断 30s 内没有任何信号命中：三种触发源都没拿到转向灯。"
                    + "请确认 补盲总开关/转向灯联动 已打开、悬浮窗权限已授予，"
                    + "并在打转向灯时保存 adb logcat -s BlindSpotDiag 日志。");
        }

        if ("shown".equals(windowState) && !noFrameWarned) {
            long lastFrame = lastFrameElapsed == 0 ? startElapsed : lastFrameElapsed;
            if (t - lastFrame >= NO_FRAME_WARN_MS && t - lastNoFrameWarnAt >= NO_FRAME_WARN_MS) {
                noFrameWarned = true;
                lastNoFrameWarnAt = t;
                AppLog.w(TAG, "S9 诊断 窗口已显示但超过 3s 没有预览帧："
                        + "检查 EVS 录制服务是否在跑、预览 mask 是否包含该机位、"
                        + "360 期间 daemon 是否已让出（共存链路应改由 hook 供帧）。");
            }
        }
    }

    /** 异常路径使用：一行说明当前链路停在哪。同类异常 15s 内只留一条，避免刷屏把现场淹掉。 */
    public static void warn(String message) {
        long t = now();
        String key = "warn:" + message;
        int repeat;
        synchronized (SOURCE_WINDOW) {
            long[] slot = SOURCE_WINDOW.get(key);
            if (slot == null) {
                SOURCE_WINDOW.put(key, new long[]{t, 0L});
                repeat = 0;
            } else if (t - slot[0] < SOURCE_WINDOW_MS) {
                slot[1]++;
                return;
            } else {
                repeat = (int) slot[1];
                slot[0] = t;
                slot[1] = 0L;
            }
        }
        AppLog.w(TAG, "S9 诊断 " + message
                + (repeat > 0 ? (" | 期间同类重复 " + repeat + " 次已省略") : ""));
    }

    public static String snapshot() {
        return "运行=" + uptime()
                + " 信号=" + lastSignalSource + "/" + lastSignalRaw
                + " 预览=" + previewState
                + " 帧=" + frameTotal
                + " 窗口=" + windowState + "/" + targetCamera
                + " 360=" + avmState;
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    private static String uptime() {
        if (startElapsed == 0) return "0s";
        return ((now() - startElapsed) / 1000L) + "s";
    }
}