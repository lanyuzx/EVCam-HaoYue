package com.kooo.evcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;

@RunWith(AndroidJUnit4.class)
public class EvsTimestampWatermarkTest {
    @Test
    public void updatesOnlyOverlayInBothYuvLayouts() {
        int width = 1280;
        int height = 800;
        int ySize = width * height;
        int chromaInset = 8 * (width / 2) + 8;
        EvsTimestampWatermark watermark = new EvsTimestampWatermark(width, height);
        byte[] nv12 = new byte[ySize * 3 / 2];
        byte[] i420 = new byte[nv12.length];
        Arrays.fill(nv12, (byte) 90);
        Arrays.fill(i420, (byte) 90);
        long time = 1_767_225_600_000L;
        watermark.draw(nv12, width, height, true, time);
        watermark.draw(i420, width, height, false, time + 500);

        byte[] luma = Arrays.copyOf(nv12, ySize);
        assertArrayEquals(luma, Arrays.copyOf(i420, ySize));
        assertEquals(24, luma[16 * width + 16] & 255);
        assertEquals(90, luma[ySize - 1] & 255);
        assertEquals(128, nv12[ySize + 2 * chromaInset] & 255);
        assertEquals(128, nv12[ySize + 2 * chromaInset + 1] & 255);
        assertEquals(128, i420[ySize + chromaInset] & 255);
        assertEquals(128, i420[ySize + ySize / 4 + chromaInset] & 255);
        assertEquals(90, nv12[nv12.length - 1] & 255);
        assertEquals(90, i420[i420.length - 1] & 255);
        boolean hasText = false;
        for (byte sample : luma) {
            if ((sample & 255) > 200) {
                hasText = true;
                break;
            }
        }
        assertTrue(hasText);

        watermark.draw(nv12, width, height, true, time + 1000);
        assertFalse(Arrays.equals(luma, Arrays.copyOf(nv12, ySize)));
    }
}
