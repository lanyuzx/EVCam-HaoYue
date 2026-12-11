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

    private static final String NOTIF_OK = "四路录制中，存储满后自动覆盖";
    private static final String NOTIF_STALL = "EVS 断流，正在重启采集…";
    private static final String NOTIF_RESTART = "EVS 采集进程已退出，正在重启…";
    private static final String NOTIF_AVM = "360 占用摄像头，EVS 录制已暂停";
    private static final String NOTIF_RESUME = "360 已退出，正在恢复 EVS 录制…";
    private static final String NOTIF_FORCE = "EVS 已强制启动，原生 360 暂停（重启车机恢复）";

    /** 供 Activity 判断 EVS 是否正在录制。 */
    private static volatile boolean sRunning = false;
    private static volatile boolean sAvmPaused = false;
    private static volatile EvsRecordingService sInstance = null;
    /** Activity 预览订阅；Service 持有唯一 EVS 客户端，预览从这里取帧。 */
    private static volatile EvsRawClient.Listener sPreviewListener = null;

    public static boolean isRunning() {
        return sRunning;
    }

    /** Activity 订阅预览帧；传 null 表示 Activity 暂停/销毁。 */
    public static void setPreviewListener(EvsRawClient.Listener listener) {
        sPreviewListener = listener;
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        if (c != null) c.setPreviewListener(hasAnyPreviewListener() ? dispatchListener() : null);
    }

    private static boolean hasAnyPreviewListener() {
        return sPreviewListener != null || sAuxPreviewListener != null
                || sPreviewCardListener != null || sWidgetListener != null
                || sStreamListener != null;
    }

    /**
     * MJPEG/网络推流的订阅者（23 款 EVS 路径用）。
     *
     * <p>Camera2 路径由 GL 直接读帧，无需此监听；EVS 路径没有 GL，
     * 只能从预览分发里取 Bitmap 转 JPEG 推流。
     */
    private static volatile EvsRawClient.Listener sStreamListener = null;

    public static void setStreamListener(EvsRawClient.Listener listener) {
        sStreamListener = listener;
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        if (c != null) {
            // 推流需要哪一路由调用方在帧回调里自己筛，这里放开全部。
            c.setWantedCameraMask(0);
            c.setPreviewListener(hasAnyPreviewListener() ? dispatchListener() : null);
        }
    }

    /** 补盲等辅助模块订阅预览帧（与 Activity 预览共用同一路采集）。 */
    private static volatile EvsRawClient.Listener sAuxPreviewListener = null;

    public static void setAuxPreviewListener(EvsRawClient.Listener listener) {
        sAuxPreviewListener = listener;
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        if (c != null) {
            // 补盲只显示左/右两路（cam1 右、cam2 左），订阅期间只转换这两路；
            // 但桌面卡片需要四路，卡片在显示时保持全量转换。
            int mask = (listener != null && sPreviewCardListener == null)
                    ? AUX_CAMERA_MASK : 0;
            c.setWantedCameraMask(mask);
            c.setPreviewListener(hasAnyPreviewListener() ? dispatchListener() : null);
        }
    }

    /** 补盲需要的机位：cam1 右、cam2 左。 */
    private static final int AUX_CAMERA_MASK = (1 << 1) | (1 << 2);

    /** 桌面四路预览卡片的订阅者；需要全部四路。 */
    private static volatile EvsRawClient.Listener sPreviewCardListener = null;

    /**
     * 桌面预览卡片订阅四路帧。
     *
     * <p>卡片需要全部四路，所以订阅时把机位掩码放开（补盲在时应以补盲为准）。
     */
    public static void setPreviewCardListener(EvsRawClient.Listener listener) {
        sPreviewCardListener = listener;
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        if (c != null) {
            // 卡片要四路；补盲同时存在时仍只要左右两路，避免抢带宽。
            int mask = 0;
            if (sAuxPreviewListener != null) {
                mask = AUX_CAMERA_MASK;
            }
            c.setWantedCameraMask(mask);
            c.setPreviewListener(hasAnyPreviewListener() ? dispatchListener() : null);
        }
    }

    public static boolean hasPreviewCard() {
        return sPreviewCardListener != null;
    }

    /** 是否有补盲窗、桌面卡片或小部件在订阅（这些需要更高的出帧优先级）。 */
    public static boolean hasExtraPreviewConsumers() {
        return sAuxPreviewListener != null
                || sPreviewCardListener != null
                || sWidgetListener != null;
    }

    /** 桌面小部件订阅者：低频刷新用，和卡片共用同一帧源。 */
    private static volatile EvsRawClient.Listener sWidgetListener = null;

    public static void setWidgetListener(EvsRawClient.Listener listener) {
        sWidgetListener = listener;
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        AppLog.i("PreviewCardWidget", "setWidgetListener listener=" + (listener != null)
                + " service=" + (service != null) + " client=" + (c != null));
        if (c != null) {
            c.setPreviewListener(hasAnyPreviewListener() ? dispatchListener() : null);
        }
    }

    /** 把同一帧同时分发给 Activity 预览、补盲和桌面卡片，避免多开一路采集。 */
    private static EvsRawClient.Listener dispatchListener() {
        return new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                EvsRawClient.Listener a = sPreviewListener;
                if (a != null) a.onFrame(cameraId, bitmap);
                EvsRawClient.Listener b = sAuxPreviewListener;
                if (b != null) b.onFrame(cameraId, bitmap);
                EvsRawClient.Listener c = sPreviewCardListener;
                if (c != null) c.onFrame(cameraId, bitmap);
                EvsRawClient.Listener w = sWidgetListener;
                if (w != null) w.onFrame(cameraId, bitmap);
                EvsRawClient.Listener s = sStreamListener;
                if (s != null) s.onFrame(cameraId, bitmap);
            }

            @Override public void onConnectionChanged(boolean connected) {
                EvsRawClient.Listener a = sPreviewListener;
                if (a != null) a.onConnectionChanged(connected);
                EvsRawClient.Listener b = sAuxPreviewListener;
                if (b != null) b.onConnectionChanged(connected);
                EvsRawClient.Listener c = sPreviewCardListener;
                if (c != null) c.onConnectionChanged(connected);
            }
        };
    }

    public static boolean isEvsConnected() {
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        return c != null && c.isConnected();
    }

    public static long getEvsLastFrameUptime() {
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        return c != null ? c.getLastFrameUptime() : 0;
    }

    public static String getEvsFrameCountSummary() {
        EvsRecordingService service = sInstance;
        EvsRawClient c = service != null ? service.client : null;
        return c != null ? c.getFrameCountSummary() : "";
    }

    /** 供 Activity 显示：是否因为 360/倒车占用而暂停。 */
    public static boolean isAvmPaused() {
        return sAvmPaused;
    }

    /** 最近一次 AVM 采集端自动恢复的结论；没有尝试过时返回 null。 */
    public static String getAvmRecoveryNote() {
        return sLastAvmRecoveryNote;
    }

    private static String explainRecovery(AvmColdStartRecovery.Result r) {
        String msg = r.message == null ? "" : r.message;
        if (r.ok) return "AVM 采集端已恢复。";
        if (msg.contains("retry gap")) return "自动恢复已尝试过，稍后会自动重试。";
        if (msg.contains("需要重启车机")) {
            return "已自动安装 AVM 采集模块，需要重启车机一次才能生效。\n\n"
                    + "重启后 EVCam 会自动接管采集，不需要再做任何设置。";
        }
        if (msg.contains("请重启车机一次")) {
            return "AVM 采集模块已安装但还没生效，请重启车机一次。\n\n"
                    + "重启后 EVCam 会自动接管采集。";
        }
        if (msg.contains("自动安装失败")) {
            return "AVM 采集模块自动安装失败。\n" + rootDiagLine() + "\n" + msg;
        }
        if (msg.contains("与采集 hook 不兼容")) {
            return "本批次车机的原厂 AVM 与采集方式不兼容。\n\n"
                    + "EVCam 靠替换 liblitecamdev.so 里的 LiteCameraFrame 抓帧，"
                    + "这台车的 AVM 里没有这个接口，所以重启多少次都不会有画面。\n\n"
                    + "这不是配置问题，也不是模块没装好——请把下面这行发给作者：\n"
                    + msg;
        }
        // 附带身份/诊断信息，用户截图就能定位是"签名没生效"还是"授权掉了"。
        String diag = rootDiagLine();
        if (msg.contains("local adb unauthorized")) {
            return "EVCam 拿不到 root：本地 ADB 未授权。\n"
                    + diag + "\n\n"
                    + "请任选一种方式，装好后重新打开 EVCam：\n"
                    + "① 装「platform（平台版）」APK（需先卸载普通版），它会自带 shell 权限；\n"
                    + "② 或在车机「开发者选项」里打开 USB 调试，重新授权一次。";
        }
        if (msg.startsWith("root command failed")) {
            return "自动恢复命令没有成功。\n" + diag + "\n原因：" + msg
                    + "\n\n请检查 Magisk 是否允许 EVCam 使用 root，或改用 platform（平台版）。";
        }
        if (msg.startsWith("root unavailable")) {
            return "自动恢复需要 root 权限，当前 EVCam 无法执行 su。\n" + diag
                    + "\n\n请在 Magisk 中允许 EVCam 使用 root，或改用 platform（平台版）。";
        }
        if (msg.startsWith("unsupported firmware")) {
            return "当前固件不支持自动恢复：" + msg;
        }
        if (msg.startsWith("unsafe state") || msg.startsWith("state changed")) {
            if (msg.contains("parked=false") && msg.contains("gear=null")) {
                return "暂时读不到原厂挡位状态（AVM 状态日志刚重启），稍后会自动重试。";
            }
            return "当前不在停车、原车影像空闲状态，不会自动重启 AVM；停车后会再试一次。";
        }
        if (msg.contains("hook 未加载")) return "模块已生效但 hook 未加载，请重新安装模块。";
        if (msg.startsWith("restart failed")) return "自动恢复未成功：" + msg;
        return null;
    }

    // 看门狗参数
    private static final long WATCHDOG_INTERVAL_MS = 6000;
    private static final long STALL_MS = 15000;
    private static final long RESTART_COOLDOWN_MS = 30000;
    private static final int STALE_CHECKS_TO_RESTART = 2;
    /** 23 款采集端自动恢复：服务启动后先观察一段时间，避免和开机挂钩竞争。 */
    private static final long AVM_RECOVERY_SETTLE_MS = 3000;
    /** 启动时的那次恢复是否已尝试过（只放宽一次挡位/车速要求）。 */
    private volatile boolean startupRecoveryDone;
    /** 最近一次自动恢复的结论，供界面解释“为什么还没出流”。 */
    private static volatile String sLastAvmRecoveryNote;
    private final java.util.concurrent.atomic.AtomicBoolean avmRecoveryRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 360/倒车检测轮询：100ms，尽量在原车引擎打开摄像头前释放 EVS */
    private static final long AVM_WATCH_INTERVAL_MS = 100;
    /** 授权/试用检查间隔：没必要每 6 秒读一次试用记录。 */
    private static final long TRIAL_CHECK_INTERVAL_MS = 60_000;

    private final Object lifecycleLock = new Object();
    private volatile EvsRawClient client;
    private volatile EvsRecordingManager manager;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;
    private EvsUsbRelay usbRelay;

    private volatile boolean running = false;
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

    public static void start(Context context) {
        // 未激活但试用期内允许录制；试用到期后拒绝启动。
        if (!LicenseManager.isActivated(context) && !TrialManager.isActive(context)) {
            AppLog.w(TAG, "未激活或试用期已届满，忽略 EVS 录制启动请求");
            return;
        }
        Intent intent = new Intent(context, EvsRecordingService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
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
        if (running) {
            return START_STICKY;
        }
        running = true;
        sRunning = true;
        serviceStartedAt = SystemClock.uptimeMillis();
        lastRestartAt = serviceStartedAt;
        acquireWakeLock();
        usbRelay = new EvsUsbRelay(this);
        new Thread(this::startRecording, "EvsServiceStart").start();
        startWatchdog();
        startAvmWatch();
        return START_STICKY;
    }

    /**
     * 识别车辆环境并应用到 {@link AppConfig}，失败不影响录制。
     */
    private void applyCarProfile() {
        // 先用缓存立刻定车型，保证采集能马上开始。
        // 实车日志显示：ensureDetected + retryNameProbeIfNeeded 里的 root 探测
        // 会连续卡 11 秒（su 5s + 5 个 magisk 路径各 2s），把出流整整推迟 11 秒。
        try {
            CarEnvironmentProbe.Profile cached = CarProfileStore.cachedProfile(this);
            if (cached != null) {
                AppConfig.setAvmHookOverride(cached == CarEnvironmentProbe.Profile.AVM_HOOK);
                AppLog.i(TAG, "car profile (cached) = " + cached);
            }
        } catch (Throwable ignored) {
        }
        // 完整的探测（含 root 命令）挪到后台线程，不挡首帧。
        new Thread(() -> {
            try {
                CarEnvironmentProbe.Profile profile = CarProfileStore.ensureDetected(this);
                AppConfig.setAvmHookOverride(profile == CarEnvironmentProbe.Profile.AVM_HOOK);
                AppLog.i(TAG, "car profile = " + profile
                        + " fp=" + CarProfileStore.cachedFingerprint(this)
                        + " proc=" + CarProfileStore.avmProcess(this)
                        + " pkg=" + CarProfileStore.factoryPackage(this)
                        + " socket=" + CarProfileStore.avmSocket(this));
                // 首次安装时 hook 可能还没起来，名字没探到；补探放在车型判定之后，
                // 且同样在后台，不影响已经开始的采集。
                CarProfileStore.retryNameProbeIfNeeded(this);
            } catch (Throwable t) {
                AppLog.w(TAG, "applyCarProfile failed: " + t);
            }
        }, "CarProfileProbe").start();
    }

    /**
     * 一行 root 身份诊断，直接显示在恢复失败的提示里。
     *
     * <p>区分三种情况，用户截图即可定位：
     * <ul>
     *   <li>uid=2000 → 平台版已生效，是 Magisk 没给授权</li>
     *   <li>uid≠2000 但装的是平台版 → 系统没认这个签名，sharedUserId 没生效</li>
     *   <li>uid≠2000 → 装的是普通版，需要 ADB 授权</li>
     * </ul>
     */
    private static String rootDiagLine() {
        int uid = android.os.Process.myUid();
        String who = uid == 2000 ? "platform/shell（平台版已生效）" : "普通 App";
        EvsRecordingService svc = sInstance;
        String su;
        try {
            su = EvsCaptureStarter.describeRootAccess(svc == null ? null : svc.getApplicationContext());
        } catch (Throwable t) {
            su = "describe failed: " + t;
        }
        return "当前身份：uid=" + uid + " " + who
                + "；test-keys=" + isTestKeys()
                + "；su=" + su;
    }

    /** 车机是否是 test-keys 构建（决定 platform 平台签名能否生效）。 */
    private static String isTestKeys() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", "ro.build.tags"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String tags = r.readLine();
            r.close();
            return tags == null ? "unknown" : tags.trim();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private void startRecording() {
        try {
            if (destroyed) return;
            // 先做一次车辆环境识别：不同批次的 23 款固件号不同，
            // 按平台代号归类后再决定采集方案，避免固件号写死导致识别失败。
            applyCarProfile();
            // 启动时先确认 360/倒车是否已经在前台。
            // 只有“已确认”的 AVM 才避让；单纯 VIDEO_REQUEST_AVM=1 不会触发，
            // 避免属性常驻 1 的车辆被误判成永久暂停、界面空白。
            final boolean hookOnly = EvsCaptureStarter.isAvmHookOnlyMode();
            AppLog.i(TAG, "采集启动: " + CaptureProbe.buildQuickLine(this));
            boolean avmAtStart = false;
            if (!hookOnly) {
                try {
                    avmAtStart = AvmForegroundMonitor.isAvmConfirmed(this);
                } catch (Throwable t) {
                    AppLog.w(TAG, "startup AVM check failed: " + t.getMessage());
                }
            }
            if (avmAtStart) {
                avmPaused = true;
                sAvmPaused = true;
                updateNotification(NOTIF_AVM);
                AppLog.w(TAG, "AVM active at startup, defer daemon start: "
                        + AvmForegroundMonitor.describe(this));
            } else {
                try {
                    // ensureOrUpgrade：覆盖安装后如果旧 daemon 还在跑，会自动替换成
                    // 当前 APK 自带的新版本（v113 为 10fps daemon）。
                    EvsCaptureStarter.Result result = EvsCaptureStarter.ensureOrUpgrade(this);
                    if (!result.ok) {
                        AppLog.w(TAG, "daemon start/upgrade failed: " + result.message);
                    }
                    Thread.sleep(1200);
                } catch (Throwable t) {
                    AppLog.e(TAG, "ensure daemon failed", t);
                }
            }

            if (destroyed) return;
            EvsRawClient newClient = new EvsRawClient(new EvsRawClient.Listener() {
                @Override public void onFrame(int cameraId, Bitmap bitmap) {
                    // 预览帧通过 setPreviewListener 动态分发。
                }

                @Override public void onConnectionChanged(boolean connected) {
                    AppLog.i(TAG, "recording evs connected=" + connected);
                    if (connected) {
                        lastHealthy = true;
                        if (!avmPaused) {
                            updateNotification(EvsCaptureStarter.wasForceUsed()
                                    ? NOTIF_FORCE : NOTIF_OK);
                        }
                    } else if (avmPaused) {
                        updateNotification(NOTIF_AVM);
                    } else {
                        updateNotification(NOTIF_STALL);
                    }
                }
            }, true, EvsCaptureStarter.isAvmHookOnlyMode()
                    ? CarProfileStore.effectiveAvmSocket(this) : EvsRawClient.SOCKET_EVS);
            // 预览转换与 Activity 是否在前台无关：补盲窗等辅助模块也要持续拿到帧。
            newClient.setPreviewListener(dispatchListener());
            EvsRecordingManager newManager = new EvsRecordingManager(this);

            // 与 onDestroy 串行化，避免“服务已销毁又开始录”的幽灵录制。
            synchronized (lifecycleLock) {
                if (destroyed) return;
                client = newClient;
                manager = newManager;
                newManager.start(newClient);
                newClient.start();
            }
            updateNotification(avmPaused
                    ? NOTIF_AVM
                    : (EvsCaptureStarter.wasForceUsed() ? NOTIF_FORCE : NOTIF_OK));
            AppLog.i(TAG, "EVS recording service started, force="
                    + EvsCaptureStarter.wasForceUsed());
            // 23 款推流：录制服务是唯一持续拿帧的地方，在这里拉起最可靠。
            // ensureRunning 内部会判断开关和是否已运行，幂等。
            try {
                com.kooo.evcam.stream.MjpegStreamManager.ensureRunning(this);
            } catch (Throwable t) {
                AppLog.w(TAG, "ensureRunning stream failed: " + t);
            }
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
                long uptime = SystemClock.uptimeMillis();
                if (uptime - lastTrialCheckAt >= TRIAL_CHECK_INTERVAL_MS) {
                    lastTrialCheckAt = uptime;
                    if (!LicenseManager.isActivated(this) && !TrialManager.isActive(this)) {
                        AppLog.w(TAG, "试用期已届满，停止 EVS 录制服务");
                        stopSelf();
                        break;
                    }
                }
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
        // 只有「纯 AVM hook 车型」才跳过：hook 跑在 AVM 进程内部，与 360 共用相机。
        // 24 款会被判成 AVM hook 但实际走 EVS，必须启动监控，否则 360 一来
        // 没有任何人通知 daemon 让出摄像头，直接卡死黑屏。
        if (EvsCaptureStarter.isAvmHookOnlyMode()) {
            // 23 款 hook 跑在 ecarx_avm 内部，与本车 360 共用相机，不存在抢占；
            // 不要因为 360 在前台就暂停录制。
            AppLog.i(TAG, "AVM hook mode: skip AVM pause monitor");
            return;
        }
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
        try {
            active = AvmForegroundMonitor.isAvmActive(this);
        } catch (Throwable t) {
            return;
        }
        if (active && !avmPaused && !avmResuming) {
            pauseForAvm();
        } else if (!active && avmPaused && !avmResuming) {
            resumeAfterAvm();
        }
    }

    /**
     * 原生 360 / 倒车影像在前台：立即停录 + 杀掉 daemon，释放 EVS camera。
     * 不杀 daemon 的话它会一直占着 avm 摄像头，原生 360 打开就会卡死。
     */
    private void pauseForAvm() {
        // 纯 AVM hook 车型（23 款）没有 EVS daemon，停不停都无意义，直接跳过。
        // 其它车型（含 24 款）一律让出摄像头——宁可多停一次，也不能让 360 卡死。
        // fresh=true：让位不能等缓存过期。
        if (EvsCaptureStarter.isAvmHookOnlyMode(true)) return;
        if (avmPaused) return;
        avmPaused = true;
        sAvmPaused = true;
        staleChecks = 0;
        AppLog.w(TAG, "AVM foreground, pause EVS recording: "
                + AvmForegroundMonitor.describe(this));
        updateNotification(NOTIF_AVM);
        // 先杀 daemon，尽快把 EVS camera 让给原生 360/倒车
        try {
            EvsCaptureStarter.stopDaemon(this);
        } catch (Throwable t) {
            AppLog.w(TAG, "stopDaemon failed: " + t.getMessage());
        }
        // 再关闭当前分段，保证 mp4 的 moov 完整
        EvsRecordingManager m = manager;
        if (m != null) {
            try {
                m.stop();
            } catch (Throwable t) {
                AppLog.w(TAG, "manager stop failed: " + t.getMessage());
            }
        }
    }

    private void resumeAfterAvm() {
        // 注意：这里不能用 isEvsSocketAvailable() 判断。
        // pauseForAvm 已经把 daemon 杀掉，socket 必然不存在，
        // 用 socket 判断会直接 return，导致永远恢复不了。
        // 真正的闸门是 avmPaused —— 只有“之前因 360 暂停过”才需要恢复。
        if (!avmPaused) return;
        avmPaused = false;
        sAvmPaused = false;
        avmResuming = true;
        AppLog.i(TAG, "AVM left, resume EVS recording: "
                + AvmForegroundMonitor.describe(this));
        updateNotification(NOTIF_RESUME);
        new Thread(() -> {
            try {
                // 静默期已在 AvmForegroundMonitor 中保证；这里再复查一次，
                // 防止 360 在恢复瞬间重新进入，或原车引擎还没释放完摄像头。
                if (AvmForegroundMonitor.isAvmConfirmed(this)) {
                    avmPaused = true;
                    sAvmPaused = true;
                    updateNotification(NOTIF_AVM);
                    AppLog.w(TAG, "AVM re-entered before resume, keep paused");
                    return;
                }
                EvsCaptureStarter.Result r = EvsCaptureStarter.restartDaemon(this);
                AppLog.i(TAG, "AVM resume daemon ok=" + r.ok + " msg=" + r.message);
                if (!r.ok && "AVM active".equals(r.message)) {
                    avmPaused = true;
                    sAvmPaused = true;
                    updateNotification(NOTIF_AVM);
                    AppLog.w(TAG, "AVM became active while resuming, keep paused");
                    return;
                }
                EvsRecordingManager m = manager;
                EvsRawClient c = client;
                if (!destroyed && m != null && c != null) {
                    m.start(c);
                }
                lastRestartAt = SystemClock.uptimeMillis();
                updateNotification(m != null && m.isRunning() ? NOTIF_OK : NOTIF_RESUME);
            } catch (Throwable t) {
                AppLog.e(TAG, "resumeAfterAvm failed", t);
            } finally {
                avmResuming = false;
            }
        }, "EvsAvmResume").start();
    }

    /** 距离最近一帧的时间；从未出帧返回 Long.MAX_VALUE。 */
    private long lastFrameAgeMs() {
        long last = getEvsLastFrameUptime();
        if (last <= 0) return Long.MAX_VALUE;
        return SystemClock.uptimeMillis() - last;
    }

    private void checkHealth() {
        try {
            // 首轮 ensure() 可能还在执行（本地 ADB 最坏 20 多秒），先别抢着重启。
            if (!initialStartDone || avmPaused || avmResuming) return;
            if (EvsCaptureStarter.isAvmHookOnlyMode()) {
                // 已经在正常出帧就什么都不用做：不要再去连一次 socket。
                // 以前每 6 秒空连一次 @evcam_avm 再断开，hook 侧日志会刷：
                //   frame client connected fd=7 clients=2
                //   frame client closed    fd=7 clients=1
                // 既没用又干扰排查。
                EvsRawClient rc = client;
                boolean flowing = rc != null && rc.isConnected();
                long frameAge = lastFrameAgeMs();
                if (flowing && frameAge <= 3000) {
                    staleChecks = 0;
                    if (!lastHealthy) {
                        lastHealthy = true;
                        updateNotification(NOTIF_OK);
                    }
                    return;
                }
                // 没出流时先留证据（每分钟一条探测摘要），再尝试自愈。
                CaptureProbe.periodic(this, "hook-health", null);
                // 采集端缺失时自动恢复：装模块 / 重启 AVM / 校验原厂健康。
                // 已在监听时 checkAvmCapture 内部直接返回，不会重复动作。
                checkAvmCapture();
                return;
            }
            EvsRawClient c = client;
            boolean connected = c != null && c.isConnected();
            long now = SystemClock.uptimeMillis();
            long last = c != null ? c.getLastFrameUptime() : 0;
            long connectedAt = c != null ? c.getConnectedAtUptime() : 0;
            // 用「最后帧 / 本次连接」的较大值，避免重连后用旧帧时间误判断流。
            long ref = Math.max(last, connectedAt);
            long since = ref != 0 ? now - ref : Long.MAX_VALUE;
            boolean stale = connected && ref != 0 && since > STALL_MS;

            if (connected && !stale) {
                staleChecks = 0;
                if (!lastHealthy) {
                    lastHealthy = true;
                    updateNotification(NOTIF_OK);
                }
                return;
            }

            if (stale) {
                staleChecks++;
                if (staleChecks < STALE_CHECKS_TO_RESTART) return;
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
            AppLog.i(TAG, "watchdog restart result ok=" + r.ok + " msg=" + r.message);
        } catch (Throwable t) {
            AppLog.e(TAG, "watchdog check failed", t);
        }
    }

    /**
     * 23 款：采集端缺失时自动恢复。
     *
     * <p>App 刚启动后的第一次恢复用<b>启动模式</b>：不再等 P 挡和零车速，
     * 只要原厂 360/倒车/工厂模式没在用就尝试重启 AVM，避免行驶中长时间没画面。
     * 启动模式只放宽「挡位和车速」，原厂影像占用的检查一条都不放松——
     * 原车 360 或倒车正在用相机时依然绝不动作。
     *
     * <p>启动模式只尝试一次；失败后回到严格模式，等停车时再恢复。
     * 采集端已在监听时不动作，交给 EvsRawClient 自己重连。
     */
    private void checkAvmCapture() {
        if (avmPaused || EvsCaptureStarter.isSocketAvailable()) return;
        if (SystemClock.uptimeMillis() - serviceStartedAt < AVM_RECOVERY_SETTLE_MS) return;
        if (!avmRecoveryRunning.compareAndSet(false, true)) return;
        final boolean startupAttempt = !startupRecoveryDone;
        new Thread(() -> {
            try {
                AvmColdStartRecovery.Result r =
                        AvmColdStartRecovery.tryRecover(this, false, startupAttempt);
                if (startupAttempt) {
                    // 启动这次机会用掉就不再放宽，避免反复在行驶中重启 AVM。
                    startupRecoveryDone = true;
                }
                AppLog.i(TAG, "AVM auto recovery" + (startupAttempt ? "(startup)" : "")
                        + ": " + r);
                sLastAvmRecoveryNote = explainRecovery(r);
                if (r.performed && r.ok) {
                    lastRestartAt = SystemClock.uptimeMillis();
                    updateNotification(NOTIF_RESUME);
                }
            } catch (Throwable t) {
                AppLog.e(TAG, "AVM auto recovery failed", t);
            } finally {
                avmRecoveryRunning.set(false);
            }
        }, "EvsAvmRecovery").start();
    }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "23豪越L四眼卫士录制", NotificationManager.IMPORTANCE_LOW);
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
                .setContentTitle("23豪越L四眼卫士 EVS 录制中")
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
        avmPaused = false;
        sAvmPaused = false;
        avmResuming = false;
        stopWatchdog();
        stopAvmWatch();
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
        releaseWakeLock();
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
