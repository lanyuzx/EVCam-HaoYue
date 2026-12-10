package com.kooo.evcam;

/**
 * 原厂 EVS 服务（evsapp / evsrenderengine）的生命周期策略。
 *
 * <p>历史事故：daemon 启动失败时走"force 兜底"，执行
 * {@code stop evsapp; stop evsrenderengine; killall evsapp evsrenderengine}，
 * 但没有任何路径把它们拉回来。用户随后挂 R 挡或打转向灯时，原厂 360 直接黑屏/不弹，
 * 只能重启车机。实测 v163 现场的"倒车 360 黑屏/卡死"即由此而来。
 *
 * <p>本类把这些判断收敛成纯函数，便于单元测试锁死：
 * <ul>
 *   <li>{@link #mayStopStock(int, long)} —— <b>恒 false</b>。除 hook 接管（由
 *       {@link EvsHookShareController} 另行门控）外，任何路径都不得停原厂服务；</li>
 *   <li>{@link #mayRestoreStock(int, long)} —— 恢复是安全的，但必须等 360 空闲且稳定满
 *       {@link #ENGINE_IDLE_MS}，避免在 360 收尾窗口里重启引擎。</li>
 * </ul>
 *
 * <p>注意：本类不依赖 Android，可被 JVM 单元测试直接覆盖（见 {@code EvsStockGuardTest}）。
 */
public final class EvsStockGuard {

    /** 引擎/daemon 空闲多久之后才允许"动引擎"（与 AvmGate 保持一致）。 */
    public static final long ENGINE_IDLE_MS = 10_000L;

    /** 与 {@link AvmGate#IDLE} 对齐；不直接引用 AvmGate 是为了让单测不依赖 Android。 */
    private static final int STATE_IDLE = 0;

    /** 被推迟的恢复：复查间隔。 */
    public static final long RESTORE_RETRY_INTERVAL_MS = 2_000L;
    /** 被推迟的恢复：最多复查多少次（150 × 2s = 5 分钟）。 */
    public static final int RESTORE_RETRY_MAX_ATTEMPTS = 150;
    /** 调试/台架可把复查间隔压到 100ms，仍不允许 0（否则会空转烧 CPU）。 */
    public static final long RESTORE_RETRY_MIN_INTERVAL_MS = 100L;
    /** 调试/台架可把间隔拉长，但不超过 10s。 */
    public static final long RESTORE_RETRY_MAX_INTERVAL_MS = 10_000L;

    private EvsStockGuard() {
    }

    /** 复查间隔；{@code overrideMs <= 0} 用默认值，否则夹在 [100ms, 10s]。 */
    public static long restoreRetryIntervalMs(long overrideMs) {
        if (overrideMs <= 0) return RESTORE_RETRY_INTERVAL_MS;
        return Math.max(RESTORE_RETRY_MIN_INTERVAL_MS,
                Math.min(RESTORE_RETRY_MAX_INTERVAL_MS, overrideMs));
    }

    /** 最多复查次数；{@code override <= 0} 用默认值，否则夹在 [1, 150]。 */
    public static int restoreRetryMaxAttempts(int override) {
        if (override <= 0) return RESTORE_RETRY_MAX_ATTEMPTS;
        return Math.max(1, Math.min(RESTORE_RETRY_MAX_ATTEMPTS, override));
    }

    /** 是否还有重试预算。 */
    public static boolean hasRestoreRetryBudget(int attempt, int maxAttempts) {
        return attempt >= 0 && attempt < maxAttempts;
    }

    /**
     * 是否允许停掉原厂 stock 服务。
     *
     * <p><b>恒 false，且不应被改成 true：</b>
     * 停掉之后 Init 不会自动拉起，用户下一次挂 R 挡/打转向灯必然黑屏。
     * 想"让出相机"只能靠不 openCamera，不能靠停原厂服务。
     *
     * @param avmState {@link AvmGate} 状态（保留参数，便于将来若引入白名单时可测）
     * @param idleMs   距最后一次 AVM 命中的时长
     */
    public static boolean mayStopStock(int avmState, long idleMs) {
        // 保留参数是有意的：一旦有人想放开，必须同时改测试，等于强制复核。
        if (avmState < 0 || idleMs < 0) return false;
        return false;
    }

    /**
     * 是否允许恢复 stock（killall hooked 引擎 + start 原厂服务）。
     *
     * <p>恢复本身是"把车修回原样"，但必须避开 360：
     * 只有 AVM 完全空闲且稳定满 10s 才允许，否则推迟（推迟的恢复必须有人重试）。
     *
     * @param everSawAvm 本进程内是否出现过 360。从未出现 = 一直空闲，不受 10s 限制，
     *                   否则冷启动时 {@code idleMs} 恒为 0 会导致永远不恢复。
     */
    public static boolean mayRestoreStock(int avmState, long idleMs, boolean everSawAvm) {
        if (avmState != STATE_IDLE) return false;
        if (!everSawAvm) return true;
        return idleMs >= ENGINE_IDLE_MS;
    }

    /** 日志用：为什么现在不能恢复。 */
    public static String whyDeferRestore(int avmState, long idleMs) {
        if (avmState != STATE_IDLE) {
            return "AVM 未空闲，state=" + avmState;
        }
        return "AVM 空闲不足 " + ENGINE_IDLE_MS + "ms（当前 " + idleMs + "ms）";
    }
}