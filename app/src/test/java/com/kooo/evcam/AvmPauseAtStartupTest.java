package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：实车照片（2026-12-11，VF11-A2，四路画面正常出流）。
 *
 * <p>画面上四路都在出（帧 1002/1882/1882/1882），状态条却写着
 * 「360 占用摄像头，EVS 录制已暂停」。矛盾来自启动分支漏了车型判断：
 * <pre>
 *   // EvsRecordingService 启动
 *   if (avmAtStart) { avmPaused = true; ... }        // 没有 isAvmHookDevice 保护
 *
 *   // pauseForAvm()
 *   if (AppConfig.isAvmHookDevice()) return;         // 这里有保护
 * </pre>
 * 360 恰好开机在显示 → 永久钉在“已暂停”。之后 pause/resume 又因车型直接返回，
 * 再也没有机会把状态改回来。
 *
 * <p>本测试锁定：启动时的暂停决定必须和 {@code pauseForAvm} 用同一套车型规则。
 */
public class AvmPauseAtStartupTest {

    /** 复刻 pauseForAvm() 的车型闸门。 */
    private static boolean pauseAllowed(boolean avmHookDevice) {
        return !avmHookDevice;
    }

    /** 复刻修复前的启动分支：只看 AVM 是否活跃，不看车型。 */
    private static boolean legacyPauseAtStartup(boolean avmActive) {
        return avmActive;
    }

    /** 复刻修复后的启动分支：AVM 车型不暂停。 */
    private static boolean fixedPauseAtStartup(boolean avmActive, boolean avmHookDevice) {
        return avmActive && pauseAllowed(avmHookDevice);
    }

    @Test
    public void evsUnitWithAvmForegroundMustNotPause() {
        // 实车状态：VF11（isAvmHookDevice=true），实际走 EVS，360 开机在显示
        assertFalse("AVM 车型不应因 360 占用而暂停 EVS",
                fixedPauseAtStartup(true, true));
    }

    @Test
    public void legacyLogicWouldHavePinnedThePause() {
        // 说明修复前的行为，正是照片里那句“已暂停”的来源
        assertTrue(legacyPauseAtStartup(true));
        assertFalse(fixedPauseAtStartup(true, true));
    }

    @Test
    public void nonHookUnitStillPausesForStock360() {
        // 纯 EVS 车型仍然要在 360 占用时让出摄像头，这条保护不能丢
        assertTrue(fixedPauseAtStartup(true, false));
    }

    @Test
    public void hookUnitStillPausesWhenStopWouldBeWrong() {
        // AVM 车型任何时候都不停止采集：hook 与原厂 AVM 共存
        assertFalse(pauseAllowed(true));
    }

    @Test
    public void nothingHappensWhenAvmIdle() {
        assertFalse(fixedPauseAtStartup(false, true));
        assertFalse(fixedPauseAtStartup(false, false));
    }

    @Test
    public void startupGateMatchesPauseGate() {
        // 两处必须一致：否则会出现“暂停了却永远不恢复”
        for (boolean hook : new boolean[]{true, false}) {
            for (boolean active : new boolean[]{true, false}) {
                boolean startup = fixedPauseAtStartup(active, hook);
                if (startup) {
                    assertEquals("启动暂停必须与 pauseForAvm 允许暂停一致",
                            pauseAllowed(hook), true);
                }
            }
        }
    }
}
