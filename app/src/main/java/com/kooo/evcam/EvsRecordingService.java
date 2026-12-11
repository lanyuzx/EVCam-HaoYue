package com.kooo.evcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;

/**
 * 四路 EVS 循环录制服务。
 *
 * 录制不再依赖 MainActivity：Activity 只负责预览，本服务保持自己的
 * EvsRawClient + EvsRecordingManager，退到后台/Activity 被回收也继续录。
 * daemon 支持多客户端，预览和录制各自一条连接。
 *
 * v100 起增加看门狗：daemon 崩溃或断流时自动重启 daemon，并把状态写到通知栏。
 */
public class EvsRecordingService extends Service {

    private static final String TAG = "EvsRecordingService";
    private static final String CHANNEL_ID = "evs_recording_channel";
    private static final int NOTIFICATION_ID = 0x3603;
    private static final String ACTION_STOP = "com.kooo.evcam.action.STOP_EVS_RECORDING";
    /** 只停止录像，保留服务/EVS daemon/预览。 */
    private static final String ACTION_STOP_RECORDING = "com.kooo.evcam.action.STOP_EVS_RECORDING_ONLY";
    /** 服务已存活时，只重新开始录像。 */
    private static final String ACTION_START_RECORDING = "com.kooo.evcam.action.START_EVS_RECORDING";
    /** 只为预览启动服务，不自动录像。 */
    private static final String ACTION_PREVIEW_ONLY = "com.kooo.evcam.action.PREVIEW_ONLY";

    private static final String NOTIF_OK = "四路录制中，存储满后自动覆盖";
    private static final String NOTIF_PREVIEW = "EVS 预览中（未录像）";
    private static final String NOTIF_STALL = "EVS 断流，正在重启采集…";
    private static final String NOTIF_RESTART = "EVS 采集进程已退出，正在重启…";
    private static final String NOTIF_AVM = "360 全景影像使用中（四眼卫士运行中）";
    private static final String NOTIF_HOOK = "360 全景录制中（原厂画面）";
    private static final String NOTIF_RESUME = "正在恢复四路录制";
    private long sourceMissingSince;
    private static final String NOTIF_FORCE = "EVS 已强制启动，原生 360 暂停（重启车机恢复）";

