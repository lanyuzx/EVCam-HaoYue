package com.kooo.evcam;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 四路 EVS 录制总控。
 *
 * - 复用 {@link EvsRawClient} 的原始帧通道
 * - 每路一个 {@link EvsVideoRecorder}，输出 EVCam 标准命名：
 *   yyyyMMdd_HHmmss_front/right/left/back.mp4
 * - 分段时长取 AppConfig，和 EVCam 现有录制设置一致
 * - 分段切换时调用 {@link StorageCleanupManager}，复用现有存储清理
 */
public class EvsRecordingManager {

    private static final String TAG = "EvsRecordingManager";

    private static final int CAM_WIDTH = 1280;
    private static final int CAM_HEIGHT = 800;

    // 2026-11-26 实车校准（VX11-A5）：前→右、后→前、右→后（左不变）。
    // 因此 cam0=前、cam1=后、cam2=左、cam3=右。
    private static final String[] POSITIONS = {"front", "back", "left", "right"};

    private final Context context;
    private final AppConfig appConfig;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final EvsVideoRecorder[] recorders = new EvsVideoRecorder[4];
    /** 复用同一个清理实例，避免每分钟 new 一个（还带 Handler）。 */
    private final StorageCleanupManager storageCleanup;

    private EvsRawClient client;
    private volatile boolean running = false;
    private volatile boolean recordersStarted = false;
    private volatile boolean startingRecorders = false;
    private volatile long lastInitAttemptAt = 0;
    private volatile String storageIssue;
    private File segmentDirectory;
    private final java.util.concurrent.atomic.AtomicInteger sessionVersion =
            new java.util.concurrent.atomic.AtomicInteger();

    private final Runnable rotateRunnable = this::rotateSegment;

    public EvsRecordingManager(Context context) {
        this.context = context.getApplicationContext();
        this.appConfig = new AppConfig(context);
        this.storageCleanup = new StorageCleanupManager(context);
    }

    public boolean isRunning() {
        return running;
    }

    String getRecordingIssue() {
        String issue = storageIssue;
        if (issue != null || !recordersStarted) return issue;
        int active = 0;
        for (EvsVideoRecorder recorder : recorders) {
            if (recorder != null && recorder.isRecording()) active++;
        }
        return active == recorders.length ? null : "录像异常：" + active + "/4 路正在写入";
    }

    public synchronized void start(EvsRawClient rawClient) {
        if (running) return;
        client = rawClient;
        sessionVersion.incrementAndGet();
        running = true;
        recordersStarted = false;
        startingRecorders = false;
        storageIssue = null;
        if (client != null) {
            client.setRawListener(this::onRawFrame);
        }
        AppLog.i(TAG, "EVS recording armed, waiting for frames");
    }

    public synchronized void stop() {
        sessionVersion.incrementAndGet();
        running = false;
        if (client != null) {
            client.setRawListener(null);
            client = null;
        }
        handler.removeCallbacks(rotateRunnable);
        stopRecorders();
        AppLog.i(TAG, "EVS recording stopped");
    }

    private void onRawFrame(int cameraId, EvsFrame frame) {
        if (!running) return;
        // 首帧初始化 4 个 MediaCodec 很慢，不能占住 socket 读线程，
        // 否则 daemon 的 200ms 发送超时会把客户端踢掉。放到独立线程做。
        if (!recordersStarted && !startingRecorders
                && android.os.SystemClock.uptimeMillis() - lastInitAttemptAt > 10_000) {
            synchronized (this) {
                if (!recordersStarted && !startingRecorders) {
                    startingRecorders = true;
                    lastInitAttemptAt = android.os.SystemClock.uptimeMillis();
                    new Thread(this::startRecorders, "EvsRecInit").start();
                }
            }
        }
        if (cameraId < 0 || cameraId >= 4) return;
        EvsVideoRecorder recorder = recorders[cameraId];
        if (recorder != null) {
            recorder.pushFrame(frame);
        }
    }

    /** 与 stop() 共用同一个锁，避免初始化到一半被 stop 后仍有 recorder 存活。 */
    private synchronized void startRecorders() {
        try {
            if (!running) return;
            for (int cam = 0; cam < 4; cam++) {
                if (!running) {
                    stopRecorders();
                    return;
                }
                EvsVideoRecorder recorder = new EvsVideoRecorder(
                        context, POSITIONS[cam], CAM_WIDTH, CAM_HEIGHT);
                recorder.start();
                recorders[cam] = recorder;
            }
            if (!running) {
                stopRecorders();
                return;
            }
            recordersStarted = true;
            EvsVideoRecorder session = recorders[0];
            handler.post(() -> prepareSegment(session));
        } catch (Throwable t) {
            AppLog.e(TAG, "startRecorders failed", t);
            stopRecorders();
        } finally {
            startingRecorders = false;
        }
    }

    private synchronized void rotateSegment() {
        if (!running || !recordersStarted) return;
        int version = sessionVersion.get();
        EvsVideoRecorder session = recorders[0];
        AtomicInteger remaining = new AtomicInteger(recorders.length);
        Runnable finished = () -> {
            if (remaining.decrementAndGet() == 0) {
                handler.post(() -> {
                    if (sessionVersion.get() == version) prepareSegment(session);
                });
            }
        };
        for (EvsVideoRecorder recorder : recorders) {
            recorder.finishSegment(finished);
        }
    }

    private synchronized void prepareSegment(EvsVideoRecorder session) {
        if (!running || recorders[0] != session) return;
        int version = sessionVersion.get();
        long duration = appConfig.getSegmentDurationMs();
        int quality = appConfig.getEvsQuality();
        boolean useUsb = appConfig.isUsingExternalSdCard();
        long segmentBytes = (long) EvsVideoRecorder.bitrateForQuality(quality)
                * recorders.length * duration / 8_000L;
        // 为码率浮动、MP4 封装及少量并发写入预留空间。
        long requiredBytes = segmentBytes + segmentBytes / 10 + 32L * 1024 * 1024;
        File previousDirectory = segmentDirectory;
        storageCleanup.prepareEvsSegment(useUsb, previousDirectory, requiredBytes,
                (directory, error) -> {
                    handler.post(() -> {
                        if (sessionVersion.get() != version) return;
                        if (appConfig.isUsingExternalSdCard() != useUsb
                                || appConfig.getEvsQuality() != quality
                                || appConfig.getSegmentDurationMs() != duration) {
                            prepareSegment(session);
                            return;
                        }
                        beginSegment(session, directory, error, quality, duration);
                    });
                });
    }

    private synchronized void beginSegment(EvsVideoRecorder session, File directory,
                                           String error, int quality, long duration) {
        if (!running || recorders[0] != session) return;
        int version = sessionVersion.get();
        handler.removeCallbacks(rotateRunnable);
        storageIssue = error;
        if (error != null) {
            AppLog.w(TAG, error);
            handler.postDelayed(rotateRunnable, 15_000L);
            return;
        }
        segmentDirectory = directory;
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        for (EvsVideoRecorder recorder : recorders) {
            recorder.beginSegment(timestamp, directory, quality, duration, version);
        }
        handler.postDelayed(rotateRunnable, duration);
    }

    private void stopRecorders() {
        for (int i = 0; i < recorders.length; i++) {
            EvsVideoRecorder recorder = recorders[i];
            if (recorder != null) {
                recorder.stop();
                recorders[i] = null;
            }
        }
        recordersStarted = false;
        segmentDirectory = null;
    }
}
