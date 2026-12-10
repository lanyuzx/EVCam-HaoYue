package com.kooo.evcam;

import android.content.Context;
import android.os.SystemClock;

import java.util.Locale;

/**
 * 原厂 360 / 倒车粘滞门控。
 *
 * <pre>
 *   IDLE ──命中──▶ PENDING ──持续命中──▶ ACTIVE
 *     ▲                                    │
 *     └──────── 静默 4s 后 ◀── SETTLING ◀──┘
 * </pre>
 *
 * 与 {@link AvmForegroundMonitor} 的分工：
 * - Monitor 只回答"这一瞬间检测到没有"，本身已带 4s 退出静默；
 * - Gate 负责把离散的检测结果变成**粘滞状态**，并给出三个动作许可：
 *   {@link #mayOpenCamera(Context)}、{@link #mayTouchEngine(Context)}、{@link #isIdle(Context)}。
 *
 * 铁律：PENDING/ACTIVE 期间禁止 openCamera、禁止 stop/start/kill 原厂引擎；
 * 恢复 stock / 接管引擎必须等 IDLE 且空闲 ≥10s（{@link #mayTouchEngine(Context)}）。
 *
 * 纯静态、进程内共享；由 Service 的 100ms AVM 轮询驱动，也可被其它调用方
 * 通过 {@link #isIdle(Context)} 即时采样（内部会自己刷新一次状态）。
 */
public final class AvmGate {

    private static final String TAG = "AvmGate";

    public static final int IDLE = 0;
    public static final int PENDING = 1;
    public static final int ACTIVE = 2;
    public static final int SETTLING = 3;

    /** 引擎/daemon 空闲多久后才允许"动引擎"。 */
    private static final long ENGINE_IDLE_MS = 10_000;
    /** 退出静默：最后一次确认命中后，还要再等这么久才允许开相机/换链路。 */
    public static final long SETTLE_MS = 4_000;

    private static volatile int state = IDLE;
    private static volatile long lastHitAt = 0;
    private static volatile long lastChangeAt = 0;
    private static volatile long lastSampleAt = 0;
    private static volatile int samples = 0;

    private AvmGate() {
    }

    /**
     * 采样一次并推进状态。
     *
     * @param confirmed {@link AvmForegroundMonitor#isAvmConfirmed(Context)} 的结果
     * @param active    {@link AvmForegroundMonitor#isAvmActive(Context)} 的结果（含 4s 静默）
     * @return 采样后的状态
     */
    public static synchronized int sample(Context context, boolean confirmed, boolean active) {
        long now = SystemClock.uptimeMillis();
        lastSampleAt = now;
        samples++;
        int before = state;

        if (confirmed) {
            lastHitAt = now;
            if (state == IDLE || state == SETTLING) {
                state = PENDING;
            } else if (state == PENDING) {
                state = ACTIVE;
            }
        } else if (active || (lastHitAt != 0 && now - lastHitAt < SETTLE_MS)) {
            // 360 已经不可见，但引擎可能还在收尾：静默 4s，期间一律按占用处理。
            // 用 Gate 自己的 lastHitAt，不依赖 Monitor 的内部计时（两者语义不同，
            // 依赖 Monitor 会让 property-only 的 360 漏掉静默期）。
            state = SETTLING;
        } else {
            state = IDLE;
        }

        if (state != before) {
            lastChangeAt = now;
            AppLog.i(TAG, "gate " + name(before) + " -> " + name(state)
                    + " confirmed=" + confirmed + " active=" + active
                    + (context == null ? "" : " " + describe(context)));
        }
        return state;
    }

    /** 采样一次（自带检测），供 Service 100ms 轮询使用。 */
    public static int poll(Context context) {
        boolean confirmed = false;
        boolean active = false;
        try {
            confirmed = AvmForegroundMonitor.isAvmConfirmed(context);
            active = confirmed || AvmForegroundMonitor.isAvmActive(context);
        } catch (Throwable t) {
            // 检测异常按"空闲"处理，交给 daemon 侧看门狗；不能因此永久暂停。
            return state;
        }
        return sample(context, confirmed, active);
    }

    public static int getState() {
        return state;
    }

    public static boolean isIdleNow() {
        return state == IDLE;
    }

    /** 采样后判断是否空闲。所有"允许开相机"的判断都必须走这里。 */
    public static boolean isIdle(Context context) {
        return poll(context) == IDLE;
    }

    /** 是否允许 daemon openCamera（= 空闲）。 */
    public static boolean mayOpenCamera(Context context) {
        return isIdle(context);
    }

    /** 是否允许动原厂引擎（= 空闲且已稳定 ≥10s）。 */
    public static boolean mayTouchEngine(Context context) {
        if (poll(context) != IDLE) return false;
        long hit = lastHitAt;
        if (hit == 0) return true;
        return SystemClock.uptimeMillis() - hit >= ENGINE_IDLE_MS;
    }

    /** 距最后一次命中已经过去多久；从未命中返回 0。 */
    public static long getIdleMs(Context context) {
        poll(context);
        long hit = lastHitAt;
        return hit == 0 ? 0 : Math.max(0, SystemClock.uptimeMillis() - hit);
    }

    /**
     * 本进程内是否曾经命中过 360/倒车。
     *
     * <p>用于区分"从未出现过 360"（一直空闲，可以动引擎）与"刚退出 360（idle=0）"——
     * 两者的 {@link #getIdleMs} 都可能是 0，单看时间会误判。
     */
    public static boolean hasEverSeenAvm() {
        return lastHitAt != 0;
    }

    public static long getLastChangeAt() {
        return lastChangeAt;
    }

    public static int getSamples() {
        return samples;
    }

    public static String name(int s) {
        switch (s) {
            case IDLE: return "IDLE";
            case PENDING: return "PENDING";
            case ACTIVE: return "ACTIVE";
            case SETTLING: return "SETTLING";
            default: return "?" + s;
        }
    }

    public static String describe(Context context) {
        long hit = lastHitAt;
        long idleMs = hit == 0 ? -1 : Math.max(0, SystemClock.uptimeMillis() - hit);
        return String.format(Locale.US, "state=%s idleMs=%d samples=%d",
                name(state), idleMs, samples);
    }

    /** 仅测试使用：复位门控。 */
    public static synchronized void reset() {
        state = IDLE;
        lastHitAt = 0;
        lastChangeAt = 0;
        lastSampleAt = 0;
        samples = 0;
    }
}