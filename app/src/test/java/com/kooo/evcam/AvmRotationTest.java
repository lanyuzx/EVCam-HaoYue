package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 23 款补盲画面旋转的数值逻辑测试（不依赖 Android 图形类）。
 *
 * <p>右转画面右旋 90°，左转左旋 90°（即 270°）。窗口按旋转后的画面比例自适应，
 * 且缩放用 cover：画面必须铺满窗口，不能留黑边。
 */
public class AvmRotationTest {

    private static final int FRAME_W = 1280;
    private static final int FRAME_H = 800;
    private static final int VIEW_W = 960;
    private static final int VIEW_H = 540;

    @Test
    public void mapsDirectionToRotation() {
        // 当前配置不旋转（横向小窗，参考画像样式），左右都返回 0。
        // 若把 AvmRotation.ROTATE_BLIND_SPOT 改回 true，则应恢复 90 / -90。
        if (AvmRotation.ROTATE_BLIND_SPOT) {
            assertEquals(90, AvmRotation.forDirection("right"));
            assertEquals(-90, AvmRotation.forDirection("left"));
        } else {
            assertEquals(0, AvmRotation.forDirection("right"));
            assertEquals(0, AvmRotation.forDirection("left"));
        }
        assertEquals(0, AvmRotation.forDirection(null));
        assertEquals(0, AvmRotation.forDirection("front"));
    }

    @Test
    public void normalizesNegativeAngles() {
        assertEquals(270, AvmRotation.normalizeDeg(-90));
        assertEquals(90, AvmRotation.normalizeDeg(90));
        assertEquals(0, AvmRotation.normalizeDeg(360));
        assertEquals(270, AvmRotation.normalizeDeg(-450));
    }

    @Test
    public void quarterTurnsSwapDimensions() {
        assertTrue(AvmRotation.isQuarterTurn(90));
        assertTrue(AvmRotation.isQuarterTurn(-90));
        assertTrue(AvmRotation.isQuarterTurn(270));
        assertFalse(AvmRotation.isQuarterTurn(0));
        assertFalse(AvmRotation.isQuarterTurn(180));
    }

    /** cover：旋转后画面必须覆盖整个窗口，不能有黑边。 */
    @Test
    public void rightRotationFillsWindow() {
        float s = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, 90);
        float dispW = FRAME_H * s;
        float dispH = FRAME_W * s;
        assertTrue("宽应覆盖: " + dispW, dispW >= VIEW_W - 0.5f);
        assertTrue("高应覆盖: " + dispH, dispH >= VIEW_H - 0.5f);
    }

    @Test
    public void leftRotationFillsWindow() {
        float s = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, -90);
        float dispW = FRAME_H * s;
        float dispH = FRAME_W * s;
        assertTrue("宽应覆盖: " + dispW, dispW >= VIEW_W - 0.5f);
        assertTrue("高应覆盖: " + dispH, dispH >= VIEW_H - 0.5f);
    }

    @Test
    public void leftAndRightUseSameScale() {
        float right = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, 90);
        float left = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, -90);
        assertEquals(right, left, 0.0001f);
    }

    @Test
    public void keepsAspectRatioAfterRotation() {
        float s = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, 90);
        float dispW = FRAME_H * s;
        float dispH = FRAME_W * s;
        assertEquals((float) FRAME_H / FRAME_W, dispW / dispH, 0.001f);
    }

    /** 旋转 90° 后窗口比例应等于画面比例。 */
    @Test
    public void fittedWindowMatchesRotatedFrameRatio() {
        int[] r = AvmRotation.fitWindowSize(FRAME_W, FRAME_H, 90, 1920, 720);
        assertEquals(800f / 1280f, (float) r[0] / r[1], 0.01f);
        assertTrue("高度应接近屏幕可用高度", r[1] >= 690);
    }

    @Test
    public void fittedWindowAlsoWorksForLeftTurn() {
        int[] l = AvmRotation.fitWindowSize(FRAME_W, FRAME_H, -90, 1920, 720);
        int[] r = AvmRotation.fitWindowSize(FRAME_W, FRAME_H, 90, 1920, 720);
        assertEquals(r[0], l[0]);
        assertEquals(r[1], l[1]);
    }

    /** 窗口按画面比例后，cover 缩放应刚好铺满，不留黑边。 */
    @Test
    public void fittedWindowLeavesNoLetterbox() {
        int[] r = AvmRotation.fitWindowSize(FRAME_W, FRAME_H, 90, 1920, 720);
        float s = AvmRotation.fillScale(FRAME_W, FRAME_H, r[0], r[1], 90);
        float dispW = FRAME_H * s;
        float dispH = FRAME_W * s;
        assertTrue("宽应覆盖窗口: " + dispW + " vs " + r[0], dispW >= r[0] - 1);
        assertTrue("高应覆盖窗口: " + dispH + " vs " + r[1], dispH >= r[1] - 1);
    }

    @Test
    public void noRotationFillsOriginalWindow() {
        float s = AvmRotation.fillScale(FRAME_W, FRAME_H, VIEW_W, VIEW_H, 0);
        assertTrue(FRAME_W * s >= VIEW_W - 0.5f);
        assertTrue(FRAME_H * s >= VIEW_H - 0.5f);
    }
}
