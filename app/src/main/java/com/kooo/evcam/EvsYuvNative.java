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
}
