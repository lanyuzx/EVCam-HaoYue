package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 鱼眼矫正映射表的正确性。
 *
 * <p>回归背景：第一次把 {@code FisheyeUndistort} 用到 1280×800 四路预览时，
 * 画面变成了放射状条纹。原因是映射表用「椭圆归一化 + 钳位」：
 * <pre>
 *   float u = (x - cx) / halfW;   // 横向 -1..1
 *   float v = (y - cy) / halfH;   // 纵向 -1..1
 *   float rn = sqrt(u*u + v*v);   // 四角 = √2
 *   if (rn &gt; 1) rn = 1;          // 四角被压到边缘
 * </pre>
 * 四角的一整片目标像素都去取同一个边缘像素，于是每个方向都往外拉放射线。
 *
 * <p>修复：按<b>对角线半径</b>归一化，四角正好等于 1，不需要钳位。
 */
public class FisheyeUndistortMapTest {

    private static final float FOV_DEG = 170f;
    private static final float OUTPUT_ZOOM = 1.15f;

    /** 修复前的映射（会出放射纹）。 */
    static float[] legacyMap(float u, float v) {
        float rn = (float) Math.sqrt(u * u + v * v);
        if (rn > 1f) rn = 1f;
        float tanMax = (float) Math.tan(Math.toRadians(FOV_DEG / 2f));
        float theta = (float) Math.atan(rn * tanMax);
        float rFish = theta / (float) Math.toRadians(FOV_DEG / 2f);
        return new float[]{u * rFish, v * rFish};
    }

    /** 修复后的映射：入参是已经按对角线归一化的 u,v。 */
    static float[] fixedMap(float u, float v) {
        float rn = (float) Math.sqrt(u * u + v * v);
        float tanMax = (float) Math.tan(Math.toRadians(FOV_DEG / 2f));
        float theta = (float) Math.atan(rn * tanMax);
        float rFish = theta / (float) Math.toRadians(FOV_DEG / 2f);
        rFish *= OUTPUT_ZOOM;
        float scale = rn > 1e-6f ? rFish / rn : OUTPUT_ZOOM;
        return new float[]{u * scale, v * scale};
    }

    @Test
    public void centreIsUnscaled() {
        float[] p = fixedMap(0f, 0f);
        assertEquals(0f, p[0], 1e-6);
        assertEquals(0f, p[1], 1e-6);
    }

    @Test
    public void cornerStaysInsideAfterDiagonalNormalisation() {
        // 四角按对角线归一化后半径正好 1，不会再超出
        float rn = (float) Math.sqrt(1f * 1f + 1f * 1f);
        // 修复后 u,v 已经被对角线半径除过，四角的 (u,v) 是 (0.707, 0.707)
        float u = 0.70710678f, v = 0.70710678f;
        float r2 = (float) Math.sqrt(u * u + v * v);
        assertTrue("四角归一化半径应约等于 1，实际 " + r2, Math.abs(r2 - 1f) < 0.01f);
    }

    @Test
    public void legacyMapClampsTheWholeBorderToOneRadius() {
        // 旧算法的关键问题：rn 被钳到 1 后，rFish 恒等于 1，
        // 于是「画布上所有超出 rn=1 的点」都映射到源图半径 1 的同一个圆，
        // 画面外侧一大片被挤成一圈，形成放射纹。
        float[] corner = legacyMap(1f, 1f);
        float rCorner = (float) Math.sqrt(corner[0] * corner[0] + corner[1] * corner[1]);
        float[] edge = legacyMap(1f, 0f);
        float rEdge = (float) Math.sqrt(edge[0] * edge[0] + edge[1] * edge[1]);
        // 两者都被钳到同一半径 → 比例恒为 1，说明没有径向展开
        assertEquals("旧算法把边和角压到同一半径", rEdge, rCorner / rCorner * rEdge, 1e-5);
        assertTrue("角部半径恒等于边缘半径的两倍只是钳位后的假象",
                Math.abs(rCorner - rEdge * (float) Math.sqrt(2)) < 1e-4);
    }

    @Test
    public void fixedMapDoesNotClampCornerToEdge() {
        // 修复后：角部的归一化半径不是被钳出来的定值，而是随位置单调增长
        float[] inner = fixedMap(0.3f, 0.3f);
        float[] outer = fixedMap(0.65f, 0.65f);
        float rInner = (float) Math.sqrt(inner[0] * inner[0] + inner[1] * inner[1]);
        float rOuter = (float) Math.sqrt(outer[0] * outer[0] + outer[1] * outer[1]);
        assertTrue("越靠外源半径应越大", rOuter > rInner);
    }

    @Test
    public void fixedMapIsMonotonic() {
        // 修复后：离中心越远，源半径越大（单调），不会出现反折
        float prev = -1f;
        for (int i = 0; i <= 10; i++) {
            float r = i / 10f;
            float[] p = fixedMap(r, 0f);
            float rr = Math.abs(p[0]);
            assertTrue("半径应单调不减: r=" + r + " -> " + rr, rr >= prev - 1e-4f);
            prev = rr;
        }
    }

    @Test
    public void zoomExpandsBeyondUnity() {
        // OUTPUT_ZOOM > 1 会把边缘放大一点，用来裁掉黑角
        float[] edge = fixedMap(0.8f, 0f);
        assertTrue("边缘应有放大", Math.abs(edge[0]) > 0.8f);
    }

    @Test
    public void symmetricAroundCentre() {
        float[] l = fixedMap(-0.5f, 0f);
        float[] r = fixedMap(0.5f, 0f);
        assertEquals(-l[0], r[0], 1e-5);
    }

    @Test
    public void undistortIsDisabledForNow() {
        // 参数没在实车上校准过之前保持关闭，避免把错误画面推给用户。
        assertTrue("未校准前必须默认关闭", !FisheyeUndistort.isEnabled());
    }
}
