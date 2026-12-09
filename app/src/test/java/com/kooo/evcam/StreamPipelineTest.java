package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 推流机位 + 缩放组合验证。
 *
 * <p>推流帧来源是 EvsRawClient 的 Bitmap，机位用 0..3 表示。
 * 这里验证"配置的摄像头位置 → 机位 id → 缩放尺寸"整条链路是否自洽。
 */
public class StreamPipelineTest {

    /** 复刻 EvsRecordingManager 的机位映射（cam0 后 / cam1 右 / cam2 左 / cam3 前）。 */
    private static final String[] POSITIONS = {"back", "right", "left", "front"};

    @Test
    public void everyPositionMapsToExpectedCamId() {
        for (int i = 0; i < POSITIONS.length; i++) {
            assertEquals("position " + POSITIONS[i], i,
                    com.kooo.evcam.stream.MjpegStreamManager.evsCameraIdFromPosition(POSITIONS[i]));
        }
    }

    @Test
    public void evsFrameScalesToDefaultStreamSize() {
        // EVS 单路原始 1280x800，默认推流设置 820x320
        int[] s = com.kooo.evcam.stream.MjpegStreamManager.fitSize(1280, 800, 820, 320);
        // 结果必须保持 1.6 宽高比（不能压扁）
        assertEquals(1.6f, (float) s[0] / s[1], 0.02f);
        assertTrue("宽不能超过限制", s[0] <= 820);
        assertTrue("高不能超过限制", s[1] <= 320);
    }

    @Test
    public void evsFrameDoesNotUpscaleWhenTargetIsLarge() {
        // 1280x800 推到 1920x1080：不放大，保持原尺寸
        int[] s = com.kooo.evcam.stream.MjpegStreamManager.fitSize(1280, 800, 1920, 1080);
        assertEquals(1280, s[0]);
        assertEquals(800, s[1]);
    }

    @Test
    public void smallerTargetShrinksProportionally() {
        int[] s = com.kooo.evcam.stream.MjpegStreamManager.fitSize(1280, 800, 640, 400);
        assertEquals(640, s[0]);
        assertEquals(400, s[1]);
    }

    @Test
    public void targetWiderThanSourceDoesNotUpscale() {
        // 1280x800 推到 1920x1080：不放大
        int[] s = com.kooo.evcam.stream.MjpegStreamManager.fitSize(1280, 800, 1920, 1080);
        assertEquals(1280, s[0]);
        assertEquals(800, s[1]);
    }
}
