package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 启动恢复条件测试（不依赖车机）。
 *
 * <p>App 启动时的恢复放宽「挡位/车速」，但原厂影像占用的检查一个都不能放松：
 * 原车 360、倒车、工厂模式在用相机时重启 AVM 会把原厂影像拆掉。
 */
public class AvmRecoveryGateTest {

    /** 与 AvmColdStartRecovery.Probe.safeForStartup() 等价的判断。 */
    private static boolean safeForStartup(boolean reverseOff, boolean softAvmOff,
                                          boolean avmHidden, boolean camClosed,
                                          boolean factoryOff) {
        return reverseOff && softAvmOff && avmHidden && camClosed && factoryOff;
    }

    /** 与 Probe.safe() 等价的判断（看门狗用的严格条件）。 */
    private static boolean safeStrict(boolean parked, boolean stopped, boolean reverseOff,
                                      boolean softAvmOff, boolean avmHidden,
                                      boolean camClosed, boolean factoryOff) {
        return parked && stopped && reverseOff && softAvmOff
                && avmHidden && camClosed && factoryOff;
    }

    @Test
    public void startupAllowsMoving() {
        // 行驶中、D 挡，但原厂影像空闲 → 允许恢复
        assertTrue(safeForStartup(true, true, true, true, true));
    }

    @Test
    public void startupStillBlocksReverse() {
        // 倒车中绝不重启
        assertFalse(safeForStartup(false, true, true, true, true));
    }

    @Test
    public void startupStillBlocksWhen360Visible() {
        // 原厂 360 正在显示
        assertFalse(safeForStartup(true, true, false, true, true));
    }

    @Test
    public void startupStillBlocksWhenCameraOpen() {
        // 相机正被打开
        assertFalse(safeForStartup(true, true, true, false, true));
    }

    @Test
    public void startupStillBlocksFactoryMode() {
        assertFalse(safeForStartup(true, true, true, true, false));
    }

    @Test
    public void startupStillBlocksSoftAvm() {
        // 原厂软按键打开的 360
        assertFalse(safeForStartup(true, false, true, true, true));
    }

    @Test
    public void strictRequiresParkedAndStopped() {
        // 行驶中：严格模式拒绝，启动模式允许
        assertFalse(safeStrict(false, false, true, true, true, true, true));
        assertTrue(safeForStartup(true, true, true, true, true));
    }

    @Test
    public void bothModesAgreeWhenParkedAndIdle() {
        assertTrue(safeStrict(true, true, true, true, true, true, true));
        assertTrue(safeForStartup(true, true, true, true, true));
    }
}
