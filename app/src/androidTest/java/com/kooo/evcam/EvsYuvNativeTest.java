package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * 验证 native 预览转换的尺寸、步长和灰度值。
 * 运行：./gradlew :app:connectedStandardDebugAndroidTest
 */
@RunWith(AndroidJUnit4.class)
public class EvsYuvNativeTest {

    @Test
    public void yuyvGrayToArgbHalfSize() {
        assertTrue(EvsYuvNative.isAvailable());
        int w = 16, h = 8, stride = w * 2;
        byte[] src = new byte[w * h * 2];
        for (int i = 0; i + 1 < src.length; i += 2) {
            src[i] = (byte) 128;      // Y
            src[i + 1] = (byte) 128;  // U/V = 128 -> gray
        }
        int[] dst = new int[(w / 2) * (h / 2)];
        int n = EvsYuvNative.yuyvToArgb(src, src.length, dst, w, h, stride, 2);
        assertEquals((w / 2) * (h / 2), n);
        for (int p : dst) {
            assertEquals(0xff808080, p);
        }
    }

    @Test
    public void yuyvGrayToRgb565HalfSize() {
        assertTrue(EvsYuvNative.isAvailable());
        int w = 16, h = 8, stride = w * 2;
        byte[] src = new byte[w * h * 2];
        for (int i = 0; i + 1 < src.length; i += 2) {
            src[i] = (byte) 128;
            src[i + 1] = (byte) 128;
        }
        int outW = w / 2, outH = h / 2;
        byte[] dst = new byte[outW * outH * 2];
        int n = EvsYuvNative.yuyvToRgb565(src, src.length, dst, w, h, stride, 2);
        assertEquals(outW * outH, n);
        for (int i = 0; i < dst.length; i += 2) {
            int c = (dst[i] & 0xff) | ((dst[i + 1] & 0xff) << 8);
            int r = (c >> 11) & 0x1f;
            int g = (c >> 5) & 0x3f;
            int b = c & 0x1f;
            assertEquals(16, r);
            assertEquals(32, g);
            assertEquals(16, b);
        }
    }

    @Test
    public void yuyvGrayToArgbStep3() {
        assertTrue(EvsYuvNative.isAvailable());
        int w = 18, h = 9, stride = w * 2;
        byte[] src = new byte[w * h * 2];
        for (int i = 0; i + 1 < src.length; i += 2) {
            src[i] = (byte) 200;
            src[i + 1] = (byte) 128;
        }
        int[] dst = new int[(w / 3) * (h / 3)];
        int n = EvsYuvNative.yuyvToArgb(src, src.length, dst, w, h, stride, 3);
        assertEquals((w / 3) * (h / 3), n);
        for (int p : dst) {
            int r = (p >> 16) & 0xff;
            int g = (p >> 8) & 0xff;
            int b = p & 0xff;
            assertEquals(200, r);
            assertEquals(200, g);
            assertEquals(200, b);
        }
    }
}
