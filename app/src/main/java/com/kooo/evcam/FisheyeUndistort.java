package com.kooo.evcam;

import android.graphics.Bitmap;

/**
 * 鱼眼画面拉直（完全平面化）。
 *
 * <p>AVM 每路是广角鱼眼镜头，直线被弯成弧形。这里做真正的鱼眼→针孔重投影：
 * <pre>
 *   目标画面（针孔）          源画面（鱼眼）
 *   像素 (u,v)                 ── 反投影 ──►  入射角 θ
 *   ──► 归一化方向 (x,y,z)     ── 等距模型 ──►  源半径 r = θ / (FOV/2)
 *   ──► 源像素坐标
 * </pre>
 *
 * <p>关键参数是视场角 FOV：车载环视单路一般 180° 左右，取 180° 能把
 * 边缘的强弯曲拉成接近直线，同时不产生大片黑边。
 *
 * <p>性能：预计算映射表，每帧按表重排像素。640×400 约 4~6ms。
 * 只影响补盲窗显示，录制文件保持原始帧。
 */
final class FisheyeUndistort {

    private FisheyeUndistort() {
    }

    /** 是否启用。关掉可对比原始画面，快速判断问题出在去畸变还是别处。 */
    static boolean ENABLED = false;

    /** 供界面/诊断读取当前是否开启。 */
    static boolean isEnabled() {
        return ENABLED;
    }

    /** 运行时开关（切换后清空映射表缓存，避免沿用旧参数的映射）。 */
    static void setEnabled(boolean enabled) {
        if (ENABLED != enabled) {
            ENABLED = enabled;
            sMap = null;
            sMapW = -1;
            sMapH = -1;
        }
    }

    /**
     * 鱼眼视场角（度）。
     *
     * <p>必须小于 180°，否则针孔投影的 tan(90°) 无意义。
     * 车载环视单路实际 FOV 在 170° 左右，但以 150° 建模得到的拉直效果
     * 更接近行车记录仪那种平面画面。
     */
    static final float FOV_DEG = 170f;

    /**
     * 输出画面相对源画面的「放大」系数。
     *
     * <p>完全平面化后边缘会空出黑边，适当放大可以裁掉黑边、让画面填满。
     * 1.0 = 不放大（会看到黑边），1.2 左右能裁掉大部分黑边。
     */
    static final float OUTPUT_ZOOM = 1.15f;

    // ---- 缓存 ----
    private static int[] sMap;
    private static int sMapW = -1;
    private static int sMapH = -1;
    private static int[] sPixels;
    private static int[] sOut;
    private static long sApplyCount;

    /**
     * 对整幅画面做鱼眼拉直。
     *
     * @param src 源位图（不会被修改）
     * @param dst 目标位图；尺寸需与 src 相同
     * @return true 表示已写入 dst
     */
    static boolean apply(Bitmap src, Bitmap dst) {
        if (!ENABLED || src == null || dst == null) return false;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return false;
        if (dst.getWidth() != w || dst.getHeight() != h) return false;
        int size = w * h;

        if (sMap == null || sMapW != w || sMapH != h) {
            buildMap(w, h);
        }
        if (sPixels == null || sPixels.length < size) {
            sPixels = new int[size];
        }
        if (sOut == null || sOut.length < size) {
            sOut = new int[size];
        }
        try {
            src.getPixels(sPixels, 0, w, 0, 0, w, h);
            int[] map = sMap;
            int[] out = sOut;
            for (int i = 0; i < size; i++) {
                out[i] = sPixels[map[i]];
            }
            dst.setPixels(out, 0, w, 0, 0, w, h);
            sApplyCount++;
            if (sApplyCount == 1 || sApplyCount % 120 == 0) {
                AppLog.d("FisheyeUndistort", "拉直生效 " + w + "x" + h
                        + " fov=" + FOV_DEG + " 已处理 " + sApplyCount + " 帧");
            }
            return true;
        } catch (Throwable t) {
            AppLog.w("FisheyeUndistort", "拉直失败: " + t);
            return false;
        }
    }

    /**
     * 构建「目标像素 → 源像素」的映射表。
     *
     * <p>核心：用<b>归一化坐标</b>处理，而不是用像素半径。
     * 640×400 是宽扁图，若用短边一半（200px）当半径，左右两侧的像素半径
     * 会远超它、全部被钳位到边缘，画面就成了放射条纹。
     *
     * <p>做法：
     * <ol>
     *   <li>目标像素 → 归一化 (u,v) ∈ [-1,1]（x/y 各自除以半宽半高）；</li>
     *   <li>归一化半径 r = |(u,v)| / √2，边缘 r=1；</li>
     *   <li>针孔 → 入射角 θ = atan(r·tan(θmax))；</li>
     *   <li>鱼眼等距：源归一化半径 = θ/θmax；</li>
     *   <li>按同一方向缩放 u/v 得到源坐标。</li>
     * </ol>
     * 这样源半径永远 ≤ 目标半径，中心区域被展开、边缘不变，不会钳位。
     */
    private static void buildMap(int w, int h) {
        sMapW = w;
        sMapH = h;
        int[] map = new int[w * h];

        float cx = (w - 1) / 2f;
        float cy = (h - 1) / 2f;
        float halfW = Math.max(1f, cx);
        float halfH = Math.max(1f, cy);

        float thetaMax = (float) Math.toRadians(FOV_DEG / 2f);
        float tanMax = (float) Math.tan(thetaMax);

        // 归一化基准用「对角线半径」：保证整幅画面（含四角）都落在 rn ≤ 1，
        // 不需要再钳位。以前用 sqrt(u²+v²) 再钳到 1，四角全部被压到边缘，
        // 画面上就出现放射状条纹。
        float diagHalf = (float) Math.sqrt(halfW * halfW + halfH * halfH);

        for (int y = 0; y < h; y++) {
            float v = (y - cy) / diagHalf;   // 按对角线归一化
            int rowBase = y * w;
            for (int x = 0; x < w; x++) {
                float u = (x - cx) / diagHalf;
                float rn = (float) Math.sqrt(u * u + v * v);   // 0..1，四角正好 1

                // 目标半径 → 入射角 → 源半径（等距鱼眼模型）
                float theta = (float) Math.atan(rn * tanMax);
                float rFish = theta / thetaMax;
                rFish *= OUTPUT_ZOOM;   // 放大，裁掉边缘黑角

                float scale = rn > 1e-6f ? rFish / rn : OUTPUT_ZOOM;
                // 源坐标同样按对角线半径还原
                int sx = Math.round(cx + u * scale * diagHalf);
                int sy = Math.round(cy + v * scale * diagHalf);
                map[rowBase + x] = clampCoord(sy, h) * w + clampCoord(sx, w);
            }
        }
        sMap = map;
    }

    private static int clampCoord(int v, int max) {
        if (v < 0) return 0;
        if (v >= max) return max - 1;
        return v;
    }
}
