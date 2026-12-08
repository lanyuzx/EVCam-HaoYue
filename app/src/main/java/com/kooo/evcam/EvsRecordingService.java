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
    private static final String NOTIF_AVM = "360 占用摄像头，EVS 录制已暂停";
    private static final String NOTIF_HOOK = "360 全景录制中（原厂画面）";
    private static final String NOTIF_RESUME = "360 已退出，正在恢复 EVS 录制…";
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

    /** 当前活动帧源：360 期间是 hook 客户端，否则是 daemon 客户端。 */
    private static EvsRawClient activeClient() {
        EvsRecordingService service = sInstance;
        if (service == null) return null;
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
        if (service != null && service.manager != null) {
            service.manager.setRecordMask(mask);
        }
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
        return service != null && service.hookRecording;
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
    private volatile boolean hookRecording = false;
    private volatile boolean hookShareEnabled = false;
    private volatile boolean hookShareFailed = false;
    private volatile long lastHookStartAttemptAt = 0;
    private volatile long lastResumeAttemptAt = 0;
    private volatile int hookRecordingRetry = 0;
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
            recordingEnabled = false;
            if (running) {
                updateNotification(NOTIF_PREVIEW);
                return START_STICKY;
            }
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
        EvsRawClient c = (hookRecording && hookClient != null) ? hookClient : client;
        if (m == null || c == null) {
            AppLog.w(TAG, "re-arm skipped, manager/client null (" + reason + ")");
            return;
        }
        try {
            m.start(c, reason);
            sRecording = true;
            updateNotification(NOTIF_OK);
            AppLog.i(TAG, "recording re-armed (" + reason + ")");
        } catch (Throwable t) {
            sRecording = false;
            AppLog.e(TAG, "re-arm failed (" + reason + ")", t);
        }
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
            // 启动时先确认 360/倒车是否已经在前台。
            // 只有“已确认”的 AVM 才避让；单纯 VIDEO_REQUEST_AVM=1 不会触发，
            // 避免属性常驻 1 的车辆被误判成永久暂停、界面空白。
            boolean avmAtStart = false;
            try {
                avmAtStart = AvmForegroundMonitor.isAvmActive(this);
            } catch (Throwable t) {
                AppLog.w(TAG, "startup AVM check failed: " + t.getMessage());
            }
            if (avmAtStart) {
                avmPaused = true;
                sAvmPaused = true;
                updateNotification(NOTIF_AVM);
                AppLog.w(TAG, "AVM active at startup, defer daemon start: "
                        + AvmForegroundMonitor.describe(this));
            } else {
                if (hookShareEnabled) maybeStartHookShare();
                try {
                    // 恢复过 stock 时直接用 ensure()：必要时强制停 stock，
                    // 把 avm 让给 daemon；否则保持原来的 ensureOrUpgrade 路径。
                    EvsCaptureStarter.Result result;
                    if (restoredStock && !hookShareEnabled) {
                        result = EvsCaptureStarter.ensure(this);
                    } else {
                        result = EvsCaptureStarter.ensureOrUpgrade(this);
                        if (!result.ok && !hookShareEnabled
                                && !AvmForegroundMonitor.isAvmActive(this)) {
                            AppLog.w(TAG, "ensureOrUpgrade failed, try force ensure: "
                                    + result.message);
                            EvsCaptureStarter.Result force = EvsCaptureStarter.ensure(this);
                            if (force.ok) result = force;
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

            // ensureOrUpgrade / 强制启动最长要十几秒，这段时间里 360 很可能已经打开。
            // 这里必须再确认一次：否则会把刚起来的 daemon 和正在显示的 360 一起锁死。
            boolean avmNow = false;
            try {
                avmNow = AvmForegroundMonitor.isAvmActive(this);
            } catch (Throwable ignored) {
            }
            if (avmNow) {
                avmPaused = true;
                sAvmPaused = true;
                updateNotification(NOTIF_AVM);
                AppLog.w(TAG, "AVM became active during startup, stop daemon and defer recording");
                try {
                    EvsCaptureStarter.stopDaemon(this);
                } catch (Throwable t) {
                    AppLog.w(TAG, "stopDaemon during startup failed: " + t.getMessage());
                }
            }

            // 上次进程被杀留下的 .tmp 无法再封片，启动时移到 Recovered/。
            try {
                EvsVideoRecorder.cleanupOrphanedTemps(this, 30_000L);
            } catch (Throwable t) {
                AppLog.w(TAG, "cleanup orphan temp failed: " + t.getMessage());
            }

            EvsRawClient newClient = new EvsRawClient(new EvsRawClient.Listener() {
                @Override public void onFrame(int cameraId, Bitmap bitmap) {
                    // 预览帧通过 setPreviewListener 动态分发。
                }

                @Override public void onConnectionChanged(boolean connected) {
                    AppLog.i(TAG, "recording evs connected=" + connected);
                    if (connected) {
                        lastHealthy = true;
                        if (!avmPaused) {
                            updateNotification(!recordingEnabled ? NOTIF_PREVIEW
                                    : (EvsCaptureStarter.wasForceUsed()
                                    ? NOTIF_FORCE : NOTIF_OK));
                        }
                    } else if (avmPaused) {
                        updateNotification(NOTIF_AVM);
                    } else {
                        updateNotification(NOTIF_STALL);
                    }
                }
            }, true);
            newClient.setPreviewListener(sPreviewDispatcher);
            int initialPreviewMask = (sConfiguredPreviewMask | sExtraPreviewMask) & 0xF;
            newClient.setPreviewMask(initialPreviewMask == 0 ? 0x6 : initialPreviewMask);
            EvsRecordingManager newManager = new EvsRecordingManager(this);

            // 与 onDestroy 串行化，避免“服务已销毁又开始录”的幽灵录制。
            synchronized (lifecycleLock) {
                if (destroyed) return;
                client = newClient;
                manager = newManager;
                // 360 活跃时先只建客户端（预览/重连），不挂录制监听；
                // 360 退出后由 resumeAfterAvm() 调用 manager.start() 真正开录。
                if (!recordingEnabled) {
                    // 预览模式：只建客户端/daemon，不挂录像。
                } else if (!avmPaused) {
                    newManager.start(newClient, "service-start");
                    sRecording = true;
                } else {
                    // 服务启动时 360 已在前台：保持暂停，原厂 360 优先。
                    // 不再启动 hook，避免和原厂引擎抢 EVS 摄像头导致黑屏。
                    AppLog.i(TAG, "AVM active at startup, stay paused (stock priority)");
                }
                newClient.start();
            }
            updateNotification(!recordingEnabled ? NOTIF_PREVIEW
                    : (hookRecording
                    ? NOTIF_HOOK
                    : (avmPaused ? NOTIF_AVM
                    : (EvsCaptureStarter.wasForceUsed() ? NOTIF_FORCE : NOTIF_OK))));
            AppLog.i(TAG, "EVS recording service started, force="
                    + EvsCaptureStarter.wasForceUsed());
        } catch (Throwable t) {
            AppLog.e(TAG, "start recording failed", t);
        } finally {
            initialStartDone = true;
        }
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
        boolean active;
        boolean confirmed;
        try {
            active = AvmForegroundMonitor.isAvmActive(this);
            confirmed = AvmForegroundMonitor.isAvmConfirmed(this);
        } catch (Throwable t) {
            return;
        }
        // 360 已经退出、但还在退出静默期：先把“暂停”改成“正在恢复”，
        // 避免用户看到几秒钟的“360占用/已暂停”以为录制停了。
        if (!confirmed && avmPaused && !avmResuming) {
            updateNotification(NOTIF_RESUME);
        }
        if (active && !avmPaused && !avmResuming) {
            pauseForAvm();
        } else if (!active && avmPaused && !avmResuming) {
            resumeAfterAvm();
        }
        // 360/倒车期间不再启动 hook；原厂 360 优先，等退出后再恢复 daemon。
    }

    /**
     * 原生 360 / 倒车影像在前台：立即停录 + 杀掉 daemon + 退出 hook，
     * 释放 EVS camera，保证原厂 360 优先。
     *
     * 注意：HAL 只允许一个活跃消费者，daemon/hook 任何一个还活着都可能
     * 让原厂 360 画面冻结，所以这里必须把两条链路都停掉。
     */
    private void pauseForAvm() {
        avmPaused = true;
        sAvmPaused = true;
        staleChecks = 0;
        AppLog.w(TAG, "AVM foreground, pause EVS recording: "
                + AvmForegroundMonitor.describe(this));
        updateNotification(NOTIF_AVM);

        // 1. 先停 hook 录制客户端（如果正在录），但先不恢复引擎。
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

        // 3. 退出 hook 引擎并恢复 stock；挂倒挡时不能让 hooked engine 继续占着。
        EvsHookShareController hs = hookShare;
        if (hs != null) {
            try {
                hs.stop();
                AppLog.i(TAG, "hook engine stopped for AVM, stock restored");
            } catch (Throwable t) {
                AppLog.w(TAG, "hook stop for AVM failed: " + t.getMessage());
            }
            hookShare = null;
        }
        hookShareFailed = false;

        // 4. 关闭当前分段，保证 mp4 的 moov 完整。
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
        if (hookShareFailed && hookShare != null) {
            // 旁路已失败：360 退出后再恢复 stock，避免在 360 期间换引擎。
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
                EvsRawClient c = client;
                if (!destroyed && m != null && c != null) {
                    if (recordingEnabled) {
                        m.start(c, "avm-resume");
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
            } else if (!AvmForegroundMonitor.isAvmActive(this)) {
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
                if (AvmForegroundMonitor.isAvmActive(this)) return;
            } catch (Throwable ignored) {
            }
            maybeStartHookShare();
        }, "EvsHookStart").start();
    }

    /** 360 期间把录制管理器挂到 @evcam_evs_hook。 */
    private synchronized void startHookRecording() {
        if (!recordingEnabled) return;
        if (!hookShareEnabled || hookShareFailed || hookRecording) return;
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
        EvsRawClient hc = new EvsRawClient(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                // hook 客户端同时用于预览和录制。
            }

            @Override public void onConnectionChanged(boolean connected) {
                AppLog.i(TAG, "hook evs connected=" + connected);
            }
        }, true, EvsRawClient.HOOK_SOCKET_NAME, previewMask);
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

    private synchronized void stopHookRecording() {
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
            if (hookRecording) {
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

            // hook 启动可能因为本地 ADB 暂时不可用而失败；静默期内定时重试。
            if (recordingEnabled && !avmPaused && !avmResuming) retryHookShareIfNeeded();

            // 首轮 ensure() 可能还在执行（本地 ADB 最坏 20 多秒），先别抢着重启。
            if (!initialStartDone || avmPaused || avmResuming) return;

            // 兜底：360 恢复失败、daemon 重启成功等路径都可能让 manager 一直停着，
            // 表现为“daemon 在、socket 也连着，就是不录制”。这里重新挂上录制。
            // 用户主动“只停录像”时 recordingEnabled=false，不能在这里偷偷恢复。
            EvsRecordingManager m0 = manager;
            EvsRawClient c0 = client;
            if (recordingEnabled && m0 != null && c0 != null && !m0.isRunning()) {
                AppLog.w(TAG, "recording manager stopped, re-arm");
                m0.start(c0, "watchdog-rearm");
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

    private void updateNotification(String status) {
        try {
            if (destroyed || notificationManager == null) return;
            notificationManager.notify(NOTIFICATION_ID, buildNotification(status));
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
            boolean avmActive = false;
            try {
                avmActive = AvmForegroundMonitor.isAvmActive(this);
            } catch (Throwable ignored) {
            }
            if (avmActive) {
                AppLog.w(TAG, "AVM active on destroy, keep hooked engine for 360");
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
