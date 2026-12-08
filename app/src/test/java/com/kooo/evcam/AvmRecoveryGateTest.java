package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 启动恢复条件测试（不依赖车机）。
 *
 * <p>原车 360 的安全优先级最高：启动恢复可以不等 P 挡，但仍要求低速，
 * 并且原厂影像占用的检查一项都不能放松。
 */
public class AvmRecoveryGateTest {

    private static final int STARTUP_MAX_SPEED = 10;

    /** 与 Probe.safeForStartup() 等价的判断（车速用整数 km/h 表示，null = 读不到）。 */
    private static boolean safeForStartup(boolean reverseOff, boolean softAvmOff,
                                          boolean avmHidden, boolean camClosed,
                                          boolean factoryOff, Integer kmh) {
        return reverseOff && softAvmOff && avmHidden && camClosed && factoryOff
                && kmh != null && kmh <= STARTUP_MAX_SPEED;
    }

    /** 与 Probe.safe() 等价的判断（看门狗用的严格条件）。 */
    private static boolean safeStrict(boolean parked, boolean stopped, boolean reverseOff,
                                      boolean softAvmOff, boolean avmHidden,
                                      boolean camClosed, boolean factoryOff) {
        return parked && stopped && reverseOff && softAvmOff
                && avmHidden && camClosed && factoryOff;
    }

    @Test
    public void startupAllowsStandstillWithoutPark() {
        // 未挂 P 挡但静止，原厂影像空闲 → 允许恢复
        assertTrue(safeForStartup(true, true, true, true, true, 0));
    }

    @Test
    public void startupAllowsSlowCrawl() {
        // 低速缓行也算安全
        assertTrue(safeForStartup(true, true, true, true, true, 10));
    }

    @Test
    public void startupRefusesMovingFast() {
        // 行驶中绝不重启
        assertFalse(safeForStartup(true, true, true, true, true, 11));
        assertFalse(safeForStartup(true, true, true, true, true, 60));
    }

    @Test
    public void startupRefusesWhenSpeedUnknown() {
        // 读不到车速时按不安全处理，宁可等
        assertFalse(safeForStartup(true, true, true, true, true, null));
    }

    @Test
    public void startupStillBlocksReverse() {
        assertFalse(safeForStartup(false, true, true, true, true, 0));
    }

    @Test
    public void startupStillBlocksWhen360Visible() {
        assertFalse(safeForStartup(true, true, false, true, true, 0));
    }

    @Test
    public void startupStillBlocksWhenCameraOpen() {
        assertFalse(safeForStartup(true, true, true, false, true, 0));
    }

    @Test
    public void startupStillBlocksFactoryMode() {
        assertFalse(safeForStartup(true, true, true, true, false, 0));
    }

    @Test
    public void startupStillBlocksSoftAvm() {
        assertFalse(safeForStartup(true, false, true, true, true, 0));
    }

    @Test
    public void strictRequiresParkedAndStopped() {
        assertFalse(safeStrict(false, false, true, true, true, true, true));
        assertTrue(safeStrict(true, true, true, true, true, true, true));
    }

    @Test
    public void bothModesAgreeWhenParkedAndIdle() {
        assertTrue(safeStrict(true, true, true, true, true, true, true));
        assertTrue(safeForStartup(true, true, true, true, true, 0));
    }

    /** 原厂车速字段是 value=0x.. 十六进制字节。 */
    @Test
    public void parsesHexSpeed() {
        assertTrue(parseAndCheck("value=0x00", 10));
        assertTrue(parseAndCheck("value=0x0a", 10));
        assertFalse(parseAndCheck("value=0x0b", 10));
        assertFalse(parseAndCheck("value=0x3f", 10));
    }

    private static boolean parseAndCheck(String raw, int max) {
        String s = raw.trim();
        if (s.startsWith("value=")) s = s.substring(6);
        int kmh = s.startsWith("0x") || s.startsWith("0X")
                ? Integer.parseInt(s.substring(2), 16)
                : Integer.parseInt(s);
        return kmh <= max;
    }
}
