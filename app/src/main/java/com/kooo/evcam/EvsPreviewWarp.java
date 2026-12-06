package com.kooo.evcam;

import android.graphics.Bitmap;

/**
 * EVS 预览的鱼眼矫正（CPU 版）。
 *
 * EVS 预览已经按 1/4 边长降采样成约 320x200 的 RGB565 Bitmap，
 * 在这个尺寸上做一次反向映射的开销很小，因此不必为了预览再引入一套 GL 管线。
 * 录制文件不经过这里，仍然保留原始画面；需要录像也矫正时再走 GPU。
 */
public final class EvsPreviewWarp {
    private static final int CAM_COUNT = 4;
    private static int[][] srcBuf = new int[CAM_COUNT][];
    private static int[][] dstBuf = new int[CAM_COUNT][];
    private static Bitmap[] outA = new Bitmap[CAM_COUNT];
    private static Bitmap[] outB = new Bitmap[CAM_COUNT];
    private static final int[] toggle = new int[CAM_COUNT];

    private EvsPreviewWarp() {
    }

    /**
     * @param src    原始 EVS 预览 Bitmap
     * @param config 参数来源
     * @param pos    back/right/left/front
     * @param cam    EVS cameraId，用于复用缓冲
     * @return 矫正后的 Bitmap；未开启矫正时原样返回
     */
    public static Bitmap apply(Bitmap src, AppConfig config, String pos, int cam) {
        if (src == null || config == null || pos == null) return src;
        if (!config.isFisheyeCorrectionEnabled()) return src;
        if (cam < 0 || cam >= CAM_COUNT) return src;

        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return src;
        int size = w * h;
        int[] srcPx = srcBuf[cam];
        if (srcPx == null || srcPx.length < size) {
            srcPx = new int[size];
            srcBuf[cam] = srcPx;
        }
        int[] dstPx = dstBuf[cam];
        if (dstPx == null || dstPx.length < size) {
            dstPx = new int[size];
            dstBuf[cam] = dstPx;
        }

        try {
            src.getPixels(srcPx, 0, w, 0, 0, w, h);
        } catch (Throwable t) {
            return src;
        }

        float k1 = config.getFisheyeCorrectionK1(pos);
        float k2 = config.getFisheyeCorrectionK2(pos);
        float zoom = config.getFisheyeCorrectionZoom(pos);
        float cx = config.getFisheyeCorrectionCenterX(pos);
        float cy = config.getFisheyeCorrectionCenterY(pos);
        if (zoom < 0.1f) zoom = 0.1f;
        if (cx <= 0f || cx >= 1f) cx = 0.5f;
        if (cy <= 0f || cy >= 1f) cy = 0.5f;
        // 参数为默认值时直接返回原图，保证和主分支的 EVS 预览像素级一致，
        // 不做无意义的重采样。
        if (Math.abs(k1) < 0.0001f && Math.abs(k2) < 0.0001f
                && Math.abs(zoom - 1f) < 0.0001f
                && Math.abs(cx - 0.5f) < 0.0001f
                && Math.abs(cy - 0.5f) < 0.0001f) {
            return src;
        }

        int black = 0xFF000000;
        for (int y = 0; y < h; y++) {
            float ny = (y + 0.5f) / h;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float nx = (x + 0.5f) / w;
                float dx = (nx - cx) / zoom;
                float dy = (ny - cy) / zoom;
                float r2 = dx * dx + dy * dy;
                float factor = 1f + k1 * r2 + k2 * r2 * r2;
                float sx = dx * factor + cx;
                float sy = dy * factor + cy;
                if (sx < 0f || sx >= 1f || sy < 0f || sy >= 1f) {
                    dstPx[row + x] = black;
                } else {
                    int ix = (int) (sx * w);
                    int iy = (int) (sy * h);
                    if (ix < 0) ix = 0;
                    if (ix >= w) ix = w - 1;
                    if (iy < 0) iy = 0;
                    if (iy >= h) iy = h - 1;
                    dstPx[row + x] = srcPx[iy * w + ix];
                }
            }
        }

        Bitmap.Config cfg = src.getConfig();
        if (cfg == null) cfg = Bitmap.Config.ARGB_8888;
        int idx = toggle[cam];
        Bitmap out = idx == 0 ? outA[cam] : outB[cam];
        if (out == null || out.getWidth() != w || out.getHeight() != h
                || out.getConfig() != cfg) {
            out = Bitmap.createBitmap(w, h, cfg);
            if (idx == 0) outA[cam] = out; else outB[cam] = out;
        }
        out.setPixels(dstPx, 0, w, 0, 0, w, h);
        toggle[cam] = 1 - idx;
        return out;
    }
}
