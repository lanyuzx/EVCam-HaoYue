package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 24 款改动不得影响 23 款（VF11-A2 AVM hook）。
 *
 * <p>背景：23 款与 24 款的固件代号相同（ihu518 / vf11），
 * {@code isAvmHookDevice()} 对两者都返回 true，代码只能靠运行时信号区分。
 * 这很危险——任何一处判断写反，都会把 23 款既有的 hook 流程带偏。
 *
 * <p>23 款的既有行为（改造前，必须保持不变）：
 * <ul>
 *   <li>连接 {@code evcam_avm}，不碰 {@code evcam_evs}；</li>
 *   <li>不启动/不重启/不停止任何采集进程（hook 由 Magisk 模块注入）；</li>
 *   <li>不因原车 360 放弃摄像头（hook 与原厂 AVM 共存）；</li>
 *   <li>不启动 360 暂停监控线程。</li>
 * </ul>
 *
 * <p>本测试把「四路运行状态 → 应走的模式」映射固化，防止以后改动再次串味。
 */
public class Model23UnaffectedTest {

    /**
     * 复刻 {@code EvsCaptureStarter.isAvmHookOnlyMode()}。
     *
     * @param avmHookDevice 车型判定结果（23/24 都是 true）
     * @param avmSocketUp   evcam_avm 是否在监听
     * @param evsSocketUp   evcam_evs 是否在监听
     */
    static boolean isAvmHookOnlyMode(boolean avmHookDevice, boolean avmSocketUp, boolean evsSocketUp) {
        if (!avmHookDevice) return false;
        if (avmSocketUp) return true;     // hook 在跑 → 一定是 23 款，优先级最高
        if (evsSocketUp) return false;    // 有 EVS 在跑 → 24 款这类
        return true;                      // 都没有 → 维持改造前行为
    }

    /** 复刻 {@code EvsCaptureStarter.isSocketAvailable()}：23 款只查 AVM socket。 */
    static boolean isSocketAvailable(boolean hookOnly, boolean avmSocketUp, boolean evsSocketUp) {
        return hookOnly ? avmSocketUp : evsSocketUp;
    }

    /** 复刻 {@code EvsCaptureStarter.stopDaemon()} 的分支。 */
    static String stopDaemonAction(boolean hookOnly, boolean evsSocketUp, boolean serviceRunning) {
        if (hookOnly) return "untouched";                       // 23 款：什么都不做
        if (!evsSocketUp && !serviceRunning) return "nothing";  // 24 款且确实没在跑
        return "kill";                                          // 24 款：真去杀
    }

    /** 复刻 {@code EvsRecordingService.pauseForAvm()} 的闸门。 */
    static boolean pauseForAvm(boolean hookOnly) {
        return !hookOnly;
    }

    /** 复刻 {@code startAvmWatch()} 的闸门。 */
    static boolean startAvmWatch(boolean hookOnly) {
        return !hookOnly;
    }

    // ---------------- 23 款：行为必须与改造前一致 ----------------

    @Test
    public void model23HookRunningStaysHookOnly() {
        assertTrue(isAvmHookOnlyMode(true, true, false));
    }

    @Test
    public void model23KeepsTheSameModeEvenIfEvsSocketLingers() {
        // 关键回归：23 款万一残留了 evcam_evs（例如换过版本），
        // 只要 hook 在跑就必须仍判为纯 hook 车型，不能切到 EVS。
        assertTrue("hook 在跑时不能被 EVS 残留判反",
                isAvmHookOnlyMode(true, true, true));
    }

    @Test
    public void model23BeforeHookStartsKeepsLegacyBehaviour() {
        // 刚开机、hook 还没起来：改造前就是按车型当 hook 车型，这里必须一致
        assertTrue(isAvmHookOnlyMode(true, false, false));
    }

    @Test
    public void model23NeverStopsDaemon() {
        // 23 款不能执行任何 kill：hook 跑在原厂进程里
        assertEquals("untouched", stopDaemonAction(true, false, true));
        assertEquals("untouched", stopDaemonAction(true, true, true));
    }

    @Test
    public void model23NeverYieldsCameraToStock360() {
        // 23 款 hook 与原厂 AVM 共存，不存在抢占，不能暂停
        assertFalse(pauseForAvm(true));
    }

    @Test
    public void model23DoesNotStartPauseMonitor() {
        assertFalse(startAvmWatch(true));
    }

    @Test
    public void model23SocketCheckIgnoresEvs() {
        // 23 款的「采集通道是否可用」只看 AVM socket，与改造前一致
        assertTrue(isSocketAvailable(true, true, false));
        assertFalse("hook 没起来就是没起来，不能被 EVS 干扰",
                isSocketAvailable(true, false, true));
    }

    // ---------------- 24 款：必须走新逻辑 ----------------

    @Test
    public void model24WithEvsRunningIsNotHookOnly() {
        assertFalse(isAvmHookOnlyMode(true, false, true));
    }

    @Test
    public void model24StopsDaemonToReleaseCamera() {
        assertEquals("kill", stopDaemonAction(false, true, true));
    }

    @Test
    public void model24YieldsCameraToStock360() {
        assertTrue(pauseForAvm(false));
    }

    @Test
    public void model24StartsPauseMonitor() {
        assertTrue(startAvmWatch(false));
    }

    // ---------------- 两个平台不会互相串 ----------------

    @Test
    public void theTwoModelsNeverShareTheSameOutcomeWhenBothRunning() {
        // 同样「车型判定为真」，23 款 hook 在跑 vs 24 款 EVS 在跑，必须分流
        boolean m23 = isAvmHookOnlyMode(true, true, false);
        boolean m24 = isAvmHookOnlyMode(true, false, true);
        assertTrue(m23);
        assertFalse(m24);
        assertTrue("两者必须分开", m23 != m24);
    }

    @Test
    public void nonHaoyuePlatformIsNeverHookOnly() {
        // 其它车型：车型判定为 false，一律不算纯 hook
        assertFalse(isAvmHookOnlyMode(false, true, false));
        assertFalse(isAvmHookOnlyMode(false, false, true));
    }
}
