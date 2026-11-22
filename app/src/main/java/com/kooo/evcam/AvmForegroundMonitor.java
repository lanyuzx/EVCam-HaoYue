package com.kooo.evcam;

import android.app.ActivityManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * 判断原生 360 / 倒车影像是否在前台。
 *
 * 优先级：
 *   1. 系统属性 VIDEO_REQUEST_AVM（最快，100~200ms 级）
 *   2. getRunningTasks 顶层 Activity（需要 REAL_GET_TASKS；平台/Shell 身份可用）
 *   3. UsageStats 事件（需要用户授予“使用情况访问”）
 *
 * 任何一个明确检测到 AVM 就返回 true；检测不可用时返回 false，
 * 避免误暂停 EVS 录制。
 */
public final class AvmForegroundMonitor {

    private static final String TAG = "AvmForegroundMonitor";

    /** 本车 360 应用包名 */
    private static final String AVM_PACKAGE = "com.ecarx.parking";
    /** 兼容部分吉利车型的 AVM 包名 */
    private static final String GEELY_AVM_PACKAGE = "com.geely.avm_app";
    /** 默认 360 渲染 Activity */
    private static final String DEFAULT_AVM_ACTIVITY = "com.geely.avm_app.AvmRenderActivity";

    private static long lastUsageCheckAt = 0;
    private static boolean lastUsageResult = false;
    private static long lastTopCheckAt = 0;
    private static Boolean lastTopResult = null;
    private static String lastRequestValue = null;

    private AvmForegroundMonitor() {
    }

    public static boolean isAvmActive(Context context) {
        // 1. 系统属性只作为“可能有 AVM”的快速提示，
        //    不单独作为暂停依据。否则某些车 VIDEO_REQUEST_AVM 常驻为 1 时，
        //    EVS 会被误判为一直暂停，界面永远空白。
        Boolean prop = readAvmProperty();
        long now = SystemClock.uptimeMillis();

        // 2. 顶层 Activity：属性提示可能有 AVM 时立即检查，否则 1 秒一次
        long topInterval = Boolean.TRUE.equals(prop) ? 0 : 1000;
        if (now - lastTopCheckAt >= topInterval) {
            lastTopCheckAt = now;
            lastTopResult = isAvmTopTask(context);
        }
        if (lastTopResult != null && lastTopResult) return true;

        // 3. UsageStats（2 秒缓存，避免频繁查询）
        if (now - lastUsageCheckAt > 2000) {
            lastUsageCheckAt = now;
            lastUsageResult = isAvmFromUsageStats(context);
        }
        return lastUsageResult;
    }

    /**
     * VIDEO_REQUEST_AVM 在 360 请求摄像头时通常从 0 变为 1。
     * 读取失败返回 null（未知），不影响其他检测。
     */
    private static Boolean readAvmProperty() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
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
        return AVM_PACKAGE.equals(pkg) || GEELY_AVM_PACKAGE.equals(pkg);
    }

    private static String configuredActivity(Context context) {
        try {
            String value = new AppConfig(context).getAvmAvoidanceActivity();
            if (value == null || value.isEmpty() || "all".equalsIgnoreCase(value)) {
                return DEFAULT_AVM_ACTIVITY;
            }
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
        return String.format(Locale.US,
                "prop=%s top=%s usage=%s", prop, top, usage);
    }
}
