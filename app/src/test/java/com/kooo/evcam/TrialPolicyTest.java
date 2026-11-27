package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 24 小时试用窗口的纯时间逻辑测试。
 * 不依赖 Android Context，可在 JVM 单元测试中直接跑。
 */
public class TrialPolicyTest {

    private static final long DAY = 24L * 60L * 60L * 1000L;
    private static final long START = 1_700_000_000_000L; // 2023-11-15，合法时间

    @Test
    public void trialIsActiveAtStartAndBefore24Hours() {
        assertTrue(LicenseManager.isTrialWindowActive(START, START, START));
        assertTrue(LicenseManager.isTrialWindowActive(
                START + DAY - 1, START, START));
    }

    @Test
    public void trialExpiresExactlyAt24Hours() {
        assertFalse(LicenseManager.isTrialWindowActive(
                START + DAY, START, START));
    }

    @Test
    public void clockRollbackEndsTrial() {
        long lastSeen = START + 2L * 60L * 60L * 1000L; // 已使用 2 小时
        long now = START + 60L * 60L * 1000L;           // 回拨到 1 小时
        assertFalse(LicenseManager.isTrialWindowActive(now, START, lastSeen));
    }

    @Test
    public void futureStartIsRejected() {
        long now = START;
        long futureStart = START + 10L * 60L * 1000L;
        assertFalse(LicenseManager.isTrialWindowActive(now, futureStart, now));
    }

    @Test
    public void invalidClockIsRejected() {
        long before2020 = 1_000_000_000_000L;
        assertFalse(LicenseManager.isTrialWindowActive(
                before2020, before2020, before2020));
    }

    @Test
    public void remainingIsClampedTo24Hours() {
        assertEquals(DAY, LicenseManager.trialRemaining(START - 60L * 60L * 1000L, START));
        assertEquals(0, LicenseManager.trialRemaining(START + DAY + 1, START));
        assertEquals(DAY / 2, LicenseManager.trialRemaining(START + DAY / 2, START));
    }
}