    /** 服务是否存活（预览也算）。 */
    private static volatile boolean sRunning = false;
    /** 是否真的在录像（区别于仅预览）。 */
    private static volatile boolean sRecording = false;
    private static volatile boolean sAvmPaused = false;
    private static volatile int sHookPreviewMask = 0xF;
    /** 用户在设置页选的 360 预览机位。 */
    private static volatile int sConfiguredPreviewMask = 0x6;
    /** 补盲等其它页面临时需要的机位，与用户选择取并集。 */
    private static volatile int sExtraPreviewMask = 0;
    private static volatile EvsRecordingService sInstance = null;
    /**
     * 预览订阅者可以有多个：主界面、补盲悬浮窗等。
     * Service 持有唯一 EVS 客户端，所有预览都从这里分发。
     */
    private static final java.util.concurrent.CopyOnWriteArrayList<EvsRawClient.Listener>
            sPreviewListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final EvsRawClient.Listener sPreviewDispatcher =
            new EvsRawClient.Listener() {
                @Override public void onFrame(int cameraId, Bitmap bitmap) {
                    for (EvsRawClient.Listener listener : sPreviewListeners) {
                        try {
                            listener.onFrame(cameraId, bitmap);
                        } catch (Throwable ignored) {
                        }
                    }
                }

                @Override public void onConnectionChanged(boolean connected) {
                    for (EvsRawClient.Listener listener : sPreviewListeners) {
                        try {
                            listener.onConnectionChanged(connected);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            };

    public static boolean isRunning() {
        return sRunning;
    }

    /** 是否正在录像。仅预览时为 false。 */
    public static boolean isRecording() {
        return sRecording;
    }

    /** 当前活动帧源：双链路时由仲裁器决定，否则退回 daemon/hook 标志。 */
    private static EvsRawClient activeClient() {
        EvsRecordingService service = sInstance;
        if (service == null) return null;
        EvsFrameSource src = service.frameSource;
        if (src != null) {
            int active = src.getActiveLink();
            if (active == EvsFrameSource.LINK_HOOK && service.hookClient != null) {
                return service.hookClient;
            }
            if (active == EvsFrameSource.LINK_DAEMON && service.client != null) {
                return service.client;
            }
        }
        if (service.hookRecording && service.hookClient != null) return service.hookClient;
        return service.client;
    }

    /** 只保留一个预览订阅者；传 null 表示清空。 */
    public static void setPreviewListener(EvsRawClient.Listener listener) {
        sPreviewListeners.clear();
        if (listener != null) sPreviewListeners.add(listener);
        attachPreviewDispatcher();
    }

    /** 增加一个预览订阅者（主界面和补盲可以同时存在）。 */
    public static void addPreviewListener(EvsRawClient.Listener listener) {
        if (listener == null) return;
        if (!sPreviewListeners.contains(listener)) sPreviewListeners.add(listener);
        attachPreviewDispatcher();
    }

    public static void removePreviewListener(EvsRawClient.Listener listener) {
        if (listener == null) return;
        sPreviewListeners.remove(listener);
    }

    private static void attachPreviewDispatcher() {
        EvsRecordingService service = sInstance;
        if (service == null) return;
        if (service.client != null) service.client.setPreviewListener(sPreviewDispatcher);
        if (service.hookClient != null) service.hookClient.setPreviewListener(sPreviewDispatcher);
    }

    /**
     * 设置页改动后立即切换预览机位，不重连、不中断录像。
     * 勾选同时决定录像：取消勾选的路停止编码并封片，节省 CPU/存储。
     */
    public static void updateHookPreviewMask(int mask) {
        mask &= 0xF;
        if (mask == 0) mask = 0x6;
        sConfiguredPreviewMask = mask;
        applyHookPreviewMask();
        EvsRecordingService service = sInstance;
        if (service == null || service.manager == null) return;
        // D6：AVM 期间只记录，退出后再生效 —— 中途改机位会封片/新建编码器。
        if (service.frameSource != null && AvmGate.getState() != AvmGate.IDLE) {
            service.pendingRecordMask = mask;
            AppLog.i(TAG, "record mask deferred until AVM idle: 0x"
                    + Integer.toHexString(mask));
            return;
        }
        service.manager.setRecordMask(mask);
    }

    /** 补盲等临时页面需要的机位；传 0 取消。 */
    public static void setExtraPreviewMask(int mask) {
        sExtraPreviewMask = mask & 0xF;
        applyHookPreviewMask();
    }

    private static void applyHookPreviewMask() {
        int mask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
        if (mask == 0) mask = 0x6;
        sHookPreviewMask = mask;
        EvsRecordingService service = sInstance;
        if (service != null) {
            if (service.hookClient != null) service.hookClient.setPreviewMask(mask);
            if (service.client != null) service.client.setPreviewMask(mask);
        }
    }

    public static boolean isEvsConnected() {
        EvsRawClient c = activeClient();
        return c != null && c.isConnected();
    }

    public static long getEvsLastFrameUptime() {
        EvsRawClient c = activeClient();
        return c != null ? c.getLastFrameUptime() : 0;
    }

    /**
     * 主界面回到前台时调用：已连接但长时间没有新帧，主动触发一次恢复。
     * 解决“偶发没画面，必须杀掉 App 重进”的问题。
     */
    public static void recoverIfStalled(String reason) {
        EvsRecordingService service = sInstance;
        if (service == null) return;
        new Thread(() -> service.recoverIfStalledInternal(reason),
                "EvsStallRecover").start();
    }

    private void recoverIfStalledInternal(String reason) {
        // 共存路径由 EvsFrameSource 仲裁，绝不能在这里重启 daemon（会抢相机）。
        if (frameSource != null) return;
        if (destroyed || avmPaused || avmResuming || hookRecording) return;
        EvsRawClient c = client;
        if (c == null || !c.isConnected()) return;
        long now = SystemClock.uptimeMillis();
        long last = c.getLastFrameUptime();
        long connectedAt = c.getConnectedAtUptime();
        long ref = Math.max(last, connectedAt);
        if (ref == 0) return;
        long since = now - ref;
        long threshold = last == 0 ? NO_FIRST_FRAME_MS : STALL_MS;
        if (since < threshold) return;
        if (now - lastRestartAt < 3000) return;
        lastRestartAt = now;
        lastHealthy = false;
        updateNotification(NOTIF_STALL);
        AppLog.w(TAG, "stall recovery on " + reason + ": last=" + last
                + " connectedAt=" + connectedAt + " since=" + since);
        try {
            EvsCaptureStarter.Result r = EvsCaptureStarter.restartDaemon(this);
            AppLog.i(TAG, "stall recovery restart ok=" + r.ok
                    + " msg=" + r.message);
        } catch (Throwable t) {
            AppLog.w(TAG, "stall recovery failed: " + t.getMessage());
        }
    }

    public static String getEvsFrameCountSummary() {
        EvsRawClient c = activeClient();
        return c != null ? c.getFrameCountSummary() : "";
    }

    /** 供 Activity 显示：是否因为 360/倒车占用而暂停。 */
    public static boolean isAvmPaused() {
        return sAvmPaused;
    }

    /** 360 期间是否正在用原厂渲染旁路帧录制。 */
    public static boolean isHookRecording() {
        EvsRecordingService service = sInstance;
        if (service == null) return false;
        EvsFrameSource src = service.frameSource;
        if (src != null) return src.isHookActive();
        return service.hookRecording;
    }

    /** 本次运行是否启用了双链路共存（实验开关 + 引擎接管成功/已接管）。 */
    public static boolean isCoexistActive() {
        EvsRecordingService service = sInstance;
        return service != null && service.frameSource != null;
    }

    /** 供状态页/日志：帧源仲裁摘要。 */
    public static String getSourceSummary() {
        EvsRecordingService service = sInstance;
        EvsFrameSource src = service == null ? null : service.frameSource;
        return src == null ? "legacy" : src.getSwitchSummary();
    }

    /**
     * 主界面显示用的机位位图：始终以用户勾选为准。
     * 补盲临时加的机位只用于转换/补盲窗口，不应改变主界面布局。
     */
    public static int getActivePreviewMask() {
        int mask = sConfiguredPreviewMask & 0xF;
        return mask == 0 ? 0x6 : mask;
    }

    // 看门狗参数
    private static final long WATCHDOG_INTERVAL_MS = 6000;
    private static final long STALL_MS = 8000;
    /** 已连接但一帧都没收到：超过这个时间直接判定异常，不等两轮。 */
    private static final long NO_FIRST_FRAME_MS = 5000;
    private static final long RESTART_COOLDOWN_MS = 15000;
    private static final int STALE_CHECKS_TO_RESTART = 2;
    /** 360/倒车检测轮询：100ms，尽量在原车引擎打开摄像头前释放 EVS */
    private static final long AVM_WATCH_INTERVAL_MS = 100;
    /** 授权/试用检查间隔：没必要每 6 秒读一次试用记录（4 个位置的文件 IO）。 */
    private static final long TRIAL_CHECK_INTERVAL_MS = 60_000;
    /** hook 旁路模式下，超过这个时间没有新帧就判定失败并恢复 stock。 */
    private static final long HOOK_STALL_MS = 10_000;
    /** 双链路共存：hook 首帧宽限（360 边沿后引擎出帧需要时间）。 */
    private static final long HOOK_FIRST_FRAME_MS = 4_000;
    /** 启动时等 hook 首帧，决定走 M2（hook 常出帧）还是 M1（idle 用 daemon）。 */
    private static final long HOOK_PROBE_MS = 2_500;
    /** hook 链路断流后的重连次数（绝不因此动引擎）。 */
    private static final int HOOK_LINK_RETRIES = 3;

    private final Object lifecycleLock = new Object();
    private volatile EvsRawClient client;
    private volatile EvsRecordingManager manager;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;
    private EvsUsbRelay usbRelay;

    private volatile boolean running = false;
    /** 用户是否希望录像；false 时保留服务/预览但不挂录像。 */
    private volatile boolean recordingEnabled = true;
    private volatile boolean destroyed = false;
    private volatile boolean initialStartDone = false;
    private volatile long serviceStartedAt = 0;

    private volatile boolean watchdogRunning = false;
    private Thread watchdogThread;
    private volatile boolean avmWatchRunning = false;
    private Thread avmWatchThread;
    private volatile long lastRestartAt = 0;
    private volatile boolean lastHealthy = true;
    private int staleChecks = 0;
    private volatile long lastTrialCheckAt = 0;

    // 360 / 倒车占用摄像头时暂停 EVS，避免和原生 AVM 抢 EVS camera
    private volatile boolean avmPaused = false;
    private volatile boolean avmResuming = false;

    // 实验：接管原厂渲染，360 期间用 @evcam_evs_hook 的四路帧继续录像。
    private volatile EvsHookShareController hookShare;
    private volatile EvsRawClient hookClient;
    /** 双链路帧源仲裁器；非 null 表示本次运行走共存路径。 */
    private volatile EvsFrameSource frameSource;
    private volatile boolean hookRecording = false;
    private volatile boolean hookShareEnabled = false;
    private volatile boolean hookShareFailed = false;
    private volatile long lastHookStartAttemptAt = 0;
    private volatile long lastResumeAttemptAt = 0;
    private volatile int hookRecordingRetry = 0;
    private volatile boolean daemonStopInFlight = false;
    private volatile long lastDaemonStopAt = 0;
    /** D6：AVM 期间被推迟的机位 mask，退出空闲后再生效。 */
    private volatile int pendingRecordMask = 0;
    private static final long HOOK_RETRY_MS = 30_000;

    public static void start(Context context) {
        // 未激活但试用期内允许录制；试用到期后拒绝启动。
        if (!LicenseManager.isActivated(context) && !TrialManager.isActive(context)) {
            AppLog.w(TAG, "未激活或试用期已届满，忽略 EVS 录制启动请求");
            return;
        }
        Intent intent = new Intent(context, EvsRecordingService.class);
        intent.setAction(ACTION_START_RECORDING);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    /**
     * 只为预览启动服务：服务没起时才起，已起则保持当前录像状态。
     * 主界面预览、补盲悬浮窗走这里，避免“只是打开预览”把用户手动停掉的录像又拉起来。
     */
    public static void startPreview(Context context) {
        if (!LicenseManager.isActivated(context) && !TrialManager.isActive(context)) {
            return;
        }
        if (isRunning()) return;
        Intent intent = new Intent(context, EvsRecordingService.class);
        intent.setAction(ACTION_PREVIEW_ONLY);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "startPreview intent failed: " + t.getMessage());
        }
    }

    /**
     * 只停止录像，保留服务、EVS daemon 和预览。
     * 这样用户点“停止录像”后画面还在，不会出现“EVS 相机未连接”。
     */
    public static void stopRecording(Context context) {
        if (!isRunning()) return;
        Intent intent = new Intent(context, EvsRecordingService.class);
        intent.setAction(ACTION_STOP_RECORDING);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "stopRecording intent failed: " + t.getMessage());
        }
    }

