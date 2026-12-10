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

    /** 单写者：只认帧源仲裁器的输出，切链路不需要 stop/start 编码器。 */
    private EvsFrameSource source;
    /** 旧路径（无仲裁器）直接使用的单一客户端。 */
    private EvsRawClient directClient;
    private volatile boolean running = false;
    private volatile boolean recordersStarted = false;
    private volatile boolean startingRecorders = false;
    /** 需要录制的机位位图（bit0=后、bit1=右、bit2=左、bit3=前）。 */
    private volatile int recordMask = 0xF;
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

    /** 当前分段的时间戳（yyyyMMdd_HHmmss）；未开录返回 null。 */
    public String getCurrentTimestamp() {
        return currentTimestamp;
    }

    /** 四路编码器是否已经真正启动（首帧之后）。 */
    public boolean isRecordersStarted() {
        return recordersStarted;
    }

    /** 当前分段已运行时长；未开录返回 -1。 */
    public long getSegmentElapsedMs() {
        long start = segmentStartAt;
        return start > 0 ? System.currentTimeMillis() - start : -1;
    }

    public synchronized void start(EvsFrameSource frameSource) {
        start(frameSource, "unspecified");
    }

    public synchronized void start(EvsFrameSource frameSource, String reason) {
        if (!beginStart(reason)) return;
        source = frameSource;
        if (source != null) source.setOutput(this::onRawFrame);
        AppLog.i(TAG, "EVS recording armed (source), reason=" + reason);
    }

    /**
     * 旧路径入口（实验开关关闭时 360 优先）：直接挂单一客户端。
     * 只保留给 {@link #start(EvsFrameSource, String)} 尚未覆盖的兼容分支，
     * 共存路径必须走帧源仲裁，不能直接拿客户端。
     */
    public synchronized void start(EvsRawClient rawClient, String reason) {
        if (!beginStart(reason)) return;
        directClient = rawClient;
        if (directClient != null) directClient.setRawListener(this::onRawFrame);
        AppLog.i(TAG, "EVS recording armed (legacy), reason=" + reason);
    }

    private boolean beginStart(String reason) {
        if (running) return false;
        running = true;
        startReason = reason;
        recordersStarted = false;
        startingRecorders = false;
        // 勾选机位 = 预览机位 = 录像机位；未勾选的路不建编码器，直接省性能。
        recordMask = normalizeMask(appConfig.getHookPreviewMask());
        // GPS/速度水印：只在开关开启时拉定位；失败静默，退回单行水印。
        if (appConfig.isGpsWatermarkEnabled()) {
            GpsWatermarkProvider.start(context);
        } else {
            GpsWatermarkProvider.stop();
        }
        return true;
    }

    /**
     * 运行中切换帧源：只换 listener，不停编码器、不封段、不动轮转。
     *
     * 依据：{@link #start(EvsFrameSource, String)} 在 running 时直接 return，
     * 而 {@link #stop()} 会封片 —— 所以切源绝不能走 stop()+start()。
     */
    public synchronized void attachSource(EvsFrameSource next, String reason) {
        if (next == source) return;
        if (source != null) source.setOutput(null);
        if (directClient != null) {
            directClient.setRawListener(null);
            directClient = null;
        }
        source = next;
        if (next != null) next.setOutput(this::onRawFrame);
        AppLog.i(TAG, "EVS source attached, reason=" + reason
                + " running=" + running + " recorders=" + recordersStarted);
    }

    public synchronized void stop() {
        running = false;
        if (source != null) {
            source.setOutput(null);
            source = null;
        }
        if (directClient != null) {
            directClient.setRawListener(null);
            directClient = null;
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
            // 以最新勾选为准：未勾选的路不建编码器，省 CPU/存储。
            recordMask = normalizeMask(appConfig.getHookPreviewMask());
            long previousSegmentMs = segmentStartAt > 0
                    ? System.currentTimeMillis() - segmentStartAt : 0;
            currentTimestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date());
            for (int cam = 0; cam < 4; cam++) {
                if (!running) {
                    stopRecorders();
                    return;
                }
                if ((recordMask & (1 << cam)) == 0) {
                    // 未勾选：不启动该路编码器，RawListener 来的帧直接丢弃。
                    continue;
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
                    + " recordMask=0x" + Integer.toHexString(recordMask)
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
        // T02-F1：轮转后必须重置计时基准，否则下一段 elapsedMs 会累加。
        segmentStartAt = System.currentTimeMillis();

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

    /**
     * 运行中切换录像机位：新勾选的路立即开始录，取消勾选的路先封片再停。
     * 设置页在主线程调用，停录/封片可能等 1.5s，统一放到后台线程，避免卡 UI。
     */
    public void setRecordMask(int mask) {
        int m = normalizeMask(mask);
        if (m == recordMask) return;
        recordMask = m;
        if (!running) return;
        new Thread(() -> applyRecordMask(), "EvsRecMask").start();
    }

    /** 反复读取 recordMask，直到追上最新一次用户勾选。 */
    private synchronized void applyRecordMask() {
        while (running && recordersStarted) {
            int target = recordMask;
            if (!applyRecordMaskOnce(target)) return;
            if (recordMask == target) return;
        }
    }

    /** @return false 表示运行态已变化，交给 stop/startRecorders 处理。 */
    private boolean applyRecordMaskOnce(int mask) {
        if (!running || !recordersStarted || currentTimestamp == null) return false;
        for (int cam = 0; cam < 4; cam++) {
            boolean want = (mask & (1 << cam)) != 0;
            EvsVideoRecorder recorder = recorders[cam];
            if (want && recorder == null) {
                try {
                    String ts = freshTimestampForEnable();
                    EvsVideoRecorder newRecorder = new EvsVideoRecorder(
                            context, POSITIONS[cam], CAM_WIDTH, CAM_HEIGHT);
                    newRecorder.start(ts);
                    recorders[cam] = newRecorder;
                    AppLog.i(TAG, "record lane enabled cam=" + cam + " ts=" + ts);
                } catch (Throwable t) {
                    AppLog.e(TAG, "enable record lane failed cam=" + cam, t);
                }
            } else if (!want && recorder != null) {
                // 先摘掉引用，后续帧不再入队；再同步封片。
                recorders[cam] = null;
                recorder.stop();
                AppLog.i(TAG, "record lane disabled cam=" + cam);
            }
        }
        return true;
    }

    /**
     * 中途勾选恢复某路时用当前时间开新文件；若与当前分段同一秒，顺延 1 秒，
     * 避免和刚封片的同名文件冲突。
     */
    private String freshTimestampForEnable() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        long now = System.currentTimeMillis();
        String ts = fmt.format(new Date(now));
        if (ts.equals(currentTimestamp)) {
            ts = fmt.format(new Date(now + 1000));
        }
        return ts;
    }

    private static int normalizeMask(int mask) {
        mask &= 0xF;
        // 至少保留一路，和设置页“至少保留一个”一致。
        return mask == 0 ? 0x6 : mask;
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
