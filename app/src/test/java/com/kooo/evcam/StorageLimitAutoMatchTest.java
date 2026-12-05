package com.kooo.evcam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** U盘容量自动匹配视频上限的规则回归测试（不依赖车机）。 */
public class StorageLimitAutoMatchTest {

    private static final long GB = 1024L * 1024L * 1024L;

    @Test
    public void smallCardKeepsReserve() {
        // 32GB：一半 16GB，保留 6.4GB 后仍取 16GB
        assertEquals(16, AppConfig.computeAutoVideoLimitGb(32 * GB));
        // 8GB：一半 4GB
        assertEquals(4, AppConfig.computeAutoVideoLimitGb(8 * GB));
    }

    @Test
    public void mediumCardUses55Percent() {
        assertEquals(70, AppConfig.computeAutoVideoLimitGb(128 * GB));
        // 255GB 仍在 55% 档（小于 256GB）
        assertEquals(140, AppConfig.computeAutoVideoLimitGb(255 * GB));
    }

    @Test
    public void largeCardUses60PercentAndReserve() {
        assertEquals(192, AppConfig.computeAutoVideoLimitGb(320 * GB));
        // 1TB 也保留 8GB
        assertEquals((int) (1024 * 0.6), AppConfig.computeAutoVideoLimitGb(1024 * GB));
    }

    @Test
    public void tinyOrUnknownCardIsSafe() {
        assertEquals(0, AppConfig.computeAutoVideoLimitGb(0));
        assertEquals(0, AppConfig.computeAutoVideoLimitGb(GB / 2));
        assertEquals(1, AppConfig.computeAutoVideoLimitGb(2 * GB));
    }

    @Test
    public void internalStorageUsesConfiguredValue() {
        assertEquals(10, AppConfig.getEffectiveVideoStorageLimitGb(10, false, 128 * GB));
        assertEquals(70, AppConfig.getEffectiveVideoStorageLimitGb(10, true, 128 * GB));
        // U盘容量读不到时保守使用用户设置
        assertEquals(10, AppConfig.getEffectiveVideoStorageLimitGb(10, true, 0));
    }
}
