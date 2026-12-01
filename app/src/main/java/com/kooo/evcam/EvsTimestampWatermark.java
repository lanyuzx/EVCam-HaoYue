package com.kooo.evcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** Encoder-thread-only overlay for tightly packed NV12 and I420 frames. */
final class EvsTimestampWatermark {
    private final SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int inset;
    private final int padding;
    private final int patchWidth;
    private final int patchHeight;
    private final Bitmap bitmap;
    private final Canvas canvas;
    private final int[] pixels;
    private final byte[] luma;
    private long renderedSecond = Long.MIN_VALUE;

    EvsTimestampWatermark(int width, int height) {
        inset = (Math.min(width, height) / 50) & ~1;
        padding = Math.max(2, height / 130);
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(Math.max(10, height / 32));
        patchWidth = even((int) Math.ceil(paint.measureText("0000-00-00 00:00:00")) + 2 * padding);
        patchHeight = even((int) Math.ceil(paint.descent() - paint.ascent()) + 2 * padding);
        bitmap = Bitmap.createBitmap(patchWidth, patchHeight, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(bitmap);
        pixels = new int[patchWidth * patchHeight];
        luma = new byte[pixels.length];
    }

    void draw(byte[] yuv, int width, int height, boolean nv12, long wallTimeMs) {
        if (inset + patchWidth > width || inset + patchHeight > height) return;
        long second = Math.floorDiv(wallTimeMs, 1000L);
        if (second != renderedSecond) {
            canvas.drawColor(Color.BLACK);
            format.setTimeZone(TimeZone.getDefault());
            canvas.drawText(format.format(new Date(wallTimeMs)), padding, padding - paint.ascent(), paint);
            bitmap.getPixels(pixels, 0, patchWidth, 0, 0, patchWidth, patchHeight);
            for (int i = 0; i < pixels.length; i++) {
                luma[i] = (byte) (24 + (pixels[i] & 255) * 211 / 255);
            }
            renderedSecond = second;
        }

        for (int row = 0; row < patchHeight; row++) {
            System.arraycopy(luma, row * patchWidth, yuv, (inset + row) * width + inset, patchWidth);
        }
        // Neutral chroma for the grayscale patch; its bounds align to 2x2 samples.
        int ySize = width * height;
        for (int row = inset / 2; row < (inset + patchHeight) / 2; row++) {
            if (nv12) {
                int start = ySize + row * width + inset;
                Arrays.fill(yuv, start, start + patchWidth, (byte) 128);
            } else {
                int u = ySize + row * (width / 2) + inset / 2;
                int v = u + ySize / 4;
                Arrays.fill(yuv, u, u + patchWidth / 2, (byte) 128);
                Arrays.fill(yuv, v, v + patchWidth / 2, (byte) 128);
            }
        }
    }

    private static int even(int value) {
        return (value + 1) & ~1;
    }
}
