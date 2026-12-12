package com.kooo.evcam;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 原始四路 EVS 帧客户端（复用组件）。
 *
 * 连接 root hook（libevs_hook.so 注入 evsrenderengine 后监听的抽象 socket
 * {@code @evcam_evs}），读到的是 4 路 1280x800 YUYV 原始帧，转成 Bitmap
 * 通过回调交给调用方渲染。
 *
 * 未加载 hook 时 socket 连接失败属正常情况，内部每 2 秒静默重试，
 * 不影响 EVCam 其它功能。
 *
 * 协议（小端，40 字节头）:
 *   magic=0x45564331, camera_id, width, height, format, stride, size, flags,
 *   timestamp_ns，随后跟 size 字节的帧数据。
 *   stride 单位 = 字节/行（YUYV 1280 像素 => 2560 字节）。
 */
public class EvsRawClient {

    public interface Listener {
        /** 收到某一路的可预览帧（Bitmap 已在后台线程转换完成）。 */
        void onFrame(int cameraId, Bitmap bitmap);

        /** 连接状态变化，用于 UI 提示（可选）。 */
        default void onConnectionChanged(boolean connected) {}
    }

    /** 录制用：每帧原始数据回调；frame 已 retain，消费完必须 release。 */
    public interface RawListener {
        void onRawFrame(int cameraId, EvsFrame frame);
    }

    private static final String TAG = "EvsRawClient";
    public static final String SOCKET_EVS = "evcam_evs";
    public static final String SOCKET_AVM = "evcam_avm";
    private static final int HEADER_SIZE = 40;
    private static final int MAGIC = 0x45564331;
    private static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;
    /**
     * 预览限频：daemon 是 10fps，这里每帧都取。
     * 用 90ms 而不是 100ms，避免 daemon 的 99ms 抖动误丢一帧变成 5fps。
     */
    private static final long PREVIEW_INTERVAL_MS = 90;
    private static final long RETRY_DELAY_MS = 2000;

    private final Listener listener;
    /** 只录制时关闭预览拷贝/转换，省 CPU 和 GC（后台 24 小时很关键）。 */
    private final boolean previewEnabled;
    /** 数据来源 socket：EVS daemon @evcam_evs 或 23 款 AVM hook @evcam_avm。 */
    private final String socketName;
    private volatile RawListener rawListener;
    /** 动态预览订阅：Activity 可见时才转换，暂停时置空。 */
    private volatile Listener previewListener;
    private final long[] lastPreviewAt = new long[4];
    private final int[] frameCounts = new int[4];
    private volatile long lastLogAt;
    private volatile long previewFrames;
    private volatile long previewConvertNanos;
    private volatile long previewLogAt;
    /** 上次打印时的累计值，用于按周期算当前耗时与帧率。 */
    private long previewFramesAtLog;
    private long previewNanosAtLog;
    private volatile long lastFrameUptime;
    private volatile long connectedAtUptime;
    /** 连接失败次数与最近一次失败日志时间：前几次全记，之后每 30 秒记一次。 */
    private volatile int connectAttempts;
    private volatile long lastConnectFailLogAt;
    private volatile boolean firstFrameLogged;

    /** 每机位一块待转换帧：读线程 retain，转换线程 release。 */
    private final Object[] frameLocks = new Object[4];
    private final EvsFrame[] pendingFrames = new EvsFrame[4];
    private final boolean[] pendingValid = new boolean[4];
    private final EvsFramePool framePool = new EvsFramePool();
    private byte[] scratch = new byte[0];
    private volatile boolean converterRunning;

    // 预览复用缓冲：避免每帧 new int[] / Bitmap 造成 GC 抖动。
    // 每个机位双缓冲，UI 显示一块时转换线程写另一块。
    private final int[][] previewPixels = new int[4][];
    private final byte[][] preview565 = new byte[4][];
    private final Bitmap[][] previewBitmaps = new Bitmap[4][2];
    private final int[] previewToggle = new int[4];

    private volatile boolean running;
    private volatile boolean connected;
    private Thread thread;
    private volatile LocalSocket socket;

    public EvsRawClient(Listener listener) {
        this(listener, true, SOCKET_EVS);
    }

    /**
     * @param previewEnabled false 时只跑 RawListener(录制)，不拷贝/转换预览帧。
     */
    public EvsRawClient(Listener listener, boolean previewEnabled) {
        this(listener, previewEnabled, SOCKET_EVS);
    }

