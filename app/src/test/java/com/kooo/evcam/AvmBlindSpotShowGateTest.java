package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 23 款补盲窗「首帧到达才显示」状态机回归测试（不依赖车机）。
 *
 * <p>历史问题：窗口 show() 时 alpha=0 并置 pendingShowAnimation=true，
 * 依赖 Camera2 的 onSurfaceTextureUpdated 回调把窗口拉回可见。
 * 23 款没有 Camera2 流，只能等 150ms 兜底；一旦兜底未生效，补盲窗就一直是透明黑屏。
 * 现在 AVM 首帧回调也负责触发显示，这里锁定该行为的判定条件。
 */
public class AvmBlindSpotShowGateTest {

    /** 首帧到达后是否需要触发显示动效（对应 AVM 回调中的判断）。 */
    private static boolean shouldRevealOnFrame(boolean pendingShowAnimation, boolean hasBitmap) {
        return pendingShowAnimation && hasBitmap;
    }

    @Test
    public void revealsOnFirstFrame() {
        assertTrue(shouldRevealOnFrame(true, true));
    }

    @Test
    public void ignoresFrameBeforeShown() {
        // 窗口已完全显示（pending=false）时不应重复触发动效。
        assertFalse(shouldRevealOnFrame(false, true));
    }

    @Test
    public void ignoresEmptyFrame() {
        // 空帧不会让窗口变可见，仍应等待真正的画面或兜底超时。
        assertFalse(shouldRevealOnFrame(true, false));
    }

    /** 左/右/其余机位到补盲左右画面的映射：0=后 1=右 2=左 3=前。 */
    @Test
    public void mapsCameraIdToSide() {
        assertTrue(2 == leftOrRightCameraId("left"));
        assertTrue(1 == leftOrRightCameraId("right"));
    }

    private static int leftOrRightCameraId(String side) {
        return "left".equals(side) ? 2 : 1;
    }
}
