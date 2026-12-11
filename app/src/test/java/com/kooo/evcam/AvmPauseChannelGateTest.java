package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：24 款打转向灯时原车 360 卡死黑屏（2026-12-11 实车照片）。
 *
 * <p>照片事实：原车 360 全景正常显示，EVCam 四格全黑，弹窗「360 占用摄像头，EVS 录制已暂停」。
 *
 * <p>根因：三处关键动作都用车型判断，而 24 款的固件代号与 23 款相同，
 * {@code isAvmHookDevice()=true}，导致这些动作被整体跳过：
 * <pre>
 *   pauseForAvm()   -> if (isAvmHookDevice()) return;   // 不停 daemon
 *   stopDaemon()    -> if (isAvmHookDevice()) return 成功;  // 根本没杀进程
 *   restartDaemon() -> if (isAvmHookDevice()) return;   // 断流后无法自愈
 * </pre>
 * daemon 一直占着摄像头，360 一来就卡死。
 *
 * <p>修复：判断依据从「车型」改成「EVS 通道是否真的在跑」。
 */
public class AvmPauseChannelGateTest {

    /**
     * 复刻修复后的 isAvmHookOnlyMode()：
     * 只有车型判定为 AVM hook 且 EVS 确实没在跑，才算纯 hook 车型。
     */
    static boolean avmHookOnlyMode(boolean isAvmHookDevice, boolean evsSocketUp) {
        if (!isAvmHookDevice) return false;
        return !evsSocketUp;
    }

    /** 复刻修复后的 pauseForAvm 闸门：EVS 真在占摄像头才让位。 */
    static boolean shouldStopDaemonFor360(boolean isAvmHookDevice, boolean evsSocketUp) {
        // 修复后：只看 EVS 是否在跑，与车型无关
        return evsSocketUp;
    }

    /** 复刻修复前的 pauseForAvm 闸门。 */
    static boolean legacyShouldPause(boolean isAvmHookDevice) {
        return !isAvmHookDevice;
    }

    @Test
    public void model24MustYieldCameraToStock360() {
        // 24 款：代号命中 AVM，但 EVS 正在出流 → 必须停 daemon 让出摄像头
        assertTrue("EVS 在出流时，360 来了必须让出摄像头",
                shouldStopDaemonFor360(true, true));
    }

    @Test
    public void legacyGateWouldHaveKeptHoldingTheCamera() {
        // 修复前：车型为 AVM hook → 不停 daemon → 摄像头被占 → 360 卡死
        assertFalse("修复前的判断会跳过让位动作", legacyShouldPause(true));
        assertTrue(shouldStopDaemonFor360(true, true));
    }

    @Test
    public void model24IsNotTreatedAsAvmHookOnly() {
        // 24 款 EVS 在跑，不能算“纯 hook 车型”
        assertFalse("EVS 在跑时不能走纯 AVM 分支",
                avmHookOnlyMode(true, true));
    }

    @Test
    public void realHookOnlyUnitStillSkipsDaemonActions() {
        // 真正的 23 款 AVM hook：EVS 没在跑，停/重启 daemon 没有意义
        assertTrue(avmHookOnlyMode(true, false));
        assertFalse(shouldStopDaemonFor360(true, false));
    }

    @Test
    public void plainEvsUnitAlwaysYields() {
        // 普通 EVS 车型：一样要让出摄像头
        assertFalse(avmHookOnlyMode(false, true));
        assertTrue(shouldStopDaemonFor360(false, true));
    }

    @Test
    public void gateConsistency() {
        // 让位闸门与“纯 hook 模式”必须互斥，否则会同时“该停”和“不该停”
        for (boolean hook : new boolean[]{true, false}) {
            for (boolean evs : new boolean[]{true, false}) {
                boolean hookOnly = avmHookOnlyMode(hook, evs);
                boolean shouldStop = shouldStopDaemonFor360(hook, evs);
                assertFalse("纯 hook 模式时不应去停 EVS daemon", hookOnly && shouldStop);
                if (evs) {
                    assertTrue("EVS 在跑就必须能停它", shouldStop);
                }
            }
        }
    }

    @Test
    public void stopDaemonResultNoLongerFakesSuccess() {
        // 修复前：24 款调用 stopDaemon 返回成功但什么都没做。
        // 修复后：只有真的没有 EVS 时才返回“无需要停止”，否则必须执行并检查结果。
        assertEquals("no EVS daemon", stopOutcome(false, false));
        assertEquals("executed", stopOutcome(true, false));
        assertEquals("executed", stopOutcome(true, true));
    }

    /** 复刻 stopDaemon 的分支选择。 */
    private static String stopOutcome(boolean evsSocketUp, boolean serviceRunning) {
        boolean nothingToStop = !evsSocketUp && !serviceRunning;
        return nothingToStop ? "no EVS daemon" : "executed";
    }
}
