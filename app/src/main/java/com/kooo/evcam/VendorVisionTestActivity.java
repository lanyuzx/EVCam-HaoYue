package com.kooo.evcam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 原始四路 EVS 测试：连接 root hook（libevs_hook.so）在 evsrenderengine 里
 * 创建的 @evcam_evs socket，读取 BufferDesc 原始帧。
 *
 * 协议（小端，40 字节头）:
 *   magic=0x45564331, camera_id, width, height, format, stride, size, flags,
 *   timestamp_ns, 再跟 size 字节数据。
 *   size=0 表示只有元数据（通常是 mmap 失败），flags bit0=1。
 */
public class VendorVisionTestActivity extends Activity {

    private static final String TAG = "VendorVisionTest";
    /** 23 款：AVM hook 的采集端是 @evcam_avm；其他机型是 @evcam_evs。 */
    private String socketName() {
        return AppConfig.isAvmHookDevice()
                ? CarProfileStore.effectiveAvmSocket(this)
                : "evcam_evs";
    }
    private static final int HEADER_SIZE = 40;
    private static final int MAGIC = 0x45564331;
    private static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PREVIEW_PER_CAMERA = 100000;

    /** 预览转换限频：每机位最快 5fps（远超实时感需求，且不再阻塞读线程）。 */
    private static final long PREVIEW_INTERVAL_MS = 200;
    /** saveRaw 异步写盘，单线程队列，与 socket 读线程解耦。 */
    private final java.util.concurrent.ExecutorService saveExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final long[] lastPreviewAt = new long[4];

    private TextView statusView;
    private final ImageView[] frameViews = new ImageView[4];
    private Button connectButton;
    private Button stopButton;

    private volatile LocalSocket socket;
    private volatile boolean running = false;
    private volatile boolean connecting = false;
    private volatile int generation = 0;
    private Thread readThread;

