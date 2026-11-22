package com.kooo.evcam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import com.kooo.evcam.camera.CameraManagerHolder;
import com.kooo.evcam.camera.MultiCameraManager;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 直接测试车机私有 evs.render.engine 服务：
 * - 从 ImageReader 的 Surface 取 IGraphicBufferProducer binder
 * - 调用 evs.render.engine 的 START_PREVIEW_AVM (0x14)
 * - 从 ImageReader 收帧，保存首帧
 * - 停止时调用 STOP_PREVIEW_AVM (0x15)
 *
 * 这是诊断实验，不是最终录制实现。
 */
public class AvmStreamTestActivity extends Activity {

    private static final String TAG = "AvmStreamTest";
    private static final String SERVICE = "evs.render.engine";
    private static final int CODE_START_PREVIEW_AVM = 0x14;
    private static final int CODE_STOP_PREVIEW_AVM = 0x15;
    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1080;

    private TextView statusView;
    private ImageView frameView;
    private Button startButton;
    private Button stopButton;

    private ImageReader imageReader;
    private HandlerThread callbackThread;
    private Handler callbackHandler;
    private boolean started = false;
    private int frameCount = 0;
    private long firstFrameAt = 0;
    private File firstFrameFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_avm_stream_test);

        statusView = findViewById(R.id.tv_avm_status);
        frameView = findViewById(R.id.iv_avm_frame);
        startButton = findViewById(R.id.btn_avm_start);
        stopButton = findViewById(R.id.btn_avm_stop);

        startButton.setOnClickListener(v -> startPreview());
        stopButton.setOnClickListener(v -> stopPreview());

        AppLog.init(getApplicationContext());
        AppLog.i(TAG, "AvmStreamTestActivity created, service=" + SERVICE);
        if (getIntent() != null && getIntent().getBooleanExtra("auto_start", false)) {
            startButton.postDelayed(this::startPreview, 500);
        }
    }

    private void startPreview() {
        if (started) {
            return;
        }
        started = true;
        frameCount = 0;
        firstFrameAt = 0;
        firstFrameFile = null;
        frameView.setImageDrawable(null);
        statusView.setText("正在创建 ImageReader / 连接 evs.render.engine ...");
        AppLog.i(TAG, "startPreview: create ImageReader " + WIDTH + "x" + HEIGHT + " RGBA_8888");
        CameraManagerHolder holder = CameraManagerHolder.getInstance();
        MultiCameraManager manager = holder.getCameraManager();
        AppLog.i(TAG, "MultiCameraManager=" + (manager == null ? "null" : "present")
                + ", connected=" + (manager == null ? -1 : manager.getConnectedCameraCount()));

        callbackThread = new HandlerThread("AvmStreamCallback");
        callbackThread.start();
        callbackHandler = new Handler(callbackThread.getLooper());

        imageReader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4);
        imageReader.setOnImageAvailableListener(this::onImageAvailable, callbackHandler);

        Surface surface = imageReader.getSurface();
        IBinderHolder holderBinder = getProducerBinder(surface);
        if (holderBinder.binder == null) {
            statusView.setText("失败：无法从 Surface 取到 producer binder\n" + holderBinder.error);
            AppLog.e(TAG, "getProducerBinder failed: " + holderBinder.error);
            cleanup();
            return;
        }
        AppLog.i(TAG, "producer binder = " + holderBinder.binder + ", surfaceName=" + holderBinder.surfaceName);

        try {
            IBinder service = null;
            boolean startedOk = false;
            Throwable lastError = null;
            for (int attempt = 0; attempt < 20 && !startedOk; attempt++) {
                try {
                    service = getServiceBinder(SERVICE);
                    AppLog.i(TAG, "service binder attempt " + attempt + " = " + service);
                    if (service == null) {
                        Thread.sleep(500);
                        continue;
                    }
                    Parcel data = Parcel.obtain();
                    Parcel reply = Parcel.obtain();
                    try {
                        data.writeInterfaceToken(SERVICE);
                        data.writeStrongBinder(holderBinder.binder);
                        boolean ok = service.transact(CODE_START_PREVIEW_AVM, data, reply, 0);
                        reply.readException();
                        startedOk = true;
                        AppLog.i(TAG, "START_PREVIEW_AVM transact ok=" + ok
                                + " attempt=" + attempt
                                + ", replySize=" + reply.dataSize());
                    } finally {
                        data.recycle();
                        reply.recycle();
                    }
                } catch (Throwable t) {
                    lastError = t;
                    AppLog.w(TAG, "START_PREVIEW_AVM attempt " + attempt + " failed: " + t);
                    // evs.render.engine 可能在启动预览时被 evsapp 重启，等服务重新注册后重试。
                    Thread.sleep(1000);
                }
            }

            if (!startedOk) {
                statusView.setText("START_PREVIEW_AVM 失败:\n" + lastError);
                AppLog.e(TAG, "START_PREVIEW_AVM failed after retries", lastError);
                cleanup();
                return;
            }

            statusView.setText("START_PREVIEW_AVM 已发送，等待帧...\n"
                    + "service=" + SERVICE + "\nproducer=" + holderBinder.binder);
        } catch (Throwable t) {
            AppLog.e(TAG, "START_PREVIEW_AVM failed", t);
            statusView.setText("START_PREVIEW_AVM 失败:\n" + android.util.Log.getStackTraceString(t));
            cleanup();
        }
    }

    private void stopPreview() {
        AppLog.i(TAG, "stopPreview");
        try {
            IBinder service = getServiceBinder(SERVICE);
            if (service != null) {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(SERVICE);
                    boolean ok = service.transact(CODE_STOP_PREVIEW_AVM, data, reply, 0);
                    reply.readException();
                    AppLog.i(TAG, "STOP_PREVIEW_AVM transact ok=" + ok);
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "STOP_PREVIEW_AVM failed", t);
        }
        cleanup();
        statusView.setText("已停止，收到帧数=" + frameCount);
    }

    private void cleanup() {
        started = false;
        try {
            if (imageReader != null) {
                imageReader.setOnImageAvailableListener(null, null);
                imageReader.close();
            }
        } catch (Exception ignored) {
        }
        imageReader = null;
        try {
            if (callbackThread != null) {
                callbackThread.quitSafely();
            }
        } catch (Exception ignored) {
        }
        callbackThread = null;
        callbackHandler = null;
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            frameCount++;
            firstFrameAt = firstFrameAt == 0 ? System.currentTimeMillis() : firstFrameAt;
            if (frameCount <= 3 || frameCount % 30 == 0) {
                AppLog.i(TAG, "FRAME #" + frameCount
                        + " size=" + image.getWidth() + "x" + image.getHeight()
                        + " format=" + image.getFormat()
                        + " ts=" + image.getTimestamp());
            }
            if (frameCount == 1) {
                saveFirstFrame(image);
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "onImageAvailable failed", t);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private void saveFirstFrame(Image image) {
        try {
            int width = image.getWidth();
            int height = image.getHeight();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * width;

            Bitmap bitmap = Bitmap.createBitmap(width + rowPadding / pixelStride, height,
                    Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            Bitmap cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height);

            File dir = new File(getExternalFilesDir(null), "avm_frames");
            dir.mkdirs();
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            firstFrameFile = new File(dir, "avm_first_" + ts + ".jpg");
            try (FileOutputStream out = new FileOutputStream(firstFrameFile)) {
                cropped.compress(Bitmap.CompressFormat.JPEG, 90, out);
            }
            AppLog.i(TAG, "FIRST_FRAME saved: " + firstFrameFile.getAbsolutePath()
                    + ", " + width + "x" + height);
            final Bitmap preview = cropped;
            runOnUiThread(() -> {
                frameView.setImageBitmap(preview);
                statusView.setText("收到首帧！帧数=" + frameCount
                        + "\n已保存: " + firstFrameFile.getAbsolutePath()
                        + "\nservice=" + SERVICE);
            });
        } catch (Throwable t) {
            AppLog.e(TAG, "saveFirstFrame failed", t);
        }
    }

    // ==================== binder helpers ====================

    private static class IBinderHolder {
        android.os.IBinder binder;
        String surfaceName;
        String error;
    }

    /**
     * 从 Surface 的 Parcel 表示中取出 IGraphicBufferProducer binder。
     * Surface.writeToParcel 先写 name(String) + singleBuffered(int)，native 再写 producer binder。
     */
    private static IBinderHolder getProducerBinder(Surface surface) {
        IBinderHolder result = new IBinderHolder();
        Parcel parcel = Parcel.obtain();
        try {
            result.surfaceName = "valid=" + surface.isValid();
            surface.writeToParcel(parcel, 0);
            int size = parcel.dataSize();
            AppLog.i(TAG, "Surface parcel size=" + size);
            parcel.setDataPosition(0);
            result.surfaceName = parcel.readString();
            int pos1 = parcel.dataPosition();
            int singleBuffered = parcel.readInt();
            int pos2 = parcel.dataPosition();
            // 这个 ROM 的 Surface parcel 在 name/int 之后还有一个 4 字节字段，
            // 真正的 IGraphicBufferProducer binder 位于偏移 12。
            parcel.setDataPosition(12);
            result.binder = parcel.readStrongBinder();
            int pos3 = parcel.dataPosition();
            AppLog.i(TAG, "parcel read: name=" + result.surfaceName
                    + ", pos1=" + pos1 + ", single=" + singleBuffered + ", pos2=" + pos2
                    + ", binder=" + result.binder + ", pos3=" + pos3);
            if (result.binder == null) {
                for (int pos : new int[]{0, 4, 8, 12, 16, 20, 24}) {
                    try {
                        parcel.setDataPosition(pos);
                        IBinder candidate = parcel.readStrongBinder();
                        AppLog.i(TAG, "candidate binder at " + pos + " = " + candidate);
                    } catch (Throwable ignored) {
                    }
                }
                result.error = "readStrongBinder returned null (name=" + result.surfaceName
                        + ", single=" + singleBuffered + ", size=" + size + ")";
            }
        } catch (Throwable t) {
            result.error = android.util.Log.getStackTraceString(t);
        } finally {
            parcel.recycle();
        }
        return result;
    }

    private static android.os.IBinder getServiceBinder(String name) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        return (android.os.IBinder) getService.invoke(null, name);
    }

    @Override
    protected void onDestroy() {
        try {
            if (started) {
                stopPreview();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
