package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 台架 T-01：daemon restart 去重（纯函数）。
 *
 * <p>watchdog（stall / coexist）与 AVM 恢复是两个线程。实测两者同时执行 restart
 * 脚本时，一个脚本刚把 daemon 起来，另一个脚本又在覆盖正在执行的二进制
 * （"Text file busy"）并重新 stop/start，最坏会把刚起来的 daemon 打掉。
 *
 * <p>这里只锁去重判据；真正的互斥由 {@code EvsCaptureStarter.DAEMON_LOCK} 保证
 * （源级断言见 {@link StockServiceInvariantTest#daemonRestart_isSerialized()}）。
 */
public class EvsDaemonRestartTest {

    private static final long MIN = 3_000L;

    @Test
    public void skipsWithinWindowWhenSocketAlive() {
        assertTrue(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 9_000L, true, true));
        assertTrue(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 10_000L - MIN + 1, true, true));
    }

    @Test
    public void doesNotSkipAtOrAfterWindow() {
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 10_000L - MIN, true, true));
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 1_000L, true, true));
    }

    @Test
    public void neverSkipsWhenSocketIsGone() {
        // socket 死了就是真故障，必须真的重启。
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 9_999L, false, true));
    }

    @Test
    public void versionUpgradeIsNeverDeduped() {
        // ensureOrUpgrade 走 dedupe=false：版本升级必须真的重启。
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                10_000L, 9_999L, true, false));
    }

    @Test
    public void firstRestartIsNotTreatedAsDuplicate() {
        // lastSuccessAt=0 表示进程内从未成功重启过，不能跳过。
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                5_000L, 0L, true, true));
    }

    @Test
    public void clockGoingBackwardsDoesNotSkip() {
        // 防御：uptime 异常回绕时宁可多重启一次，也不能永久跳过。
        assertFalse(EvsCaptureStarter.shouldSkipDuplicateRestart(
                1_000L, 9_000L, true, true));
    }
}