    /** 彻底停止服务（退出应用/通知栏停止）。 */
    public static void stop(Context context) {
        sRecording = false;
        try {
            context.stopService(new Intent(context, EvsRecordingService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        destroyed = false;
        // 普通预览也要用用户选择的机位，不能等 360 的 hook 启动才读。
        sConfiguredPreviewMask = new AppConfig(this).getHookPreviewMask();
        sHookPreviewMask = sConfiguredPreviewMask;
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 未激活且不在试用期时，即使被系统/外部拉起也立即退出。
        if (!LicenseManager.isActivated(this) && !TrialManager.isActive(this)) {
            AppLog.w(TAG, "未激活或试用期已届满，EVS 录制服务退出");
            startForegroundInternal();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!startForegroundInternal()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean previewOnly = intent != null
                && ACTION_PREVIEW_ONLY.equals(intent.getAction());
        if (previewOnly) {
            if (running) {
                // 服务已在跑：补盲/360 的预览请求只是“订阅帧”，不是“用户要停录”。
                // 这里以前无条件 recordingEnabled=false，会让正在录的会话被标记成仅预览，
                // 之后 watchdog 重启服务就再也不录像（真机默认 evsMode=true 时必现）。
                updateNotification(currentStatusText());
                return START_STICKY;
            }
            // 服务未运行：确实只需要预览（例如用户在设置页只开 360 预览）。
            recordingEnabled = false;
        }
        if (intent != null && ACTION_STOP_RECORDING.equals(intent.getAction())) {
            recordingEnabled = false;
            stopRecordingOnly("user-stop");
            updateNotification(NOTIF_PREVIEW);
            return START_STICKY;
        }
        if (intent != null && ACTION_START_RECORDING.equals(intent.getAction())) {
            recordingEnabled = true;
            if (running) {
                rearmRecording("user-start");
                return START_STICKY;
            }
        }
        if (running) {
            return START_STICKY;
        }
        running = true;
        sRunning = true;
        recordingEnabled = !previewOnly;
        serviceStartedAt = SystemClock.uptimeMillis();
        lastRestartAt = serviceStartedAt;
        acquireWakeLock();
        usbRelay = new EvsUsbRelay(this);
        new Thread(this::startRecording, "EvsServiceStart").start();
        startWatchdog();
        startAvmWatch();
        return START_STICKY;
    }

    /** 只停录像，保留 daemon/client/预览。 */
    private void stopRecordingOnly(String reason) {
        sRecording = false;
        EvsRecordingManager m = manager;
        if (m != null) {
            try {
                m.stop();
            } catch (Throwable t) {
                AppLog.w(TAG, "stop recording only failed: " + t.getMessage());
            }
        }
        AppLog.i(TAG, "recording stopped only (" + reason + "), preview kept");
    }

    /** 服务还活着时，只重新挂录像。 */
    private void rearmRecording(String reason) {
        EvsRecordingManager m = manager;
        EvsFrameSource src = frameSource;
        if (m == null || src == null) {
            AppLog.w(TAG, "re-arm skipped, manager/source null (" + reason + ")");
            return;
        }
        try {
            if (!m.isRunning()) m.start(src, reason);
            else m.attachSource(src, reason);
            sRecording = true;
            updateNotification(currentStatusText());
            AppLog.i(TAG, "recording re-armed (" + reason + ")");
        } catch (Throwable t) {
            sRecording = false;
            AppLog.e(TAG, "re-arm failed (" + reason + ")", t);
        }
    }

    private String currentStatusText() {
        if (!recordingEnabled) return NOTIF_PREVIEW;
        EvsFrameSource src = frameSource;
        if (src != null && src.isHookActive()) return NOTIF_HOOK;
        if (avmPaused) return NOTIF_AVM;
        return EvsCaptureStarter.wasForceUsed() ? NOTIF_FORCE : NOTIF_OK;
    }

    private EvsRawClient newDaemonClient() {
        EvsRawClient c = new EvsRawClient(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                // 预览帧通过 setPreviewListener 动态分发。
            }

            @Override public void onConnectionChanged(boolean connected) {
                AppLog.i(TAG, "recording evs connected=" + connected);
                if (connected) {
                    lastHealthy = true;
                    if (!avmPaused) updateNotification(currentStatusText());
                } else if (avmPaused) {
                    updateNotification(NOTIF_AVM);
                } else if (frameSource == null || !frameSource.isHookFreshNow()) {
                    updateNotification(NOTIF_STALL);
                }
            }
        }, true);
        c.setPreviewListener(sPreviewDispatcher);
        int mask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
        c.setPreviewMask(mask == 0 ? 0x6 : mask);
        return c;
    }

    private EvsRawClient newHookClient(int previewMask) {
        EvsRawClient c = new EvsRawClient(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                // hook 链路同时供预览与录制。
            }

            @Override public void onConnectionChanged(boolean connected) {
                AppLog.i(TAG, "hook evs connected=" + connected);
                if (connected) hookRecordingRetry = 0;
            }
        }, true, EvsRawClient.HOOK_SOCKET_NAME, previewMask);
        c.setPreviewListener(sPreviewDispatcher);
        return c;
    }

