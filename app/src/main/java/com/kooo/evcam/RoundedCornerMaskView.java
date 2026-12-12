package com.kooo.evcam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 单路预览的 12dp 圆角边框。
 *
 * <p>EVS 预览在车机 ROM 上不响应 clipToOutline，直接裁视频无效。
 * 这里用与窗口背景同色的角部遮罩盖住视频直角，再描一圈圆角边框，
 * 视觉上就是每路预览都有 12dp 圆角；不依赖视频渲染方式。
 */
public class RoundedCornerMaskView extends View {

    private static final float RADIUS_DP = 12f;
    private static final float STROKE_DP = 1.5f;

    private final Path round = new Path();
    private final Path mask = new Path();
    private final RectF rect = new RectF();
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float radiusPx;

    public RoundedCornerMaskView(Context context, int cornerColor) {
        super(context);
        radiusPx = RADIUS_DP * getResources().getDisplayMetrics().density;
        fillPaint.setColor(cornerColor);
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setColor(0x66FFFFFF);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(STROKE_DP * getResources().getDisplayMetrics().density);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        rect.set(0, 0, w, h);
        round.reset();
        round.addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW);
        mask.reset();
        mask.addRect(rect, Path.Direction.CW);
        mask.op(round, Path.Op.DIFFERENCE);
        canvas.drawPath(mask, fillPaint);
        float inset = strokePaint.getStrokeWidth() / 2f;
        rect.inset(inset, inset);
        canvas.drawRoundRect(rect, radiusPx, radiusPx, strokePaint);
    }
}
