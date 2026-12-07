package com.kooo.evcam;

import android.app.ActivityManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * 判断原生 360 / 倒车影像是否在前台。
 *
 * 检测顺序（任何一个确认就暂停 EVS，避免 daemon 占着 avm 摄像头导致原车 360 卡死）：
 *   1. 无障碍窗口事件：360 窗口一出现就记录（最快，需要开启 EVCam 保活无障碍服务）
 *   2. 系统属性 VIDEO_REQUEST_AVM 的 0→1 边沿：只认边沿，避免属性常驻 1 时永久暂停
 *   3. getRunningTasks 顶层 Activity（平台/Shell 身份可用）
 *   4. UsageStats 事件（需要用户授予“使用情况访问”）
 *
 * 360 退出后保持 {@link #RESUME_SETTLE_MS} 的静默期再恢复录制，
 * 给原生引擎留出 stopVideoStream / 释放摄像头的时间。
 */
public final class AvmForegroundMonitor {

    private static final String TAG = "AvmForegroundMonitor";

    /** 本车 360 应用包名 */
    private static final String AVM_PACKAGE = "com.ecarx.parking";
    /** 兼容部分吉利车型的 AVM 包名 */
    private static final String GEELY_AVM_PACKAGE = "com.geely.avm_app";
    /** 其他可能的 AVM 包名，仅用于窗口/Activity 识别 */
    private static final String ECARX_AVM_PACKAGE = "com.ecarx.avm";
    /** 默认 360 渲染 Activity */
    private static final String DEFAULT_AVM_ACTIVITY = "com.geely.avm_app.AvmRenderActivity";

    /** 顶层 Activity 检查间隔（缩短，尽快释放摄像头） */
    private static final long TOP_CHECK_INTERVAL_MS = 200;
    /** 360 退出后的静默期：期间不重启 daemon */
    private static final long RESUME_SETTLE_MS = 4000;
    /** 无障碍识别到 AVM 后的保持时间（避免频繁窗口事件导致误恢复） */
    private static final long ACCESSIBILITY_HOLD_MS = 15_000;

    private static long lastUsageCheckAt = 0;
    private static boolean lastUsageResult = false;
    private static long lastTopCheckAt = 0;
    private static Boolean lastTopResult = null;
    private static String lastRequestValue = null;

    /** 是否已经观察到 VIDEO_REQUEST_AVM=0，只有 0→1 边沿才可信 */
    private static boolean propWasOff = false;
    /** 0→1 之后锁存，直到属性回到 0 */
    private static boolean propLatched = false;

    /** 最后一次确认 AVM 活跃的时间，用于退出静默期 */
    private static long lastAvmSeenAt = 0;

    /** 无障碍窗口识别 */
    private static volatile boolean accessibilityAvm = false;
    private static volatile long lastAccessibilityAvmAt = 0;

    private AvmForegroundMonitor() {
    }

    /**
     * 是否应该暂停 EVS：AVM 活跃，或刚退出还在静默期内。
     */
    public static boolean isAvmActive(Context context) {
        long now = SystemClock.uptimeMillis();
        if (isAvmConfirmed(context)) {
            lastAvmSeenAt = now;
            return true;
        }
        return lastAvmSeenAt != 0 && now - lastAvmSeenAt < RESUME_SETTLE_MS;
    }

    /**
     * 只判断 AVM 当前是否真的活跃，不包含退出静默期。
     * 用于启动时避让和恢复前复查。
     */
    public static boolean isAvmConfirmed(Context context) {
        long now = SystemClock.uptimeMillis();

        // 1. 系统属性：只认 0→1 边沿。
        //    某些车 VIDEO_REQUEST_AVM 常驻为 1，不能只看电平，否则会永久暂停。
        Boolean prop = readAvmProperty();
        boolean propOn = Boolean.TRUE.equals(prop);
        if (propOn) {
            if (propWasOff) propLatched = true;
        } else if (Boolean.FALSE.equals(prop)) {
            propWasOff = true;
            propLatched = false;
        }
        if (propOn && propLatched) {
            logActive("VIDEO_REQUEST_AVM edge");
            return true;
        }

        // 2. 无障碍窗口事件：包名/类名命中 360 时立即生效。
        if (accessibilityAvm && now - lastAccessibilityAvmAt < ACCESSIBILITY_HOLD_MS) {
            logActive("accessibility window");
            return true;
        }

        // 3. 顶层 Activity：200ms 缓存，属性为 1 时每轮都查。
        long topInterval = Boolean.TRUE.equals(prop) ? 0 : TOP_CHECK_INTERVAL_MS;
        if (now - lastTopCheckAt >= topInterval) {
            lastTopCheckAt = now;
            lastTopResult = isAvmTopTask(context);
        }
        if (Boolean.TRUE.equals(lastTopResult)) {
            logActive("top activity");
            return true;
        }

        // 4. UsageStats：只在 getRunningTasks 不可用时兜底。
        //    每 2 秒扫一遍 120 秒的事件是 binder + 遍历，在常驻录制里纯属浪费。
        if (lastTopResult == null && now - lastUsageCheckAt > 2000) {
            lastUsageCheckAt = now;
            lastUsageResult = isAvmFromUsageStats(context);
        }
        if (lastTopResult == null && lastUsageResult) {
            logActive("usage stats");
            return true;
        }
        return false;
    }

    private static long lastActiveLogAt = 0;

    // 缓存 SystemProperties.get 反射，避免每 100ms 重新 Class.forName/getMethod。
    private static volatile Method sPropGetMethod;
    private static volatile boolean sPropGetInitialized;
    private static final Object sPropGetLock = new Object();

    /** 配置的 AVM Activity 缓存：isAvmTopTask 每 200ms 调一次，不能每次都 new AppConfig。 */
    private static final long CONFIGURED_ACTIVITY_TTL_MS = 30_000;
    private static volatile String sConfiguredActivity;
    private static volatile long sConfiguredActivityAt;

    private static void logActive(String reason) {
        long now = SystemClock.uptimeMillis();
        if (now - lastActiveLogAt < 2000) return;
        lastActiveLogAt = now;
        AppLog.d(TAG, "AVM active: " + reason);
    }

    /**
     * 无障碍服务回调：只使用窗口包名/类名，不读取窗口内容。
     * 360 窗口出现时立即锁存；切换到其他应用窗口时解除。
     */
    public static void onAccessibilityWindow(Context context, CharSequence pkg,
                                             CharSequence cls, int eventType) {
        if (pkg == null) return;
        String packageName = pkg.toString();
        String className = cls != null ? cls.toString() : "";
        boolean avm = isAvmPackage(packageName);
        if (!avm) {
            String configured = configuredActivity(context);
            avm = configured != null && !configured.isEmpty() && configured.equals(className);
        }

        long now = SystemClock.uptimeMillis();
        if (avm) {
            accessibilityAvm = true;
            lastAccessibilityAvmAt = now;
            AppLog.i(TAG, "accessibility AVM foreground: " + packageName + "/" + className);
            return;
        }

        // 只处理真正的应用窗口切换；状态栏/系统弹窗不应清除 AVM 状态。
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && !"com.android.systemui".equals(packageName)
                && !"android".equals(packageName)) {
            if (accessibilityAvm) {
                AppLog.i(TAG, "accessibility AVM left: " + packageName + "/" + className);
            }
            accessibilityAvm = false;
            lastAccessibilityAvmAt = 0;
        }
    }


    /**
     * VIDEO_REQUEST_AVM 在 360 请求摄像头时通常从 0 变为 1。
     * 读取失败返回 null（未知），不影响其他检测。
     */
    private static Boolean readAvmProperty() {
        try {
            Method get = getSystemPropertiesGetMethod();
            if (get == null) return null;
            String value = (String) get.invoke(null, "VIDEO_REQUEST_AVM", "0");
            if (value == null) return null;
            value = value.trim();
            if (!value.equals(lastRequestValue)) {
                lastRequestValue = value;
                AppLog.d(TAG, "VIDEO_REQUEST_AVM=" + value);
            }
            return "1".equals(value);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method getSystemPropertiesGetMethod() {
        if (!sPropGetInitialized) {
            synchronized (sPropGetLock) {
                if (!sPropGetInitialized) {
                    try {
                        Class<?> sp = Class.forName("android.os.SystemProperties");
                        sPropGetMethod = sp.getMethod("get", String.class, String.class);
                    } catch (Throwable ignored) {
                        sPropGetMethod = null;
                    }
                    sPropGetInitialized = true;
                }
            }
        }
        return sPropGetMethod;
    }

    private static Boolean isAvmTopTask(Context context) {
        try {
            ActivityManager am =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks == null || tasks.isEmpty()) return null;
            ComponentName top = tasks.get(0).topActivity;
            if (top == null) return null;
            if (isAvmPackage(top.getPackageName())) return true;
            String configured = configuredActivity(context);
            if (configured != null && !configured.isEmpty()
                    && top.getClassName().equals(configured)) {
                return true;
            }
            return false;
        } catch (Throwable t) {
            // 没有 REAL_GET_TASKS 权限时返回 null，交给 UsageStats
            return null;
        }
    }

    private static boolean isAvmFromUsageStats(Context context) {
        try {
            UsageStatsManager usm = (UsageStatsManager)
                    context.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return false;
            String configured = configuredActivity(context);
            long now = System.currentTimeMillis();
            UsageEvents events = usm.queryEvents(now - 120_000, now);
            if (events == null) return false;

            UsageEvents.Event event = new UsageEvents.Event();
            Boolean lastState = null;
            while (events.hasNextEvent()) {
                events.getNextEvent(event);
                String pkg = event.getPackageName();
                String cls = event.getClassName();
                boolean match = isAvmPackage(pkg)
                        || (configured != null && configured.equals(cls));
                if (!match) continue;
                if (event.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    lastState = true;
                } else if (event.getEventType() == UsageEvents.Event.MOVE_TO_BACKGROUND) {
                    lastState = false;
                }
            }
            return lastState != null && lastState;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isAvmPackage(String pkg) {
        if (pkg == null) return false;
        return AVM_PACKAGE.equals(pkg)
                || GEELY_AVM_PACKAGE.equals(pkg)
                || ECARX_AVM_PACKAGE.equals(pkg);
    }

    private static String configuredActivity(Context context) {
        long now = SystemClock.uptimeMillis();
        String cached = sConfiguredActivity;
        if (cached != null && now - sConfiguredActivityAt < CONFIGURED_ACTIVITY_TTL_MS) {
            return cached;
        }
        try {
            String value = new AppConfig(context).getAvmAvoidanceActivity();
            if (value == null || value.isEmpty() || "all".equalsIgnoreCase(value)) {
                value = DEFAULT_AVM_ACTIVITY;
            }
            sConfiguredActivity = value;
            sConfiguredActivityAt = now;
            return value;
        } catch (Throwable t) {
            return DEFAULT_AVM_ACTIVITY;
        }
    }

    /** 调试用：返回当前检测到的 AVM 状态描述。 */
    public static String describe(Context context) {
        Boolean prop = readAvmProperty();
        Boolean top = isAvmTopTask(context);
        boolean usage = isAvmFromUsageStats(context);
        long settle = lastAvmSeenAt == 0 ? -1
                : Math.max(0, RESUME_SETTLE_MS - (SystemClock.uptimeMillis() - lastAvmSeenAt));
        return String.format(Locale.US,
                "prop=%s latch=%s acc=%s top=%s usage=%s settle=%dms",
                prop, propLatched, accessibilityAvm, top, usage, settle);
    }
}