    private int frameCount = 0;
    private final int[] cameraFrames = new int[4];
    private final int[] metaFrames = new int[4];
    private final int[] previewFrames = new int[4];
    private final boolean[] savedRaw = new boolean[4];
    private long connectedAt = 0;
    private String lastError = "";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_vendor_vision_test);

        statusView = findViewById(R.id.tv_evs_status);
        frameViews[0] = findViewById(R.id.iv_evs_cam0);
        frameViews[1] = findViewById(R.id.iv_evs_cam1);
        frameViews[2] = findViewById(R.id.iv_evs_cam2);
        frameViews[3] = findViewById(R.id.iv_evs_cam3);
        connectButton = findViewById(R.id.btn_evs_connect);
        stopButton = findViewById(R.id.btn_evs_stop);

        connectButton.setOnClickListener(v -> restart());
        stopButton.setOnClickListener(v -> stop());

        AppLog.init(getApplicationContext());
        AppLog.i(TAG, "VendorVisionTestActivity created");
        start();
    }

    private void start() {
        if (running) return;
        running = true;
        generation++;
        resetCounters();
        connectLoop(generation);
    }

    private void restart() {
        stop();
        mainHandler.postDelayed(this::start, 300);
    }

    private void resetCounters() {
        frameCount = 0;
        for (int i = 0; i < 4; i++) {
            cameraFrames[i] = 0;
            metaFrames[i] = 0;
            previewFrames[i] = 0;
            savedRaw[i] = false;
            frameViews[i].setImageDrawable(null);
        }
        connectedAt = 0;
        lastError = "";
    }

    /** 自动重连：hook 进程比 App 晚启动、或 evsrenderengine 重启都能恢复。 */
    private void connectLoop(int gen) {
        if (!running || connecting || gen != generation) return;
        connecting = true;
        final String name = socketName();
        updateStatus("连接 @" + name + " ...");

        readThread = new Thread(() -> {
            LocalSocket local = null;
            try {
                local = new LocalSocket();
                local.connect(new LocalSocketAddress(name,
                        LocalSocketAddress.Namespace.ABSTRACT));
                socket = local;
                connectedAt = System.currentTimeMillis();
                AppLog.i(TAG, "connected to @" + name);
                mainHandler.post(() -> updateStatus("已连接，等待原始帧..."));

                DataInputStream dis = new DataInputStream(local.getInputStream());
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
                    int flags = hb.getInt();
                    long timestamp = hb.getLong();

                    if (cameraId < 0 || cameraId > 3) {
                        throw new IOException("bad camera id " + cameraId);
                    }
                    if (size < 0 || size > MAX_FRAME_BYTES) {
                        throw new IOException("bad frame size " + size);
                    }

                    byte[] data = null;
                    if (size > 0) {
                        data = new byte[size];
                        dis.readFully(data);
                    }

                    handleFrame(cameraId, width, height, format, stride, size,
                            flags, timestamp, data);
                }
            } catch (EOFException eof) {
                AppLog.w(TAG, "socket closed by hook");
            } catch (Throwable t) {
                lastError = String.valueOf(t);
                AppLog.e(TAG, "read loop failed", t);
                mainHandler.post(() -> updateStatus("等待 hook 启动...\n" + t));
            } finally {
                closeSocket(local);
                socket = null;
                connecting = false;
                if (running && gen == generation) {
                    mainHandler.postDelayed(() -> connectLoop(gen), 2000);
                }
            }
        }, "VendorVisionReader");
        readThread.start();
    }

    private void handleFrame(int cameraId, int width, int height, int format,
                             int stride, int size, int flags, long timestamp,
                             byte[] data) {
        frameCount++;
        cameraFrames[cameraId]++;

        if (size == 0) {
            metaFrames[cameraId]++;
            if (frameCount <= 8 || metaFrames[cameraId] <= 2) {
                mainHandler.post(() -> updateStatus(
                        "收到元数据（无像素数据）cam=" + cameraId
                                + " " + width + "x" + height
                                + " fmt=" + format + " stride=" + stride
                                + " flags=" + flags));
            }
            return;
        }

        // 与预览同步：显示过的帧都落盘，便于与 hook 端 fdump 逐帧对照。
        // 落盘是 FUSE 外存 IO，耗时百毫秒级，放后台线程避免拖住读循环。
        saveExecutor.execute(() -> saveRaw(cameraId, width, height, format,
                stride, data));

        // Java 逐像素转换较慢：按 200ms/机位 节流，并且只解码到显示尺寸，
        // 避免 1280x800 全尺寸 ARGB 每帧分配几十 MB 导致 OOM / 卡死。
        long now = SystemClock.uptimeMillis();
        if (now - lastPreviewAt[cameraId] >= PREVIEW_INTERVAL_MS) {
            lastPreviewAt[cameraId] = now;
            previewFrames[cameraId]++;
            long t0 = SystemClock.uptimeMillis();
            int targetW = 640;
            Bitmap bitmap = convertToBitmap(width, height, format, stride,
                    data, targetW);
            if (bitmap != null && frameCount % 30 == 0) {
                AppLog.i(TAG, "convert cam=" + cameraId + " ms="
                        + (SystemClock.uptimeMillis() - t0));
            }
            if (bitmap != null) {
                final int cam = cameraId;
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed() || !running) {
                        bitmap.recycle();
                        return;
                    }
                    frameViews[cam].setImageBitmap(bitmap);
                    // 有画面后去掉“等待”提示，避免盖住状态信息。
                    if (previewFrames[cam] == 1 && statusView != null) {
                        updateStatus("原始画面出流中  cam0/1/2/3="
                                + cameraFrames[0] + "/" + cameraFrames[1] + "/"
                                + cameraFrames[2] + "/" + cameraFrames[3]);
                    }
                });
            }
        }

        if (frameCount <= 12 || frameCount % 20 == 0) {
            mainHandler.post(() -> updateStatus(
                    "已连接 " + elapsedSeconds() + "s  总帧=" + frameCount
                            + "\ncam0/1/2/3=" + cameraFrames[0] + "/"
                            + cameraFrames[1] + "/" + cameraFrames[2] + "/"
                            + cameraFrames[3]
                            + "  元数据=" + metaFrames[0] + "/" + metaFrames[1]
                            + "/" + metaFrames[2] + "/" + metaFrames[3]
                            + "\n最后一帧: cam=" + cameraId + " " + width + "x"
                            + height + " fmt=" + format + "(" + formatName(format)
                            + ") stride=" + stride + " size=" + size
                            + "\nts=" + timestamp));
        }
    }

    private String elapsedSeconds() {
        if (connectedAt == 0) return "0";
        return String.valueOf((System.currentTimeMillis() - connectedAt) / 1000);
    }

    private void updateStatus(String text) {
        statusView.setText(text);
    }

    private void stop() {
        running = false;
        generation++;
        closeSocket(socket);
        socket = null;
        if (readThread != null) {
            readThread.interrupt();
            readThread = null;
        }
        connecting = false;
        updateStatus("已停止，收到帧数=" + frameCount
                + "\ncam0/1/2/3=" + cameraFrames[0] + "/" + cameraFrames[1]
                + "/" + cameraFrames[2] + "/" + cameraFrames[3]);
    }

    private void closeSocket(LocalSocket s) {
        try {
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
    }

    private void saveRaw(int cameraId, int width, int height, int format,
                         int stride, byte[] data) {
        try {
            File dir = new File(getExternalFilesDir(null), "vendor_frames");
            if (!dir.exists() && !dir.mkdirs()) {
                AppLog.w(TAG, "mkdirs failed: " + dir);
                return;
            }
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            File file = new File(dir, "cam" + cameraId + "_" + ts + "_"
                    + width + "x" + height + "_fmt" + format + "_stride"
                    + stride + ".raw");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }
            AppLog.i(TAG, "saved " + file.getAbsolutePath() + " size="
                    + data.length + " stride=" + stride);
        } catch (Throwable t) {
            AppLog.e(TAG, "saveRaw failed", t);
        }
    }

    private static String formatName(int format) {
        switch (format) {
            case 1:
                return "RGBA_8888";
            case 2:
                return "RGBX_8888";
            case 5:
                return "BGRA_8888";
            case 17:
                return "NV21";
            case 35:
                return "YCbCr_420_888";
            case 0x32315659:
                return "YV12";
            case 0x3231564E:
                return "NV12";
            case 0x56595559:
                return "YUYV";
            default:
                return "0x" + Integer.toHexString(format);
        }
    }

    private static Bitmap convertToBitmap(int width, int height, int format,
                                          int stride, byte[] data, int targetWidth) {
        try {
            if (width <= 0 || height <= 0 || stride <= 0) return null;
            if ((long) stride * height > data.length + 64L) {
                // YUYV 的 stride 可能是字节数也可能是像素数，按字节再校验一次。
                if ((long) stride * height / 2 > data.length + 64L) return null;
            }
            if (format == 0x56595559) {
                return yuyvToBitmap(width, height, stride, data, targetWidth);
            }
            if (format == 1 || format == 2) {
                return rgbaToBitmap(width, height, stride, data, false, targetWidth);
            }
            if (format == 5) {
                return rgbaToBitmap(width, height, stride, data, true, targetWidth);
            }
            if (format == 17) {
                return yuv420ToBitmap(width, height, stride, data, true);
            }
            if (format == 0x32315659) {
                return yuv420ToBitmap(width, height, stride, data, false);
            }
            if (format == 35 || format == 0x3231564E) {
                return yuv420ToBitmap(width, height, stride, data, false);
            }
            return yPlaneToBitmap(width, height, stride, data);
        } catch (Throwable t) {
            AppLog.e(TAG, "convertToBitmap failed format=" + format, t);
            return null;
        }
    }

    private static Bitmap rgbaToBitmap(int width, int height, int stride,
                                       byte[] data, boolean bgra, int targetWidth) {
        int step = Math.max(1, width / Math.max(1, targetWidth));
        int ow = width / step;
        int oh = height / step;
        int[] pixels = new int[ow * oh];
        for (int oy = 0; oy < oh; oy++) {
            int y = oy * step;
            int row = y * stride;
            for (int ox = 0; ox < ow; ox++) {
                int o = row + ox * step * 4;
                if (o + 3 >= data.length) break;
                int c0 = data[o] & 0xff;
                int c1 = data[o + 1] & 0xff;
                int c2 = data[o + 2] & 0xff;
                int r = bgra ? c2 : c0;
                int b = bgra ? c0 : c2;
                pixels[oy * ow + ox] = 0xff000000 | (r << 16) | (c1 << 8) | b;
            }
        }
        return Bitmap.createBitmap(pixels, ow, oh, Bitmap.Config.ARGB_8888);
    }

    private static Bitmap yuyvToBitmap(int width, int height, int stride,
                                       byte[] data, int targetWidth) {
        int step = Math.max(2, width / Math.max(1, targetWidth));
        step += step & 1; // 保持偶数，YUYV 宏像素对齐
        int ow = Math.max(2, width / step);
        int oh = Math.max(1, height / step);
        int rowBytes = stride >= width * 2 ? stride : width * 2;
        int[] pixels = new int[ow * oh];
        for (int oy = 0; oy < oh; oy++) {
            int y = oy * step;
            int row = y * rowBytes;
            for (int ox = 0; ox < ow; ox += 2) {
                int o = row + ox * step * 2;
                if (o + 3 >= data.length) break;
                int y0 = data[o] & 0xff;
                int u = (data[o + 1] & 0xff) - 128;
                int y1 = data[o + 2] & 0xff;
                int v = (data[o + 3] & 0xff) - 128;
                pixels[oy * ow + ox] = yuvToArgb(y0, u, v);
                if (ox + 1 < ow) {
                    pixels[oy * ow + ox + 1] = yuvToArgb(y1, u, v);
                }
            }
        }
        return Bitmap.createBitmap(pixels, ow, oh, Bitmap.Config.ARGB_8888);
    }

    /** NV21: VU interleaved; otherwise U V. */
    private static Bitmap yuv420ToBitmap(int width, int height, int stride,
                                         byte[] data, boolean nv21) {
        int[] pixels = new int[width * height];
        int uvBase = stride * height;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int yIndex = y * stride + x;
                if (yIndex >= data.length) break;
                int yv = data[yIndex] & 0xff;
                int uvIndex = uvBase + (y / 2) * stride + (x / 2) * 2;
                int u = 0;
                int v = 0;
                if (uvIndex + 1 < data.length) {
                    if (nv21) {
                        v = (data[uvIndex] & 0xff) - 128;
                        u = (data[uvIndex + 1] & 0xff) - 128;
                    } else {
                        u = (data[uvIndex] & 0xff) - 128;
                        v = (data[uvIndex + 1] & 0xff) - 128;
                    }
                }
                pixels[y * width + x] = yuvToArgb(yv, u, v);
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    /** 未知格式先按 Y 平面显示，至少能确认是不是相机画面。 */
    private static Bitmap yPlaneToBitmap(int width, int height, int stride,
                                         byte[] data) {
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * stride + x;
                if (i >= data.length) break;
                int v = data[i] & 0xff;
                pixels[y * width + x] = 0xff000000 | (v << 16) | (v << 8) | v;
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    private static int yuvToArgb(int y, int u, int v) {
        int r = (int) (y + 1.402f * v);
        int g = (int) (y - 0.344136f * u - 0.714136f * v);
        int b = (int) (y + 1.772f * u);
        r = Math.max(0, Math.min(255, r));
        g = Math.max(0, Math.min(255, g));
        b = Math.max(0, Math.min(255, b));
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }

    @Override
    protected void onDestroy() {
        stop();
        super.onDestroy();
    }
}
