package com.kooo.evcam;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileReader;
import java.util.Locale;

/**
 * 右上角系统状态浮层：CPU 温度 + 内存占用。
 *
 * - 温度从 /sys/class/thermal/thermal_zone* 读取，优先 CPU/SOC 相关 zone；
 * - 读文件放在独立 HandlerThread，不阻塞主线程；
 * - zone 列表只枚举一次并缓存；
 * - 跟随录制界面可见性显示/隐藏；
 * - 每 2 秒刷新，随 Activity 的 onResume/onPause 启停。
 */
public class SystemMonitorOverlay {

    private static final long REFRESH_MS = 5000;
    private static final long GB = 1024L * 1024L * 1024L;

    private final Context context;
    private final ViewGroup parent;
    private final View anchor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView view;
    private Runnable tick;
    private HandlerThread workerThread;
    private Handler worker;

    private ActivityManager activityManager;
    private File[] thermalZones;
    private boolean thermalZonesLoaded = false;
    private boolean tempWarned = false;

    public SystemMonitorOverlay(Context context, ViewGroup parent, View anchor) {
        this.context = context;
        this.parent = parent;
        this.anchor = anchor;
    }

    public void start() {
        if (view != null) {
            if (tick != null) {
                mainHandler.removeCallbacks(tick);
                mainHandler.post(tick);
            }
            return;
        }
        activityManager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        ensureWorker();

        float d = context.getResources().getDisplayMetrics().density;
        view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        view.setTextColor(Color.WHITE);
        view.setPadding((int) (10 * d), (int) (6 * d),
                (int) (10 * d), (int) (6 * d));
        view.setBackgroundColor(0x88000000);
        view.setText("CPU --   RAM --");

        ViewGroup.LayoutParams lp;
        if (parent instanceof FrameLayout) {
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.END);
            // 放在顶部按钮条下方，避免压住拍照/退出按钮
            flp.topMargin = (int) (84 * d);
            flp.rightMargin = (int) (18 * d);
            lp = flp;
        } else {
            lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        parent.addView(view, lp);

        tick = new Runnable() {
            @Override public void run() {
                Handler w = worker;
                if (view != null && w != null) w.post(SystemMonitorOverlay.this::readAndApply);
            }
        };
        mainHandler.post(tick);
    }

    public void stop() {
        if (tick != null) mainHandler.removeCallbacks(tick);
        tick = null;
        Handler w = worker;
        worker = null;
        if (w != null) w.removeCallbacksAndMessages(null);
        HandlerThread t = workerThread;
        workerThread = null;
        if (t != null) t.quitSafely();
        if (view != null && view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
        view = null;
    }

    private void ensureWorker() {
        if (workerThread != null && workerThread.isAlive()) return;
        workerThread = new HandlerThread("SystemMonitor");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    /** 在后台线程读取，然后在主线程更新 TextView。 */
    private void readAndApply() {
        float temp = readCpuTempC();
        String ramText = readRamText();
        String tempText = Float.isNaN(temp)
                ? "--" : String.format(Locale.US, "%.0f°C", temp);
        String text = "CPU " + tempText + "   " + ramText;

        int color = Color.WHITE;
        if (!Float.isNaN(temp) && temp >= 80f) {
            color = 0xFFFF6B6B;   // 高温红色
        } else if (!Float.isNaN(temp) && temp >= 70f) {
            color = 0xFFFFD166;   // 偏高黄色
        }

        final int textColor = color;
        mainHandler.post(() -> {
            TextView v = view;
            if (v == null) return;
            v.setText(text);
            v.setTextColor(textColor);
            if (anchor != null) {
                v.setVisibility(anchor.getVisibility() == View.VISIBLE
                        ? View.VISIBLE : View.GONE);
            }
            if (tick != null) mainHandler.postDelayed(tick, REFRESH_MS);
        });
    }

    private String readRamText() {
        if (activityManager == null) return "RAM --";
        try {
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            activityManager.getMemoryInfo(info);
            if (info.totalMem <= 0) return "RAM --";
            long used = info.totalMem - info.availMem;
            return String.format(Locale.US, "RAM %.1f/%.1fG",
                    used / (double) GB, info.totalMem / (double) GB);
        } catch (Throwable t) {
            return "RAM --";
        }
    }

    /** 读取 SoC/CPU 温度（摄氏度），读不到返回 NaN。 */
    private float readCpuTempC() {
        File[] zones = loadThermalZones();
        float best = readThermalZones(zones);
        if (Float.isNaN(best)) {
            best = firstValid(
                    "/sys/devices/system/cpu/cpu0/cpufreq/cpu_temp",
                    "/sys/devices/system/cpu/cpu0/cpufreq/temp1_input",
                    "/sys/class/hwmon/hwmon0/temp1_input");
        }
        if (Float.isNaN(best) && !tempWarned) {
            tempWarned = true;
            AppLog.w("SystemMonitor", "CPU 温度不可读（SELinux 或路径不支持），显示 --");
        }
        return best;
    }

    private File[] loadThermalZones() {
        if (thermalZonesLoaded) return thermalZones;
        thermalZonesLoaded = true;
        File base = new File("/sys/class/thermal");
        File[] all = base.listFiles((dir, name) -> name.startsWith("thermal_zone"));
        thermalZones = all != null ? all : new File[0];
        return thermalZones;
    }

    private static float readThermalZones(File[] zones) {
        if (zones == null || zones.length == 0) return Float.NaN;
        float best = Float.NaN;
        float fallback = Float.NaN;
        for (File zone : zones) {
            String type = readText(new File(zone, "type"));
            float value = parseTemp(readText(new File(zone, "temp")));
            if (Float.isNaN(value)) continue;
            String lower = type == null ? "" : type.toLowerCase(Locale.US);
            if (lower.contains("battery") || lower.contains("charger")
                    || lower.contains("usb")) {
                continue;
            }
            fallback = Float.isNaN(fallback) ? value : Math.max(fallback, value);
            if (lower.contains("cpu") || lower.contains("soc")
                    || lower.contains("cluster") || lower.contains("tsens")
                    || lower.contains("big") || lower.contains("little")
                    || lower.equals("ap") || lower.contains("ap_")) {
                best = Float.isNaN(best) ? value : Math.max(best, value);
            }
        }
        return !Float.isNaN(best) ? best : fallback;
    }

    private static float firstValid(String... paths) {
        for (String path : paths) {
            float value = parseTemp(readText(new File(path)));
            if (!Float.isNaN(value)) return value;
        }
        return Float.NaN;
    }

    private static String readText(File file) {
        try (FileReader reader = new FileReader(file)) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[64];
            int n;
            while ((n = reader.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > 128) break;
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private static float parseTemp(String raw) {
        if (raw == null || raw.isEmpty()) return Float.NaN;
        try {
            String first = raw.trim().split("\\s+")[0];
            float v = Float.parseFloat(first);
            if (v > 1000f) v /= 1000f;       // 毫摄氏度
            else if (v > 200f) v /= 10f;     // 0.1 摄氏度
            if (v < -40f || v > 200f) return Float.NaN;
            return v;
        } catch (Throwable t) {
            return Float.NaN;
        }
    }
}
