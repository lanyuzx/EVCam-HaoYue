package com.kooo.evcam;

import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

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
    public static final String DEFAULT_SOCKET_NAME = "evcam_evs";
    public static final String HOOK_SOCKET_NAME = "evcam_evs_hook";
    private static final int HEADER_SIZE = 40;
    private static final int MAGIC = 0x45564331;
    private static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;
    private static final String SHM_PATH =
            "/storage/emulated/0/Android/data/com.kooo.evcam/files/evcam_hook_shm";
    private static final int SHM_MAGIC = 0x45565332;
    private static final int FRAME_MAGIC_SHM = 0x45564332;
    private static final int SHM_SLOT_COUNT = 4;
    private static final int SHM_CONTROL_BYTES = 4096;
    private static final int BANNER_W = 5120;
    private static final int BANNER_H = 800;
    private static final int CAM_W = 1280;
    private static final int CAM_H = 800;
    private static final int BANNER_BYTES = BANNER_W * BANNER_H * 2;
    private static final int CAM_BYTES = CAM_W * CAM_H * 2;
    private static final byte[] SHM_HELLO = {'E', 'V', 'S', '2'};
    /**
     * 预览限频：hook/daemon 录制优先，预览降到 5fps，降低四路转换和 UI 负载。
     */
    private static final long PREVIEW_INTERVAL_MS = 90;
    private static final long RETRY_DELAY_MS = 2000;

    private final Listener listener;
    private final String socketName;
    /** bit0=后、bit1=右、bit2=左、bit3=前；运行中可改，下一次预览转换生效。 */
    private volatile int previewMask;
    /** 只录制时关闭预览拷贝/转换，省 CPU 和 GC（后台 24 小时很关键）。 */
    private final boolean previewEnabled;
    private volatile RawListener rawListener;
    /** 动态预览订阅：Activity 可见时才转换，暂停时置空。 */
    private volatile Listener previewListener;
    private final long[] lastPreviewAt = new long[4];
    private final int[] frameCounts = new int[4];
    private volatile long lastLogAt;
    private volatile long previewFrames;
    private volatile long previewConvertNanos;
    private volatile long previewLogAt;
    private volatile long lastFrameUptime;
    private volatile long connectedAtUptime;

    /** 每机位一块待转换帧：读线程 retain，转换线程 release。 */
    private final Object[] frameLocks = new Object[4];
    private final EvsFrame[] pendingFrames = new EvsFrame[4];
    private final boolean[] pendingValid = new boolean[4];
    private final EvsFramePool framePool = new EvsFramePool();
    private byte[] scratch = new byte[0];
    private volatile boolean converterRunning;
    /** 预览待转换信号的锁：没有预览时转换线程真正休眠，不再 8ms 空转。 */
    private final Object convertLock = new Object();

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
    private volatile MappedByteBuffer shmMap;

    public EvsRawClient(Listener listener) {
        this(listener, true);
    }

    /**
     * @param previewEnabled false 时只跑 RawListener(录制)，不拷贝/转换预览帧。
     */
    public EvsRawClient(Listener listener, boolean previewEnabled) {
        this(listener, previewEnabled, DEFAULT_SOCKET_NAME, 0xF);
    }

    public EvsRawClient(Listener listener, boolean previewEnabled, String socketName) {
        this(listener, previewEnabled, socketName, 0xF);
    }

    /** previewMask：bit0=后、bit1=右、bit2=左、bit3=前。 */
    public EvsRawClient(Listener listener, boolean previewEnabled, String socketName,
                        int previewMask) {
        this.listener = listener;
        this.previewEnabled = previewEnabled;
        this.socketName = socketName == null || socketName.isEmpty()
                ? DEFAULT_SOCKET_NAME : socketName;
        this.previewMask = previewMask & 0xF;
        for (int i = 0; i < 4; i++) frameLocks[i] = new Object();
    }

    /** 运行中切换预览机位；不重连、不影响录制。 */
    public void setPreviewMask(int mask) {
        this.previewMask = mask & 0xF;
    }

    public int getPreviewMask() {
        return previewMask;
    }

    public String getSocketName() {
        return socketName;
    }

    /** 只有 hook 链路使用共享内存横幅；daemon 走纯 socket 协议。 */
    public boolean isHookSocket() {
        return HOOK_SOCKET_NAME.equals(socketName);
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
        // Activity 刚订阅时立即唤醒转换线程，不用等 500ms 超时。
        synchronized (convertLock) {
            convertLock.notifyAll();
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
        synchronized (convertLock) {
            convertLock.notifyAll();
        }
        closeSocket();
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
            try {
                // 等读线程退出，避免 hook 会话切换时累积 EvsRawClient/Bitmap。
                t.join(500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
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
                local.connect(new LocalSocketAddress(socketName,
                        LocalSocketAddress.Namespace.ABSTRACT));
                // stop() 可能刚好发生在 connect 返回之后；这里必须再检查一次，
                // 否则会把新 socket 赋给字段后一直阻塞在 readFully，线程/内存泄漏。
                if (!running) {
                    try {
                        local.close();
                    } catch (IOException ignored) {
                    }
                    break;
                }
                // 给读线程一个超时兜底，保证 stop() 后即使 close 没打断也能退出。
                try {
                    local.setSoTimeout(2000);
                } catch (Throwable ignored) {
                }
                socket = local;
                setConnected(true);
                AppLog.i(TAG, "connected to @" + socketName);

                MappedByteBuffer mapped = isHookSocket() ? openShm() : null;
                shmMap = mapped;
                if (mapped != null) {
                    try {
                        local.getOutputStream().write(SHM_HELLO);
                        local.getOutputStream().flush();
                        AppLog.i(TAG, "shm hello sent");
                    } catch (IOException e) {
                        shmMap = null;
                    }
                }

                DataInputStream dis = new DataInputStream(
                        local.getInputStream());
                byte[] header = new byte[HEADER_SIZE];
                while (running) {
                    // 2s 读超时是在“无帧”时的正常现象（M1：引擎空闲不出帧），
                    // 不能当成断链去重连。先读首字节（无中间状态），超时就继续等；
                    // 首字节之后的 39 字节按完整头读取，缺字节=协议错误才重连。
                    int first;
                    try {
                        first = dis.read();
                    } catch (IOException idle) {
                        if (!isIdleRead(idle)) throw idle;
                        continue;
                    }
                    if (first < 0) throw new EOFException("eof at header");
                    header[0] = (byte) first;
                    dis.readFully(header, 1, header.length - 1);
                    ByteBuffer hb = ByteBuffer.wrap(header)
                            .order(ByteOrder.LITTLE_ENDIAN);
                    int magic = hb.getInt();
                    if (magic != MAGIC && magic != FRAME_MAGIC_SHM) {
                        throw new IOException("bad magic 0x"
                                + Integer.toHexString(magic));
                    }
                    int cameraId = hb.getInt();
                    int width = hb.getInt();
                    int height = hb.getInt();
                    int format = hb.getInt();
                    int stride = hb.getInt();
                    int size = hb.getInt();
                    int flags = hb.getInt();
                    long timestampNs = hb.getLong();

                    if (magic == FRAME_MAGIC_SHM) {
                        if (cameraId != -1 || size != BANNER_BYTES
                                || flags < 0 || flags >= SHM_SLOT_COUNT) {
                            throw new IOException("bad shm frame");
                        }
                        deliverShmBanner(flags, timestampNs);
                        continue;
                    }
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
                AppLog.w(TAG, "socket closed by hook");
            } catch (Throwable t) {
                if (running) AppLog.w(TAG, "read loop: " + t);
            } finally {
                shmMap = null;
                closeSocket();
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

    private MappedByteBuffer openShm() {
        File file = new File(SHM_PATH);
        if (!file.isFile()) return null;
        long need = SHM_CONTROL_BYTES + (long) BANNER_BYTES * SHM_SLOT_COUNT;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r");
             FileChannel channel = raf.getChannel()) {
            if (channel.size() < need) return null;
            MappedByteBuffer map = channel.map(FileChannel.MapMode.READ_ONLY, 0, need);
            map.order(ByteOrder.LITTLE_ENDIAN);
            if (map.getInt(0) != SHM_MAGIC || map.getInt(4) != 1
                    || map.getInt(8) != SHM_SLOT_COUNT
                    || map.getInt(12) != BANNER_BYTES) {
                return null;
            }
            return map;
        } catch (Throwable t) {
            AppLog.w(TAG, "map hook shm failed: " + t.getMessage());
            return null;
        }
    }

    /** 从共享内存横幅切四路，避免 socket payload 拷贝。 */
    private void deliverShmBanner(int slot, long timestampNs) {
        MappedByteBuffer map = shmMap;
        if (map == null) return;
        int base = SHM_CONTROL_BYTES + slot * BANNER_BYTES;
        EvsFrame[] frames = new EvsFrame[4];
        byte[][] lanes = new byte[4][];
        int got = 0;
        for (int cam = 0; cam < 4; cam++) {
            EvsFrame frame = framePool.obtain(CAM_BYTES);
            if (frame == null) break;
            frames[cam] = frame;
            lanes[cam] = frame.data;
            got++;
        }
        if (got == 4) {
            int rc = -1;
            if (EvsYuvNative.isAvailable()) {
                rc = EvsYuvNative.splitBannerDirect(map, base, lanes,
                        CAM_BYTES, BANNER_W * 2, CAM_W * 2, CAM_H);
            }
            if (rc == 0) {
                for (int cam = 0; cam < 4; cam++) {
                    EvsFrame frame = frames[cam];
                    frame.size = CAM_BYTES;
                    frame.width = CAM_W;
                    frame.height = CAM_H;
                    frame.format = 0x56595559; // YUYV
                    frame.stride = CAM_W * 2;
                    frame.timestampNs = timestampNs;
                    handleFrame(cam, frame);
                }
                return;
            }
        }
        // 原生拆分不可用时回退 Java 逐行拆分。
        for (int cam = 0; cam < 4; cam++) {
            EvsFrame frame = frames[cam];
            if (frame == null) {
                frame = framePool.obtain(CAM_BYTES);
                if (frame == null) break;
                frames[cam] = frame;
            }
            for (int row = 0; row < CAM_H; row++) {
                map.position(base + (row * BANNER_W + cam * CAM_W) * 2);
                map.get(frame.data, row * CAM_W * 2, CAM_W * 2);
            }
            frame.size = CAM_BYTES;
            frame.width = CAM_W;
            frame.height = CAM_H;
            frame.format = 0x56595559; // YUYV
            frame.stride = CAM_W * 2;
            frame.timestampNs = timestampNs;
            handleFrame(cam, frame);
            frames[cam] = null;
        }
        for (int cam = 0; cam < 4; cam++) {
            if (frames[cam] != null) frames[cam].release();
        }
    }

    private void handleFrame(int cameraId, EvsFrame frame) {
        frameCounts[cameraId]++;
        long now = SystemClock.uptimeMillis();
        lastFrameUptime = now;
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
            if ((previewMask & (1 << cameraId)) == 0) return;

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
            // 唤醒可能正在空闲等待的转换线程。
            synchronized (convertLock) {
                convertLock.notifyAll();
            }
        } finally {
            frame.release();
        }
    }

    /** 独立转换线程：逐个机位把最新待转换帧做成 Bitmap 回调。 */
    private void convertLoop() {
        // 预览是“可丢”的，低优先级，让位给录制和 socket 读。
        android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_BACKGROUND);
        while (running) {
            boolean didWork = false;
            for (int cam = 0; cam < 4; cam++) {
                EvsFrame frame;
                synchronized (frameLocks[cam]) {
                    if (!pendingValid[cam]) continue;
                    frame = pendingFrames[cam];
                    pendingFrames[cam] = null;
                    pendingValid[cam] = false;
                }
                didWork = true;
                if ((previewMask & (1 << cam)) == 0) {
                    frame.release();
                    continue;
                }
                Bitmap bitmap = null;
                try {
                    long convertStart = System.nanoTime();
                    bitmap = convertToBitmap(cam, frame.width, frame.height,
                            frame.format, frame.stride, frame.data, frame.size);
                    previewConvertNanos += System.nanoTime() - convertStart;
                    previewFrames++;
                } finally {
                    frame.release();
                }
                Listener sink = previewListener;
                if (bitmap != null && sink != null) {
                    sink.onFrame(cam, bitmap);
                }
                long now = SystemClock.uptimeMillis();
                if (now - previewLogAt >= 10000) {
                    previewLogAt = now;
                    AppLog.i(TAG, "preview frames=" + previewFrames
                            + " avgConvert=" + (previewFrames == 0 ? 0
                            : previewConvertNanos / 1_000_000L / previewFrames)
                            + "ms");
                }
            }
            if (!didWork) {
                synchronized (convertLock) {
                    if (!running) break;
                    try {
                        // 新帧会 notify；500ms 超时兜底，避免漏唤醒后预览永久停住。
                        convertLock.wait(500);
                    } catch (InterruptedException ie) {
                        break;
                    }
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

    /**
     * 读超时 / EAGAIN 属于“当前没有帧”，不是断链。
     *
     * 不同 Android 版本的 LocalSocket 对 SO_TIMEOUT 抛的异常不一样
     * （SocketTimeoutException 或 IOException("Try again")），这里统一识别；
     * 真正的断链是 EOFException 或 "Connection refused" / "Broken pipe"。
     */
    private static boolean isIdleRead(IOException e) {
        if (e instanceof SocketTimeoutException) return true;
        String msg = e.getMessage();
        return msg != null && msg.toLowerCase().contains("try again");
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
            AppLog.e(TAG, "convert failed", t);
            return null;
        }
    }

    private Bitmap yuyvToBitmap(int cam, int width, int height, int stride,
                                byte[] data, int dataSize) {
        // 预览按 1/2 边长采样（640×400），恢复主分支的清晰度；不再用 1/4 采样。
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
                bmp565.copyPixelsFromBuffer(
                        java.nio.ByteBuffer.wrap(packed, 0, bytes));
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
