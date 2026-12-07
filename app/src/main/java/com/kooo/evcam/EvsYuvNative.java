package com.kooo.evcam;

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
            android.util.Log.e(TAG, "load evs_yuv failed: " + t);
            AppLog.w(TAG, "load evs_yuv failed: " + t.getMessage());
        }
        LOADED = ok;
        // 加载结果直接进 logcat，便于在没有 AppLog 文件时确认走的是 Native 还是 Java 回退。
        android.util.Log.i(TAG, "evs_yuv native available=" + ok);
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
}
