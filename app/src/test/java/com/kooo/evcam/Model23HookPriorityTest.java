package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 23 款 AVM hook 车型的判定不能被 EVS 残留干扰。
 *
 * <p>实车背景（23 款 VF11-A2 / IHU518G / 226 / uid=2000）：
 * 这类车靠 Magisk 模块 hook ecarx_avm 取流，本来和 EVS 无关。
 *
 * <p>历史隐患：{@code isAvmHookOnlyMode()} 曾经写成
 * “没有 hook socket 但存在 evcam_evs socket → 当成 EVS 车”，
 * 于是 23 款只要残留一个 evcam_evs，整个 hook 路径就会被跳过，
 * 表现为「AVM hook 未连接、帧一直 0」。
 *
 * <p>修复后的判定顺序：
 * <ol>
 *   <li>hook socket 在监听 → 一定是 23 款（最高优先级）；</li>
 *   <li>EVS 真的出过帧 → 才认为这台车靠 EVS 工作；</li>
 *   <li>其余一律按 23 款 hook 车型处理（等同改造前行为）。</li>
 * </ol>
 */
public class Model23HookPriorityTest {

    /** 复刻修复后的 isAvmHookOnlyMode。 */
    static boolean hookOnly(boolean avmHookDevice, boolean avmSocketUp,
                            boolean evsEverDeliveredFrame) {
        if (!avmHookDevice) return false;
        if (avmSocketUp) return true;
        if (evsEverDeliveredFrame) return false;
        return true;
    }

    /** 复刻修复前的实现（用于对照）。 */
    static boolean legacyHookOnly(boolean avmHookDevice, boolean avmSocketUp,
                                  boolean evsSocketExists) {
        if (!avmHookDevice) return false;
        if (avmSocketUp) return true;
        if (evsSocketExists) return false;
        return true;
    }

    @Test
    public void hookRunningAlwaysWins() {
        // hook 已经在监听，不管 EVS 什么状态，都必须是 23 款
        assertTrue(hookOnly(true, true, false));
        assertTrue(hookOnly(true, true, true));
    }

    @Test
    public void staleEvsSocketNoLongerFlipsModel23() {
        // 关键回归：23 款残留一个 evcam_evs socket，
        // 但从来没出过帧 → 不能因此被判成 EVS 车
        boolean evsSocketExists = true;
        boolean evsEverDeliveredFrame = false;
        assertFalse("修复前会判成 EVS 车", legacyHookOnly(true, false, evsSocketExists));
        assertTrue("修复后仍按 23 款处理", hookOnly(true, false, evsEverDeliveredFrame));
    }

    @Test
    public void realEvsUnitIsStillDetected() {
        // 24 款这类：EVS 确实出过帧 → 按 EVS 车处理
        assertFalse(hookOnly(true, false, true));
    }

    @Test
    public void freshBootWithoutAnyChannelDefaultsToHook() {
        // 刚开机、hook 还没起、也没帧：维持改造前行为
        assertTrue(hookOnly(true, false, false));
    }

    @Test
    public void nonHaoyueIsNeverHookOnly() {
        assertFalse(hookOnly(false, true, false));
        assertFalse(hookOnly(false, false, true));
    }

    @Test
    public void model23AndModel24StaySeparated() {
        // 同样“车型判定为真、hook 没起”，靠「是否出过帧」区分
        boolean m23 = hookOnly(true, false, false);
        boolean m24 = hookOnly(true, false, true);
        assertTrue(m23);
        assertFalse(m24);
        assertEquals("两个平台必须分流", true, m23 != m24 ? true : false);
    }

    @Test
    public void deliveredFrameIsTheOnlyEvsEvidence() {
        // “出过帧”比“有 socket”更可靠：socket 在但取不到帧，说明不是 EVS 车
        assertTrue("有 socket 无帧 → 仍按 23 款", hookOnly(true, false, false));
        assertFalse("有帧 → EVS 车", hookOnly(true, false, true));
    }
}
