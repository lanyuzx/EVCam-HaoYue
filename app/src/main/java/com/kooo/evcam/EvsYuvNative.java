package com.kooo.evcam;

import java.nio.ByteBuffer;

/**
 * 原生 YUYV -> NV12 / I420 转换。
 *
 * 车机是 arm64，优先走 libevs_yuv.so 的 NEON 实现；
 * 加载失败时调用方回退到 Java 实现。
 */
public final class EvsYuvNative {

    private static final String TAG = "EvsYuvNative";
    private static final boolean LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("evs_yuv");
            ok = true;
        } catch (Throwable t) {
            ok = false;
            AppLog.w(TAG, "load evs_yuv failed: " + t.getMessage());
        }
        LOADED = ok;
    }

    private EvsYuvNative() {
    }

    public static boolean isAvailable() {
        return LOADED;
    }

    /**
     * @param src         YUYV 源数据
     * @param srcSize     有效字节数（通常 width*height*2）
     * @param dst         输出缓冲，至少 width*height*3/2
     * @param width       宽
     * @param height      高
     * @param semiPlanar  true=NV12，false=I420
     * @return 写入字节数，失败返回 -1
     */
    public static native int yuyvToNv12(byte[] src, int srcSize, byte[] dst,
                                        int width, int height,
                                        boolean semiPlanar);

    /** 直接写入 MediaCodec input ByteBuffer，省掉中间 NV12 数组和 put 拷贝。 */
    public static native int yuyvToNv12Direct(byte[] src, int srcSize,
                                              ByteBuffer dst,
                                              int width, int height,
                                              boolean semiPlanar);

    /**
     * YUYV 隔行隔列降采样为 ARGB int[]，供预览 Bitmap.setPixels 使用。
     *
     * @param src         YUYV 源数据
     * @param srcSize     有效字节数
     * @param dst         输出 int[]，长度至少 (width/step)*(height/step)
     * @param width       源宽
     * @param height      源高
     * @param stride      源每行字节数（通常 width*2）
     * @param step        采样步长，2 表示 1/2 宽高
     * @return 写入像素数，失败返回 -1
     */
    public static native int yuyvToArgb(byte[] src, int srcSize, int[] dst,
                                        int width, int height, int stride,
                                        int step);

    /**
     * YUYV 隔行隔列降采样为 RGB_565 字节流，供 Bitmap.copyPixelsFromBuffer 使用。
     *
     * @param dst 输出缓冲，长度至少 (width/step)*(height/step)*2
     * @return 写入像素数，失败返回 -1
     */
    public static native int yuyvToRgb565(byte[] src, int srcSize, byte[] dst,
                                          int width, int height, int stride,
                                          int step);

    /**
     * 原生拆分 hook SHM 的 5120×800 YUYV 横幅到四路 1280×800 数组。
     *
     * @param banner     直接 ByteBuffer（MappedByteBuffer）
     * @param offset     横幅起始偏移（control + slot）
     * @param lanes      四个目标 byte[]，每个至少 laneBytes
     * @param laneBytes  每路字节数（1280×800×2）
     * @param stride     横幅每行字节数（5120×2）
     * @param laneRowBytes 每路每行字节数（1280×2）
     * @param height     高度（800）
     * @return 0 成功，-1 失败
     */
    public static native int splitBannerDirect(ByteBuffer banner, int offset,
                                               byte[][] lanes, int laneBytes,
                                               int stride, int laneRowBytes,
                                               int height);

    /**
     * 把 ARGB 贴图按 alpha 混合到 NV12/I420 的 Y 平面（左下角/左上角时间水印用）。
     * U/V 平面不动（黑白文字为中性色，不影响色度）。
     *
     * @param nv12   frame 的 YUV 数据，长度至少 width*height*3/2
     * @param width  帧宽
     * @param height 帧高
     * @param argb   贴图像素（ARGB_8888）
     * @param ow     贴图宽
     * @param oh     贴图高
     * @param x      叠加位置（帧坐标，左上角）
     * @param y      叠加位置（帧坐标，左上角）
     * @return 写入像素数，失败返回 -1
     */
    public static native int blendArgbToY(byte[] nv12, int width, int height,
                                          int[] argb, int ow, int oh,
                                          int x, int y);

    /** 直接写 MediaCodec input ByteBuffer 的 Y 平面。 */
    public static native int blendArgbToYDirect(ByteBuffer nv12, int width, int height,
                                                int[] argb, int ow, int oh,
                                                int x, int y);
}
