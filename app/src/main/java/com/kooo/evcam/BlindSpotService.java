package com.kooo.evcam;

import android.app.ActivityManager;
import android.app.Service;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Display;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

import com.kooo.evcam.camera.MultiCameraManager;
import com.kooo.evcam.camera.SingleCamera;

/**
 * 补盲选项服务
 * 负责管理主屏悬浮窗和副屏显示
 */
public class BlindSpotService extends Service {
    private static final String TAG = "BlindSpotService";
    private static BlindSpotService sInstance;

    private WindowManager secondaryWindowManager;
    private View secondaryFloatingView;
    private TextureView secondaryTextureView;
    private Surface secondaryCachedSurface;
    private View secondaryBorderView;
    private SingleCamera secondaryCamera;
    private String secondaryDesiredCameraPos = null; // 目标副屏摄像头位置

    private MainFloatingWindowView mainFloatingWindowView;
    private BlindSpotFloatingWindowView dedicatedBlindSpotWindow;
    private BlindSpotFloatingWindowView previewBlindSpotWindow;
    private boolean isMainTempShown = false; // 是否为主屏临时显示
    private boolean isSecondaryAdjustMode = false;
    private int secondaryAttachedDisplayId = -1;
    
    // 超视模式双悬浮窗
    private BlindSpotFloatingWindowView supervisionLeftWindow;  // 左视悬浮窗
    private BlindSpotFloatingWindowView supervisionRightWindow; // 右视悬浮窗
    private boolean isSupervisionModeActive = false; // 超视模式是否激活
    private boolean wasSupervisionModeActiveBeforeDoor = false; // 车门打开前超视模式是否激活（用于恢复）
    
    // 长视模式双悬浮窗（转向灯触发）
    private BlindSpotFloatingWindowView longViewLeftWindow;  // 长视模式左悬浮窗
    private BlindSpotFloatingWindowView longViewRightWindow; // 长视模式右悬浮窗
    private boolean isLongViewModeActive = false; // 长视模式是否激活
    
    // 预创建的补盲窗口池（用于快速显示）
    private BlindSpotFloatingWindowView preCreatedLeftWindow;  // 预创建的左窗口
    private BlindSpotFloatingWindowView preCreatedRightWindow; // 预创建的右窗口
    private boolean isPreCreatedWindowsReady = false; // 预创建窗口是否已准备好

    private LogcatSignalObserver logcatSignalObserver;
    private VhalSignalObserver vhalSignalObserver;
    private CarSignalManagerObserver carSignalManagerObserver;
    private DoorSignalObserver doorSignalObserver; // 车门联动观察者
    // 23 款 VF11：原厂 AVM 进程内经 hook 回传的挡位/转向灯
    private AvmStateClient avmStateClient;
    private AvmTurnLightLogObserver turnLightLogObserver;
    private volatile boolean avmLeftOn;
    private volatile boolean avmRightOn;
    private volatile long avmLastTurnAt;
    /** 最近一次读到的车速（km/h），来自 AVM 状态日志，每秒更新。 */
    private volatile int lastVehicleSpeedKmh;
    /** 上次处理的方向灯值，用于去重：原厂日志会持续重复上报同一个值。 */
    private volatile int lastTurnLightValue = Integer.MIN_VALUE;
    /** 是否已经收到过车速；没收到时不做车速判断，避免启动初期误拦补盲。 */
    private volatile boolean speedKnown;
    /** 最近一次收到车速的时间（uptime），用于判断数据是否已过期。 */
    private volatile long lastSpeedAtUptime;
    /** 车速超过这么久没更新就视为未知，避免日志断流后一直用旧值。 */
    private static final long SPEED_STALE_MS = 5000;
    /** 车速峰值窗口：覆盖日志每秒一条 + 管道延迟（实测约 1.4 秒）。 */
    private static final long SPEED_PEAK_WINDOW_MS = 4000;
    /** 最近若干次车速样本，用于取窗口内峰值。 */
    private final int[] speedSamples = new int[8];
    private final long[] speedSampleAt = new long[8];
    private int speedSamplePos;
    /** 后台采样的「原厂 360 是否在前台」结果，供补盲触发时做最终确认。 */
    private volatile boolean avmForegroundSample;
    private volatile boolean avmSampleRunning;
    /** 采样间隔：200ms 足够覆盖转向灯触发的时机，又不至于太耗电。 */
    private static final long AVM_SAMPLE_INTERVAL_MS = 200;
    private final Handler hideHandler = new Handler(Looper.getMainLooper());
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable hideRunnable;
    private Runnable signalKeepAliveRunnable; // 信号保活计时器（debounce）
    private static final long SIGNAL_KEEPALIVE_MS = 1200; // 1.2秒无信号视为转向灯已关闭（约3个闪烁周期）
    // volatile：采样线程要读它判断是否撤窗，主线程会频繁改写。
    private volatile String currentSignalCamera = null; // 当前转向灯触发的摄像头
    private Runnable secondaryRetryRunnable;
    private int secondaryRetryCount = 0;
    private String previewCameraPos = null;

    private AppConfig appConfig;
    private DisplayManager displayManager;

    // 全景影像避让
    private Runnable avmCheckRunnable;
    private boolean isAvmAvoidanceActive = false; // 当前是否处于避让状态（AVM或自身前台）
    private int avmDeactivateCount = 0; // 连续未检测到AVM前台的次数（去抖）
    private static final int AVM_DEACTIVATE_THRESHOLD = 2; // 连续2次（2秒）未检测到才解除避让
    private static final long AVM_CHECK_INTERVAL_MS = 1000; // 前台检测轮询间隔
    private static volatile boolean isSelfInForeground = false; // EVCam自身Activity是否在前台（生命周期驱动）

    /** MainActivity.onResume 时调用 */
    public static void notifySelfForeground() {
        isSelfInForeground = true;
    }

    /** MainActivity.onPause 时调用 */
    public static void notifySelfBackground() {
        isSelfInForeground = false;
    }

    /**
     * 获取当前补盲活跃的摄像头位置（供 MJPEG 流等外部消费者轮询）。
     * 优先级：转向灯信号 > 预览信号 > null（无补盲活跃）。
     * 注意：long_view / 车门补盲等特殊标记也会返回，调用方需自行判断有效性。
     */
    public static String getActiveBlindSpotCamera() {
        BlindSpotService inst = sInstance;
        if (inst == null) return null;
        if (inst.currentSignalCamera != null) return inst.currentSignalCamera;
        if (inst.previewCameraPos != null) return inst.previewCameraPos;
        return null;
    }

    /**
     * 检查是否有活跃的摄像头悬浮窗（补盲悬浮窗、常驻悬浮窗、副屏、超视模式、长视模式）正在使用摄像头。
     * 用于 MainActivity.onPause() 判断是否应该保持摄像头连接。
     */
    public static boolean hasActiveCameraWindows() {
        BlindSpotService inst = sInstance;
        if (inst == null) return false;
        return inst.mainFloatingWindowView != null
                || inst.secondaryFloatingView != null
                || inst.dedicatedBlindSpotWindow != null
                || inst.supervisionLeftWindow != null
                || inst.supervisionRightWindow != null
                || inst.longViewLeftWindow != null
                || inst.longViewRightWindow != null;
    }

    /**
     * 重新启动超视模式窗口的摄像头预览（用于应用从后台返回前台时）
     */
    public static void restartSupervisionCameraPreview() {
        BlindSpotService inst = sInstance;
        if (inst == null) return;
        if (inst.supervisionLeftWindow != null) {
            inst.supervisionLeftWindow.restartCameraPreview();
        }
        if (inst.supervisionRightWindow != null) {
            inst.supervisionRightWindow.restartCameraPreview();
        }
    }

    // 定制键唤醒
    private boolean isCustomKeyPreviewShown = false; // 定制键唤醒的预览是否已显示

    private WindowManager mockControlWindowManager;
    private View mockControlView;
    private WindowManager.LayoutParams mockControlParams;

    private BroadcastReceiver supervisionModeReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        appConfig = new AppConfig(this);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        initSignalObserver();
        initAvmAvoidance();
        // 后台持续采样原厂 360 是否在前台，供转向灯触发时做最终确认。
        startAvmForegroundSampler();
        initCustomKeyWakeup();
        initSupervisionModeReceiver();
        
