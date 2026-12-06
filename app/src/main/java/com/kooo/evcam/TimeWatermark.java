package com.kooo.evcam;

import java.nio.ByteBuffer;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 录像时间水印：按“秒”缓存 ARGB 贴图，供 {@link EvsVideoRecorder} 在编码前
 * 叠加到 NV12/I420 的 Y 平面。
 *
 * 内容格式：机位 + 时间，例如「后 2026-11-29 21:26:17」。
 * 四路各自持有一个实例（机位不同），同一秒内复用同一张贴图，渲染成本可忽略。
 * 任何异常都静默跳过，绝不影响录制主链路。
 */
final class TimeWatermark {

    private static final String TAG = "TimeWatermark";

    private final SimpleDateFormat dateFormat =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
    private final String laneLabel;

    /** 已渲染的秒级时间戳；-1 表示尚未渲染。 */
    private long cachedSecond = -1;
    private int[] pixels;
    private int overlayW;
    private int overlayH;
    private int overlayX;
    private int overlayY;

    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    TimeWatermark(String position) {
        this.laneLabel = labelOf(position);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setStyle(Paint.Style.FILL);

        strokePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        strokePaint.setColor(0xFF000000);
        strokePaint.setStyle(Paint.Style.STROKE);

        bgPaint.setColor(0x66000000);
        bgPaint.setStyle(Paint.Style.FILL);
    }

    /** front/back/left/right → 前/后/左/右。 */
    static String labelOf(String position) {
        if (position == null) return "";
        switch (position) {
            case "front": return "前";
            case "back": return "后";
            case "left": return "左";
            case "right": return "右";
            default: return position;
        }
    }

    /**
     * 在 YUV 帧的 Y 平面叠加当前时间水印。
     *
     * @param nv12   YUV 数据（Y 平面在前，长度至少 width*height）
     * @param width  帧宽
     * @param height 帧高
     * @param wallMs 该帧的墙钟毫秒时间
     */
    void draw(byte[] nv12, int width, int height, long wallMs) {
        if (nv12 == null || width <= 0 || height <= 0) return;
        if (nv12.length < width * height) return;
        try {
            long second = wallMs / 1000L;
            if (second != cachedSecond) {
                render(width, height, wallMs);
                cachedSecond = second;
            }
            if (pixels == null) return;
            EvsYuvNative.blendArgbToY(nv12, width, height,
                    pixels, overlayW, overlayH, overlayX, overlayY);
        } catch (Throwable t) {
            // 水印失败不能影响录制
            AppLog.w(TAG, "draw watermark failed: " + t.getMessage());
        }
    }

    /** 直接写 MediaCodec 输入缓冲的 Y 平面，省掉中间 NV12 字节数组。 */
    void draw(ByteBuffer nv12, int width, int height, long wallMs) {
        if (nv12 == null || !nv12.isDirect()
                || nv12.capacity() < width * height || width <= 0 || height <= 0) {
            return;
        }
        try {
            long second = wallMs / 1000L;
            if (second != cachedSecond) {
                render(width, height, wallMs);
                cachedSecond = second;
            }
            if (pixels == null) return;
            EvsYuvNative.blendArgbToYDirect(nv12, width, height,
                    pixels, overlayW, overlayH, overlayX, overlayY);
        } catch (Throwable t) {
            AppLog.w(TAG, "draw watermark direct failed: " + t.getMessage());
        }
    }

    static final class Overlay {
        final int[] pixels;
        final int width;
        final int height;
        final int x;
        final int y;
        final long second;

        Overlay(int[] pixels, int width, int height, int x, int y, long second) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.x = x;
            this.y = y;
            this.second = second;
        }
    }

    /** 给 GPU 编码器取当前秒的水印 ARGB 贴图。 */
    synchronized Overlay overlay(int width, int height, long wallMs) {
        if (width <= 0 || height <= 0) return null;
        long second = wallMs / 1000L;
        if (second != cachedSecond) {
            render(width, height, wallMs);
            cachedSecond = second;
        }
        if (pixels == null) return null;
        return new Overlay(pixels, overlayW, overlayH, overlayX, overlayY, second);
    }

    private void render(int width, int height, long wallMs) {
        float textSize = Math.max(12f, height * 0.045f);   // 1280x800 → 36px
        float margin = Math.max(8f, height * 0.02f);       // 800 → 16px
        float pad = textSize * 0.32f;

        textPaint.setTextSize(textSize);
        strokePaint.setTextSize(textSize);
        strokePaint.setStrokeWidth(Math.max(1.5f, textSize * 0.12f));

        String text = laneLabel.isEmpty()
                ? dateFormat.format(new Date(wallMs))
                : laneLabel + " " + dateFormat.format(new Date(wallMs));

        // 第二行：GPS/速度（开关开启且已有定位点时才有）。
        String line2 = GpsWatermarkProvider.getLine();
        boolean hasLine2 = line2 != null && !line2.isEmpty();

        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        float textW = textPaint.measureText(text);
        if (hasLine2) {
            textW = Math.max(textW, textPaint.measureText(line2));
        }
        float lineGap = textSize * 0.12f;
        int lines = hasLine2 ? 2 : 1;

        int w = (int) Math.ceil(textW + pad * 2);
        int h = (int) Math.ceil(textH * lines + lineGap * (lines - 1) + pad * 2);
        if (w <= 0 || h <= 0) return;

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawRoundRect(new RectF(0, 0, w, h), pad, pad, bgPaint);
            float baseline = pad - fm.ascent;
            canvas.drawText(text, pad, baseline, strokePaint);
            canvas.drawText(text, pad, baseline, textPaint);
            if (hasLine2) {
                float baseline2 = baseline + textH + lineGap;
                canvas.drawText(line2, pad, baseline2, strokePaint);
                canvas.drawText(line2, pad, baseline2, textPaint);
            }
            pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
        } finally {
            bmp.recycle();
        }

        overlayW = w;
        overlayH = h;
        // 左上角，与设置页「时间角标」文案一致
        overlayX = (int) margin;
        overlayY = (int) margin;
    }
}
