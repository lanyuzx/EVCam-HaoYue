package com.kooo.evcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 在 EVS 每路录制画面的右上角烧录时间角标。
 *
 * 性能设计：
 * - 每秒只渲染一次文字（yyyy-MM-dd HH:mm:ss），四路各渲染一次；
 * - 文字用「黑色描边 + 白色填充」，不铺满半透明底板，非透明像素更少；
 * - 每秒把非透明像素的亮度/透明度/目标偏移缓存到紧凑数组；
 * - 每帧只遍历真正有文字的几千个像素，而不是整个 340×42 区域；
 * - 只改 Y 平面，不动 UV；10fps 四路同时录制的额外开销很小。
 */
final class EvsTimestampOverlay {

    private static final String TAG = "EvsTimestampOverlay";
    private static final String PATTERN = "yyyy-MM-dd HH:mm:ss";
    private static final int MARGIN = 14;
    private static final int TEXT_SIZE = 30;
    private static final int PADDING_X = 8;
    private static final int PADDING_Y = 6;

    private final int videoWidth;
    private final int videoHeight;
    private final int overlayWidth;
    private final int overlayHeight;
    private final int left;
    private final int top;
    private final Bitmap bitmap;
    private final Canvas canvas;
    private final Paint strokePaint;
    private final Paint fillPaint;
    private final int[] pixels;
    private final int[] dstOffsets;
    private final int[] dirtyDst;
    private final byte[] dirtyLuma;
    private final byte[] dirtyAlpha;
    private final SimpleDateFormat format =
            new SimpleDateFormat(PATTERN, Locale.US);
    private long lastSecond = -1;
    private int dirtyCount;

    // 性能统计：每 60 秒（10fps×600 帧）打一行平均耗时。
    private long statFrames;
    private long statNanos;

    EvsTimestampOverlay(int videoWidth, int videoHeight) {
        this.videoWidth = videoWidth;
        this.videoHeight = videoHeight;

        strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(4f);
        strokePaint.setColor(0xCC000000);
        strokePaint.setTextSize(TEXT_SIZE);
        strokePaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        strokePaint.setStrokeJoin(Paint.Join.ROUND);

        fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        fillPaint.setColor(Color.WHITE);
        fillPaint.setTextSize(TEXT_SIZE);
        fillPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));

        // 用固定格式样例计算尺寸；等宽字体保证每秒宽度一致。
        String sample = format.format(new Date());
        float textWidth = fillPaint.measureText(sample);
        overlayWidth = Math.min(videoWidth, (int) Math.ceil(textWidth) + PADDING_X * 2);
        overlayHeight = TEXT_SIZE + PADDING_Y * 2;

        left = Math.max(0, videoWidth - overlayWidth - MARGIN);
        top = MARGIN;

        bitmap = Bitmap.createBitmap(overlayWidth, overlayHeight, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(bitmap);
        pixels = new int[overlayWidth * overlayHeight];
        dstOffsets = new int[overlayWidth * overlayHeight];
        dirtyDst = new int[overlayWidth * overlayHeight];
        dirtyLuma = new byte[overlayWidth * overlayHeight];
        dirtyAlpha = new byte[overlayWidth * overlayHeight];

        int idx = 0;
        for (int row = 0; row < overlayHeight; row++) {
            int dstRow = (top + row) * videoWidth + left;
            for (int col = 0; col < overlayWidth; col++) {
                dstOffsets[idx++] = dstRow + col;
            }
        }
    }

    /** 把当前时间角标叠加到 Y 平面。 */
    void draw(byte[] nv12OrI420, long wallClockMs) {
        if (nv12OrI420 == null || nv12OrI420.length < videoWidth * videoHeight) return;
        long startNs = System.nanoTime();
        long second = wallClockMs / 1000L;
        if (second != lastSecond) {
            lastSecond = second;
            render(wallClockMs);
        }

        int yPlaneSize = videoWidth * videoHeight;
        for (int i = 0; i < dirtyCount; i++) {
            int dst = dirtyDst[i];
            if (dst < 0 || dst >= yPlaneSize) continue;
            int a = dirtyAlpha[i] & 0xff;
            if (a == 0) continue;
            int oldY = nv12OrI420[dst] & 0xff;
            int newY = (oldY * (255 - a) + (dirtyLuma[i] & 0xff) * a) / 255;
            nv12OrI420[dst] = (byte) newY;
        }

        statFrames++;
        statNanos += System.nanoTime() - startNs;
        if (statFrames >= 600) {
            long avgUs = statNanos / statFrames / 1000L;
            AppLog.d(TAG, "overlay avg=" + avgUs + "us pixels=" + dirtyCount
                    + " size=" + overlayWidth + "x" + overlayHeight);
            statFrames = 0;
            statNanos = 0;
        }
    }

    private void render(long wallClockMs) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);

        String text = format.format(new Date(wallClockMs));
        float textWidth = fillPaint.measureText(text);
        Paint.FontMetrics fm = fillPaint.getFontMetrics();
        float baseline = (overlayHeight - (fm.descent - fm.ascent)) / 2f - fm.ascent;
        float x = Math.max(PADDING_X, (overlayWidth - textWidth) / 2f);
        canvas.drawText(text, x, baseline, strokePaint);
        canvas.drawText(text, x, baseline, fillPaint);

        bitmap.getPixels(pixels, 0, overlayWidth, 0, 0, overlayWidth, overlayHeight);
        dirtyCount = 0;
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            int a = (p >>> 24) & 0xff;
            if (a == 0) continue;
            int r = (p >> 16) & 0xff;
            int g = (p >> 8) & 0xff;
            int b = p & 0xff;
            dirtyDst[dirtyCount] = dstOffsets[i];
            dirtyAlpha[dirtyCount] = (byte) a;
            dirtyLuma[dirtyCount] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
            dirtyCount++;
        }
    }
}
