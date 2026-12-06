package com.kooo.evcam;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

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

    // 2026-11-14 实车确认：cam1/2 左右正确，cam0/3 前后相反。
    // 因此 cam0=后、cam3=前。
    private static final String[] POSITIONS = {"back", "right", "left", "front"};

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
    private long segmentStartAt = 0;
    private String currentTimestamp;
    private String startReason = "initial";

    private final Runnable rotateRunnable = this::rotateSegment;

    public EvsRecordingManager(Context context) {
        this.context = context.getApplicationContext();
        this.appConfig = new AppConfig(context);
        this.storageCleanup = new StorageCleanupManager(context);
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void start(EvsRawClient rawClient) {
        start(rawClient, "unspecified");
    }

    public synchronized void start(EvsRawClient rawClient, String reason) {
        if (running) return;
        client = rawClient;
        running = true;
        startReason = reason;
        recordersStarted = false;
        startingRecorders = false;
        if (client != null) {
            client.setRawListener(this::onRawFrame);
        }
        // GPS/速度水印：只在开关开启时拉定位；失败静默，退回单行水印。
        if (appConfig.isGpsWatermarkEnabled()) {
            GpsWatermarkProvider.start(context);
        } else {
            GpsWatermarkProvider.stop();
        }
        AppLog.i(TAG, "EVS recording armed, reason=" + reason + ", waiting for frames");
    }

    public synchronized void stop() {
        running = false;
        if (client != null) {
            client.setRawListener(null);
            client = null;
        }
        handler.removeCallbacks(rotateRunnable);
        stopRecorders();
        GpsWatermarkProvider.stop();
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
            // 防御：任何残留 recorder 先停掉并封片，避免新段开始后旧 .tmp 变成孤儿。
            stopRecorders();
            long previousSegmentMs = segmentStartAt > 0
                    ? System.currentTimeMillis() - segmentStartAt : 0;
            currentTimestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            for (int cam = 0; cam < 4; cam++) {
                if (!running) {
                    stopRecorders();
                    return;
                }
                EvsVideoRecorder recorder = new EvsVideoRecorder(
                        context, POSITIONS[cam], CAM_WIDTH, CAM_HEIGHT);
                recorder.start(currentTimestamp);
                recorders[cam] = recorder;
            }
            if (!running) {
                stopRecorders();
                return;
            }
            recordersStarted = true;
            segmentStartAt = System.currentTimeMillis();
            long duration = appConfig.getSegmentDurationMs();
            handler.removeCallbacks(rotateRunnable);
            handler.postDelayed(rotateRunnable, duration);
            AppLog.i(TAG, "EVS recorders started, segment=" + currentTimestamp
                    + " reason=" + startReason
                    + " durationMs=" + duration
                    + " previousSegmentMs=" + previousSegmentMs);
        } catch (Throwable t) {
            AppLog.e(TAG, "startRecorders failed", t);
            stopRecorders();
        } finally {
            startingRecorders = false;
        }
    }

    private void rotateSegment() {
        if (!running) return;
        currentTimestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        for (EvsVideoRecorder recorder : recorders) {
            if (recorder != null) {
                recorder.rotate(currentTimestamp);
            }
        }
        long elapsedMs = segmentStartAt > 0
                ? System.currentTimeMillis() - segmentStartAt : -1;
        AppLog.i(TAG, "EVS segment rotate -> " + currentTimestamp
                + " elapsedMs=" + elapsedMs
                + " configuredMs=" + appConfig.getSegmentDurationMs());

        // 复用同一个存储清理实例，按整段删除；显式保护当前正在写的段。
        try {
            storageCleanup.cleanupNow(currentTimestamp);
        } catch (Throwable t) {
            AppLog.w(TAG, "cleanupNow failed: " + t.getMessage());
        }

        long duration = appConfig.getSegmentDurationMs();
        handler.removeCallbacks(rotateRunnable);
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
        segmentStartAt = 0;
    }
}
