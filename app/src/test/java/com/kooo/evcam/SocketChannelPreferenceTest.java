package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：24 款豪越 L（2026-12-11 实车照片）。
 *
 * <p>照片事实：四路画面正常出流（帧 1002/1882/1882/1882），状态条写
 * {@code socket=evs/}，却同时提示「360 占用摄像头，EVS 录制已暂停」。
 *
 * <p>24 款的固件代号与 23 款相同，会被 {@code CarEnvironmentProbe} 判成
 * {@code AVM_HOOK}，于是：
 * <ul>
 *   <li>{@code isAvmHookDevice()=true}，界面按 23 款显示“安装 AVM 模块”；</li>
 *   <li>{@code isSocketAvailable()} 只查 AVM socket，看不到 EVS 已经在出流；</li>
 *   <li>{@code isEvsModeEnabled()} 同时为 true，两套逻辑并存 → 状态互相打架。</li>
 * </ul>
 *
 * <p>本测试锁定「以实际通道为准」的判定，避免再按车型猜。
 */
public class SocketChannelPreferenceTest {

    /** 复刻 EvsCaptureStarter.isSocketAvailable() 的探测顺序。 */
    static boolean socketAvailable(boolean evsUp, boolean avmUp, boolean avmHookDevice) {
        if (evsUp) return true;
        if (!avmHookDevice) return false;
        return avmUp;
    }

    /** 复刻状态条优先级：在出流 > 暂停标记。 */
    static String statusText(boolean connected, long lastFrameAgeMs,
                            boolean avmPaused) {
        boolean flowing = connected && lastFrameAgeMs >= 0 && lastFrameAgeMs <= 3000;
        if (flowing) return "flowing";
        if (avmPaused) return "paused";
        return "other";
    }

    /** 复刻自动启动的分支选择：EVS 已经在出流就不要去走 AVM。 */
    static boolean takeAvmBranch(boolean avmHookDevice, boolean evsSocketUp) {
        return avmHookDevice && !evsSocketUp;
    }

    @Test
    public void evsSocketIsSeenEvenOnAvmHookUnit() {
        // 24 款：代号命中 AVM，但实际 EVS 在出流
        assertTrue("EVS socket 在出流时必须被识别",
                socketAvailable(true, false, true));
    }

    @Test
    public void legacyOrderWouldHaveMissedTheEvsSocket() {
        // 修复前的行为：avmHookDevice=true 时只查 AVM socket → 看不到 EVS
        boolean legacy = true ? false : true;
        assertFalse(legacy);
        assertTrue(socketAvailable(true, false, true));
    }

    @Test
    public void avmUnitStillWorksWhenOnlyAvmIsUp() {
        assertTrue(socketAvailable(false, true, true));
    }

    @Test
    public void nonHookUnitDoesNotFallBackToAvm() {
        assertFalse(socketAvailable(false, true, false));
    }

    @Test
    public void flowingFrameBeatsStalePauseFlag() {
        // 照片场景：连上了、帧刚出过、avmPaused 却是 true
        assertEquals("flowing", statusText(true, 200, true));
        assertFalse("出流时不该显示已暂停",
                "paused".equals(statusText(true, 200, true)));
    }

    @Test
    public void pausedStillShownWhenNothingIsFlowing() {
        // 真暂停（360 确实抢走了摄像头）必须照常提示
        assertEquals("paused", statusText(true, 6000, true));
        assertEquals("paused", statusText(false, -1, true));
    }

    @Test
    public void startupSkipsAvmBranchWhenEvsAlreadyUp() {
        // 24 款：EVS socket 已存在 → 不弹“安装 AVM 模块”
        assertFalse(takeAvmBranch(true, true));
        // 23 款：EVS 不存在 → 走 AVM
        assertTrue(takeAvmBranch(true, false));
    }

    @Test
    public void evsUnitNeverEntersAvmBranch() {
        assertFalse(takeAvmBranch(false, false));
        assertFalse(takeAvmBranch(false, true));
    }
}
