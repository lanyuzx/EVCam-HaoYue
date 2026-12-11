package com.kooo.evcam;

import android.content.Context;
import android.graphics.Bitmap;

/**
 * 23 款软件补盲的数据源：复用录制服务已有的 AVM 预览帧（@evcam_avm），
 * 不再通过 Camera2 打开摄像头（23 款环视由原厂 AVM 独占，Camera2 打不开）。
 *
 * <p>特性：
 * <ul>
 *   <li>只订阅已有预览，不新增采集连接，不影响原厂 360 和录像；</li>
 *   <li>按左/右视角取帧，供补盲悬浮窗显示；</li>
 *   <li>从没有开启过补盲时不会触发任何额外工作。</li>
 * </ul>
 */
final class AvmBlindSpotSource {

    private static final String TAG = "AvmBlindSpotSource";

    /** 补盲窗当前关注的视角（"left" / "right"），null 表示不关注。 */
    private static volatile String sWanted;

    private static volatile AvmBlindSpotSource sInstance;

    /** 悬浮窗侧的回调，主线程调用。 */
    interface Listener {
        void onBitmaps(Bitmap left, Bitmap right);
    }

    private volatile Listener listener;
    /** 补盲窗需要的最新画面（主线程写入）。 */
    private volatile Bitmap latestLeft;
    private volatile Bitmap latestRight;

    private final Context context;

    private AvmBlindSpotSource(Context context) {
        this.context = context.getApplicationContext();
    }

    static void request(String side) {
        sWanted = side;
    }

    static void release() {
        sWanted = null;
    }

    static boolean isRequested() {
        return sWanted != null;
    }

    /** 只在 23 款 AVM hook 机型上启用（Camera2 机型仍走原补盲预览）。 */
    static boolean isApplicable() {
        return AppConfig.isAvmHookDevice();
    }

    static AvmBlindSpotSource get(Context context) {
        if (sInstance == null) {
            synchronized (AvmBlindSpotSource.class) {
                if (sInstance == null) {
                    sInstance = new AvmBlindSpotSource(context);
                }
            }
        }
        return sInstance;
    }

    /**
     * 订阅录制服务的预览帧。重复调用安全。
     * 预览帧按 EVS 机位映射：0=后 1=右 2=左 3=前。
     */
    void start(Listener l) {
        this.listener = l;
        if (!isApplicable()) return;
        aux = new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                // 补盲是辅助功能，任何异常都不能影响录制主链路。
                // 实车日志里出现过 copyForUi 抛 ArrayIndexOutOfBoundsException
                // 直接把 EvsRawConvert 线程打崩的情况：
                //   E/CRASH: java.lang.ArrayIndexOutOfBoundsException: length=2; index=2
                //   at AvmBlindSpotSource.copyForUi
                try {
                    if (bitmap == null || sWanted == null) return;
                    if (cameraId == 2) latestLeft = copyForUi(bitmap, 0);
                    else if (cameraId == 1) latestRight = copyForUi(bitmap, 1);
                    else return;
                    frameCount++;
                    logFrames();
                    Listener cb = listener;
                    if (cb != null) cb.onBitmaps(latestLeft, latestRight);
                } catch (Throwable t) {
                    // 记一次就够，避免每帧刷屏把日志冲掉
                    if (copyErrorCount++ % 100 == 0) {
                        AppLog.w(TAG, "blind spot copy failed (ignored): " + t);
                    }
                }
            }
        };
        EvsRecordingService.setAuxPreviewListener(aux);
        AppLog.i(TAG, "subscribe aux preview, running=" + EvsRecordingService.isRunning());
        ensureServiceRunning();
    }

    /** 补盲窗自己的双缓冲，避免与录制的预览 Bitmap 互相改写导致画面卡住。 */
    /** 2 路（左/右）× 2 缓冲 = 4 个槽位，下标用 slot*2+idx（最大 3）。 */
    private final Bitmap[] uiBuffers = new Bitmap[4];
    private final int[] uiToggle = new int[2];
    /** 补盲拷贝失败的累计次数，仅用于限频打日志。 */
    private int copyErrorCount = 0;

    /**
     * 把录制侧的双缓冲 Bitmap 拷到补盲专用的缓冲里。
     *
     * <p>录制侧的 Bitmap 会在下一帧被 {@code copyPixelsFromBuffer} 直接改写，
     * 补盲窗如果直接用同一对象，绘制过程中内容被替换就会卡住或撕裂。
     */
    private Bitmap copyForUi(Bitmap src, int slot) {
        // 两道防护：外层保证 slot 合法，内层保证任何异常都退回原 Bitmap，
        // 绝不把异常抛到 EvsRawConvert 线程上（那会直接打崩录制）。
        if (src == null || slot < 0 || slot > 1) return src;
        try {
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) return src;
            // 位掩码而不是直接用 slot 当下标：即使 slot 越界也不会崩
            int idx = uiToggle[slot & 1];
            int pos = (slot & 1) * 2 + (idx & 1);
            Bitmap dst = uiBuffers[pos];
            if (dst == null || dst.getWidth() != w || dst.getHeight() != h
                    || dst.getConfig() != src.getConfig()) {
                dst = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                uiBuffers[pos] = dst;
            }
            android.graphics.Canvas c = new android.graphics.Canvas(dst);
            c.drawBitmap(src, 0, 0, null);
            uiToggle[slot & 1] = 1 - idx;
            return dst;
        } catch (Throwable t) {
            return src;
        }
    }

    void stop() {
        listener = null;
        if (aux != null) {
            EvsRecordingService.setAuxPreviewListener(null);
            aux = null;
        }
    }

    /** 确保录制服务在运行（补盲需要持续收到预览帧，即使主界面不可见）。 */
    void ensureServiceRunning() {
        try {
            boolean wasRunning = EvsRecordingService.isRunning();
            if (!wasRunning) {
                EvsRecordingService.start(context);
                // 只有服务原本没运行时才需要补一次绑定（客户端稍后创建）；
                // 已经在运行时重复绑定会覆盖分发器，导致补盲收不到帧。
                context.getMainExecutor().execute(() -> EvsRecordingService
                        .setAuxPreviewListener(aux));
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "ensureServiceRunning failed: " + t);
        }
    }

    private volatile EvsRawClient.Listener aux;
    private volatile long frameCount;

    /** 帧计数日志：只记首帧和每 30 帧一次，避免刷屏。 */
    private void logFrames() {
        if (frameCount != 1 && frameCount % 30 != 0) return;
        AppLog.d(TAG, "frames=" + frameCount + " want=" + sWanted
                + " left=" + (latestLeft != null) + " right=" + (latestRight != null));
    }
}