    /**
     * @param socketName {@link #SOCKET_EVS} 或 {@link #SOCKET_AVM}
     */
    public EvsRawClient(Listener listener, boolean previewEnabled, String socketName) {
        this.listener = listener;
        this.previewEnabled = previewEnabled;
        this.socketName = socketName != null ? socketName : SOCKET_EVS;
        for (int i = 0; i < 4; i++) frameLocks[i] = new Object();
    }


    public boolean isConnected() {
        return connected;
    }

    /** 最近一次收到任一机位帧的 uptimeMillis，用于判断是否断流。 */
    public long getLastFrameUptime() {
        return lastFrameUptime;
    }

    /** 最近一次连接成功的 uptimeMillis（用于判断连接后迟迟没有首帧）。 */
    public long getConnectedAtUptime() {
        return connectedAtUptime;
    }

    /** 四路累计帧数，用于状态展示。 */
    public String getFrameCountSummary() {
        return frameCounts[0] + "/" + frameCounts[1] + "/"
                + frameCounts[2] + "/" + frameCounts[3];
    }

    public void setRawListener(RawListener listener) {
        this.rawListener = listener;
    }

    /** 动态订阅预览帧；传 null 表示 Activity 已暂停，停止拷贝/转换。 */
    public void setPreviewListener(Listener listener) {
        this.previewListener = listener;
        if (listener != null) {
            listener.onConnectionChanged(connected);
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        if (previewEnabled) {
            converterRunning = true;
            Thread ct = new Thread(this::convertLoop, "EvsRawConvert");
            ct.setDaemon(true);
            ct.start();
        }
        thread = new Thread(this::connectLoop, "EvsRawClient");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        converterRunning = false;
        closeSocket();
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
        for (int i = 0; i < 4; i++) {
            synchronized (frameLocks[i]) {
                if (pendingFrames[i] != null) {
                    pendingFrames[i].release();
                    pendingFrames[i] = null;
                }
                pendingValid[i] = false;
                frameLocks[i].notifyAll();
            }
        }
    }

    private void connectLoop() {
        // socket 读线程优先于预览转换，避免 daemon 发送超时。
        android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_DISPLAY);
        while (running) {
            LocalSocket local = null;
            try {
                local = new LocalSocket();
                // 必须让成员变量指向同一个对象：closeSocket() 关的是 this.socket，
                // 而原来这里只在局部变量里保存，导致每轮重连都泄漏一个 fd，
                // hook 侧看到客户端数一路涨到上限，再把正常连接踢掉。
                socket = local;
                connectAttempts++;
                local.connect(new LocalSocketAddress(socketName,
                        LocalSocketAddress.Namespace.ABSTRACT));
                if (!running) break;
                setConnected(true);
                AppLog.i(TAG, "connected to @" + socketName
                        + " after " + connectAttempts + " attempt(s)");

                DataInputStream dis = new DataInputStream(
                        local.getInputStream());
                byte[] header = new byte[HEADER_SIZE];
                while (running) {
                    dis.readFully(header);
                    ByteBuffer hb = ByteBuffer.wrap(header)
                            .order(ByteOrder.LITTLE_ENDIAN);
                    int magic = hb.getInt();
                    if (magic != MAGIC) {
                        throw new IOException("bad magic 0x"
                                + Integer.toHexString(magic));
                    }
                    int cameraId = hb.getInt();
                    int width = hb.getInt();
                    int height = hb.getInt();
                    int format = hb.getInt();
                    int stride = hb.getInt();
                    int size = hb.getInt();
                    hb.getInt();       // flags
                    long timestampNs = hb.getLong();

                    if (cameraId < 0 || cameraId > 3) {
                        throw new IOException("bad camera id " + cameraId);
                    }
                    if (size < 0 || size > MAX_FRAME_BYTES) {
                        throw new IOException("bad frame size " + size);
                    }
                    if (size > 0) {
                        EvsFrame frame = framePool.obtain(size);
                        if (frame != null) {
                            boolean handedOff = false;
                            try {
                                dis.readFully(frame.data, 0, size);
                                frame.size = size;
                                frame.width = width;
                                frame.height = height;
                                frame.format = format;
                                frame.stride = stride;
                                frame.timestampNs = timestampNs;
                                handedOff = true;
                                handleFrame(cameraId, frame);
                            } finally {
                                if (!handedOff) frame.release();
                            }
                        } else {
                            // 帧池耗尽：仍然把 socket 数据读掉，避免 daemon 阻塞。
                            if (scratch.length < size) scratch = new byte[size];
                            dis.readFully(scratch, 0, size);
                        }
                    }
                }
            } catch (EOFException eof) {
                AppLog.w(TAG, "socket closed by hook @" + socketName
                        + " (attempt " + connectAttempts + ")");
            } catch (Throwable t) {
                if (running) {
                    long now = SystemClock.uptimeMillis();
                    // 前 3 次全部记录（启动阶段最常见），之后限频，避免日志刷屏。
                    if (connectAttempts <= 3 || now - lastConnectFailLogAt > 30_000) {
                        lastConnectFailLogAt = now;
                        AppLog.w(TAG, "socket @" + socketName + " failed (attempt "
                                + connectAttempts + "): " + t);
                    }
                }
            } finally {
                closeSocket();
                // 兜底：即使成员变量被别处置空，也要关掉本轮创建的 socket。
                if (local != null) {
                    try {
                        local.close();
                    } catch (IOException ignored) {
                    }
                }
                setConnected(false);
            }
            if (running) {
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    private void handleFrame(int cameraId, EvsFrame frame) {
        frameCounts[cameraId]++;
        long now = SystemClock.uptimeMillis();
        lastFrameUptime = now;
        if (connectAttempts > 0 && frameCounts[cameraId] == 1) {
            AppLog.i(TAG, "first frame cam" + cameraId + " " + frame.width + "x"
                    + frame.height + " fmt=" + frame.format + " stride=" + frame.stride
                    + " size=" + frame.size + " @" + socketName);
        }
        if (now - lastLogAt >= 10000) {
            lastLogAt = now;
            AppLog.i(TAG, "frames cam0/1/2/3=" + frameCounts[0] + "/"
                    + frameCounts[1] + "/" + frameCounts[2] + "/"
                    + frameCounts[3]);
        }

        try {
            // 录制回调 retain 自己的引用；读线程最后统一 release。
            RawListener rl = rawListener;
            if (rl != null) {
                rl.onRawFrame(cameraId, frame);
            }

            // 没有预览订阅者时，只录制，不转换。
            if (!previewEnabled) return;
            if (previewListener == null) return;

            // 只在「该机位没有待转换帧」且到达预览节流间隔时才 retain。
            if (now - lastPreviewAt[cameraId] < PREVIEW_INTERVAL_MS) return;
            synchronized (frameLocks[cameraId]) {
                if (pendingValid[cameraId]) return;
                frame.retain();
                pendingFrames[cameraId] = frame;
                pendingValid[cameraId] = true;
                lastPreviewAt[cameraId] = now;
                frameLocks[cameraId].notifyAll();
            }
        } finally {
            frame.release();
        }
    }

    /**
     * 补盲订阅时只要左/右两路，前/后转换了也没人用。
     * 用位掩码指定需要转换的机位；0 表示全部。
     */
    private volatile int wantedCameraMask;
    /** 每机位复用的直接 ByteBuffer，避免每帧分配。 */
    private final java.nio.ByteBuffer[] preview565Buffers = new java.nio.ByteBuffer[4];

    /**
     * 设置需要转换的机位掩码：bit0=cam0 后，bit1=cam1 右，bit2=cam2 左，bit3=cam3 前。
     * 传 0 恢复全部。
     *
     * <p>补盲只显示左/右，这样能省掉一半转换开销，把有限的转换线程让给正在显示的机位。
     */
    public void setWantedCameraMask(int mask) {
        wantedCameraMask = mask & 0xF;
    }

    private boolean isWanted(int cameraId) {
        int mask = wantedCameraMask;
        return mask == 0 || (mask & (1 << cameraId)) != 0;
    }

    /**
     * 是否有「对实时性有要求」的额外订阅者（补盲窗、桌面卡片、小部件）。
     *
     * <p>这些都有持续查看的需求，转换线程需要更高的优先级才能稳定出帧。
     */
    private boolean hasExtraSubscribers() {
        try {
            return EvsRecordingService.hasExtraPreviewConsumers();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 每路一个去畸变输出缓冲，避免每帧新建 Bitmap。 */
    private final Bitmap[] undistortBuffers = new Bitmap[4];

    /**
     * 对预览帧做鱼眼拉直，复用缓冲。
     *
     * @return 拉直后的 Bitmap；失败时返回原图
     */
    private Bitmap undistortPreview(int cam, Bitmap src) {
        try {
            int w = src.getWidth(), h = src.getHeight();
            Bitmap dst = undistortBuffers[cam];
            if (dst == null || dst.getWidth() != w || dst.getHeight() != h
                    || dst.isRecycled()) {
                dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                undistortBuffers[cam] = dst;
            }
            return FisheyeUndistort.apply(src, dst) ? dst : src;
        } catch (Throwable t) {
            return src;
        }
    }

    /** 独立转换线程：逐个机位把最新待转换帧做成 Bitmap 回调。 */
    private void convertLoop() {
        // 纯录制时用低优先级让位给 socket 读；有预览/补盲订阅时需要及时出帧，
        // BACKGROUND 优先级会被系统压到丢帧，所以按订阅状态切换。
        android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_BACKGROUND);
        while (running) {
            boolean didWork = false;
            for (int cam = 0; cam < 4; cam++) {
                // 补盲只订阅左右两路时，没必要转换另外两路。
                if (!isWanted(cam)) continue;
                EvsFrame frame;
                synchronized (frameLocks[cam]) {
                    if (!pendingValid[cam]) continue;
                    frame = pendingFrames[cam];
                    pendingFrames[cam] = null;
                    pendingValid[cam] = false;
                }
                didWork = true;
                Bitmap bitmap = null;
                try {
                    long convertStart = System.nanoTime();
                    bitmap = convertToBitmap(cam, frame.width, frame.height,
                            frame.format, frame.stride, frame.data, frame.size);
                    // 鱼眼拉直：把弯曲的画面重投影成接近平面的画面。
                    // 只处理预览，录制仍走原始帧，避免拉直影响取证画面。
                    if (bitmap != null && FisheyeUndistort.isEnabled()) {
                        bitmap = undistortPreview(cam, bitmap);
                    }
                    previewConvertNanos += System.nanoTime() - convertStart;
                    previewFrames++;
                } finally {
                    frame.release();
                }
                Listener sink = previewListener;
                if (bitmap != null && sink != null) {
                    sink.onFrame(cam, bitmap);
                }
                // 补盲/小部件订阅时需要稳定出帧：优先级提到 FOREGROUND，
                // 否则 BACKGROUND 会被系统压到 7fps 左右。
                android.os.Process.setThreadPriority(
                        (wantedCameraMask != 0 || hasExtraSubscribers())
                                ? android.os.Process.THREAD_PRIORITY_FOREGROUND
                                : android.os.Process.THREAD_PRIORITY_BACKGROUND);
                long now = SystemClock.uptimeMillis();
                if (now - previewLogAt >= 10000) {
                    // 按周期统计，避免把启动初期的慢帧一直摊到平均值里看不清当前表现。
                    long framesInWindow = previewFrames - previewFramesAtLog;
                    long nanosInWindow = previewConvertNanos - previewNanosAtLog;
                    long avgMs = framesInWindow == 0 ? 0 : nanosInWindow / 1_000_000L / framesInWindow;
                    long fps = (framesInWindow * 1000L) / Math.max(1, now - previewLogAt);
                    AppLog.i(TAG, "preview frames=" + previewFrames
                            + " avgConvert=" + avgMs + "ms"
                            + " fps=" + fps
                            + " mask=0x" + Integer.toHexString(wantedCameraMask));
                    previewLogAt = now;
                    previewFramesAtLog = previewFrames;
                    previewNanosAtLog = previewConvertNanos;
                }
            }
            if (!didWork) {
                try {
                    Thread.sleep(8);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    private void setConnected(boolean value) {
        if (connected == value) return;
        connected = value;
        if (value) connectedAtUptime = SystemClock.uptimeMillis();
        if (listener != null) listener.onConnectionChanged(value);
        Listener pl = previewListener;
        if (pl != null) pl.onConnectionChanged(value);
    }

    private void closeSocket() {
        LocalSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------- YUYV / RGBA 转 Bitmap ----------------

    private Bitmap convertToBitmap(int cameraId, int width, int height, int format,
                                   int stride, byte[] data, int dataSize) {
        try {
            if (width <= 0 || height <= 0) return null;
            if (format == 0x56595559) {           // 'YUYV'
                return yuyvToBitmap(cameraId, width, height, stride, data, dataSize);
            }
            if (format == 0x34325241 || format == 0x34325258) { // RGBA/RGBX
                return rgbaToBitmap(width, height, stride, data);
            }
            // 未知格式：按单通道灰度兜底，便于定位
            return grayToBitmap(width, height, stride, data);
        } catch (Throwable t) {
            Log.e(TAG, "convert failed", t);
            return null;
        }
    }

    private Bitmap yuyvToBitmap(int cam, int width, int height, int stride,
                                byte[] data, int dataSize) {
        // 预览采样到 1/2：补盲窗口只有 438 宽，640x400 完全够用，省一半转换量。
        final int step = 2;
        int outW = Math.max(1, width / step);
        int outH = Math.max(1, height / step);
        int size = outW * outH;
        int[] pixels = previewPixels[cam];
        if (pixels == null || pixels.length < size) {
            pixels = new int[size];
            previewPixels[cam] = pixels;
        }
        int rowBytes = stride > 0 ? stride : width * 2;

        // 优先走 RGB565 原生路径：直接 copyPixelsFromBuffer，省掉 int[] + setPixels。
        if (EvsYuvNative.isAvailable()) {
            int bytes = size * 2;
            byte[] packed = preview565[cam];
            if (packed == null || packed.length < bytes) {
                packed = new byte[bytes];
                preview565[cam] = packed;
            }
            int written = EvsYuvNative.yuyvToRgb565(data, dataSize, packed,
                    width, height, rowBytes, step);
            if (written == size) {
                int idx565 = previewToggle[cam];
                Bitmap bmp565 = previewBitmaps[cam][idx565];
                if (bmp565 == null || bmp565.getWidth() != outW
                        || bmp565.getHeight() != outH
                        || bmp565.getConfig() != Bitmap.Config.RGB_565) {
                    bmp565 = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565);
                    previewBitmaps[cam][idx565] = bmp565;
                }
                // 复用 ByteBuffer，避免每帧 new 包装对象（补盲 15fps 下是持续分配）。
                java.nio.ByteBuffer buf = preview565Buffers[cam];
                if (buf == null || buf.capacity() < bytes) {
                    buf = java.nio.ByteBuffer.allocateDirect(bytes);
                    preview565Buffers[cam] = buf;
                }
                buf.clear();
                buf.put(packed, 0, bytes);
                buf.position(0);
                bmp565.copyPixelsFromBuffer(buf);
                previewToggle[cam] = 1 - idx565;
                return bmp565;
            }
        }

        boolean converted = false;
        if (EvsYuvNative.isAvailable()) {
            int written = EvsYuvNative.yuyvToArgb(data, dataSize, pixels,
                    width, height, rowBytes, step);
            converted = written == size;
        }

        if (!converted) {
            // Native 不可用/失败时回退 Java，保证预览不黑屏。
            for (int oy = 0; oy < outH; oy++) {
                int y = oy * step;
                int row = y * rowBytes;
                int p = oy * outW;
                for (int ox = 0; ox < outW; ox++) {
                    int x = ox * step;
                    int o = row + x * 2;
                    if (o + 3 >= dataSize) break;
                    int y0 = data[o] & 0xff;
                    int u = (data[o + 1] & 0xff) - 128;
                    int v = (data[o + 3] & 0xff) - 128;
                    pixels[p + ox] = yuvToArgb(y0, u, v);
                }
            }
        }

        // 双缓冲复用 Bitmap，避免每帧 new Bitmap / int[] 引起 GC 抖动。
        int idx = previewToggle[cam];
        Bitmap bmp = previewBitmaps[cam][idx];
        if (bmp == null || bmp.getWidth() != outW || bmp.getHeight() != outH
                || bmp.getConfig() != Bitmap.Config.RGB_565) {
            bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565);
            previewBitmaps[cam][idx] = bmp;
        }
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH);
        previewToggle[cam] = 1 - idx;
        return bmp;
    }

    private static Bitmap rgbaToBitmap(int width, int height, int stride,
                                       byte[] data) {
        int[] pixels = new int[width * height];
        int rowBytes = stride > 0 ? stride : width * 4;
        for (int y = 0; y < height; y++) {
            int row = y * rowBytes;
            for (int x = 0; x < width; x++) {
                int o = row + x * 4;
                if (o + 3 >= data.length) break;
                int r = data[o] & 0xff;
                int g = data[o + 1] & 0xff;
                int b = data[o + 2] & 0xff;
                int a = data[o + 3] & 0xff;
                pixels[y * width + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return Bitmap.createBitmap(pixels, width, height,
                Bitmap.Config.ARGB_8888);
    }

    private static Bitmap grayToBitmap(int width, int height, int stride,
                                       byte[] data) {
        int[] pixels = new int[width * height];
        int rowBytes = stride > 0 ? stride : width;
        for (int y = 0; y < height; y++) {
            int row = y * rowBytes;
            for (int x = 0; x < width; x++) {
                int o = row + x;
                if (o >= data.length) break;
                int g = data[o] & 0xff;
                pixels[y * width + x] = 0xff000000 | (g << 16) | (g << 8) | g;
            }
        }
        return Bitmap.createBitmap(pixels, width, height,
                Bitmap.Config.ARGB_8888);
    }

    private static int yuvToArgb(int y, int u, int v) {
        int r = (int) (y + 1.402f * v);
        int g = (int) (y - 0.344136f * u - 0.714136f * v);
        int b = (int) (y + 1.772f * u);
        return 0xff000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