        // 预创建补盲窗口（在后台线程中）
        preCreateBlindSpotWindows();
    }
    
    /**
     * 预创建补盲窗口，用于快速显示
     * 在服务启动时后台创建窗口，避免转向灯触发时再创建导致的延迟
     */
    private void preCreateBlindSpotWindows() {
        if (!appConfig.isTurnSignalLinkageEnabled() && !appConfig.isLongViewModeEnabled()) {
            AppLog.d(TAG, "转向灯联动和长视模式都未启用，跳过预创建窗口");
            return;
        }
        
        // 在后台线程预创建窗口
        new Thread(() -> {
            try {
                Thread.sleep(2000); // 延迟2秒，等待服务完全启动
                
                if (!WakeUpHelper.hasOverlayPermission(this)) {
                    AppLog.d(TAG, "无悬浮窗权限，跳过预创建窗口");
                    return;
                }
                
                mainHandler.post(() -> {
                    try {
                        // 预创建左窗口
                        if (preCreatedLeftWindow == null) {
                            preCreatedLeftWindow = new BlindSpotFloatingWindowView(this, false);
                            preCreatedLeftWindow.setCameraPos("left");
                            AppLog.d(TAG, "✅ 预创建左补盲窗口完成");
                        }
                        
                        // 预创建右窗口
                        if (preCreatedRightWindow == null) {
                            preCreatedRightWindow = new BlindSpotFloatingWindowView(this, false);
                            preCreatedRightWindow.setCameraPos("right");
                            AppLog.d(TAG, "✅ 预创建右补盲窗口完成");
                        }
                        
                        isPreCreatedWindowsReady = true;
                        AppLog.i(TAG, "✅ 补盲窗口预创建完成，准备就绪");
                    } catch (Exception e) {
                        AppLog.e(TAG, "预创建补盲窗口失败: " + e.getMessage());
                    }
                });
            } catch (InterruptedException e) {
                AppLog.e(TAG, "预创建窗口线程被中断");
            }
        }, "PreCreateBlindSpotWindows").start();
    }

    private void initSupervisionModeReceiver() {
        supervisionModeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                AppLog.i(TAG, "🎯 收到广播: " + intent.getAction());
                if ("com.kooo.evcam.SUPERVISION_MODE_CHANGED".equals(intent.getAction())) {
                    boolean enabled = intent.getBooleanExtra("enabled", false);
                    AppLog.i(TAG, "🎯 超视模式广播 received, enabled=" + enabled + ", current=" + isSupervisionModeActive);
                    if (enabled) {
                        startSupervisionMode();
                    } else {
                        stopSupervisionMode();
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter("com.kooo.evcam.SUPERVISION_MODE_CHANGED");
        // 使用RECEIVER_EXPORTED标志，允许应用内部发送的广播被接收
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(supervisionModeReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(supervisionModeReceiver, filter);
        }
        AppLog.i(TAG, "🎯 超视模式广播接收器已注册 (EXPORTED)");
    }

    private void initSignalObserver() {
        // 23 款：通道还活着就直接复用，不能每次调用都停掉重建——
        // 重建期间会有新旧两个客户端同时连 @evcam_avm_state，互相挤掉导致反复断连。
        if (AppConfig.isAvmHookDevice() && avmStateClient != null
                && (avmStateClient.isChannelFresh() || avmStateClient.isConnected())) {
            AppLog.d(TAG, "AVM state observer alive, keep existing connection");
            return;
        }

        // 停止旧的观察者
        stopSignalObservers();

        // 23 款 VF11 实车结论：
        // - hook 进程内回调与 AVM 自身的 Vehicle_TurnLight 打灯时不更新（一直 0x00）；
        // - VHAL 属性流返回 UNAVAILABLE，CarSignalManager 未连接；
        // - 车机 AVM 适配层日志 avm_service_adatper 的 turnLight=N 是真实值（仅变化时打印）。
        // 因此转向灯以适配层日志为主信号，AVM 通道保留用于挡位等信息。
        if (AppConfig.isAvmHookDevice()) {
            initAvmStateObserver();
            initTurnLightLogObserver();
            if (appConfig.isDoorLinkageEnabled()) {
                initDoorSignalObserver();
            }
            return;
        }

        String mode = appConfig.getTurnSignalTriggerMode();
        if (appConfig.isCarSignalManagerTriggerMode()) {
            initCarSignalManagerObserver();
        } else if (appConfig.isVhalGrpcTriggerMode()) {
            initVhalSignalObserver();
        } else {
            initLogcatSignalObserver();
        }
        
        // 车门联动（独立于转向灯联动）
        if (appConfig.isDoorLinkageEnabled()) {
            initDoorSignalObserver();
        }
    }

    /**
     * 检查信号观察者是否存活，若已死亡则重新初始化。
     * 由 onStartCommand（即 update()）调用，修复观察者因连接断开、
     * 初始化失败等原因静默死亡后无法自愈的问题。
     */
    private void ensureSignalObserversAlive() {
        if (!appConfig.isBlindSpotGlobalEnabled() && !appConfig.isCustomKeyWakeupEnabled()) return;
        if (!appConfig.isTurnSignalLinkageEnabled() && !appConfig.isDoorLinkageEnabled()
                && !appConfig.isCustomKeyWakeupEnabled()) return;

        boolean needReinit = false;
        if (AppConfig.isAvmHookDevice() && avmStateClient != null) {
            // 23 款：只看原厂进程内信号通道是否还活着；通道能连上但信号
            // 还没推上来时不重连，等原厂 AVM 自己把事件调起来。
            if (!avmStateClient.isChannelFresh()) {
                AppLog.w(TAG, "AVM state channel stale, reconnecting");
                needReinit = true;
            }
        } else if (appConfig.isCarSignalManagerTriggerMode()) {
            if (carSignalManagerObserver == null || !carSignalManagerObserver.isAlive()) {
                AppLog.w(TAG, "CarSignalManager observer dead, reinitializing");
                needReinit = true;
            }
        } else if (appConfig.isVhalGrpcTriggerMode()) {
            if (vhalSignalObserver == null || !vhalSignalObserver.isAlive()) {
                AppLog.w(TAG, "VHAL observer dead, reinitializing");
                needReinit = true;
            }
        } else {
            if (logcatSignalObserver == null || !logcatSignalObserver.isAlive()) {
                AppLog.w(TAG, "Logcat observer dead, reinitializing");
                needReinit = true;
            }
        }

        if (needReinit) {
            initSignalObserver();
        }
    }

    private void initVhalSignalObserver() {        AppLog.d(TAG, "Using vehicle API trigger mode");

        vhalSignalObserver = new VhalSignalObserver(new VhalSignalObserver.TurnSignalListener() {
            @Override
            public void onTurnSignal(String direction, boolean on) {
                if (!appConfig.isBlindSpotGlobalEnabled()) return;
                if (!appConfig.isTurnSignalLinkageEnabled()) return;

                if (on) {
                    handleTurnSignal(direction);
                } else {
                    // 转向灯关闭，启动隐藏计时器
                    startHideTimer();
                }
            }

            @Override
            public void onConnectionStateChanged(boolean connected) {
                AppLog.d(TAG, "Vehicle API connection: " + (connected ? "connected" : "disconnected"));
            }
        });
        vhalSignalObserver.start();
    }

    /**
     * 23 款 VF11：接入 AVM hook 回传的原厂挡位/转向灯。
     *
     * <p>返回 false 表示当前不可用（hook 未注入或模块未安装），调用方应回退到
     * 原有的信号来源。这里只负责“建立通道”，真正的开关判断和 UI 动作仍由
     * {@link #showBlindSpotCamera(String)} / {@link #startHideTimer()} 承担。
     */
    private boolean initAvmStateObserver() {
        if (!appConfig.isBlindSpotGlobalEnabled() || !appConfig.isTurnSignalLinkageEnabled()) {
            AppLog.d(TAG, "AVM state observer skipped: blind spot or turn linkage disabled");
            return false;
        }
        // 只允许一个实例：多个客户端同时连同一个状态通道会互相挤掉，
        // 表现为连接刚建立就断开（state connected true/false 反复刷）。
        // initSignalObserver() 会被服务启动和保活检查重复调用，这里必须先拦住。
        if (avmStateClient != null) {
            if (avmStateClient.isChannelFresh() || avmStateClient.isConnected()) {
                AppLog.d(TAG, "AVM state client already running, skip duplicate");
                return true;
            }
            avmStateClient.stop();
            avmStateClient = null;
        }
        AppLog.i(TAG, "Using in-process AVM state (gear/turn-light) trigger mode; caller="
                + android.util.Log.getStackTraceString(new Throwable()).split("\n")[2]);
        avmStateClient = new AvmStateClient(new AvmStateClient.Listener() {
            @Override
            public void onAvmState(int gear, int indicators) {
                onAvmStateChanged(gear, indicators);
            }

            @Override
            public void onConnectionChanged(boolean connected) {
                AppLog.i(TAG, "AVM state connection: " + (connected ? "connected" : "disconnected"));
            }
        });
        avmStateClient.start();
        return true;
    }

    /** 把原厂原始字节翻译成左右转向灯事件，复用现有的去抖/隐藏逻辑。 */
    private void onAvmStateChanged(int gear, int indicators) {
        if (!appConfig.isBlindSpotGlobalEnabled()) return;
        if (!appConfig.isTurnSignalLinkageEnabled()) return;
        if (indicators < 0) return;

        boolean left = indicators == 0x01 || indicators == 0x03;
        boolean right = indicators == 0x02 || indicators == 0x03;
        long now = SystemClock.uptimeMillis();
        boolean leftStarted = left && !avmLeftOn;
        boolean rightStarted = right && !avmRightOn;
        boolean leftStopped = !left && avmLeftOn;
        boolean rightStopped = !right && avmRightOn;
        avmLeftOn = left;
        avmRightOn = right;

        AppLog.d(TAG, "AVM state gear=" + gear + " indicators=" + indicators
                + " left=" + left + " right=" + right);

        if (leftStarted && rightStarted) {
            // 双闪：只显示一次，避免左右窗口来回切
            avmLastTurnAt = now;
            showBlindSpotCamera("left");
        } else if (leftStarted) {
            avmLastTurnAt = now;
            showBlindSpotCamera("left");
        } else if (rightStarted) {
            avmLastTurnAt = now;
            AppLog.i(TAG, "rightStarted -> showBlindSpotCamera(right)");
            showBlindSpotCamera("right");
        } else if (leftStopped && rightStopped) {
            startHideTimer();
        } else if ((leftStopped || rightStopped) && !left && !right) {
            startHideTimer();
        }
    }

    /** 23 款：只用 CarSignalManager 取转向灯，返回是否接入成功。 */
    private boolean initCarSignalManagerTurnLightOnly() {
        try {
            if (carSignalManagerObserver != null) return true;
            carSignalManagerObserver = new CarSignalManagerObserver(this,
                    new CarSignalManagerObserver.TurnSignalListener() {
                @Override public void onTurnSignal(String direction, boolean on) {
                    if (!appConfig.isBlindSpotGlobalEnabled()) return;
                    if (!appConfig.isTurnSignalLinkageEnabled()) return;
                    AppLog.i(TAG, "turn(CarSignalManager) " + direction + " on=" + on);
                    if (on) showBlindSpotCamera(direction);
                    else startHideTimer();
                }

                @Override public void onConnectionStateChanged(boolean connected) {
                    AppLog.d(TAG, "CarSignalManager connection: "
                            + (connected ? "connected" : "disconnected"));
                }
            });
            carSignalManagerObserver.start();
            return true;
        } catch (Throwable t) {
            AppLog.w(TAG, "CarSignalManager turn source failed: " + t);
            return false;
        }
    }

    /** 23 款：VHAL 转向灯，返回是否接入成功。 */
    private boolean initVhalTurnLightOnly() {
        try {
            if (vhalSignalObserver != null) return true;
            vhalSignalObserver = new VhalSignalObserver(new VhalSignalObserver.TurnSignalListener() {
                @Override public void onTurnSignal(String direction, boolean on) {
                    if (!appConfig.isBlindSpotGlobalEnabled()) return;
                    if (!appConfig.isTurnSignalLinkageEnabled()) return;
                    AppLog.i(TAG, "turn(VHAL) " + direction + " on=" + on);
                    if (on) showBlindSpotCamera(direction);
                    else startHideTimer();
                }

                @Override public void onConnectionStateChanged(boolean connected) {
                    AppLog.d(TAG, "VHAL connection: "
                            + (connected ? "connected" : "disconnected"));
                }
            });
            vhalSignalObserver.start();
            return true;
        } catch (Throwable t) {
            AppLog.w(TAG, "VHAL turn source failed: " + t);
            return false;
        }
    }

    private void initCarSignalManagerObserver() {        AppLog.d(TAG, "Using CarSignalManager API trigger mode");

        carSignalManagerObserver = new CarSignalManagerObserver(this, new CarSignalManagerObserver.TurnSignalListener() {
            @Override
            public void onTurnSignal(String direction, boolean on) {
                if (!appConfig.isBlindSpotGlobalEnabled()) return;
                if (!appConfig.isTurnSignalLinkageEnabled()) return;

                if (on) {
                    //handleTurnSignal(direction);
                    // 转向灯打开，显示摄像头
                    // 注意：不能调用 handleTurnSignal()，因为它会触发 resetSignalKeepAlive()
                    // CarSignalManager API 通过轮询获取精确状态，不需要 debounce 机制
                    showBlindSpotCamera(direction);
                } else {
                    // 转向灯关闭，启动隐藏计时器
                    startHideTimer();
                }
            }

            @Override
            public void onConnectionStateChanged(boolean connected) {
                AppLog.d(TAG, "CarSignalManager connection: " + (connected ? "connected" : "disconnected"));
            }
        });
        carSignalManagerObserver.start();
    }

    /**
     * 初始化车门联动观察者
     * - 车辆API 模式（E5/星舰7）: 复用已有的信号观察者，设置 DoorSignalListener
     * - CarSignalManager 模式（L6/L7/博越L）: 使用独立的 DoorSignalObserver
     */
    private void initDoorSignalObserver() {
        AppLog.i(TAG, "🚪 ========== 开始初始化车门联动观察者 ==========");
        AppLog.i(TAG, "🚪 补盲功能总开关: " + appConfig.isBlindSpotGlobalEnabled());
        AppLog.i(TAG, "🚪 车门联动开关: " + appConfig.isDoorLinkageEnabled());
        AppLog.i(TAG, "🚪 车门联动车型: " + appConfig.getTurnSignalPresetSelection() + " (复用转向联动配置)");
        AppLog.i(TAG, "🚪 车门消失延迟: " + appConfig.getTurnSignalTimeout() + "秒 (复用转向联动配置)");
        AppLog.i(TAG, "🚪 触发模式: " + appConfig.getTurnSignalTriggerMode());

        if (AppConfig.isAvmHookDevice() && appConfig.isVhalGrpcTriggerMode()) {
            // 23 款 VHAL 拿不到真实车门状态，gRPC 只会每 3 秒连上一次即被断开，跳过避免刷屏。
            AppLog.i(TAG, "23 款跳过 gRPC 车门监听（该车 VHAL 无车门数据）");
        } else if (appConfig.isVhalGrpcTriggerMode()) {
            // E5/星舰7: 通过车辆API 监听车门状态
            initVhalDoorSignalObserver();
        } else if (appConfig.isCarSignalManagerTriggerMode()) {
            // L6/L7/博越L: 通过 CarSignalManager API 监听车门状态
            initCarSignalManagerDoorObserver();
        } else {
            AppLog.w(TAG, "🚪 当前触发模式不支持车门联动: " + appConfig.getTurnSignalTriggerMode());
        }

        AppLog.i(TAG, "🚪 ========== 车门联动观察者初始化完成 ==========");
    }

    /**
     * 车辆API 车门联动（E5/星舰7）
     * 复用已有的信号观察者连接，附加 DoorSignalListener
     */
    private void initVhalDoorSignalObserver() {
        AppLog.i(TAG, "� 使用车辆API 车门联动 (E5/星舰7)");

        VhalSignalObserver.DoorSignalListener doorCallback = createDoorSignalCallback();

        if (vhalSignalObserver != null) {
            // 转向联动已启动 VhalSignalObserver，直接附加车门监听
            AppLog.i(TAG, "� 复用已有的信号观察者，附加车门监听");
            vhalSignalObserver.setDoorSignalListener(doorCallback);
        } else {
            // 转向联动未启动，需要单独创建 VhalSignalObserver（仅用于车门）
            AppLog.i(TAG, "� 转向联动未启动，创建信号观察者用于车门联动");
            vhalSignalObserver = new VhalSignalObserver(new VhalSignalObserver.TurnSignalListener() {
                @Override
                public void onTurnSignal(String direction, boolean on) {
                    // 转向联动未启用，忽略转向灯事件
                }
                @Override
                public void onConnectionStateChanged(boolean connected) {
                    AppLog.d(TAG, "车辆API连接 (door-only): " + (connected ? "connected" : "disconnected"));
                }
            });
            vhalSignalObserver.setDoorSignalListener(doorCallback);
            vhalSignalObserver.start();
        }
    }

    /**
     * CarSignalManager 车门联动（L6/L7/博越L）
     */
    private void initCarSignalManagerDoorObserver() {
        AppLog.i(TAG, "🚪 使用 CarSignalManager API 车门联动 (L6/L7/博越L)");

        doorSignalObserver = new DoorSignalObserver(this, new DoorSignalObserver.DoorSignalListener() {
            @Override
            public void onDoorOpen(String side) {
                handleDoorOpen(side);
            }

            @Override
            public void onDoorClose(String side) {
                handleDoorClose(side);
            }

            @Override
            public void onConnectionStateChanged(boolean connected) {
                AppLog.i(TAG, "🚪 车门监听连接状态: " + (connected ? "✅ 已连接" : "❌ 未连接"));
            }
        });

        doorSignalObserver.start();
    }

    /**
     * 创建车辆API 车门信号回调（复用相同的车门处理逻辑）
     */
    private VhalSignalObserver.DoorSignalListener createDoorSignalCallback() {
        return new VhalSignalObserver.DoorSignalListener() {
            @Override
            public void onDoorOpen(String side) {
                handleDoorOpen(side);
            }

            @Override
            public void onDoorClose(String side) {
                handleDoorClose(side);
            }

            @Override
            public void onConnectionStateChanged(boolean connected) {
                AppLog.i(TAG, "� 车辆API车门监听连接状态: " + (connected ? "✅ 已连接" : "❌ 未连接"));
            }
        };
    }

    /**
     * 处理车门打开事件（车辆API 和 CarSignalManager 共用）
     */
    private void handleDoorOpen(String side) {
        AppLog.i(TAG, "🚪🚪🚪 收到车门打开事件: " + side);

        if (!appConfig.isBlindSpotGlobalEnabled()) {
            AppLog.w(TAG, "🚪 补盲功能未启用，跳过车门触发");
            return;
        }
        if (!appConfig.isDoorLinkageEnabled()) {
            AppLog.w(TAG, "🚪 车门联动未启用，跳过车门触发");
            return;
        }

        // 如果当前有转向灯激活，车门联动让路（转向灯优先级更高）
        if (currentSignalCamera != null && !currentSignalCamera.isEmpty()) {
            AppLog.w(TAG, "🚪 转向灯正在使用(" + currentSignalCamera + ")，车门联动让路");
            return;
        }

        // 如果同侧摄像头已经在显示（车门联动触发的），跳过重复显示
        if (isMainTempShown && mainFloatingWindowView != null) {
            AppLog.i(TAG, "🚪 车门联动摄像头已在显示，跳过重复创建");
            // 但需要取消隐藏计时器（门重新打开了）
            if (hideRunnable != null) {
                hideHandler.removeCallbacks(hideRunnable);
                hideRunnable = null;
                AppLog.i(TAG, "🚪 取消隐藏计时器（门重新打开）");
            }
            return;
        }

        AppLog.i(TAG, "🚪 ✅ 车门打开: " + side + "，准备显示摄像头");

        // 如果超视模式激活，保存状态并关闭它
        if (isSupervisionModeActive) {
            AppLog.i(TAG, "🚪 超视模式激活中，保存状态并关闭，显示车门补盲");
            wasSupervisionModeActiveBeforeDoor = true;
            stopSupervisionMode();
        } else {
            wasSupervisionModeActiveBeforeDoor = false;
        }

        showDoorCamera(side);
    }

    /**
     * 处理车门关闭事件（车辆API 和 CarSignalManager 共用）
     */
    private void handleDoorClose(String side) {
        AppLog.i(TAG, "🚪🚪🚪 收到车门关闭事件: " + side);

        if (!appConfig.isDoorLinkageEnabled()) {
            AppLog.w(TAG, "🚪 车门联动未启用，跳过关闭逻辑");
            return;
        }

        // 只有在没有转向灯激活时才关闭车门摄像头
        if (currentSignalCamera != null && !currentSignalCamera.isEmpty()) {
            AppLog.w(TAG, "🚪 转向灯正在使用(" + currentSignalCamera + ")，不关闭车门摄像头");
            return;
        }

        // 检查是否有车门联动触发的窗口在显示
        if (!isMainTempShown && dedicatedBlindSpotWindow == null) {
            AppLog.i(TAG, "🚪 没有车门联动窗口在显示，跳过关闭逻辑");
            return;
        }

        AppLog.i(TAG, "🚪 ✅ 车门关闭: " + side + "，准备延迟关闭摄像头");
        startDoorHideTimer();
    }

    private void initLogcatSignalObserver() {
        AppLog.d(TAG, "Using Logcat trigger mode");

        // 安全兜底：即使 logcat -T 已从源头跳过历史缓冲，
        // 仍保留 500ms 预热期以防极端情况（如系统时间跳变）
        final long observerStartTime = System.currentTimeMillis();
        final long WARMUP_MS = 500;

        logcatSignalObserver = new LogcatSignalObserver((line, data1) -> {
            if (System.currentTimeMillis() - observerStartTime < WARMUP_MS) return;

            if (!appConfig.isBlindSpotGlobalEnabled()) return;
            if (!appConfig.isTurnSignalLinkageEnabled()) return;

            String leftKeyword = appConfig.getTurnSignalLeftTriggerLog();
            String rightKeyword = appConfig.getTurnSignalRightTriggerLog();

            boolean matched = false;
            if (leftKeyword != null && !leftKeyword.isEmpty() && line.contains(leftKeyword)) {
                matched = true;
                hideHandler.post(() -> handleTurnSignal("left"));
            } else if (rightKeyword != null && !rightKeyword.isEmpty() && line.contains(rightKeyword)) {
                matched = true;
                hideHandler.post(() -> handleTurnSignal("right"));
            }

            if (matched) return;

            if (line.contains("left front turn signal:0") && line.contains("right front turn signal:0")) {
                hideHandler.post(this::startHideTimer);
                return;
            }

            if (line.contains("data1 = 0") || data1 == 0) {
                hideHandler.post(this::startHideTimer);
                return;
            }
        });
        // 将用户配置的触发关键字传入，用于构建 logcat -e 原生过滤正则。
        // 行驶中车机日志量暴增，不做原生过滤会导致转向灯信号被"淹没"而延迟。
        logcatSignalObserver.setFilterKeywords(
                appConfig.getTurnSignalLeftTriggerLog(),
                appConfig.getTurnSignalRightTriggerLog()
        );
        logcatSignalObserver.start();
    }

    /**
     * 23 款转向灯兜底：直接读原厂 AVM 状态日志里的 Vehicle_TurnLight。
     * 与 hook 的进程内信号二选一触发（状态值变化时触发，重复值忽略）。
     */
    private void initTurnLightLogObserver() {
        if (turnLightLogObserver != null) return;
        // 用匿名 Listener 而不是 lambda：需要同时实现 onTurnLight 和 onSpeed。
        turnLightLogObserver = new AvmTurnLightLogObserver(
                new AvmTurnLightLogObserver.Listener() {
            @Override
            public void onTurnLight(int indicators) {
                if (!appConfig.isBlindSpotGlobalEnabled()) return;
                if (!appConfig.isTurnSignalLinkageEnabled()) return;
                // 只在上报值变化时处理。原厂日志里 turnLight 会持续重复上报，
                // 每帧都走一遍会让日志和 UI 都被刷爆。
                if (indicators == lastTurnLightValue) return;
                lastTurnLightValue = indicators;
                // 回调在日志读取线程；窗口创建和动画必须在主线程执行，
                // 否则会抛 "Animators may only be run on Looper threads"。
                AppLog.i(TAG, "turn light changed -> " + indicators);
                mainHandler.post(() -> onAvmStateChanged(-1, indicators));
            }

            @Override
            public void onSpeed(int kmh) {
                lastVehicleSpeedKmh = kmh;
                lastSpeedAtUptime = android.os.SystemClock.elapsedRealtime();
                speedKnown = true;
                recordSpeedSample(kmh);
            }
        });
        turnLightLogObserver.start();
    }

    private void stopSignalObservers() {
        if (turnLightLogObserver != null) {
            turnLightLogObserver.stop();
            turnLightLogObserver = null;
        }
        if (avmStateClient != null) {
            avmStateClient.stop();
            avmStateClient = null;
            avmLeftOn = false;
            avmRightOn = false;
        }
        if (logcatSignalObserver != null) {
            logcatSignalObserver.stop();
            logcatSignalObserver = null;
        }
        if (vhalSignalObserver != null) {
            vhalSignalObserver.setDoorSignalListener(null); // 清除车门监听
            vhalSignalObserver.setCustomKeyListener(null); // 清除定制键监听
            vhalSignalObserver.stop();
            vhalSignalObserver = null;
        }
        if (carSignalManagerObserver != null) {
            carSignalManagerObserver.stop();
            carSignalManagerObserver = null;
        }
        if (doorSignalObserver != null) {
            doorSignalObserver.stop();
            doorSignalObserver = null;
        }
    }

    /**
     * 转向灯补盲的车速门槛。
     *
     * <p>23 款原车 360 在低速/停车时会自己弹出，这时再弹 EVCam 补盲窗两个画面会互相打断。
     * 因此默认只在车速 &gt; 35 km/h 时弹补盲；阈值设为 0 表示不限制。
     *
     * <p>车速来自 AVM 状态日志，每秒一条。刚启动、或日志断流超过
     * {@link #SPEED_STALE_MS} 时视为未知并放行，避免因为没数据而让补盲整体失效。
     *
     * @return true 表示允许显示补盲窗
     */
    private boolean passesSpeedGate(String cameraPos) {
        int minKmh = appConfig.getBlindSpotMinSpeedKmh();
        if (minKmh <= 0) return true;
        if (!speedKnown) {
            AppLog.d(TAG, "车速未知，放行补盲: " + cameraPos);
            return true;
        }
        long ageMs = android.os.SystemClock.elapsedRealtime() - lastSpeedAtUptime;
        if (ageMs > SPEED_STALE_MS) {
            AppLog.d(TAG, "车速已 " + ageMs + "ms 未更新，按未知放行: " + cameraPos);
            return true;
        }
        // 车速日志每秒一条、还带管道延迟，打灯瞬间读到的常是上一秒的值
        // （实测滞后约 1.4 秒：打灯时报 25，1.4 秒后真实车速 49）。
        // 所以取最近几秒的峰值判断，避免加速中打灯被误拦。
        int kmh = recentPeakSpeed();
        if (kmh > minKmh) {
            if (kmh != lastVehicleSpeedKmh) {
                AppLog.i(TAG, "车速门限放行（近期峰值 " + kmh + "，当前 " + lastVehicleSpeedKmh
                        + " > " + minKmh + "）: " + cameraPos);
            }
            return true;
        }
        AppLog.i(TAG, "车速 " + kmh + " km/h ≤ " + minKmh
                + " km/h，交给原车 360，不弹补盲窗: " + cameraPos);
        // 当前不弹，但转向灯仍在亮：清掉记录，等车速上来再打灯才能重新触发。
        currentSignalCamera = null;
        return false;
    }

    /** 最近 SPEED_PEAK_WINDOW_MS 内记录过的最大车速（含当前值）。 */
    private int recentPeakSpeed() {
        long now = android.os.SystemClock.elapsedRealtime();
        int peak = lastVehicleSpeedKmh;
        synchronized (speedSamples) {
            for (int i = 0; i < speedSamples.length; i++) {
                if (now - speedSampleAt[i] > SPEED_PEAK_WINDOW_MS) continue;
                if (speedSamples[i] > peak) peak = speedSamples[i];
            }
        }
        return peak;
    }

    /** 记录一次车速样本（保留最近几秒的峰值用于门限判断）。 */
    private void recordSpeedSample(int kmh) {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (speedSamples) {
            speedSamples[speedSamplePos] = kmh;
            speedSampleAt[speedSamplePos] = now;
            speedSamplePos = (speedSamplePos + 1) % speedSamples.length;
        }
    }

    /**
     * 补盲触发时的最终确认：原厂 360 是否正在显示。
     *
     * <p>dumpsys 不能放在主线程（会卡住 UI），所以用最近一次后台采样的结果。
     * 采样线程在补盲触发前一直在跑，足够实时。
     */
    private boolean isAvmAvoidanceTargetInForegroundNow() {
        return avmForegroundSample;
    }

    /** 后台持续采样原厂 360 是否在前台，给补盲触发做最终确认。 */
    private void startAvmForegroundSampler() {
        if (avmSampleRunning) return;
        avmSampleRunning = true;
        Thread t = new Thread(() -> {
            boolean lastState = false;
            while (avmSampleRunning) {
                try {
                    boolean cur = queryAvmForeground();
                    if (cur != lastState) {
                        AppLog.i(TAG, "原厂影像占用状态: " + cur
                                + "（补盲将" + (cur ? "让开" : "恢复可用") + "）");
                        lastState = cur;
                    }
                    avmForegroundSample = cur;
                    // 原车 360 占用了画面时，撤掉正在显示的补盲窗。
                    // 放在采样线程里做，不依赖 postDelayed，避免时序错过。
                    // currentSignalCamera 是 volatile，跨线程可见。
                    if (cur) {
                        String sig = currentSignalCamera;
                        if (sig != null) {
                            AppLog.i(TAG, "原车 360 接管，准备撤窗 signal=" + sig);
                            mainHandler.post(this::dismissBlindSpotForStockAvm);
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(AVM_SAMPLE_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }, "AvmForegroundSampler");
        t.setDaemon(true);
        t.start();
    }

    /** 原厂 AVM 运行时状态（dumpsys ecarx_avm 的原始字段）。 */
    private static final class AvmRuntimeState {
        final boolean showing;
        final boolean cameraOpen;

        AvmRuntimeState(boolean showing, boolean cameraOpen) {
            this.showing = showing;
            this.cameraOpen = cameraOpen;
        }
    }

    /**
     * 读取原厂 AVM 服务状态。
     *
     * <p>这是判断「360 是否正在占用画面」最可靠的来源：
     * <pre>
     *   AVM isAVMShowIng: 1   360 正在显示
     *   AVM isCameraOpen: 1   原厂已打开摄像头
     * </pre>
     * 两者任一为 1 都说明原厂在用相机，补盲必须让开。
     *
     * @return null 表示读不到
     */
    /**
     * 上次 dumpsys 成功的服务名。避免每次都从第一候选试起：
     * 这个方法在补盲采样线程里每 100ms 调一次，失败时试 3 个名字会放大 3 倍开销。
     */
    private volatile String lastDumpsysService = null;

    private AvmRuntimeState readAvmRuntimeState() {
        // 优先用上次成功的名字
        String hit = lastDumpsysService;
        if (hit != null) {
            AvmRuntimeState st = dumpsysOne(hit);
            if (st != null) return st;
            lastDumpsysService = null;
        }
        // 否则按候选顺序找一次，找到就记住
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        names.add(CarProfileStore.effectiveAvmProcess(this));
        names.add("ecarx_avm");
        names.add("avm");
        for (String name : names) {
            AvmRuntimeState st = dumpsysOne(name);
            if (st != null) {
                lastDumpsysService = name;
                return st;
            }
        }
        return null;
    }

    private AvmRuntimeState dumpsysOne(String serviceName) {
        try {
            java.lang.Process p = Runtime.getRuntime().exec(
                    new String[]{"dumpsys", serviceName});
            boolean showing = false;
            boolean camOpen = false;
            boolean sawAny = false;
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String t = line.trim();
                    if (t.startsWith("AVM isAVMShowIng:")) {
                        sawAny = true;
                        showing = valueIsOne(t);
                    } else if (t.startsWith("AVM isCameraOpen:")) {
                        sawAny = true;
                        camOpen = valueIsOne(t);
                    }
                }
            }
            p.destroy();
            return sawAny ? new AvmRuntimeState(showing, camOpen) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 原车 360 占用画面时撤掉补盲窗（主线程调用）。 */
    private void dismissBlindSpotForStockAvm() {
        if (currentSignalCamera == null) return;
        AppLog.i(TAG, "原车 360 已接管画面，撤掉补盲窗: " + currentSignalCamera);
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.dismiss();
            dedicatedBlindSpotWindow = null;
        }
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.dismiss();
            mainFloatingWindowView = null;
        }
        currentSignalCamera = null;
    }

    /** 延迟复查原车 360 是否起来；起来了就撤掉补盲窗。 */
    private void scheduleStockAvmRecheck(String cameraPos) {
        if (!appConfig.isAvmAvoidanceEnabled()) return;
        if (stockRecheckRunnable != null) {
            mainHandler.removeCallbacks(stockRecheckRunnable);
        }
        stockRecheckRunnable = () -> {
            stockRecheckRunnable = null;
            if (!cameraPos.equals(currentSignalCamera)) return;
            new Thread(() -> {
                boolean stockOn = readAvmRuntimeStateShowing()
                        || isAvmAvoidanceTargetInForegroundNow();
                AppLog.d(TAG, "补盲复查: stockOn=" + stockOn);
                if (stockOn) mainHandler.post(this::dismissBlindSpotForStockAvm);
            }, "StockAvmRecheck").start();
        };
        mainHandler.postDelayed(stockRecheckRunnable, STOCK_AVM_RECHECK_MS);
    }

    /** 原车 360 从转向灯触发到真正打开相机约 0.8 秒，这里留足余量。 */
    private static final long STOCK_AVM_RECHECK_MS = 1200;
    private Runnable stockRecheckRunnable;

    /** 实时读一次原厂是否已占用相机（不复用采样缓存）。 */
    private boolean readAvmRuntimeStateShowing() {
        AvmRuntimeState st = readAvmRuntimeState();
        return st != null && (st.showing || st.cameraOpen);
    }

    /** 解析 "AVM isAVMShowIng: 1" 这类行，取最后一个 token 是否为 1。 */
    private static boolean valueIsOne(String line) {
        int i = line.lastIndexOf(':');
        if (i < 0) return false;
        String v = line.substring(i + 1).trim();
        return "1".equals(v);
    }

    /** 真正查询原厂 360 是否在前台（后台线程调用）。 */
    private boolean queryAvmForeground() {
        // 优先用原厂 AVM 服务自己的状态：isAVMShowIng=1 表示 360 正在显示，
        // isCameraOpen=1 表示原厂已经打开摄像头。
        // 这两项比 Activity 更可靠——实测 ecarx.pdc/.MainActivity 启动后
        // 没有车辆信号就会立刻退出，前台检测永远匹配不到。
        AvmRuntimeState st = readAvmRuntimeState();
        if (st != null && (st.showing || st.cameraOpen)) {
            return true;
        }

        // 状态读不到时再退回 Activity 检测。
        String target = appConfig.getAvmAvoidanceActivity();
        if (target == null || target.isEmpty()) return false;
        if ("all".equalsIgnoreCase(target)) return true;
        // 取包名部分：ecarx.pdc.MainActivity -> ecarx.pdc
        String pkg = target;
        int slash = target.indexOf('/');
        if (slash > 0) {
            pkg = target.substring(0, slash);
        } else {
            int dot = target.lastIndexOf('.');
            if (dot > 0) pkg = target.substring(0, dot);
        }
        if (pkg.isEmpty()) return false;
        try {
            java.lang.Process p = Runtime.getRuntime().exec(
                    new String[]{"dumpsys", "activity", "activities"});
            boolean found = false;
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    // 只看 resumed/focused 行，避免历史栈里的同名包误命中
                    if (!line.contains("mResumedActivity")
                            && !line.contains("mFocusedActivity")) continue;
                    if (line.contains(pkg)) {
                        found = true;
                        break;
                    }
                }
            }
            p.destroy();
            if (found) return true;
        } catch (Throwable ignored) {
        }
        return isActivityInForeground(target);
    }

    /**
     * 显示盲区摄像头（用于 CarSignalManager API，不使用 debounce）
     */
    private void showBlindSpotCamera(String cameraPos) {
        AppLog.i(TAG, "showBlindSpotCamera(" + cameraPos + ") avoid=" + isAvmAvoidanceActive
                + " supervision=" + isSupervisionModeActive + " current=" + currentSignalCamera);
        // 全景影像避让：目标Activity在前台时不弹出补盲窗口。
        // 轮询有间隔，这里再实时查一次，避免原厂 360 刚弹出时误弹补盲窗。
        if (isAvmAvoidanceActive) {
            AppLog.d(TAG, "全景影像避让中，忽略CarSignalManager转向灯信号: " + cameraPos);
            return;
        }
        if (appConfig.isAvmAvoidanceEnabled() && isAvmAvoidanceTargetInForegroundNow()) {
            AppLog.i(TAG, "原厂影像当前在前台，跳过补盲: " + cameraPos);
            return;
        }
        // 原车 360 比转向灯晚约 0.8 秒才真正打开相机（实测 22:27:15.07 打灯，
        // 22:27:15.89 才 isCameraOpen=1）。这里延迟复查一次，若原车画面起来了
        // 就立刻撤掉补盲窗，保证两个画面不会同时存在。
        scheduleStockAvmRecheck(cameraPos);

        // 超视模式激活时，不显示转向灯补盲窗口（避免干扰超视模式）
        if (isSupervisionModeActive) {
            AppLog.d(TAG, "超视模式激活中，忽略转向灯信号: " + cameraPos);
            return;
        }

        // 低速时原车 360 会自己弹出，此时不弹补盲窗，避免两个画面打架。
        if (!passesSpeedGate(cameraPos)) return;

        AppLog.i(TAG, "🚦 转向灯触发摄像头: " + cameraPos);
        
        // 如果车门联动窗口在显示，先关闭（转向灯优先级更高）
        if (isMainTempShown) {
            AppLog.i(TAG, "🚦 检测到车门联动窗口，转向灯接管（优先级更高）");
            isMainTempShown = false;
        }
        
        // 取消隐藏计时器
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
            hideRunnable = null;
            AppLog.d(TAG, "🚦 已取消隐藏计时器");
        }

        // 取消信号保活计时器（如果之前从其他模式切换过来）
        if (signalKeepAliveRunnable != null) {
            hideHandler.removeCallbacks(signalKeepAliveRunnable);
            signalKeepAliveRunnable = null;
        }

        if (cameraPos.equals(currentSignalCamera)) {
            AppLog.d(TAG, "转向灯相同，不重复切换: " + cameraPos);
            return;
        }

        currentSignalCamera = cameraPos;
        AppLog.i(TAG, "🚦 转向灯激活，设置 currentSignalCamera = " + cameraPos);

        // --- 1. 尽早创建窗口 UI（addView 触发布局，与后续 IPC 并行，Surface 就绪更快） ---
        boolean reuseMain = appConfig.isTurnSignalReuseMainFloating();
        if (reuseMain && AppConfig.isAvmHookDevice()) {
            // 23 款环视只有 AVM 一路帧，主悬浮窗没有 AVM 渲染能力，复用只会得到黑屏。
            AppLog.i(TAG, "23 款强制使用独立补盲窗（复用主悬浮窗不支持 AVM 帧）");
            reuseMain = false;
        }

        if (reuseMain) {
            // 复用主屏悬浮窗
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
            }
            if (WakeUpHelper.hasOverlayPermission(this)) {
                mainFloatingWindowView = new MainFloatingWindowView(this, appConfig);
                mainFloatingWindowView.setDesiredCamera(cameraPos, true);
                mainFloatingWindowView.show();
                mainFloatingWindowView.updateStatusLabel(cameraPos);
                isMainTempShown = true;
                AppLog.d(TAG, "主屏开启临时补盲悬浮窗");
            }
        } else {
            // 使用独立补盲悬浮窗
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
                isMainTempShown = false;
            }
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;
            }
            try {
                dedicatedBlindSpotWindow = new BlindSpotFloatingWindowView(this, false);
                dedicatedBlindSpotWindow.setCameraPos(cameraPos);
                dedicatedBlindSpotWindow.show();
                dedicatedBlindSpotWindow.updateStatusLabel(cameraPos);
                AppLog.i(TAG, "补盲窗已显示 pos=" + cameraPos);
                // 23 款：show() 之后没有 Camera2 Surface 回调，立即绑定 AVM 预览帧。
                if (AvmBlindSpotSource.isApplicable()) {
                    final String pos = cameraPos;
                    mainHandler.postDelayed(() -> {
                        if (dedicatedBlindSpotWindow != null) {
                            dedicatedBlindSpotWindow.setCamera(pos);
                        }
                    }, 120);
                }
            } catch (Throwable t) {
                AppLog.e(TAG, "show blind spot window failed", t);
            }
            // setCamera 需要 CameraManager，延后到初始化之后调用
        }

        // 副屏窗口预创建（addView 触发布局）
        if (appConfig.isSecondaryDisplayEnabled()) {
            if (secondaryFloatingView == null) {
                showSecondaryDisplay();
            }
        }

        if (AvmBlindSpotSource.isApplicable()) {
            // 23 款：环视由原厂 AVM 独占，Camera2 打不开（endConfigure 报 -11/-38）。
            // 补盲画面直接复用录制服务的 AVM 预览帧，不启动相机服务和 Camera2。
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.setCamera(cameraPos);
            }
        } else {
            // --- 2. 异步启动前台服务和初始化相机（与 UI 布局并行） ---
            CameraForegroundService.start(this, "补盲运行中", "正在显示补盲画面");
            com.kooo.evcam.camera.CameraManagerHolder.getInstance().getOrInit(this);

            // --- 3. 提前打开相机（与 Surface 创建并行，节省 ~20-60ms） ---
            MultiCameraManager cm = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
            if (cm != null) {
                SingleCamera cam = cm.getCamera(cameraPos);
                if (cam != null && !cam.isCameraOpened()) {
                    CameraForegroundService.whenReady(this, cam::openCameraDeferred);
                }
            }

            // --- 4. 需要 CameraManager 的操作 ---
            if (!reuseMain && dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.setCamera(cameraPos);
            }
        }

        // 显示转向箭头
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.showTurnSignalArrow(cameraPos);
        }
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.showTurnSignalArrow(cameraPos);
        }

        // 副屏摄像头预览
        if (appConfig.isSecondaryDisplayEnabled()) {
            startSecondaryCameraPreviewDirectly(cameraPos);
        }
    }

    private void handleTurnSignal(String cameraPos) {
        // 超视模式激活时，不响应转向灯触发的补盲画面
        if (isSupervisionModeActive) {
            AppLog.d(TAG, "超视模式激活中，忽略转向灯信号: " + cameraPos);
            return;
        }
        
        // 长视模式启用时，显示左右双画面
        if (appConfig.isLongViewModeEnabled()) {
            handleLongViewModeTurnSignal();
            return;
        }
        
        // 取消隐藏计时器
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
            hideRunnable = null;
        }

        // 重置信号保活计时器（debounce）
        // 每次收到有效信号（value:1）都重置，超过 1.2 秒无新信号则认为转向灯已关闭
        resetSignalKeepAlive();

        if (cameraPos.equals(currentSignalCamera)) {
            AppLog.d(TAG, "转向灯相同，不重复切换: " + cameraPos);
            return;
        }

        currentSignalCamera = cameraPos;
        AppLog.d(TAG, "转向灯触发摄像头: " + cameraPos);

        // --- 1. 尽早创建窗口 UI（addView 触发布局，与后续 IPC 并行，Surface 就绪更快） ---
        boolean reuseMain = false;
        // 全景影像避让：目标Activity在前台时只跳过主屏窗口，副屏仍正常工作
        if (!isAvmAvoidanceActive) {
            reuseMain = appConfig.isTurnSignalReuseMainFloating();
            if (reuseMain && AppConfig.isAvmHookDevice()) {
                AppLog.i(TAG, "23 款强制使用独立补盲窗（复用主悬浮窗不支持 AVM 帧）");
                reuseMain = false;
            }

            if (reuseMain) {
                // --- 复用主屏悬浮窗逻辑 ---
                // 切换方向时重建悬浮窗，确保窗口尺寸/旋转参数与新摄像头匹配
                if (mainFloatingWindowView != null) {
                    mainFloatingWindowView.dismiss();
                    mainFloatingWindowView = null;
                }
                if (WakeUpHelper.hasOverlayPermission(this)) {
                    mainFloatingWindowView = new MainFloatingWindowView(this, appConfig);
                    mainFloatingWindowView.setDesiredCamera(cameraPos, true);
                    mainFloatingWindowView.show();
                    mainFloatingWindowView.updateStatusLabel(cameraPos);
                    isMainTempShown = true;
                    AppLog.d(TAG, "主屏开启临时补盲悬浮窗");
                }
            } else {
                // --- 使用独立补盲悬浮窗逻辑 ---
                if (mainFloatingWindowView != null) {
                    mainFloatingWindowView.dismiss();
                    mainFloatingWindowView = null;
                    isMainTempShown = false;
                }
                // 窗口已存在且挂在屏幕上时直接切换视角，不销毁重建：
                // 重建会先移除窗口再等 120ms 绑定，左右来回打灯时会出现明显空档。
                if (dedicatedBlindSpotWindow != null
                        && dedicatedBlindSpotWindow.getParent() != null) {
                    AppLog.d(TAG, "复用当前补盲窗，直接切换视角: " + cameraPos);
                    dedicatedBlindSpotWindow.setCameraPos(cameraPos);
                    dedicatedBlindSpotWindow.setCamera(cameraPos);
                    dedicatedBlindSpotWindow.updateStatusLabel(cameraPos);
                    // 副屏仍按原逻辑处理，其余 Camera2 初始化对 23 款无意义。
                    if (appConfig.isSecondaryDisplayEnabled() && secondaryFloatingView == null) {
                        showSecondaryDisplay();
                    }
                    return;
                }
                if (dedicatedBlindSpotWindow != null) {
                    dedicatedBlindSpotWindow.dismiss();
                    dedicatedBlindSpotWindow = null;
                }
                
                // 优先使用预创建的窗口
                if (cameraPos.equals("left") && preCreatedLeftWindow != null) {
                    dedicatedBlindSpotWindow = preCreatedLeftWindow;
                    preCreatedLeftWindow = null; // 清空引用，下次需要时重新预创建
                    AppLog.d(TAG, "✅ 使用预创建的左补盲窗口");
                } else if (cameraPos.equals("right") && preCreatedRightWindow != null) {
                    dedicatedBlindSpotWindow = preCreatedRightWindow;
                    preCreatedRightWindow = null; // 清空引用，下次需要时重新预创建
                    AppLog.d(TAG, "✅ 使用预创建的右补盲窗口");
                } else {
                    // 没有预创建窗口，新建一个
                    dedicatedBlindSpotWindow = new BlindSpotFloatingWindowView(this, false);
                    dedicatedBlindSpotWindow.setCameraPos(cameraPos);
                    AppLog.d(TAG, "⚠️ 未使用预创建窗口，新建窗口");
                }
                
                dedicatedBlindSpotWindow.show();
                dedicatedBlindSpotWindow.updateStatusLabel(cameraPos);
                // setCamera 需要 CameraManager，延后到初始化之后调用
                
                // 异步重新预创建窗口（为下次做准备）
                if (!isPreCreatedWindowsReady || preCreatedLeftWindow == null || preCreatedRightWindow == null) {
                    preCreateBlindSpotWindows();
                }
            }
        } else {
            AppLog.d(TAG, "全景影像避让中，跳过主屏窗口创建，副屏正常处理: " + cameraPos);
        }

        // --- 副屏窗口预创建（addView 触发布局） ---
        if (appConfig.isSecondaryDisplayEnabled()) {
            if (secondaryFloatingView == null) {
                showSecondaryDisplay();
            }
        }

        // --- 2. 异步启动前台服务和初始化相机（与 UI 布局并行） ---
        // 前台服务是后台访问摄像头的前提条件，但 addView 不需要它
        // 冷启动时 CameraForegroundService 可能还未启动，导致摄像头被系统 CAMERA_DISABLED 拦截
        CameraForegroundService.start(this, "补盲运行中", "正在显示补盲画面");

        // 确保摄像头已初始化（通过全局 Holder，不依赖 MainActivity）
        com.kooo.evcam.camera.CameraManagerHolder.getInstance().getOrInit(this);

        // --- 3. 立即打开相机（不等待服务就绪，进一步减少延迟） ---
        {
            MultiCameraManager cm = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
            if (cm != null) {
                SingleCamera cam = cm.getCamera(cameraPos);
                if (cam != null && !cam.isCameraOpened()) {
                    // 直接打开相机，不等待服务就绪回调，减少延迟
                    cam.openCameraDeferred();
                    AppLog.d(TAG, "📷 立即打开相机: " + cameraPos);
                } else if (cam != null && cam.isCameraOpened()) {
                    AppLog.d(TAG, "📷 相机已打开: " + cameraPos);
                }
            }
        }

        // --- 4. 需要 CameraManager 的操作 ---
        // dedicatedBlindSpotWindow.setCamera() 需要 CameraManager 获取 previewSize
        // show() 之后 Surface 已就绪，可以立即绑定相机
        if (!isAvmAvoidanceActive && !reuseMain && dedicatedBlindSpotWindow != null) {
            mainHandler.post(() -> {
                if (dedicatedBlindSpotWindow != null) {
                    dedicatedBlindSpotWindow.setCamera(cameraPos);
                    AppLog.d(TAG, "📷 绑定相机到窗口: " + cameraPos);
                }
            });
        }

        // 显示转向箭头
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.showTurnSignalArrow(cameraPos);
        }
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.showTurnSignalArrow(cameraPos);
        }

        // --- 副屏摄像头预览 ---
        if (appConfig.isSecondaryDisplayEnabled()) {
            startSecondaryCameraPreviewDirectly(cameraPos);
        }
    }
    
    /**
     * 处理长视模式的转向灯信号
     * 同时显示左右两个补盲画面
     */
    private void handleLongViewModeTurnSignal() {
        AppLog.i(TAG, "🎯 长视模式：打转向灯，显示左右双画面");
        
        // 取消隐藏计时器
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
            hideRunnable = null;
        }
        
        // 重置信号保活计时器
        resetSignalKeepAlive();
        
        // 如果已经在长视模式，不重复创建
        if (isLongViewModeActive) {
            AppLog.d(TAG, "长视模式已在运行中，不重复创建");
            return;
        }
        
        isLongViewModeActive = true;
        currentSignalCamera = "long_view"; // 标记为长视模式
        
        // 关闭其他可能冲突的窗口
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.dismiss();
            dedicatedBlindSpotWindow = null;
        }
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.dismiss();
            mainFloatingWindowView = null;
            isMainTempShown = false;
        }
        
        // 创建左视悬浮窗（使用超视模式的配置）
        if (longViewLeftWindow == null) {
            longViewLeftWindow = new BlindSpotFloatingWindowView(this, false);
            longViewLeftWindow.setCameraPos("left");
            longViewLeftWindow.show();
            longViewLeftWindow.setCamera("left");
            longViewLeftWindow.updateStatusLabel("left");
            // 确保使用超视模式的配置重新加载位置和大小
            longViewLeftWindow.reloadSupervisionBoundsForCameraPos();
        }
        
        // 创建右视悬浮窗（使用超视模式的配置）
        if (longViewRightWindow == null) {
            longViewRightWindow = new BlindSpotFloatingWindowView(this, false);
            longViewRightWindow.setCameraPos("right");
            longViewRightWindow.show();
            longViewRightWindow.setCamera("right");
            longViewRightWindow.updateStatusLabel("right");
            // 确保使用超视模式的配置重新加载位置和大小
            longViewRightWindow.reloadSupervisionBoundsForCameraPos();
        }
        
        // 启动前台服务
        CameraForegroundService.start(this, "长视模式运行中", "正在显示左右补盲画面");
        
        // 确保摄像头已初始化
        com.kooo.evcam.camera.CameraManagerHolder.getInstance().getOrInit(this);
        
        // 提前打开左右相机
        MultiCameraManager cm = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
        if (cm != null) {
            SingleCamera leftCam = cm.getCamera("left");
            SingleCamera rightCam = cm.getCamera("right");
            if (leftCam != null && !leftCam.isCameraOpened()) {
                CameraForegroundService.whenReady(this, leftCam::openCameraDeferred);
            }
            if (rightCam != null && !rightCam.isCameraOpened()) {
                CameraForegroundService.whenReady(this, rightCam::openCameraDeferred);
            }
        }
        
        AppLog.i(TAG, "🎯 长视模式已启动 - 左右双画面");
    }
    
    /**
     * 停止长视模式
     */
    private void stopLongViewMode() {
        if (!isLongViewModeActive) {
            return;
        }
        
        AppLog.i(TAG, "🎯 停止长视模式");
        isLongViewModeActive = false;
        currentSignalCamera = null;
        
        if (longViewLeftWindow != null) {
            longViewLeftWindow.dismiss();
            longViewLeftWindow = null;
        }
        
        if (longViewRightWindow != null) {
            longViewRightWindow.dismiss();
            longViewRightWindow = null;
        }
        
        // 恢复主屏悬浮窗（如果配置启用）
        if (appConfig.isMainFloatingEnabled()) {
            updateMainFloatingWindow();
        }
        
        AppLog.i(TAG, "🎯 长视模式已停止");
    }

    private void startSecondaryCameraPreviewDirectly(String cameraPos) {
        secondaryDesiredCameraPos = cameraPos;
        BlindSpotCorrection.apply(secondaryTextureView, appConfig, cameraPos, appConfig.getSecondaryDisplayRotation());
        MultiCameraManager cameraManager = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
        if (cameraManager == null) {
            scheduleSecondaryRetry(cameraPos);
            return;
        }

        SingleCamera newCamera = cameraManager.getCamera(cameraPos);
        if (newCamera == null) {
            scheduleSecondaryRetry(cameraPos);
            return;
        }
        
        boolean surfaceReady = secondaryTextureView != null && secondaryTextureView.isAvailable()
            && secondaryCachedSurface != null && secondaryCachedSurface.isValid();
        if (newCamera == secondaryCamera && surfaceReady && newCamera.isSecondaryDisplaySurfaceBound(secondaryCachedSurface)) {
            cancelSecondaryRetry();
            AppLog.d(TAG, "副屏摄像头未变化且 Surface 已绑定，跳过 Session 重建: " + cameraPos);
            return;
        }

        cancelSecondaryRetry();
        boolean isSwitchingCamera = secondaryCamera != null && secondaryCamera != newCamera;
        if (isSwitchingCamera) {
            stopSecondaryCameraPreview();
        }
        secondaryCamera = newCamera;
        
        if (secondaryCamera != null && secondaryTextureView != null && secondaryTextureView.isAvailable()) {
            if (secondaryCachedSurface == null || !secondaryCachedSurface.isValid()) {
                Size previewSize = secondaryCamera.getPreviewSize();
                if (previewSize == null || !secondaryCamera.isCameraOpened()) {
                    // 相机未打开：注册一次性回调，相机打开时立即绑定（无需轮询）
                    // 回调在 onOpened 的 backgroundHandler 线程中同步执行，
                    // 在 createCameraPreviewSession 之前完成，确保副屏 Surface 被第一次 Session 包含
                    AppLog.d(TAG, "副屏注册 onCameraOpened 回调等待绑定: " + cameraPos);
                    cancelSecondaryRetry();
                    final SingleCamera cam = secondaryCamera;
                    final TextureView tv = secondaryTextureView;
                    cam.addOnCameraOpenedCallback(() -> {
                        Size ps = cam.getPreviewSize();
                        if (ps != null && tv != null && tv.isAvailable()) {
                            android.graphics.SurfaceTexture st = tv.getSurfaceTexture();
                            if (st != null) {
                                st.setDefaultBufferSize(ps.getWidth(), ps.getHeight());
                                if (secondaryCachedSurface != null) secondaryCachedSurface.release();
                                secondaryCachedSurface = new Surface(st);
                                cam.setSecondaryDisplaySurface(secondaryCachedSurface, st);
                                AppLog.d(TAG, "副屏通过 onCameraOpened 回调立即绑定 Surface: " + cameraPos);
                            }
                        }
                    });
                    // 如果相机未打开，判断是否需要副屏主动打开
                    // 当主屏悬浮窗正在创建时，由主屏的 updateCamera() 打开相机，
                    // 这样 onCameraOpened 回调中副屏 Surface 已就绪，session 一次建成无需重建
                    if (!cam.isCameraOpened()) {
                        boolean mainWindowWillOpenCamera = mainFloatingWindowView != null || dedicatedBlindSpotWindow != null;
                        if (!mainWindowWillOpenCamera) {
                            AppLog.d(TAG, "副屏主动打开相机（无主屏窗口触发）: " + cameraPos);
                            CameraForegroundService.whenReady(BlindSpotService.this, cam::openCamera);
                        } else {
                            AppLog.d(TAG, "副屏等待主屏窗口打开相机（避免过早创建session）: " + cameraPos);
                        }
                    }
                    return;
                }
                if (secondaryCachedSurface != null) secondaryCachedSurface.release();
                android.graphics.SurfaceTexture surfaceTexture = secondaryTextureView.getSurfaceTexture();
                if (surfaceTexture != null) {
                    surfaceTexture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
                }
                secondaryCachedSurface = new Surface(secondaryTextureView.getSurfaceTexture());
            }
            
            if (isSwitchingCamera) {
                // 切换摄像头：延迟绑定副屏 Surface，等旧 session 完全关闭释放 Surface
                // 主悬浮窗会先显示（不含副屏 Surface），副屏稍后加入，避免 "connect: already connected"
                AppLog.d(TAG, "副屏延迟绑定 Surface（等待旧 session 关闭）: " + cameraPos);
                final SingleCamera delayedCamera = secondaryCamera;
                final Surface delayedSurface = secondaryCachedSurface;
                hideHandler.postDelayed(() -> {
                    // 确认仍然是同一个摄像头和 Surface（防止快速切换导致的过期回调）
                    if (delayedCamera == secondaryCamera && delayedSurface == secondaryCachedSurface
                            && delayedSurface != null && delayedSurface.isValid()) {
                        AppLog.d(TAG, "副屏绑定 Surface 并重建 Session: " + cameraPos);
                        android.graphics.SurfaceTexture delaySt = (secondaryTextureView != null && secondaryTextureView.isAvailable()) ? secondaryTextureView.getSurfaceTexture() : null;
                        delayedCamera.setSecondaryDisplaySurface(delayedSurface, delaySt);
                        delayedCamera.recreateSession(false);
                    }
                }, 300);
            } else {
                // 同一个摄像头或首次绑定：立即设置
                // 首次绑定：始终使用紧急模式
                // - 主屏通过 createCameraPreviewSession() 直接创建 session，不走 recreateSession，
                //   因此不存在双 urgent 冲突
                // - urgent=true 时 isConfiguring=true 的 delay=50ms（vs 非紧急的 500ms），
                //   足够等主屏 session 完成配置后立即重建
                AppLog.d(TAG, "副屏绑定新 Surface 并重建 Session: " + cameraPos + " (urgent=true)");
                android.graphics.SurfaceTexture secSt = (secondaryTextureView != null && secondaryTextureView.isAvailable()) ? secondaryTextureView.getSurfaceTexture() : null;
                secondaryCamera.setSecondaryDisplaySurface(secondaryCachedSurface, secSt);
                secondaryCamera.recreateSession(true);
            }
            BlindSpotCorrection.apply(secondaryTextureView, appConfig, cameraPos, appConfig.getSecondaryDisplayRotation());
        } else {
            AppLog.d(TAG, "副屏 TextureView 尚未就绪，暂不绑定 Surface: " + cameraPos);
            scheduleSecondaryRetry(cameraPos);
        }
    }

    private void scheduleSecondaryRetry(String cameraPos) {
        cancelSecondaryRetry();
        secondaryRetryCount++;
        long delayMs;
        if (secondaryRetryCount <= 5) {
            // 前5次快速重试（50ms），覆盖冷启动等待 previewSize 就位的场景
            delayMs = 50;
        } else if (secondaryRetryCount <= 15) {
            delayMs = 500;
        } else if (secondaryRetryCount <= 35) {
            delayMs = 1000;
        } else {
            delayMs = 3000;
        }
        secondaryRetryRunnable = () -> startSecondaryCameraPreviewDirectly(cameraPos);
        hideHandler.postDelayed(secondaryRetryRunnable, delayMs);
    }

    private void cancelSecondaryRetry() {
        if (secondaryRetryRunnable != null) {
            hideHandler.removeCallbacks(secondaryRetryRunnable);
            secondaryRetryRunnable = null;
        }
        secondaryRetryCount = 0;
    }

    /**
     * 预触发相机打开（与 UI 创建并行执行）。
     * 在创建悬浮窗之前调用，使 openCamera 的异步操作与窗口创建/布局同时进行，
     * 避免等 TextureView 就绪后才串行触发 openCamera 的延迟。
     * openCamera 内部有 isOpening/isCameraOpened 防护，不会重复打开。
     */
    private void preOpenCamera(String cameraPos) {
        MultiCameraManager cameraManager = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
        if (cameraManager == null) return;
        SingleCamera cam = cameraManager.getCamera(cameraPos);
        if (cam != null && !cam.isCameraOpened()) {
            AppLog.d(TAG, "预触发相机打开（与UI并行）: " + cameraPos);
            CameraForegroundService.whenReady(this, cam::openCamera);
        }
    }

    /**
     * 重置信号保活计时器（debounce 机制）
     * 转向灯闪烁时，每 ~400ms 会产生一次 value:1 的日志。
     * 如果超过 1.2 秒没有收到新的 value:1 信号，说明转向灯已关闭，
     * 此时启动隐藏计时器（用户配置的延迟时间）。
     */
    private void resetSignalKeepAlive() {
        if (signalKeepAliveRunnable != null) {
            hideHandler.removeCallbacks(signalKeepAliveRunnable);
        }
        signalKeepAliveRunnable = () -> {
            AppLog.d(TAG, "转向灯信号超时（" + SIGNAL_KEEPALIVE_MS + "ms 无新信号），启动隐藏计时器");
            signalKeepAliveRunnable = null;
            startHideTimer();
        };
        hideHandler.postDelayed(signalKeepAliveRunnable, SIGNAL_KEEPALIVE_MS);
    }

    private void startHideTimer() {
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
        }

        int timeout = appConfig.getTurnSignalTimeout();
        AppLog.i(TAG, "🚦 转向灯熄灭，启动隐藏计时器: " + timeout + "秒后关闭摄像头");

        hideRunnable = () -> {
            AppLog.i(TAG, "🚦 ⏰ 转向灯超时(" + timeout + "秒)，隐藏补盲画面");
            
            // 长视模式激活时，停止长视模式
            if (isLongViewModeActive) {
                stopLongViewMode();
                hideRunnable = null;
                return;
            }
            
            currentSignalCamera = null;
            AppLog.i(TAG, "🚦 清除 currentSignalCamera，车门联动恢复可用");
            
            // 恢复主屏悬浮窗状态
            if (isMainTempShown && mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
                isMainTempShown = false;
            } else if (mainFloatingWindowView != null) {
                mainFloatingWindowView.updateCamera(appConfig.getMainFloatingCamera());
            }

            // 隐藏独立补盲窗
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.hideTurnSignalArrow();
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;

                // 如果原本主屏悬浮窗就是开启的，补盲结束后需要恢复它
                if (appConfig.isMainFloatingEnabled()) {
                    updateMainFloatingWindow();
                }
            }

            // 隐藏主屏悬浮窗的箭头
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.hideTurnSignalArrow();
            }

            // --- 副屏显示恢复 ---
            updateSecondaryDisplay();
            hideRunnable = null;

            // 补盲结束，如果没有持久 Surface 在用且 Activity 在后台，释放相机
            closeCamerasIfIdle();
        };

        hideHandler.postDelayed(hideRunnable, timeout * 1000L);
    }

    // ==================== 车门联动相关方法 ====================
    
    /**
     * 显示车门摄像头（专用于车门联动）
     */
    private void showDoorCamera(String side) {
        // 全景影像避让：目标Activity在前台时不弹出补盲窗口
        if (isAvmAvoidanceActive) {
            AppLog.d(TAG, "全景影像避让中，忽略车门信号: " + side);
            return;
        }

        // 超视模式激活时，不显示车门补盲窗口（避免干扰超视模式）
        if (isSupervisionModeActive) {
            AppLog.d(TAG, "超视模式激活中，忽略车门信号: " + side);
            return;
        }

        AppLog.i(TAG, "🚪 ========== showDoorCamera 开始执行 ==========");
        AppLog.i(TAG, "🚪 触发侧: " + side);
        
        // 取消车门隐藏计时器
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
            hideRunnable = null;
            AppLog.d(TAG, "🚪 已取消隐藏计时器");
        }
        
        // 取消信号保活计时器
        if (signalKeepAliveRunnable != null) {
            hideHandler.removeCallbacks(signalKeepAliveRunnable);
            signalKeepAliveRunnable = null;
            AppLog.d(TAG, "🚪 已取消信号保活计时器");
        }
        
        // --- 1. 尽早创建窗口 UI（addView 触发布局，与后续 IPC 并行，Surface 就绪更快） ---
        boolean reuseMain = appConfig.isTurnSignalReuseMainFloating();
        AppLog.i(TAG, "🚪 复用主屏悬浮窗: " + reuseMain + " (复用转向联动配置)");
        
        if (reuseMain) {
            // 复用主屏悬浮窗
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
                AppLog.d(TAG, "🚪 已关闭旧的主屏悬浮窗");
            }
            if (WakeUpHelper.hasOverlayPermission(this)) {
                AppLog.i(TAG, "🚪 创建主屏悬浮窗，显示 " + side + " 侧摄像头");
                mainFloatingWindowView = new MainFloatingWindowView(this, appConfig);
                mainFloatingWindowView.setDesiredCamera(side, true);
                mainFloatingWindowView.show();
                mainFloatingWindowView.updateStatusLabel(side);
                isMainTempShown = true;
                AppLog.i(TAG, "🚪 ✅ 主屏车门临时补盲悬浮窗已显示");
            } else {
                AppLog.e(TAG, "🚪 ❌ 没有悬浮窗权限！");
            }
        } else {
            // 使用独立补盲悬浮窗
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
                isMainTempShown = false;
                AppLog.d(TAG, "🚪 已关闭主屏悬浮窗");
            }
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;
                AppLog.d(TAG, "🚪 已关闭旧的独立补盲窗");
            }
            AppLog.i(TAG, "🚪 创建独立补盲窗，显示 " + side + " 侧摄像头");
            dedicatedBlindSpotWindow = new BlindSpotFloatingWindowView(this, false);
            dedicatedBlindSpotWindow.setCameraPos(side);
            dedicatedBlindSpotWindow.show();
            dedicatedBlindSpotWindow.updateStatusLabel(side);
            // setCamera 需要 CameraManager，延后到初始化之后调用
        }
        
        // 副屏窗口预创建（addView 触发布局）
        if (appConfig.isSecondaryDisplayEnabled()) {
            if (secondaryFloatingView == null) {
                AppLog.d(TAG, "🚪 显示副屏");
                showSecondaryDisplay();
            }
        }
        
        // --- 2. 异步启动前台服务和初始化相机（与 UI 布局并行） ---
        AppLog.d(TAG, "🚪 启动前台服务");
        CameraForegroundService.start(this, "补盲运行中", "正在显示补盲画面");
        AppLog.d(TAG, "🚪 初始化摄像头管理器");
        com.kooo.evcam.camera.CameraManagerHolder.getInstance().getOrInit(this);
        
        // --- 3. 提前打开相机（与 Surface 创建并行） ---
        {
            MultiCameraManager cm = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
            if (cm != null) {
                SingleCamera cam = cm.getCamera(side);
                if (cam != null && !cam.isCameraOpened()) {
                    CameraForegroundService.whenReady(this, cam::openCameraDeferred);
                }
            }
        }
        
        // --- 4. 需要 CameraManager 的操作 ---
        if (!reuseMain && dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.setCamera(side);
            AppLog.i(TAG, "🚪 ✅ 独立补盲窗已显示");
        }
        
        // 副屏摄像头预览（复用转向联动的配置）
        if (appConfig.isSecondaryDisplayEnabled()) {
            AppLog.d(TAG, "🚪 启动副屏摄像头预览: " + side);
            startSecondaryCameraPreviewDirectly(side);
        }
        
        AppLog.i(TAG, "🚪 ========== showDoorCamera 执行完成 ==========");
    }
    
    /**
     * 启动车门隐藏计时器（复用转向联动的延迟配置）
     */
    private void startDoorHideTimer() {
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
        }
        
        int timeout = appConfig.getTurnSignalTimeout();
        AppLog.i(TAG, "🚪 车门关闭，启动隐藏计时器: " + timeout + "秒后关闭摄像头 (复用转向联动配置)");
        
        hideRunnable = () -> {
            AppLog.i(TAG, "🚪 ⏰ 车门超时(" + timeout + "秒)，隐藏补盲画面");
            
            // 恢复主屏悬浮窗状态
            if (isMainTempShown && mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
                isMainTempShown = false;
                AppLog.i(TAG, "🚪 ✅ 主屏车门临时悬浮窗已关闭");
            } else if (mainFloatingWindowView != null) {
                mainFloatingWindowView.updateCamera(appConfig.getMainFloatingCamera());
            }
            
            // 隐藏独立补盲窗
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.hideTurnSignalArrow();
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;
                AppLog.i(TAG, "🚪 ✅ 独立补盲窗已关闭");

                // 如果原本主屏悬浮窗就是开启的，补盲结束后需要恢复它
                if (appConfig.isMainFloatingEnabled()) {
                    updateMainFloatingWindow();
                }
            }

            // 隐藏主屏悬浮窗的箭头
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.hideTurnSignalArrow();
            }

            // 副屏显示恢复
            updateSecondaryDisplay();
            hideRunnable = null;

            // 如果车门打开前超视模式是激活的，恢复超视模式
            if (wasSupervisionModeActiveBeforeDoor) {
                AppLog.i(TAG, "🚪 恢复超视模式（车门打开前处于激活状态）");
                wasSupervisionModeActiveBeforeDoor = false;
                startSupervisionMode();
            }

            // 补盲结束，如果没有持久 Surface 在用且 Activity 在后台，释放相机
            closeCamerasIfIdle();
        };

        hideHandler.postDelayed(hideRunnable, timeout * 1000L);
    }

    /**
     * 补盲结束后，检查是否可以释放相机资源。
     * 条件：Activity 在后台 且 没有持久悬浮窗/副屏/超视模式窗口在使用相机。
     */
    private void closeCamerasIfIdle() {
        if (isSelfInForeground) {
            return; // Activity 在前台，由 Activity 管理相机
        }
        if (mainFloatingWindowView != null || secondaryFloatingView != null) {
            return; // 仍有持久 Surface 在使用相机
        }
        // 超视模式激活时，保持相机连接
        if (isSupervisionModeActive) {
            AppLog.d(TAG, "超视模式激活中，保持相机连接");
            return;
        }
        MultiCameraManager cameraManager = com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
        if (cameraManager != null) {
            if (cameraManager.isRecording()) {
                AppLog.d(TAG, "补盲结束但正在录制中，保持相机连接");
                return;
            }
            AppLog.d(TAG, "补盲结束且无持久 Surface，释放相机资源");
            cameraManager.closeAllCameras();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String mockSignal = intent.getStringExtra("mock_turn_signal");
            if (mockSignal != null) {
                triggerMockSignal(mockSignal);
                return START_STICKY;
            }

            String action = intent.getStringExtra("action");
            if ("setup_blind_spot_window".equals(action)) {
                showBlindSpotSetupWindow();
                return START_STICKY;
            }
            if ("preview_blind_spot".equals(action)) {
                String cameraPos = intent.getStringExtra("camera_pos");
                if (cameraPos == null) cameraPos = "right";
                previewCameraPos = cameraPos;
                showPreviewWindow(cameraPos);
                updateWindows();
                return START_STICKY;
            }
            if ("stop_preview_blind_spot".equals(action)) {
                previewCameraPos = null;
                if (previewBlindSpotWindow != null) {
                    previewBlindSpotWindow.dismiss();
                    previewBlindSpotWindow = null;
                }
                updateWindows();
                return START_STICKY;
            }
            if ("enter_secondary_display_adjust".equals(action)) {
                isSecondaryAdjustMode = true;
                updateWindows();
                return START_STICKY;
            }
            if ("exit_secondary_display_adjust".equals(action)) {
                isSecondaryAdjustMode = false;
                updateWindows();
                return START_STICKY;
            }
            if ("START_SUPERVISION_MODE".equals(intent.getAction())) {
                startSupervisionMode();
                return START_STICKY;
            }
            if ("STOP_SUPERVISION_MODE".equals(intent.getAction())) {
                stopSupervisionMode();
                return START_STICKY;
            }
        }
        // 重新初始化新功能（设置变更时通过 update() 触发）
        appConfig = new AppConfig(this);
        ensureSignalObserversAlive();
        initAvmAvoidance();
        initCustomKeyWakeup();
        updateWindows();
        return START_STICKY;
    }

    private void showPreviewWindow(String cameraPos) {
        if (!WakeUpHelper.hasOverlayPermission(this)) return;

        if (previewBlindSpotWindow == null) {
            previewBlindSpotWindow = new BlindSpotFloatingWindowView(this, false);
            previewBlindSpotWindow.enableAdjustPreviewMode();
            previewBlindSpotWindow.setCameraPos(cameraPos); // 先设置摄像头位置，再 show
            previewBlindSpotWindow.show();
        }
        previewBlindSpotWindow.setCamera(cameraPos);

        if (appConfig.isSecondaryDisplayEnabled()) {
            if (secondaryFloatingView == null) {
                showSecondaryDisplay();
            }
            startSecondaryCameraPreviewDirectly(cameraPos);
        }
    }

    private void showBlindSpotSetupWindow() {
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.dismiss();
        }
        dedicatedBlindSpotWindow = new BlindSpotFloatingWindowView(this, true);
        dedicatedBlindSpotWindow.show();
    }

    /**
     * 启动超视模式
     * 同时显示左右两个补盲悬浮窗
     */
    private void startSupervisionMode() {
        if (isSupervisionModeActive) {
            AppLog.d(TAG, "超视模式已经在运行中");
            return;
        }

        AppLog.i(TAG, "🎯 启动超视模式");
        isSupervisionModeActive = true;

        // 用户手动启动超视模式，重置车门恢复标志（避免自动恢复冲突）
        if (wasSupervisionModeActiveBeforeDoor) {
            AppLog.d(TAG, "🎯 用户手动启动超视模式，重置车门恢复标志");
            wasSupervisionModeActiveBeforeDoor = false;
        }
        
        // 关闭其他可能冲突的窗口
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.dismiss();
            dedicatedBlindSpotWindow = null;
        }
        
        // 获取默认大小（两个窗口一样大）
        int defaultWidth = appConfig.getSupervisionLeftWidth();
        int defaultHeight = appConfig.getSupervisionLeftHeight();
        
        // 创建左视悬浮窗
        if (supervisionLeftWindow == null) {
            supervisionLeftWindow = new BlindSpotFloatingWindowView(this, false);
            supervisionLeftWindow.setCameraPos("left");
            supervisionLeftWindow.setSupervisionMode(true); // 启用超视模式触摸处理（必须在show之前）
            supervisionLeftWindow.show();
            supervisionLeftWindow.setCamera("left"); // 启动左摄像头预览
            supervisionLeftWindow.updateStatusLabel("left");
        }
        
        // 创建右视悬浮窗
        if (supervisionRightWindow == null) {
            supervisionRightWindow = new BlindSpotFloatingWindowView(this, false);
            supervisionRightWindow.setCameraPos("right");
            supervisionRightWindow.setSupervisionMode(true); // 启用超视模式触摸处理（必须在show之前）
            supervisionRightWindow.show();
            supervisionRightWindow.setCamera("right"); // 启动右摄像头预览
            supervisionRightWindow.updateStatusLabel("right");
        }
        
        // 设置同步调整回调
        supervisionLeftWindow.setSupervisionPartner(supervisionRightWindow);
        supervisionRightWindow.setSupervisionPartner(supervisionLeftWindow);
        
        // 设置窗口位置和大小
        updateSupervisionWindowBounds();
        
        AppLog.i(TAG, "🎯 超视模式已启动 - 左右双视窗");
    }
    
    /**
     * 停止超视模式
     */
    private void stopSupervisionMode() {
        if (!isSupervisionModeActive) {
            return;
        }
        
        AppLog.i(TAG, "🎯 停止超视模式");
        isSupervisionModeActive = false;
        
        if (supervisionLeftWindow != null) {
            supervisionLeftWindow.dismiss();
            supervisionLeftWindow = null;
        }
        
        if (supervisionRightWindow != null) {
            supervisionRightWindow.dismiss();
            supervisionRightWindow = null;
        }
        
        AppLog.i(TAG, "🎯 超视模式已停止");
    }
    
    /**
     * 更新超视模式悬浮窗的位置和大小
     * 注意：BlindSpotFloatingWindowView.init()已经根据cameraPos加载了正确的配置
     * 此方法只在需要同步两个窗口大小时调用
     */
    private void updateSupervisionWindowBounds() {
        if (!isSupervisionModeActive) return;
        
        // 获取当前保存的配置
        int leftWidth = appConfig.getSupervisionLeftWidth();
        int leftHeight = appConfig.getSupervisionLeftHeight();
        int rightWidth = appConfig.getSupervisionRightWidth();
        int rightHeight = appConfig.getSupervisionRightHeight();
        
        // 确保两个窗口大小一致（使用左窗口的大小作为标准）
        if (leftWidth != rightWidth || leftHeight != rightHeight) {
            AppLog.w(TAG, "🎯 左右窗口大小不一致，同步为左窗口大小: w=" + leftWidth + ", h=" + leftHeight);
            appConfig.setSupervisionRightBounds(
                appConfig.getSupervisionRightX(),
                appConfig.getSupervisionRightY(),
                leftWidth,
                leftHeight
            );
        }
        
        // 注意：不再调用updateBounds()，因为init()已经正确设置了位置和大小
        // 如果需要同步大小，可以在ACTION_MOVE中处理
        AppLog.i(TAG, "🎯 updateSupervisionWindowBounds() 跳过， init()已经设置了正确的值");
    }

    private void updateWindows() {
        // 如果超视模式激活，保持运行
        if (isSupervisionModeActive) {
            CameraForegroundService.start(this, "超视模式运行中", "正在显示左右补盲画面");
            return;
        }
        
        // 全局开关关闭时，清理所有补盲窗口（调整模式和预览模式除外）
        if (!appConfig.isBlindSpotGlobalEnabled() && !isSecondaryAdjustMode && previewCameraPos == null) {
            removeSecondaryView();
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
            }
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;
            }
            removeMockControlWindow();
            currentSignalCamera = null;
            isMainTempShown = false;
            // 定制键唤醒独立于补盲全局开关，仅当它也关闭时才停止服务
            if (!appConfig.isCustomKeyWakeupEnabled()) {
                stopSelf();
            }
            return;
        }

        updateSecondaryDisplay();
        updateMainFloatingWindow();
        updateMockControlWindow();
        applyTransforms();
        
        if (isSecondaryAdjustMode
                || appConfig.isMainFloatingEnabled() // 加入主屏悬浮窗检查
                || appConfig.isTurnSignalLinkageEnabled() // 加入转向灯联动检查
                || appConfig.isDoorLinkageEnabled()  // 加入车门联动检查
                || appConfig.isMockTurnSignalFloatingEnabled() // 加入模拟转向灯检查
                || appConfig.isAvmAvoidanceEnabled() // 全景影像避让
                || appConfig.isCustomKeyWakeupEnabled() // 定制键唤醒
                || currentSignalCamera != null // 加入转向灯联动检查
                || previewCameraPos != null) {
            CameraForegroundService.start(this, "补盲运行中", "正在显示补盲画面");
        }
        
        // 如果两个功能都关闭了，可以考虑停止服务
        // 但若转向灯联动或车门联动开启，仍需要服务常驻以便触发补盲窗口
        if (!isSecondaryAdjustMode
                && !appConfig.isMainFloatingEnabled()
                && !appConfig.isTurnSignalLinkageEnabled()
                && !appConfig.isDoorLinkageEnabled()  // 加入车门联动检查
                && !appConfig.isMockTurnSignalFloatingEnabled()
                && !appConfig.isAvmAvoidanceEnabled() // 全景影像避让
                && !appConfig.isCustomKeyWakeupEnabled() // 定制键唤醒
                && previewCameraPos == null) {
            AppLog.i(TAG, "🚪 所有功能都关闭，停止服务");
            stopSelf();
        }
    }

    private void applyTransforms() {
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.applyTransformNow();
        }
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.applyTransformNow();
        }
        if (previewBlindSpotWindow != null) {
            previewBlindSpotWindow.applyTransformNow();
        }
        String secondaryCameraPos = currentSignalCamera != null ? currentSignalCamera : (previewCameraPos != null ? previewCameraPos : secondaryDesiredCameraPos);
        if (secondaryCameraPos != null) {
            BlindSpotCorrection.apply(secondaryTextureView, appConfig, secondaryCameraPos, appConfig.getSecondaryDisplayRotation());
        } else {
            BlindSpotCorrection.apply(secondaryTextureView, appConfig, null, appConfig.getSecondaryDisplayRotation());
        }
    }

    private void triggerMockSignal(String mockSignal) {
        AppLog.d(TAG, "收到模拟转向灯信号: " + mockSignal);
        handleTurnSignal(mockSignal);

        hideHandler.postDelayed(() -> {
            AppLog.d(TAG, "模拟转向灯结束，执行熄灭");
            startHideTimer();
        }, 3000);
    }

    private void updateSecondaryDisplay() {
        boolean shouldShow = isSecondaryAdjustMode || (appConfig.isSecondaryDisplayEnabled() && (currentSignalCamera != null || previewCameraPos != null));

        if (!shouldShow) {
            removeSecondaryView();
            return;
        }

        int rawDisplayId = appConfig.getSecondaryDisplayId();
        int resolvedDisplayId = EvccDashcastDisplayResolver.resolve(this, rawDisplayId);
        if (resolvedDisplayId < 0) {
            // EVCC 仪表投屏占位符但 EVCC 没起投屏 — 暂不显示，等 EVCC 起来后下次触发再试
            if (secondaryFloatingView != null) removeSecondaryView();
            AppLog.w(TAG, "副屏选了 EVCC 仪表投屏但当前不可用（EVCC 未启动投屏？），跳过");
            return;
        }
        if (secondaryFloatingView != null && secondaryAttachedDisplayId != -1 && secondaryAttachedDisplayId != resolvedDisplayId) {
            removeSecondaryView();
        }

        if (secondaryFloatingView == null) {
            showSecondaryDisplay(resolvedDisplayId);
        } else {
            updateSecondaryDisplayLayout();
        }

        if (secondaryFloatingView != null) {
            if (isSecondaryAdjustMode) {
                stopSecondaryCameraPreview();
                if (secondaryBorderView != null) {
                    secondaryBorderView.setVisibility(View.VISIBLE);
                }
            } else if (appConfig.isSecondaryDisplayEnabled() && (currentSignalCamera != null || previewCameraPos != null)) {
                if (secondaryBorderView != null) {
                    secondaryBorderView.setVisibility(appConfig.isSecondaryDisplayBorderEnabled() ? View.VISIBLE : View.GONE);
                }
                String cameraPos = currentSignalCamera != null ? currentSignalCamera : previewCameraPos;
                if (cameraPos != null) {
                    startSecondaryCameraPreviewDirectly(cameraPos);
                }
            } else {
                stopSecondaryCameraPreview();
            }
        }
    }

    /**
     * 更新副屏悬浮窗的布局参数和旋转
     */
    private void updateSecondaryDisplayLayout() {
        if (secondaryFloatingView == null || secondaryWindowManager == null) return;

        int x = appConfig.getSecondaryDisplayX();
        int y = appConfig.getSecondaryDisplayY();
        int width = appConfig.getSecondaryDisplayWidth();
        int height = appConfig.getSecondaryDisplayHeight();
        int orientation = appConfig.getSecondaryDisplayOrientation();
        int rotation = appConfig.getSecondaryDisplayRotation();

        AppLog.d(TAG, "更新副屏布局: x=" + x + ", y=" + y + ", w=" + width + ", h=" + height + ", orientation=" + orientation);

        // 如果方向是 90 或 270 度，交换宽高
        int finalWidth = width;
        int finalHeight = height;
        if (orientation == 90 || orientation == 270) {
            finalWidth = height;
            finalHeight = width;
        }

        WindowManager.LayoutParams params = (WindowManager.LayoutParams) secondaryFloatingView.getLayoutParams();
        params.x = x;
        params.y = y;
        params.width = finalWidth > 0 ? finalWidth : WindowManager.LayoutParams.WRAP_CONTENT;
        params.height = finalHeight > 0 ? finalHeight : WindowManager.LayoutParams.WRAP_CONTENT;

        secondaryWindowManager.updateViewLayout(secondaryFloatingView, params);
        secondaryFloatingView.setRotation(orientation);

        // 应用透明度
        float alpha = appConfig.getSecondaryDisplayAlpha() / 100f;
        secondaryFloatingView.setAlpha(alpha);

        String cameraPos = currentSignalCamera != null ? currentSignalCamera : (previewCameraPos != null ? previewCameraPos : secondaryDesiredCameraPos);
        BlindSpotCorrection.apply(secondaryTextureView, appConfig, cameraPos, rotation);
        
        // 设置边框
        if (secondaryBorderView != null) {
            if (isSecondaryAdjustMode) {
                secondaryBorderView.setVisibility(View.VISIBLE);
            } else {
                secondaryBorderView.setVisibility(appConfig.isSecondaryDisplayBorderEnabled() ? View.VISIBLE : View.GONE);
            }
        }
    }

    /** 无参版本：从配置读取 raw displayId 后做 EVCC 仪表投屏占位符解析。 */
    private void showSecondaryDisplay() {
        int rawDisplayId = appConfig.getSecondaryDisplayId();
        int resolved = EvccDashcastDisplayResolver.resolve(this, rawDisplayId);
        if (resolved < 0) {
            AppLog.w(TAG, "副屏选了 EVCC 仪表投屏但当前不可用，跳过显示");
            return;
        }
        showSecondaryDisplay(resolved);
    }

    private void showSecondaryDisplay(int displayId) {
        if (secondaryFloatingView != null) return; // 已经显示了

        Display display = displayManager.getDisplay(displayId);
        if (display == null) {
            AppLog.e(TAG, "找不到指定的副屏 Display ID: " + displayId);
            return;
        }
        secondaryAttachedDisplayId = displayId;

        // 创建对应显示器的 Context
        Context displayContext;
        try {
            displayContext = createDisplayContext(display);
        } catch (Exception e) {
            AppLog.e(TAG, "创建副屏 Context 失败（APK 资源可能不可用）: " + e.getMessage());
            return;
        }
        if (displayContext.getResources() == null) {
            AppLog.e(TAG, "副屏 Context 资源为空，跳过显示");
            return;
        }
        secondaryWindowManager = (WindowManager) displayContext.getSystemService(Context.WINDOW_SERVICE);

        // 加载布局
        secondaryFloatingView = LayoutInflater.from(displayContext).inflate(R.layout.presentation_secondary_display, null);
        secondaryTextureView = secondaryFloatingView.findViewById(R.id.secondary_texture_view);
        secondaryBorderView = secondaryFloatingView.findViewById(R.id.secondary_border);

        // 设置边框
        secondaryBorderView.setVisibility(isSecondaryAdjustMode ? View.VISIBLE :
                (appConfig.isSecondaryDisplayBorderEnabled() ? View.VISIBLE : View.GONE));

        // 设置悬浮窗参数
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY :
                WindowManager.LayoutParams.TYPE_PHONE;

        int x = appConfig.getSecondaryDisplayX();
        int y = appConfig.getSecondaryDisplayY();
        int width = appConfig.getSecondaryDisplayWidth();
        int height = appConfig.getSecondaryDisplayHeight();
        int orientation = appConfig.getSecondaryDisplayOrientation();
        int rotation = appConfig.getSecondaryDisplayRotation();

        AppLog.d(TAG, "显示副屏: x=" + x + ", y=" + y + ", w=" + width + ", h=" + height + ", orientation=" + orientation + ", rotation=" + rotation);

        // 如果方向是 90 或 270 度，交换宽高
        int finalWidth = width;
        int finalHeight = height;
        if (orientation == 90 || orientation == 270) {
            finalWidth = height;
            finalHeight = width;
        }

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                finalWidth > 0 ? finalWidth : WindowManager.LayoutParams.WRAP_CONTENT,
                finalHeight > 0 ? finalHeight : WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
        );

        params.gravity = Gravity.TOP | Gravity.START;
        params.x = x;
        params.y = y;

        // 设置屏幕方向 (旋转整个容器)
        // 注意：某些车机系统对 WindowManager 根视图的 setRotation 支持有限
        // 我们尝试同时设置旋转和内部视图的变换
        secondaryFloatingView.setRotation(orientation);

        // 设置内容旋转 (将 orientation 和 rotation 结合处理)
        // 最终旋转角度 = 摄像头内容旋转 + 屏幕方向补偿
        String cameraPos = currentSignalCamera != null ? currentSignalCamera : (previewCameraPos != null ? previewCameraPos : secondaryDesiredCameraPos);
        BlindSpotCorrection.apply(secondaryTextureView, appConfig, cameraPos, rotation);

        secondaryTextureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture surface, int w, int h) {
                String cameraPos = null;
                if (appConfig.isSecondaryDisplayEnabled()) {
                    if (secondaryDesiredCameraPos != null) {
                        cameraPos = secondaryDesiredCameraPos;
                    } else if (previewCameraPos != null) {
                        cameraPos = previewCameraPos;
                    } else if (currentSignalCamera != null) {
                        cameraPos = currentSignalCamera;
                    }
                }
                if (cameraPos == null) {
                    AppLog.d(TAG, "副屏 Surface 就绪，但未启用视频输出");
                    return;
                }
                AppLog.d(TAG, "副屏 Surface 就绪，启动预览: " + cameraPos);
                startSecondaryCameraPreviewDirectly(cameraPos);
            }

            @Override
            public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture surface, int w, int h) {}

            @Override
            public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture surface) {
                // 保存当前 TextureView 的引用，用于判断回调是否来自旧的已替换的 TextureView
                final TextureView currentTv = secondaryTextureView;
                if (currentTv != null) {
                    android.graphics.SurfaceTexture currentSt = currentTv.getSurfaceTexture();
                    // 如果当前副屏的 SurfaceTexture 不是被销毁的那个，说明是旧的 TextureView
                    if (currentSt != null && currentSt != surface) {
                        AppLog.d(TAG, "Ignoring old secondary TextureView destroy callback");
                        return true;
                    }
                }
                stopSecondaryCameraPreview();
                if (secondaryCachedSurface != null) {
                    secondaryCachedSurface.release();
                    secondaryCachedSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture surface) {}
        });

        // 应用透明度
        float alpha = appConfig.getSecondaryDisplayAlpha() / 100f;
        secondaryFloatingView.setAlpha(alpha);

        try {
            secondaryWindowManager.addView(secondaryFloatingView, params);
        } catch (Exception e) {
            AppLog.e(TAG, "无法添加副屏悬浮窗: " + e.getMessage());
        }
    }

    private void updateMainFloatingWindow() {
        // 全景影像避让：目标Activity在前台时不显示主屏补盲窗口
        if (isAvmAvoidanceActive) {
            AppLog.d(TAG, "全景影像避让中，跳过主屏悬浮窗更新");
            return;
        }

        if (appConfig.isMainFloatingEnabled()) {
            isMainTempShown = false; // 用户开启
            if (mainFloatingWindowView == null) {
                if (WakeUpHelper.hasOverlayPermission(this)) {
                    mainFloatingWindowView = new MainFloatingWindowView(this, appConfig);
                    mainFloatingWindowView.show();
                }
            } else {
                mainFloatingWindowView.updateLayout();
            }
            if (mainFloatingWindowView != null && currentSignalCamera == null) {
                mainFloatingWindowView.updateCamera(appConfig.getMainFloatingCamera());
            }
        } else if (currentSignalCamera == null) {
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
            }
            isMainTempShown = false;
        }
    }

    private void stopSecondaryCameraPreview() {
        if (secondaryCamera != null) {
            // 立即停止推帧并关闭 session，确保 Surface 被释放
            // 这样新摄像头才能使用同一个 Surface，避免 "connect: already connected"
            secondaryCamera.stopRepeatingNow();
            secondaryCamera.setSecondaryDisplaySurface(null);
            secondaryCamera.recreateSession();
            secondaryCamera = null;
        }
    }

    private void removeSecondaryView() {
        stopSecondaryCameraPreview();
        secondaryDesiredCameraPos = null;
        secondaryAttachedDisplayId = -1;
        if (secondaryWindowManager != null && secondaryFloatingView != null) {
            try {
                secondaryWindowManager.removeView(secondaryFloatingView);
            } catch (Exception e) {
                // Ignore
            }
            secondaryFloatingView = null;
            secondaryTextureView = null;
            secondaryBorderView = null;
            secondaryWindowManager = null;
        }
        if (secondaryCachedSurface != null) {
            secondaryCachedSurface.release();
            secondaryCachedSurface = null;
        }
    }

    private void updateMockControlWindow() {
        if (appConfig.isMockTurnSignalFloatingEnabled()) {
            showMockControlWindow();
        } else {
            removeMockControlWindow();
        }
    }

    private void showMockControlWindow() {
        if (mockControlView != null) return;
        if (!WakeUpHelper.hasOverlayPermission(this)) {
            appConfig.setMockTurnSignalFloatingEnabled(false);
            return;
        }

        mockControlWindowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (mockControlWindowManager == null) {
            appConfig.setMockTurnSignalFloatingEnabled(false);
            return;
        }

        mockControlView = LayoutInflater.from(this).inflate(R.layout.view_mock_turn_signal_floating, null);
        Button leftButton = mockControlView.findViewById(R.id.btn_mock_left);
        Button rightButton = mockControlView.findViewById(R.id.btn_mock_right);
        Button closeButton = mockControlView.findViewById(R.id.btn_close);
        TextView dragHandle = mockControlView.findViewById(R.id.tv_drag_handle);

        leftButton.setOnClickListener(v -> triggerMockSignal("left"));
        rightButton.setOnClickListener(v -> triggerMockSignal("right"));
        closeButton.setOnClickListener(v -> {
            appConfig.setMockTurnSignalFloatingEnabled(false);
            updateWindows();
        });

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY :
                WindowManager.LayoutParams.TYPE_PHONE;

        int x = appConfig.getMockTurnSignalFloatingX();
        int y = appConfig.getMockTurnSignalFloatingY();

        mockControlParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        mockControlParams.gravity = Gravity.TOP | Gravity.START;
        mockControlParams.x = x;
        mockControlParams.y = y;

        dragHandle.setOnTouchListener(new View.OnTouchListener() {
            private int initialX;
            private int initialY;
            private float initialTouchX;
            private float initialTouchY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (mockControlParams == null || mockControlWindowManager == null || mockControlView == null) return false;
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initialX = mockControlParams.x;
                        initialY = mockControlParams.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        mockControlParams.x = initialX + (int) (event.getRawX() - initialTouchX);
                        mockControlParams.y = initialY + (int) (event.getRawY() - initialTouchY);
                        try {
                            mockControlWindowManager.updateViewLayout(mockControlView, mockControlParams);
                        } catch (Exception e) {
                            AppLog.e(TAG, "更新模拟悬浮窗位置失败: " + e.getMessage());
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        appConfig.setMockTurnSignalFloatingPosition(mockControlParams.x, mockControlParams.y);
                        return true;
                }
                return false;
            }
        });

        try {
            mockControlWindowManager.addView(mockControlView, mockControlParams);
        } catch (Exception e) {
            AppLog.e(TAG, "无法添加模拟悬浮窗: " + e.getMessage());
            mockControlView = null;
            mockControlWindowManager = null;
            mockControlParams = null;
            appConfig.setMockTurnSignalFloatingEnabled(false);
        }
    }

    private void removeMockControlWindow() {
        if (mockControlWindowManager != null && mockControlView != null) {
            try {
                mockControlWindowManager.removeView(mockControlView);
            } catch (Exception e) {
                // Ignore
            }
        }
        mockControlView = null;
        mockControlWindowManager = null;
        mockControlParams = null;
    }

    // ==================== 全景影像避让 ====================

    /**
     * 初始化全景影像避让（前台Activity检测轮询）
     */
    private void initAvmAvoidance() {
        stopAvmAvoidance();
        if (!appConfig.isAvmAvoidanceEnabled()) return;

        String target = appConfig.getAvmAvoidanceActivity();
        AppLog.d(TAG, "启动全景影像避让检测，目标Activity: " + target);

        // "all" 模式：始终避让，不需要轮询检测前台应用
        if ("all".equalsIgnoreCase(target)) {
            isAvmAvoidanceActive = true;
            AppLog.i(TAG, "全景影像避让：all 模式，主屏补盲窗口始终隐藏");
            if (mainFloatingWindowView != null) {
                mainFloatingWindowView.dismiss();
                mainFloatingWindowView = null;
            }
            if (dedicatedBlindSpotWindow != null) {
                dedicatedBlindSpotWindow.dismiss();
                dedicatedBlindSpotWindow = null;
            }
            return;
        }

        avmCheckRunnable = new Runnable() {
            @Override
            public void run() {
                if (!appConfig.isAvmAvoidanceEnabled()) {
                    stopAvmAvoidance();
                    return;
                }
                checkAvmForeground();
                hideHandler.postDelayed(this, AVM_CHECK_INTERVAL_MS);
            }
        };
        hideHandler.post(avmCheckRunnable);
    }

    /**
     * 停止全景影像避让检测
     */
    private void stopAvmAvoidance() {
        if (avmCheckRunnable != null) {
            hideHandler.removeCallbacks(avmCheckRunnable);
            avmCheckRunnable = null;
        }
        if (isAvmAvoidanceActive) {
            isAvmAvoidanceActive = false;
            // 恢复窗口显示
            updateMainFloatingWindow();
        }
    }

    /**
     * 检测目标Activity是否在前台，并相应隐藏/恢复主屏补盲窗口
     */
    private void checkAvmForeground() {
        String targetActivity = appConfig.getAvmAvoidanceActivity();
        if (targetActivity == null || targetActivity.isEmpty()) return;

        // "all" 模式始终视为前台，主屏补盲永不显示
        boolean isAvmForeground = "all".equalsIgnoreCase(targetActivity)
                || isActivityInForeground(targetActivity);

        // EVCam 自身前台检测（基于 Activity 生命周期，即时准确，不依赖 UsageEvents）
        // 23 款例外：补盲是独立悬浮窗，与 EVCam 界面不冲突，
        // 且用户就在 EVCam 界面上看预览，若把自身前台也算作避让，补盲将永远不弹。
        boolean selfFg = !AppConfig.isAvmHookDevice() && isSelfInForeground;

        if (isAvmForeground || selfFg) {
            if (isAvmForeground) {
                avmDeactivateCount = 0; // AVM 确实在前台，重置去抖
            }
            if (!isAvmAvoidanceActive) {
                isAvmAvoidanceActive = true;
                AppLog.i(TAG, "全景影像避让：隐藏主屏补盲窗口（AVM=" + isAvmForeground + ", 自身前台=" + selfFg + "）");
                if (mainFloatingWindowView != null) {
                    mainFloatingWindowView.dismiss();
                    mainFloatingWindowView = null;
                }
                if (dedicatedBlindSpotWindow != null) {
                    dedicatedBlindSpotWindow.dismiss();
                    dedicatedBlindSpotWindow = null;
                }
            }
        } else if (isAvmAvoidanceActive) {
            // 两个条件都不满足：AVM 不在前台，EVCam 也不在前台
            avmDeactivateCount++;
            AppLog.d(TAG, "全景影像避让：未检测到前台 (" + avmDeactivateCount + "/" + AVM_DEACTIVATE_THRESHOLD + ")");
            if (avmDeactivateCount >= AVM_DEACTIVATE_THRESHOLD) {
                isAvmAvoidanceActive = false;
                avmDeactivateCount = 0;
                AppLog.i(TAG, "全景影像避让：" + targetActivity + " 已离开前台，恢复主屏补盲窗口");
                updateMainFloatingWindow();
            }
        }
    }

    /**
     * 检测指定Activity（完整类名）是否在前台
     * 使用 UsageEvents 精确到 Activity 级别（需 PACKAGE_USAGE_STATS 权限）
     * 查询最近5分钟的事件，追踪最后一次前台/后台切换来判断当前状态
     */
    private boolean isActivityInForeground(String activityClassName) {
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return false;

            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents events = usm.queryEvents(now - 300000, now);
            if (events == null) return false;

            android.app.usage.UsageEvents.Event event = new android.app.usage.UsageEvents.Event();
            Boolean targetLastState = null;

            while (events.hasNextEvent()) {
                events.getNextEvent(event);
                String className = event.getClassName();
                if (activityClassName.equals(className)) {
                    if (event.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                        targetLastState = true;
                    } else if (event.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_BACKGROUND) {
                        targetLastState = false;
                    }
                }
            }

            return targetLastState != null && targetLastState;
        } catch (Exception e) {
            AppLog.e(TAG, "检测前台Activity失败: " + e.getMessage());
        }
        return false;
    }

    /**
     * 检测指定包名的应用是否在前台
     * 使用 UsageEvents 查询最近5分钟的事件，追踪该包名下任意Activity的最后前台/后台状态
     */
    private boolean isPackageInForeground(String packageName) {
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return false;

            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents events = usm.queryEvents(now - 300000, now);
            if (events == null) return false;

            android.app.usage.UsageEvents.Event event = new android.app.usage.UsageEvents.Event();
            Boolean lastState = null;

            while (events.hasNextEvent()) {
                events.getNextEvent(event);
                if (packageName.equals(event.getPackageName())) {
                    if (event.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                        lastState = true;
                    } else if (event.getEventType() == android.app.usage.UsageEvents.Event.MOVE_TO_BACKGROUND) {
                        lastState = false;
                    }
                }
            }

            return lastState != null && lastState;
        } catch (Exception e) {
            AppLog.e(TAG, "检测前台包名失败: " + e.getMessage());
        }
        return false;
    }

    // ==================== 定制键唤醒 ====================

    /**
     * 初始化定制键唤醒（配置信号观察者的 CustomKeyListener）
     */
    private void initCustomKeyWakeup() {
        if (!appConfig.isCustomKeyWakeupEnabled()) return;

        AppLog.d(TAG, "启动定制键唤醒，速度属性=" + appConfig.getCustomKeySpeedPropId()
                + "，按钮属性=" + appConfig.getCustomKeyButtonPropId()
                + "，速度阈值=" + appConfig.getCustomKeySpeedThreshold());

        // 如果信号观察者还未创建，先创建一个
        if (vhalSignalObserver == null) {
            vhalSignalObserver = new VhalSignalObserver(new VhalSignalObserver.TurnSignalListener() {
                @Override
                public void onTurnSignal(String direction, boolean on) {
                    // 转向联动未启用，忽略
                }
                @Override
                public void onConnectionStateChanged(boolean connected) {
                    AppLog.d(TAG, "Vehicle API connection (custom key): " + (connected ? "connected" : "disconnected"));
                }
            });
            vhalSignalObserver.start();
        }

        vhalSignalObserver.configureCustomKey(
                appConfig.getCustomKeySpeedPropId(),
                appConfig.getCustomKeyButtonPropId(),
                appConfig.getCustomKeySpeedThreshold()
        );

        vhalSignalObserver.setCustomKeyListener(() -> {
            AppLog.d(TAG, "定制键唤醒：按钮触发");
            toggleCustomKeyPreview();
        });
    }

    /**
     * 切换定制键唤醒的预览状态
     */
    private void toggleCustomKeyPreview() {
        if (isCustomKeyPreviewShown) {
            // 当前已显示，退出到后台
            AppLog.d(TAG, "定制键唤醒：退出预览到后台");
            isCustomKeyPreviewShown = false;
            WakeUpHelper.sendBackgroundBroadcast(this);
        } else {
            // 检查速度条件
            float speedThreshold = appConfig.getCustomKeySpeedThreshold();
            if (vhalSignalObserver != null && vhalSignalObserver.getCurrentSpeed() < speedThreshold) {
                AppLog.d(TAG, "定制键唤醒：速度未达到阈值，忽略");
                return;
            }
            // 唤醒预览界面
            AppLog.d(TAG, "定制键唤醒：唤醒预览界面");
            isCustomKeyPreviewShown = true;
            WakeUpHelper.launchForForeground(this);
        }
    }

    @Override
    public void onDestroy() {
        stopSignalObservers();
        stopAvmAvoidance();
        if (hideRunnable != null) {
            hideHandler.removeCallbacks(hideRunnable);
        }
        if (signalKeepAliveRunnable != null) {
            hideHandler.removeCallbacks(signalKeepAliveRunnable);
        }
        cancelSecondaryRetry();
        removeSecondaryView();
        removeMockControlWindow();
        if (mainFloatingWindowView != null) {
            mainFloatingWindowView.dismiss();
        }
        if (dedicatedBlindSpotWindow != null) {
            dedicatedBlindSpotWindow.dismiss();
        }
        if (previewBlindSpotWindow != null) {
            previewBlindSpotWindow.dismiss();
        }
        // 停止超视模式
        stopSupervisionMode();
        // 停止长视模式
        stopLongViewMode();
        // 注销广播接收器
        if (supervisionModeReceiver != null) {
            unregisterReceiver(supervisionModeReceiver);
        }
        sInstance = null;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * 更新服务状态
     */
    public static void update(Context context) {
        Intent intent = new Intent(context, BlindSpotService.class);
        context.startService(intent);
    }
}
