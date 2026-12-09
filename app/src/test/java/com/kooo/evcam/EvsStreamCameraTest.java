package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.kooo.evcam.stream.MjpegStreamManager;

/**
 * 23 款推流机位映射测试（不依赖车机）。
 *
 * <p>EVS 路径没有 MultiCameraManager，机位用整数 id 表示，
 * 必须和 {@code EvsRecordingManager} 的 cam0..3 映射保持一致。
 */
public class EvsStreamCameraTest {

    @Test
    public void positionMapsToCameraId() {
        assertEquals(0, MjpegStreamManager.evsCameraIdFromPosition("back"));
        assertEquals(1, MjpegStreamManager.evsCameraIdFromPosition("right"));
        assertEquals(2, MjpegStreamManager.evsCameraIdFromPosition("left"));
        assertEquals(3, MjpegStreamManager.evsCameraIdFromPosition("front"));
    }

    @Test
    public void positionIsCaseInsensitive() {
        assertEquals(1, MjpegStreamManager.evsCameraIdFromPosition("RIGHT"));
        assertEquals(2, MjpegStreamManager.evsCameraIdFromPosition(" Left "));
    }

    @Test
    public void unknownPositionFallsBackToBack() {
        assertEquals(0, MjpegStreamManager.evsCameraIdFromPosition(null));
        assertEquals(0, MjpegStreamManager.evsCameraIdFromPosition(""));
        assertEquals(0, MjpegStreamManager.evsCameraIdFromPosition("rear"));
    }

    // ---- 推流缩放：必须保持比例，不能压扁 ----

    @Test
    public void evs1280x800KeepsAspectRatio() {
        // EVS 单路 1280x800 推到默认 820x320，必须等比缩小而不是压扁
        int[] r = MjpegStreamManager.fitSize(1280, 800, 820, 320);
        float srcRatio = 1280f / 800f;   // 1.6
        float dstRatio = (float) r[0] / r[1];
        assertEquals(srcRatio, dstRatio, 0.02f);
        assertTrue("should shrink", r[0] < 1280);
    }

    @Test
    public void doesNotUpscaleSmallImage() {
        int[] r = MjpegStreamManager.fitSize(640, 400, 1920, 1080);
        assertEquals(640, r[0]);
        assertEquals(400, r[1]);
    }

    @Test
    public void fitsWithinBothBounds() {
        int[] r = MjpegStreamManager.fitSize(1920, 1080, 800, 800);
        assertTrue(r[0] <= 800);
        assertTrue(r[1] <= 800);
    }

    @Test
    public void handlesInvalidSize() {
        int[] r = MjpegStreamManager.fitSize(0, 0, 800, 600);
        assertEquals(0, r[0]);
        assertEquals(0, r[1]);
    }
}