    /** 等链路首帧，用于启动时判定 M1/M2。 */
    private static boolean waitForFirstFrame(EvsRawClient c, long timeoutMs) {
        if (c == null) return false;
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (c.getLastFrameUptime() > 0) return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException ie) {
                return false;
            }
        }
        return c.getLastFrameUptime() > 0;
    }

    private void startRecording() {
        try {
            if (destroyed) return;
            AppConfig startupConfig = new AppConfig(this);
            hookShareEnabled = startupConfig.isHookShareEnabled();
            hookShareFailed = false;
            boolean restoredStock = false;
            // Plan A：只有真正接管过 hook（marker 存在）才清理 stock。
            // 首启没有 marker 时完全不碰 ADB/stock，启动路径与主分支一致。
            if (!hookShareEnabled && startupConfig.isHookShareSupported()
                    && EvsHookShareController.hasTakeoverMarker(this)) {
                try {
                    restoredStock = new EvsHookShareController(this).restoreIfHooked();
                } catch (Throwable t) {
                    AppLog.w(TAG, "stale hook cleanup failed: " + t.getMessage());
                }
            }
            if (restoredStock) {
                // Plan B：刚恢复 stock 时不要立刻起 daemon，给 stock 引擎
                // 释放 avm 的时间；下面若 360 已在前台则继续暂停。
                AppLog.i(TAG, "stock restored from hook marker, wait before daemon start");
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {
                }
            }

            // 启动时用粘滞门控判定 360/倒车（PENDING 也算占用）。
            boolean avmAtStart = AvmGate.poll(this) != AvmGate.IDLE;
            AppLog.i(TAG, "startup gate=" + AvmGate.describe(this)
                    + " hookShareEnabled=" + hookShareEnabled);
            if (avmAtStart) {
                updateNotification(NOTIF_AVM);
                AppLog.w(TAG, "AVM active at startup, daemon openCamera deferred: "
                        + AvmForegroundMonitor.describe(this));
            } else if (hookShareEnabled) {
                // 空闲窗口接管一次；失败不影响 daemon 路径。
                maybeStartHookShare();
            }

            // 1) 先把 hook 链路连上并等首帧：
            //    有帧 = M2（引擎空闲也持相机），全程走 hook，daemon 永不开相机；
            //    无帧 = M1（引擎空闲不出帧），idle 由 daemon 供帧。
            EvsFrameSource newSource = new EvsFrameSource(this);
            int initialPreviewMask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
            if (initialPreviewMask == 0) initialPreviewMask = 0x6;

            EvsRawClient newHook = null;
            boolean hookFresh = false;
            // 只有“引擎已接管”或“hook socket 已经在监听”（接管/adopt）时才建 hook 链路；
            // 否则每次启动都白白重连一个不存在的 socket（真车默认路径）。
            boolean hookPossible = hookShareEnabled
                    && (EvsCaptureStarter.isHookSocketAvailable()
                    || (hookShare != null && hookShare.isRunning()));
            if (hookPossible) {
                // 懒创建（onAvmActive）和这里可能并发：必须复用同一个客户端。
                // 否则两个 EvsRawClient 会互相顶掉 hook 的唯一 socket，
                // 表现为每 2s 重连一次、帧源 hook/none 反复抖动。
                newHook = obtainHookClient(initialPreviewMask);
                newHook.start();
                newSource.attachHook(newHook);
                hookFresh = waitForFirstFrame(newHook, HOOK_PROBE_MS);
                AppLog.i(TAG, "hook probe: connected=" + newHook.isConnected()
                        + " firstFrame=" + hookFresh + " => "
                        + (hookFresh ? "M2(hook always fresh)" : "M1(daemon for idle)"));
                if (hookFresh && EvsCaptureStarter.isSocketAvailable()) {
                    // hook 已是权威帧源，daemon 不能同时占相机。
                    requestStopDaemon("hook-m2");
                }
            } else if (hookShareEnabled) {
                AppLog.i(TAG, "hook link not available yet (no socket), daemon only");
            }

            // 2) 需要 daemon 时才 openCamera：M1 的空闲期，或 adopt 后补链路。
            boolean needDaemon = !hookFresh;
            if (needDaemon && !avmAtStart) {
                try {
                    EvsCaptureStarter.Result result;
                    if (restoredStock && !hookShareEnabled) {
                        result = EvsCaptureStarter.ensure(this);
                    } else {
                        result = EvsCaptureStarter.ensureOrUpgrade(this);
                        if (!result.ok && !hookShareEnabled
                                && AvmGate.mayOpenCamera(this)) {
                            // 2026-12-10 P0：不再有 force 兜底（停原厂 evsapp 会把 360 弄黑）。
                            // 这里只是"重启一次 daemon"的重试，拿不到相机就如实失败。
                            AppLog.w(TAG, "ensureOrUpgrade failed, retry plain ensure: "
                                    + result.message);
                            EvsCaptureStarter.Result retry = EvsCaptureStarter.ensure(this);
                            if (retry.ok) result = retry;
                        }
                    }
                    if (!result.ok) {
                        AppLog.w(TAG, "daemon start/upgrade failed: " + result.message);
                    }
                    Thread.sleep(1200);
                } catch (Throwable t) {
                    AppLog.e(TAG, "ensure daemon failed", t);
                }
            }

            if (destroyed) return;

            // 3) ensure 最长要十几秒，360 可能已经打开：再确认一次，绝不能在
            //    360 前台留下刚起来的 daemon。
            if (AvmGate.poll(this) != AvmGate.IDLE) {
                avmAtStart = true;
                AppLog.w(TAG, "AVM became active during startup, release daemon");
                requestStopDaemon("startup-avm");
            }

            // 上次进程被杀留下的 .tmp 无法再封片，启动时移到 Recovered/。
            try {
                EvsVideoRecorder.cleanupOrphanedTemps(this, 30_000L);
            } catch (Throwable t) {
                AppLog.w(TAG, "cleanup orphan temp failed: " + t.getMessage());
            }

            // 4) daemon 链路始终建好（连接失败只会静默重试，不会 openCamera），
            //    hook 断流/退出 360 后仲裁器可直接切回 daemon。
            EvsRawClient newClient = newDaemonClient();
            newClient.start();
            newSource.attachDaemon(newClient);

            EvsRecordingManager newManager = new EvsRecordingManager(this);

            // 与 onDestroy 串行化，避免“服务已销毁又开始录”的幽灵录制。
            synchronized (lifecycleLock) {
                if (destroyed) return;
                client = newClient;
                // 启动探测时为 null 但 onAvmActive 已经懒创建的客户端要接住，
                // 不能用一个 null 覆盖掉它（会泄漏一个抢 socket 的客户端）。
                if (newHook == null) newHook = hookClient;
                hookClient = newHook;
                if (newHook != null && newSource.getHookClient() != newHook) {
                    newSource.attachHook(newHook);
                    if (!hookFresh) {
                        hookFresh = newHook.isConnected()
                                && newHook.getLastFrameUptime() > 0;
                    }
                }
                frameSource = newSource;
                manager = newManager;
                newSource.setGateIdle(AvmGate.isIdleNow());
                newSource.start();

                if (!recordingEnabled) {
                    // 预览模式：只建客户端/daemon，不挂录像。
                } else if (hookShareEnabled) {
                    // 共存路径：录制器常挂；360 期间只是"没有帧"，不封段。
                    newManager.start(newSource, "service-start");
                    sRecording = true;
                    avmPaused = avmAtStart && !hookFresh;
                    sAvmPaused = avmPaused;
                } else if (!avmAtStart) {
                    newManager.start(newSource, "service-start");
                    sRecording = true;
                } else {
                    // 旧路径：360 已在，保持暂停，原厂 360 优先。
                    AppLog.i(TAG, "AVM active at startup, stay paused (stock priority)");
                    avmPaused = true;
                    sAvmPaused = true;
                }
            }
            updateNotification(currentStatusText());
            AppLog.i(TAG, "EVS recording service started, force="
                    + EvsCaptureStarter.wasForceUsed()
                    + " coexist=" + (hookShareEnabled ? "on" : "off")
                    + " source=" + newSource.getSwitchSummary());
        } catch (Throwable t) {
            AppLog.e(TAG, "start recording failed", t);
        } finally {
            initialStartDone = true;
        }
    }

    /** 异步杀 daemon（100ms AVM 轮询里不能阻塞），带 2s 去抖。 */
    private void requestStopDaemon(String reason) {
        if (daemonStopInFlight) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastDaemonStopAt < 2000) return;
        daemonStopInFlight = true;
        lastDaemonStopAt = now;
        new Thread(() -> {
            try {
                EvsCaptureStarter.Result r = EvsCaptureStarter.stopDaemon(this);
                AppLog.i(TAG, "stopDaemon(" + reason + ") ok=" + r.ok
                        + " msg=" + r.message);
            } catch (Throwable t) {
                AppLog.w(TAG, "stopDaemon(" + reason + ") failed: " + t.getMessage());
            } finally {
                daemonStopInFlight = false;
            }
        }, "EvsStopDaemon").start();
    }

    // ---------------- 看门狗 ----------------

    private void startWatchdog() {
        if (watchdogRunning) return;
        watchdogRunning = true;
        watchdogThread = new Thread(() -> {
            while (watchdogRunning) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    break;
                }
                if (!watchdogRunning) break;
                checkHealth();
            }
        }, "EvsWatchdog");
        watchdogThread.setDaemon(true);
        watchdogThread.start();
        AppLog.i(TAG, "watchdog started");
    }

    private void stopWatchdog() {
        watchdogRunning = false;
        Thread t = watchdogThread;
        watchdogThread = null;
        if (t != null) t.interrupt();
    }

    /** 360/倒车检测要快（100ms），不能等 6 秒的录制看门狗。 */
    private void startAvmWatch() {
        if (avmWatchRunning) return;
        avmWatchRunning = true;
        avmWatchThread = new Thread(() -> {
            while (avmWatchRunning) {
                try {
                    Thread.sleep(AVM_WATCH_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    break;
                }
                if (!avmWatchRunning) break;
                checkAvm();
            }
        }, "EvsAvmWatch");
        avmWatchThread.setDaemon(true);
        avmWatchThread.start();
    }

    private void stopAvmWatch() {
        avmWatchRunning = false;
        Thread t = avmWatchThread;
        avmWatchThread = null;
        if (t != null) t.interrupt();
    }

    // ---------------- 360 / 倒车避让 ----------------

    private void checkAvm() {
        if (destroyed) return;
        int before = AvmGate.getState();
        int state;
        try {
            state = AvmGate.poll(this);
        } catch (Throwable t) {
            return;
        }
        boolean idle = state == AvmGate.IDLE;
        EvsFrameSource src = frameSource;
        if (src != null) src.setGateIdle(idle);
        if (state == before) return;
        AppLog.i(TAG, "AVM gate " + AvmGate.name(before) + " -> " + AvmGate.name(state)
                + " " + AvmForegroundMonitor.describe(this));
        if (!idle) {
            onAvmActive(state);
        } else {
            onAvmIdle();
        }
    }

    /**
     * 360/倒车进入（PENDING/ACTIVE）。
     *
     * 共存路径：不碰引擎、不 stop 录制器，只把 daemon 的相机让给引擎；
     * 帧源仲裁器会在 hook 有帧后立即切换。旧路径（开关关闭）维持暂停语义。
     */
    private void onAvmActive(int state) {
        if (!hookShareEnabled) {
            if (!avmPaused && !avmResuming) pauseForAvm();
            return;
        }
        staleChecks = 0;
        // 铁律 2：AVM 期间禁止 openCamera；已在跑的 daemon 立即让出。
        requestStopDaemon("avm-" + AvmGate.name(state));
        EvsFrameSource src = frameSource;
        boolean hookFresh = src != null && src.isHookFreshNow();
        // D3：360 一出现就打开 hook 窗口。引擎已接管时立即可用；
        // 未接管则只能异步探测（start() 自身会在 360 前台拒绝换引擎）。
        EvsHookShareController hs = hookShare;
        if (hs != null && hs.isRunning()) {
            startHookRecording();
        } else {
            // 接管失败/尚未接管，但 hook socket 可能已经存在（adopt 或台架 mock）。
            if (EvsCaptureStarter.isHookSocketAvailable()) ensureHookClient();
            maybeStartHookShareAsync();
        }
        avmPaused = false;
        sAvmPaused = false;
        updateNotification(hookFresh ? NOTIF_HOOK : NOTIF_AVM);
        AppLog.i(TAG, "coexist: AVM " + AvmGate.name(state)
                + ", recording kept, hookFresh=" + hookFresh
                + " source=" + (src == null ? "none" : src.getSwitchSummary()));
    }

    /** 360/倒车退出（静默期结束）。共存路径下按需把 daemon 接回来。 */
    private void onAvmIdle() {
        applyPendingRecordMask();
        if (!hookShareEnabled) {
            if (avmPaused && !avmResuming) resumeAfterAvm();
            return;
        }
        avmPaused = false;
        sAvmPaused = false;
        EvsFrameSource src = frameSource;
        boolean hookFresh = src != null && src.isHookFreshNow();
        if (hookFresh) {
            // M2：引擎始终出帧，继续用 hook，不启动 daemon（避免抢相机）。
            startHookRecording();
            updateNotification(NOTIF_HOOK);
            AppLog.i(TAG, "coexist: AVM idle, hook still fresh, stay on hook");
        } else {
            // 回到 daemon 供帧；hook 窗口关闭，引擎健康检查降频。
            stopHookRecording();
            updateNotification(NOTIF_RESUME);
            ensureDaemonAfterAvm("avm-exit");
        }
        retryHookShareIfNeeded();
    }

    /** D6：把 AVM 期间推迟的机位 mask 应用一次。 */
    private void applyPendingRecordMask() {
        int pending = pendingRecordMask;
        if (pending == 0) return;
        pendingRecordMask = 0;
        EvsRecordingManager m = manager;
        if (m == null) return;
        m.setRecordMask(pending);
        AppLog.i(TAG, "deferred record mask applied: 0x"
                + Integer.toHexString(pending));
    }

    /** 360 退出后把 daemon 接回来；任何时刻都不 force、不碰原厂引擎。 */
    private void ensureDaemonAfterAvm(String reason) {
        new Thread(() -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ie) {
                return;
            }
            if (destroyed) return;
            if (AvmGate.poll(this) != AvmGate.IDLE) return;
            EvsFrameSource src = frameSource;
            if (src != null && (src.isHookFreshNow() || src.isDaemonFreshNow())) return;
            try {
                EvsCaptureStarter.Result r = EvsCaptureStarter.restartDaemon(this);
                AppLog.i(TAG, "daemon restore after AVM (" + reason + ") ok="
                        + r.ok + " msg=" + r.message);
            } catch (Throwable t) {
                AppLog.w(TAG, "daemon restore after AVM failed: " + t.getMessage());
            }
        }, "EvsDaemonIdle").start();
    }

    /**
     * 旧路径（实验开关关闭）：原生 360 / 倒车影像在前台时立即停录 + 杀 daemon，
     * 释放 EVS camera，保证原厂 360 优先。
     *
     * P0-B1：这里**不再** stop/start/kill 原厂引擎（S-01/S-02）。
     */
    private void pauseForAvm() {
        avmPaused = true;
        sAvmPaused = true;
        staleChecks = 0;
        AppLog.w(TAG, "AVM foreground, pause EVS recording: "
                + AvmForegroundMonitor.describe(this));
        updateNotification(NOTIF_AVM);

        // 1. 停 hook 消费端（如果存在），不恢复引擎。
        stopHookRecording();

        // 2. 杀掉 daemon，尽快把 EVS camera 让给原生 360/倒车。
        try {
            EvsCaptureStarter.Result r = EvsCaptureStarter.stopDaemon(this);
            if (!r.ok) {
                AppLog.w(TAG, "stopDaemon failed, native 360 may conflict: " + r.message);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "stopDaemon failed: " + t.getMessage());
        }

        // 3. 关闭当前分段，保证 mp4 的 moov 完整。
        EvsRecordingManager m = manager;
        if (m != null) {
            try {
                m.stop();
            } catch (Throwable t) {
                AppLog.w(TAG, "manager stop failed: " + t.getMessage());
            }
        }
        sRecording = false;
        updateNotification(recordingEnabled ? NOTIF_AVM : NOTIF_PREVIEW);
    }

    private void resumeAfterAvm() {
        if (avmResuming) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastResumeAttemptAt < 5000) return;
        lastResumeAttemptAt = now;
        // 注意：这里先不要清 avmPaused，只有 daemon 真正起来且 360 仍不在前台时才清。
        avmResuming = true;
        stopHookRecording();
        if (hookShareFailed && hookShare != null
                && AvmGate.mayTouchEngine(this)) {
            // P0-B5：旁路已失败时，恢复 stock 必须等空闲 ≥10s，
            // 避免 360 刚退、用户又挂 R 挡时在边界换引擎。
            hookShare.stop();
            hookShare = null;
        }
        // 本次 360 失败不代表下一次也失败；退出后允许重新探测。
        hookShareFailed = false;
        AppLog.i(TAG, "AVM left, wait stable then resume EVS: "
                + AvmForegroundMonitor.describe(this));
        updateNotification(NOTIF_RESUME);
        new Thread(() -> {
            try {
                // 连续复查 1.5 秒，避免 360 刚退出又马上倒挡，daemon 在摄像头释放前抢入。
                for (int i = 0; i < 6; i++) {
                    if (destroyed) return;
                    if (AvmForegroundMonitor.isAvmActive(this)) {
                        avmPaused = true;
                        sAvmPaused = true;
                        updateNotification(NOTIF_AVM);
                        AppLog.w(TAG, "AVM re-entered before resume, keep paused");
                        return;
                    }
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                if (destroyed) return;

                EvsCaptureStarter.Result r = null;
                for (int attempt = 1; attempt <= 3 && !destroyed; attempt++) {
                    r = EvsCaptureStarter.restartDaemon(this);
                    AppLog.i(TAG, "AVM resume daemon attempt=" + attempt
                            + " ok=" + r.ok + " msg=" + r.message);
                    if (r.ok) break;
                    if ("AVM active".equals(r.message)) break;
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                if (r == null || !r.ok) {
                    if (r != null && "AVM active".equals(r.message)) {
                        avmPaused = true;
                        sAvmPaused = true;
                        updateNotification(NOTIF_AVM);
                        AppLog.w(TAG, "AVM became active while resuming, keep paused");
                    } else {
                        // fail-open：保持暂停状态，5 秒后由 checkAvm 继续重试，
                        // 不能假装已经恢复录制。
                        avmPaused = true;
                        sAvmPaused = true;
                        updateNotification(NOTIF_RESTART);
                        AppLog.w(TAG, "AVM resume failed, will retry");
                    }
                    return;
                }

                // daemon 起来后再观察 600ms；如果 360 又打开，立即杀掉 daemon 让路。
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                }
                if (AvmForegroundMonitor.isAvmActive(this)) {
                    EvsCaptureStarter.stopDaemon(this);
                    avmPaused = true;
                    sAvmPaused = true;
                    updateNotification(NOTIF_AVM);
                    AppLog.w(TAG, "AVM re-entered after daemon start, stopped daemon");
                    return;
                }

                EvsRecordingManager m = manager;
                EvsFrameSource src = frameSource;
                if (!destroyed && m != null && src != null) {
                    if (recordingEnabled) {
                        if (m.isRunning()) m.attachSource(src, "avm-resume");
                        else m.start(src, "avm-resume");
                        sRecording = true;
                    }
                    avmPaused = false;
                    sAvmPaused = false;
                }
                lastRestartAt = SystemClock.uptimeMillis();
                updateNotification(!recordingEnabled ? NOTIF_PREVIEW
                        : (m != null && m.isRunning() ? NOTIF_OK : NOTIF_RESUME));
                if (!destroyed && !avmPaused && recordingEnabled) maybeStartHookShareAsync();
            } catch (Throwable t) {
                AppLog.e(TAG, "resumeAfterAvm failed", t);
                avmPaused = true;
                sAvmPaused = true;
                updateNotification(NOTIF_RESTART);
            } finally {
                avmResuming = false;
            }
        }, "EvsAvmResume").start();
    }

    /** 启动旁路链路；失败则本次服务退回原有暂停/恢复逻辑。 */
    private void maybeStartHookShare() {
        if (!hookShareEnabled) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastHookStartAttemptAt < 5000) return;
        lastHookStartAttemptAt = now;
        try {
            if (hookShare == null) hookShare = new EvsHookShareController(this);
            if (hookShare.start()) {
                hookShareFailed = false;
                // 非 360 期间让 hook watchdog 静默，避免每 5 秒拉一次 ADB。
                hookShare.setQuiet(!hookRecording && !avmPaused);
                AppLog.i(TAG, "hook share ready");
            } else if (AvmGate.mayTouchEngine(this)) {
                hookShareFailed = true;
                AppLog.w(TAG, "hook share unavailable, retry in "
                        + (HOOK_RETRY_MS / 1000) + "s");
            }
        } catch (Throwable t) {
            hookShareFailed = true;
            AppLog.e(TAG, "hook share start failed", t);
        }
    }

    /** 360 退出/暂停失败后给 hook 一次重新探测的机会，避免一次失败永久放弃。 */
    private void retryHookShareIfNeeded() {
        if (!hookShareEnabled || avmPaused || hookRecording) return;
        if (hookShare != null && hookShare.isRunning()) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastHookStartAttemptAt < HOOK_RETRY_MS) return;
        hookShareFailed = false;
        maybeStartHookShareAsync();
    }

    private void maybeStartHookShareAsync() {
        if (!hookShareEnabled || hookShareFailed) return;
        new Thread(() -> {
            if (destroyed) return;
            try {
                if (!AvmGate.mayTouchEngine(this)) return;
            } catch (Throwable ignored) {
            }
            maybeStartHookShare();
        }, "EvsHookStart").start();
    }

    /** 360 期间把录制管理器挂到 @evcam_evs_hook。 */
    private synchronized void startHookRecording() {
        if (!recordingEnabled) return;
        if (!hookShareEnabled || hookShareFailed) return;
        if (frameSource != null) {
            // 共存路径（D3）：hook 客户端在服务启动时就已建好并挂在仲裁器上，
            // 这里只负责“确保引擎在跑 + 打开监控窗口”，绝不复用旧逻辑去
            // 新建客户端、停掉录制器 —— 那会封段（B4）。
            EvsHookShareController hs = hookShare;
            if (hs == null || !hs.isRunning()) {
                maybeStartHookShareAsync();
                return;
            }
            hs.setQuiet(false);
            // 启动时 socket 还不存在而跳过的场景：等接管成功后再补 hook 链路。
            if (hookClient == null && EvsCaptureStarter.isHookSocketAvailable()) {
                ensureHookClient();
            }
            if (hookClient == null) return;
            hookRecording = true;
            hookRecordingRetry = 0;
            EvsFrameSource src = frameSource;
            updateNotification(src != null && src.isHookActive() ? NOTIF_HOOK : NOTIF_AVM);
            AppLog.i(TAG, "hook window open (coexist), source="
                    + (src == null ? "none" : src.getSwitchSummary()));
            return;
        }
        if (hookRecording) return;
        EvsHookShareController hs = hookShare;
        EvsRecordingManager m = manager;
        if (hs == null || !hs.isRunning() || m == null) return;
        // 360 期间恢复正常 watchdog（5 秒健康检查）。
        hs.setQuiet(false);
        sConfiguredPreviewMask = new AppConfig(this).getHookPreviewMask();
        int previewMask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
        if (previewMask == 0) previewMask = 0x6;
        sHookPreviewMask = previewMask;
        AppLog.i(TAG, "hook preview mask=0x" + Integer.toHexString(previewMask));
        EvsRawClient hc = obtainHookClient(previewMask);
        hc.setPreviewMask(previewMask);
        hc.setPreviewListener(sPreviewDispatcher);
        hc.start();
        hookClient = hc;
        m.start(hc, "hook");
        hookRecording = true;
        hookRecordingRetry = 0;
        sRecording = true;
        updateNotification(NOTIF_HOOK);
        AppLog.i(TAG, "hook recording armed");
    }

    /** 共存路径下按需补建 hook 链路（接管成功晚于服务启动时）。 */
    private synchronized EvsRawClient ensureHookClient() {
        if (hookClient != null) return hookClient;
        int previewMask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
        if (previewMask == 0) previewMask = 0x6;
        EvsRawClient hc = obtainHookClient(previewMask);
        EvsFrameSource src = frameSource;
        if (src != null) src.attachHook(hc);
        AppLog.i(TAG, "hook client created lazily, mask=0x"
                + Integer.toHexString(previewMask));
        return hc;
    }

    /**
     * 进程内唯一的 hook 客户端。
     *
     * <p>hook 引擎的 {@code @evcam_evs_hook} 只接受一个客户端：新连接会顶掉旧连接。
     * 服务启动探测和 onAvmActive 的懒创建必须共用同一个实例，否则两个客户端
     * 每 2 秒互相踢一次，表现为帧源 hook/none 抖动、倒车期间录像断续。
     */
    private synchronized EvsRawClient obtainHookClient(int previewMask) {
        if (hookClient != null) return hookClient;
        EvsRawClient hc = newHookClient(previewMask);
        hc.start();
        hookClient = hc;
        return hc;
    }

    private synchronized void stopHookRecording() {
        if (frameSource != null) {
            // 共存路径（B4）：只关闭监控窗口，不停录制器、不关 hook 客户端。
            // hook 有没有帧由仲裁器判断；关掉管理器会封段并造成存储缺口。
            if (!hookRecording) return;
            hookRecording = false;
            sHookPreviewMask = 0xF;
            EvsHookShareController hs = hookShare;
            if (hs != null) hs.setQuiet(true);
            AppLog.i(TAG, "hook window closed (coexist), recording kept");
            return;
        }
        if (!hookRecording && hookClient == null) return;
        hookRecording = false;
        sRecording = false;
        EvsRecordingManager m = manager;
        if (m != null) m.stop();
        EvsRawClient hc = hookClient;
        hookClient = null;
        if (hc != null) hc.stop();
        // 退出 360 后重新静默，避免 watchdog 继续每 5 秒拉 ADB。
        EvsHookShareController hs = hookShare;
        if (hs != null) hs.setQuiet(true);
        sHookPreviewMask = 0xF;
        EvsRawClient daemonClient = client;
        if (daemonClient != null) daemonClient.setPreviewListener(sPreviewDispatcher);
        AppLog.i(TAG, "hook recording stopped");
    }

    /** hook 断流：停止 hook 录制，但先保留 hooked 引擎，避免中途把原车 360 停掉。 */
    private void onHookFailed() {
        if (frameSource != null) {
            // 共存路径（B4）：hook 断流不再等于“失败退出”。引擎还活着就继续用，
            // 仲裁器会在 1.5s 后自动回落到 daemon；只有引擎真的没了才交给控制器救场。
            EvsFrameSource src = frameSource;
            AppLog.w(TAG, "hook stalled (coexist), keep engine: source="
                    + (src == null ? "none" : src.getSwitchSummary()));
            EvsHookShareController hs = hookShare;
            if (hs != null && !hs.isHealthy() && AvmGate.isIdleNow()) {
                AppLog.w(TAG, "hook engine unhealthy at idle, hand back to controller");
                hookShareFailed = true;
                hookShare = null;
                hs.stop();
            }
            return;
        }
        stopHookRecording();
        // 连接刚建立时偶尔会漏掉首帧；360 仍在前台且引擎健康时先重试两次，
        // 不要一次 10 秒没有帧就永久退回“暂停”。
        boolean avm = false;
        try {
            avm = AvmForegroundMonitor.isAvmActive(this);
        } catch (Throwable ignored) {
        }
        EvsHookShareController hs = hookShare;
        if (avm && hookRecordingRetry < 2 && hs != null && hs.isRunning()) {
            hookRecordingRetry++;
            AppLog.w(TAG, "hook recording stalled, retry " + hookRecordingRetry + "/2");
            new Thread(() -> {
                try {
                    Thread.sleep(1800);
                } catch (InterruptedException ignored) {
                }
                if (AvmForegroundMonitor.isAvmActive(EvsRecordingService.this)) {
                    startHookRecording();
                }
            }, "EvsHookRetry").start();
            return;
        }
        AppLog.w(TAG, "hook recording failed, fail-open restore stock");
        // hook 断流时不要继续占着原厂渲染引擎；恢复 stock，让原车 360 优先。
        EvsHookShareController failedHs = hookShare;
        if (failedHs != null) {
            try {
                failedHs.stop();
            } catch (Throwable t) {
                AppLog.w(TAG, "fail-open restore stock failed: " + t.getMessage());
            }
            hookShare = null;
        }
        hookShareFailed = true;
        avmPaused = true;
        sAvmPaused = true;
        updateNotification(NOTIF_AVM);
    }

    private void checkHealth() {
        try {
            // 试用/授权只需要分钟级精度；每 6 秒读一遍试用记录（私有 prefs + 4 个文件）
            // 在 24 小时常驻场景下是纯浪费，还占 eMMC IO。
            long uptime = SystemClock.uptimeMillis();
            if (uptime - lastTrialCheckAt >= TRIAL_CHECK_INTERVAL_MS) {
                lastTrialCheckAt = uptime;
                if (!LicenseManager.isActivated(this) && !TrialManager.isActive(this)) {
                    AppLog.w(TAG, "试用期已届满，停止 EVS 录制服务");
                    stopSelf();
                    return;
                }
            }
            // 旁路模式：360 期间不重启 daemon，只检查 hook 帧是否还在。
            // 共存路径由仲裁器决定用哪条链路，这里只做“engine 还活着吗”的兜底。
            if (frameSource == null && hookRecording) {
                EvsRawClient hc = hookClient;
                boolean connected = hc != null && hc.isConnected();
                long last = hc != null ? hc.getLastFrameUptime() : 0;
                long connectedAt = hc != null ? hc.getConnectedAtUptime() : 0;
                long ref = Math.max(last, connectedAt);
                long since = ref != 0 ? uptime - ref : Long.MAX_VALUE;
                if (!connected || ref == 0 || since > HOOK_STALL_MS) {
                    onHookFailed();
                } else {
                    lastHealthy = true;
                }
                return;
            }
            if (frameSource != null) {
                // 共存：hook 新鲜就用 hook；否则空闲期必须保证 daemon 在供帧
                // （M1 常态，或 M2 下 hook 意外失效后的回落）。
                EvsFrameSource src = frameSource;
                boolean idle = AvmGate.isIdleNow();
                src.setGateIdle(idle);
                if (src.isHookFreshNow()) {
                    sourceMissingSince = 0;
                    lastHealthy = true;
                    staleChecks = 0;
                    return;
                }
                if (!idle) {
                    sourceMissingSince = 0;
                    // 360 期间 daemon 已被主动让出，不能在这里重启。
                    return;
                }
                boolean fresh = src.isDaemonFreshNow();
                if (fresh) sourceMissingSince = 0;
                else if (sourceMissingSince == 0) sourceMissingSince = uptime;
                if (EvsFrameRecoveryPolicy.shouldRecover(idle, fresh, sourceMissingSince,
                        uptime, STALL_MS) && uptime - lastRestartAt >= RESTART_COOLDOWN_MS) {
                    lastRestartAt = uptime;
                    sourceMissingSince = uptime;
                    AppLog.w(TAG, "coexist: no progressing frames, recover daemon socket="
                            + EvsCaptureStarter.isSocketAvailable());
                    updateNotification(NOTIF_STALL);
                    ensureDaemonAfterAvm("no-frame-progress");
                    return;
                }
                if (!EvsCaptureStarter.isSocketAvailable()) {
                    if (uptime - lastRestartAt >= RESTART_COOLDOWN_MS) {
                        lastRestartAt = uptime;
                        AppLog.w(TAG, "coexist: no fresh source and daemon socket gone, restart daemon");
                        ensureDaemonAfterAvm("coexist-no-source");
                    }
                    return;
                }
            }

            // hook 启动可能因为本地 ADB 暂时不可用而失败；静默期内定时重试。
            if (recordingEnabled && !avmPaused && !avmResuming) retryHookShareIfNeeded();

            // 首轮 ensure() 可能还在执行（本地 ADB 最坏 20 多秒），先别抢着重启。
            if (!initialStartDone || avmPaused || avmResuming) return;

            // 兜底：360 恢复失败、daemon 重启成功等路径都可能让 manager 一直停着，
            // 表现为“daemon 在、socket 也连着，就是不录制”。这里重新挂上录制。
            // 用户主动“只停录像”时 recordingEnabled=false，不能在这里偷偷恢复。
            EvsRecordingManager m0 = manager;
            EvsFrameSource src0 = frameSource;
            EvsRawClient c0 = client;
            if (recordingEnabled && m0 != null && !m0.isRunning()
                    && (src0 != null || c0 != null)) {
                AppLog.w(TAG, "recording manager stopped, re-arm");
                if (src0 != null) m0.start(src0, "watchdog-rearm");
                else m0.start(c0, "watchdog-rearm");
                sRecording = true;
            }

            EvsRawClient c = client;
            boolean connected = c != null && c.isConnected();
            long now = SystemClock.uptimeMillis();
            long last = c != null ? c.getLastFrameUptime() : 0;
            long connectedAt = c != null ? c.getConnectedAtUptime() : 0;
            // 用「最后帧 / 本次连接」的较大值，避免重连后用旧帧时间误判断流。
            long ref = Math.max(last, connectedAt);
            long since = ref != 0 ? now - ref : Long.MAX_VALUE;
            // 已连接但一帧都没收到：HAL 可能被原厂 360/其他客户端抢占，
            // 不用等两轮看门狗，5 秒内直接重启 daemon。
            long threshold = last == 0 ? NO_FIRST_FRAME_MS : STALL_MS;
            boolean stale = connected && ref != 0 && since > threshold;

            if (connected && !stale) {
                staleChecks = 0;
                if (!lastHealthy) {
                    lastHealthy = true;
                    updateNotification(!recordingEnabled ? NOTIF_PREVIEW
                            : (EvsCaptureStarter.wasForceUsed() ? NOTIF_FORCE : NOTIF_OK));
                }
                return;
            }

            if (stale) {
                staleChecks++;
                int need = (last == 0) ? 1 : STALE_CHECKS_TO_RESTART;
                if (staleChecks < need) return;
            } else {
                staleChecks = 0;
            }

            boolean socket = connected || EvsCaptureStarter.isSocketAvailable();
            // daemon 还在、只是客户端暂时断开：客户端会自己重连，不用重启。
            if (!connected && socket) return;

            if (now - lastRestartAt < RESTART_COOLDOWN_MS) return;
            lastRestartAt = now;
            lastHealthy = false;
            updateNotification(stale ? NOTIF_STALL : NOTIF_RESTART);
            AppLog.w(TAG, "watchdog restart: connected=" + connected
                    + " stale=" + stale + " socket=" + socket
                    + " since=" + since);
            EvsCaptureStarter.Result r = EvsCaptureStarter.restartDaemon(this);
            if (!r.ok && "AVM active".equals(r.message)) {
                // 实际上没有尝试重启（360 又出现），不消耗 30 秒冷却，退出后能立刻恢复。
                lastRestartAt = 0;
            }
            AppLog.i(TAG, "watchdog restart result ok=" + r.ok + " msg=" + r.message);
        } catch (Throwable t) {
            AppLog.e(TAG, "watchdog check failed", t);
        }
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "豪越L四眼卫士录制", NotificationManager.IMPORTANCE_LOW);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String status) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launch,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stop = new Intent(this, EvsRecordingService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("豪越L四眼卫士 EVS 录制中")
                .setContentText(status)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pi)
                .addAction(0, "停止录制", stopPi)
                .build();
    }

    private boolean startForegroundInternal() {
        try {
            Notification n = buildNotification(NOTIF_OK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            return true;
        } catch (Throwable t) {
            AppLog.e(TAG, "startForeground failed", t);
            return false;
        }
    }

    private volatile String lastNotifiedStatus;

    private void updateNotification(String status) {
        try {
            if (destroyed || notificationManager == null) return;
            // 通知栏只保留稳定状态：断流/重启/360 暂停/恢复这类提示不再上通知，
            // 避免原厂 360 触发时被误认为报错；真正排障看日志/诊断页。
            String effective = status;
            if (NOTIF_STALL.equals(status) || NOTIF_RESTART.equals(status)
                    || NOTIF_AVM.equals(status) || NOTIF_RESUME.equals(status)
                    || NOTIF_FORCE.equals(status)) {
                effective = EvsRecordingService.isHookRecording()
                        ? NOTIF_HOOK
                        : (recordingEnabled ? NOTIF_OK : NOTIF_PREVIEW);
            }
            if (effective.equals(lastNotifiedStatus)) return;
            lastNotifiedStatus = effective;
            notificationManager.notify(NOTIFICATION_ID, buildNotification(effective));
        } catch (Throwable t) {
            AppLog.w(TAG, "updateNotification failed: " + t.getMessage());
        }
    }

    // ---------------- 生命周期 ----------------

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EVCam:EvsRecording");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
            AppLog.i(TAG, "wake lock acquired");
        } catch (Throwable t) {
            AppLog.w(TAG, "wake lock failed: " + t.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        AppLog.i(TAG, "service destroy");
        if (sInstance == this) sInstance = null;
        destroyed = true;
        running = false;
        sRunning = false;
        sRecording = false;
        recordingEnabled = false;
        avmPaused = false;
        sAvmPaused = false;
        avmResuming = false;
        stopWatchdog();
        stopAvmWatch();
        stopHookRecording();
        if (usbRelay != null) {
            usbRelay.stop();
            usbRelay = null;
        }
        synchronized (lifecycleLock) {
            EvsFrameSource src = frameSource;
            frameSource = null;
            if (src != null) src.stop();
            if (hookClient != null) {
                hookClient.stop();
                hookClient = null;
            }
            if (manager != null) {
                manager.stop();
                manager = null;
            }
            if (client != null) {
                client.stop();
                client = null;
            }
        }
        EvsHookShareController hs = hookShare;
        hookShare = null;
        if (hs != null) {
            if (!AvmGate.mayOpenCamera(this)) {
                // 360 前台：绝不换引擎，留着 hooked 引擎给原厂用。
                // 但必须挂一个推迟恢复，否则 360 退出后没人把 stock 拉回来（I3）。
                AppLog.w(TAG, "AVM active on destroy, keep hooked engine for 360");
                hs.deferRestore();
            } else {
                new Thread(hs::stop, "EvsHookStop").start();
            }
        }
        releaseWakeLock();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
        releaseDaemonIfUnused();
    }

    /**
     * 服务结束后释放 EVS camera。
     *
     * daemon 不会因为客户端断开就退出，会一直占着 avm 摄像头；
     * 用户“停止录制/退出应用”后再挂倒挡，原生 360 打开同一个摄像头就会卡死。
     * 这里延迟 800ms 再杀，给“停止后立刻重新启动”留出窗口，避免误杀新实例的 daemon。
     */
    private void releaseDaemonIfUnused() {
        final Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
            }
            if (sInstance != null) {
                AppLog.i(TAG, "service restarted, keep EVS daemon");
                return;
            }
            try {
                EvsCaptureStarter.Result r = EvsCaptureStarter.stopDaemon(app);
                AppLog.i(TAG, "release EVS daemon after destroy: ok=" + r.ok
                        + " msg=" + r.message);
            } catch (Throwable t2) {
                AppLog.w(TAG, "release EVS daemon failed: " + t2.getMessage());
            }
        }, "EvsReleaseDaemon");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
