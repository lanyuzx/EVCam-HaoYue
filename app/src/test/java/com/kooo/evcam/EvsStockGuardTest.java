package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * G-08：原厂服务生命周期策略（真值表）。
 *
 * <p>锁死两条不变量：
 * I1 —— 任何情况下都不得停原厂 stock 服务；
 * I3 —— 恢复只允许在"空闲 + 稳定 ≥10s"，其余一律推迟。
 */
public class EvsStockGuardTest {

    private static final int IDLE = 0;
    private static final int PENDING = 1;
    private static final int ACTIVE = 2;
    private static final int SETTLING = 3;

    @Test
    public void stopStock_isNeverAllowed() {
        long[] idles = {0L, 1L, 999L, EvsStockGuard.ENGINE_IDLE_MS,
                EvsStockGuard.ENGINE_IDLE_MS + 1, 600_000L};
        int[] states = {IDLE, PENDING, ACTIVE, SETTLING};
        for (int state : states) {
            for (long idle : idles) {
                assertFalse("mayStopStock 必须恒 false: state=" + state + " idle=" + idle,
                        EvsStockGuard.mayStopStock(state, idle));
            }
        }
    }

    @Test
    public void restoreStock_requiresIdleAndTenSeconds() {
        assertTrue(EvsStockGuard.mayRestoreStock(IDLE, EvsStockGuard.ENGINE_IDLE_MS, true));
        assertTrue(EvsStockGuard.mayRestoreStock(IDLE, EvsStockGuard.ENGINE_IDLE_MS + 5_000, true));

        assertFalse("差 1ms 也不行",
                EvsStockGuard.mayRestoreStock(IDLE, EvsStockGuard.ENGINE_IDLE_MS - 1, true));
        assertFalse("刚退出 360",
                EvsStockGuard.mayRestoreStock(IDLE, 0, true));

        assertFalse(EvsStockGuard.mayRestoreStock(PENDING, 600_000, true));
        assertFalse(EvsStockGuard.mayRestoreStock(ACTIVE, 600_000, true));
        assertFalse(EvsStockGuard.mayRestoreStock(SETTLING, 600_000, true));
    }

    @Test
    public void restoreStock_coldStartIsNotBlockedByZeroIdle() {
        // 从未出现过 360：idleMs=0，但必须允许恢复，否则启动时的
        // "上次接管过就还原 stock"会永远被推迟。
        assertTrue(EvsStockGuard.mayRestoreStock(IDLE, 0, false));
        // 但 360 正在前台时，即使从未命中过也不能恢复（防御性）。
        assertFalse(EvsStockGuard.mayRestoreStock(ACTIVE, 0, false));
    }

    @Test
    public void deferReason_isActionable() {
        String notIdle = EvsStockGuard.whyDeferRestore(ACTIVE, 600_000);
        assertTrue(notIdle.contains("AVM"));
        String notLongEnough = EvsStockGuard.whyDeferRestore(IDLE, 1_000);
        assertTrue(notLongEnough.contains("10000"));
        assertEquals("10000", String.valueOf(EvsStockGuard.ENGINE_IDLE_MS));
    }

    @Test
    public void deferredRestore_budgetIsFiveMinutes() {
        // 默认 150 × 2s = 300s，正好 5 分钟；改任一项都必须同时改测试。
        assertEquals(2_000L, EvsStockGuard.RESTORE_RETRY_INTERVAL_MS);
        assertEquals(150, EvsStockGuard.RESTORE_RETRY_MAX_ATTEMPTS);
        assertEquals(300_000L,
                EvsStockGuard.RESTORE_RETRY_INTERVAL_MS
                        * EvsStockGuard.RESTORE_RETRY_MAX_ATTEMPTS);
        assertEquals("5min", (EvsStockGuard.RESTORE_RETRY_INTERVAL_MS
                * EvsStockGuard.RESTORE_RETRY_MAX_ATTEMPTS / 60_000) + "min");
    }

    @Test
    public void retryOverrides_areClamped() {
        // 0/负数 = 用默认值（不能把间隔调成 0 导致空转）。
        assertEquals(2_000L, EvsStockGuard.restoreRetryIntervalMs(0));
        assertEquals(2_000L, EvsStockGuard.restoreRetryIntervalMs(-5));
        // 下限 100ms（台架缩短用），上限 10s。
        assertEquals(100L, EvsStockGuard.restoreRetryIntervalMs(1));
        assertEquals(10_000L, EvsStockGuard.restoreRetryIntervalMs(600_000));
        assertEquals(300L, EvsStockGuard.restoreRetryIntervalMs(300));

        assertEquals(150, EvsStockGuard.restoreRetryMaxAttempts(0));
        assertEquals(1, EvsStockGuard.restoreRetryMaxAttempts(1));
        assertEquals(150, EvsStockGuard.restoreRetryMaxAttempts(10_000));
    }

    @Test
    public void retryBudget_hasExactBoundary() {
        assertTrue(EvsStockGuard.hasRestoreRetryBudget(0, 3));
        assertTrue(EvsStockGuard.hasRestoreRetryBudget(2, 3));
        assertFalse("第 maxAttempts 次必须停止",
                EvsStockGuard.hasRestoreRetryBudget(3, 3));
        assertFalse(EvsStockGuard.hasRestoreRetryBudget(-1, 3));
    }
}