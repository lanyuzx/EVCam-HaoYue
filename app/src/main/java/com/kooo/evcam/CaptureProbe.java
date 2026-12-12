package com.kooo.evcam;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 23 款（VF11-A2 / IHU518G）采集链路探测与诊断。
 *
 * <p>车机现场问题大多无法连 ADB，本类把“为什么没画面”需要的证据一次性写进
 * 应用日志和 {@code filesDir/logs/capture_probe_*.txt}，车主可以直接
 * “扫码导出日志”把文件发给作者。</p>
 *
 * <p>探测分两档：</p>
 * <ul>
 *   <li>轻量：设备键值、车型识别、root 文件、模块目录、进程、socket、录制状态、存储、权限，
 *       不主动请求 root，可在启动/周期检查时调用；</li>
 *   <li>完整：额外执行 su/magisk/模块 module.prop/进程列表等 root 命令。
 *       只在失败弹窗、用户主动导出时调用，避免每次启动弹 Magisk 授权。</li>
 * </ul>
 */
public final class CaptureProbe {

    public static final String TAG = "CaptureProbe";

    private static final String[] SU_CANDIDATES = {
            "su", "/system/xbin/su", "/system/bin/su", "/sbin/su",
            "/su/bin/su", "/debug_ramdisk/su"
    };

    /** getprop 里值得记录的键：车型识别、系统版本、Magisk/AB 分区信息。 */
    private static final String[] INTERESTING_PROPS = {
            "ro.product.model", "ro.product.name", "ro.product.device",
            "ro.product.board", "ro.product.brand", "ro.product.manufacturer",
            "ro.product.vendor.model", "ro.product.vendor.device", "ro.product.vendor.name",
            "ro.build.product", "ro.build.version.release", "ro.build.version.sdk",
            "ro.build.fingerprint", "ro.build.display.id", "ro.build.date",
            "ro.board.platform", "ro.hardware", "ro.serialno",
            "persist.sys.car.model", "persist.sys.vehicle.type",
            "ro.miui.ui.version.name", "ro.magisk.version"
    };

    private static final long QUICK_REFRESH_MS = 15_000L;
    private static final long PERIODIC_LOG_MS = 60_000L;

    private static final AtomicBoolean sRefreshing = new AtomicBoolean(false);
    private static volatile String sQuickLine = "";
    private static volatile long sQuickAt = 0;
    private static volatile long sLastPeriodicAt = 0;
    private static volatile boolean sProbeRunning = false;

    private CaptureProbe() {
    }

    // ==================== 对外接口 ====================

    /** 缓存的一行摘要，供状态条/页面使用；首次调用会异步刷新。 */
    public static String getQuickLine(Context context) {
        long now = SystemClock.uptimeMillis();
        if (now - sQuickAt > QUICK_REFRESH_MS) {
            refreshQuickAsync(context);
        }
        return sQuickLine;
    }

    /** 异步刷新轻量摘要（不请求 root）。 */
    public static void refreshQuickAsync(Context context) {
        if (context == null) return;
        if (!sRefreshing.compareAndSet(false, true)) return;
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                sQuickLine = buildQuickLine(app);
                sQuickAt = SystemClock.uptimeMillis();
            } catch (Throwable t) {
                sQuickLine = "探测失败: " + t;
            } finally {
                sRefreshing.set(false);
            }
        }, "CaptureProbeQuick").start();
    }

    /**
     * 失败/主动导出：生成完整报告，写入日志目录并用 AppLog 记一行入口。
     * 可在任意线程调用，内部自行切后台。
     */
    public static void logAndSave(Context context, String reason, String error, boolean withRoot) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final String safeReason = sanitize(reason);
        new Thread(() -> {
            if (!sProbeRunning) sProbeRunning = true;
            try {
                String report = buildReport(app, safeReason, error, withRoot);
                File dir = AppLog.getLogSessionDir(app);
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                File out = new File(dir, "capture_probe_" + ts + "_" + safeReason + ".txt");
                writeFile(out, report);
                AppLog.i(TAG, "诊断报告已生成: " + out.getName()
                        + " (" + out.length() + "B, root=" + withRoot + ", reason=" + safeReason + ")");
                // 摘要进会话日志，方便在 /logs 页面直接看到结论
                String quick = buildQuickLine(app);
                AppLog.i(TAG, "探测摘要: " + quick);
                pruneOldReports(dir);
            } catch (Throwable t) {
                AppLog.w(TAG, "生成诊断报告失败: " + t);
            } finally {
                sProbeRunning = false;
            }
        }, "CaptureProbeSave").start();
    }

    /** 周期性轻量记录：只在未出流/断流时每分钟写一次，避免刷爆日志。 */
    public static void periodic(Context context, String reason, String error) {
        if (context == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - sLastPeriodicAt < PERIODIC_LOG_MS) return;
        sLastPeriodicAt = now;
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                String line = buildQuickLine(app);
                boolean streaming = EvsRecordingService.isEvsConnected()
                        && lastFrameAgeMs() < 3000;
                if (streaming) {
                    AppLog.i(TAG, "周期探测(" + reason + "): " + line);
                } else {
                    AppLog.w(TAG, "周期探测(" + reason + "): " + line
                            + (error == null || error.isEmpty() ? "" : " error=" + error));
                }
            } catch (Throwable t) {
                AppLog.w(TAG, "周期探测失败: " + t);
            }
        }, "CaptureProbePeriodic").start();
    }

    /** -1 未知，0 无信号，1 有信号。 */
    private static volatile int sAvmSignal = -1;

    /**
     * 是否发现 AVM hook 信号：@evcam_avm 在监听，或 /data/adb/modules/evcam_avm_hook 存在。
     * 用于车型键值没命中、但实际是 23 款的情况（避免误弹 EVS 启动失败）。
     */
    public static boolean hasAvmHookSignal(Context context) {
        int cached = sAvmSignal;
        if (cached != -1) return cached == 1;
        // 主线程不做 socket/root 探测，交给后台；本次先按 false 处理。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            new Thread(() -> hasAvmHookSignal(context), "AvmSignalProbe").start();
            return false;
        }
        boolean signal = "✓".equals(canConnect(EvsRawClient.SOCKET_AVM));
        if (!signal) {
            try {
                if (RootShell.hasRoot()) {
                    String out = RootShell.run(
                            "[ -d /data/adb/modules/" + AvmHookInstaller.MODULE_ID
                                    + " ] && echo YES || echo NO", 8000);
                    signal = out.contains("YES");
                }
            } catch (Throwable ignored) {
            }
        }
        sAvmSignal = signal ? 1 : 0;
        if (signal) {
            AppLog.w(TAG, "检测到 AVM hook 信号（车型键值未命中），按 23 款处理");
        }
        return signal;
    }

    /** 一行摘要：root / 模块 / 进程 / socket / 帧 / 画面。 */
    /** canConnect 返回 ✓/✗，这里转成布尔。 */
    private static boolean isSocketOk(String marker) {
        return "✓".equals(marker);
    }

    public static String buildQuickLine(Context context) {
        StringBuilder sb = new StringBuilder(220);
        sb.append("机型=").append(Build.MODEL)
                .append("(").append(Build.DEVICE).append('/').append(Build.PRODUCT).append(')');
        // 按「实际在用哪条通道」输出，而不是按车型。
        // 23 款也可能跑 EVS（车机自带 EVS HAL 时），此时 AVM 那些字段
        // （ecarx_avm 进程、模块目录）本来就不该有值，显示出来只会让人误判。
        boolean evsSocket = isSocketOk(canConnect(EvsRawClient.SOCKET_EVS));
        boolean avmSocket = isSocketOk(canConnect(EvsRawClient.SOCKET_AVM));
        // 23 款优先按 AVM 显示：它的诊断字段（ecarx_avm 进程、模块目录）
        // 才是排查问题的关键，不能因为残留的 evcam_evs 被切成 EVS 视图。
        boolean preferAvm = AppConfig.isAvmHookDevice() && avmSocket;
        if (!preferAvm && (evsSocket || !AppConfig.isAvmHookDevice())) {
            sb.append(" 通道=EVS");
            sb.append(" root=").append(rootMarker());
            sb.append(" 帧=").append(framesMarker());
            return sb.toString();
        }
        sb.append(" hook=").append(AppConfig.isAvmHookDevice());
        sb.append(" 通道=AVM");
        sb.append(" root=").append(rootMarker());
        sb.append(" 模块=").append(moduleMarker(context));
        sb.append(" 进程=").append(processMarker(false));
        sb.append(" socket=").append(socketMarker());
        sb.append(" 帧=").append(framesMarker());
        return sb.toString();
    }

    /**
     * 完整诊断报告。
     *
     * @param reason    触发原因（startup / evs-fail / avm-fail / manual / no-frames）
     * @param error     最近一次错误原文，可为空
     * @param withRoot  true 时执行 su/magisk/module.prop 等 root 命令
     */
    public static String buildReport(Context context, String reason, String error, boolean withRoot) {
        StringBuilder sb = new StringBuilder(12288);
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());

        sb.append("================ EVCam 采集探测报告 ================\n");
        sb.append("生成时间: ").append(now).append('\n');
        sb.append("触发原因: ").append(safe(reason)).append('\n');
        if (error != null && !error.trim().isEmpty()) {
            sb.append("最近错误: ").append(clip(error.trim(), 600)).append('\n');
        }
        sb.append("说明: 23 款靠 Magisk 模块 hook ecarx_avm 取流；没有 EVS daemon。\n\n");

        appendDevice(sb, context);
        appendRootAndModule(sb, withRoot);
        appendAvmPipeline(sb, context, withRoot);
        appendConfigAndStorage(sb, context);
        appendPermissions(sb, context);
        appendRecentWarnings(sb, context);
        sb.append("===================================================\n");
        return sb.toString();
    }

    // ==================== 各分节 ====================

    private static void appendDevice(StringBuilder sb, Context context) {
        sb.append("---------- 设备与版本 ----------\n");
        sb.append("MANUFACTURER=").append(safe(Build.MANUFACTURER))
                .append(", BRAND=").append(safe(Build.BRAND))
                .append(", MODEL=").append(safe(Build.MODEL)).append('\n');
        sb.append("DEVICE=").append(safe(Build.DEVICE))
                .append(", PRODUCT=").append(safe(Build.PRODUCT))
                .append(", BOARD=").append(safe(Build.BOARD))
                .append(", HARDWARE=").append(safe(Build.HARDWARE)).append('\n');
        sb.append("Android=").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(')')
                .append(", abis=").append(java.util.Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("fingerprint=").append(safe(Build.FINGERPRINT)).append('\n');
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            sb.append("app=").append(pi.packageName)
                    .append(" versionName=").append(pi.versionName)
                    .append(" versionCode=").append(pi.getLongVersionCode()).append('\n');
        } catch (Throwable t) {
            sb.append("app=read failed: ").append(t).append('\n');
        }
        sb.append("uid=").append(android.os.Process.myUid())
                .append(" (2000=shell/平台版, 10xxx=普通版)")
                .append('\n');

        // 车型识别：把命中的原始键值全部记下来，便于修正识别规则。
        String keys = (safe(Build.PRODUCT) + "|" + safe(Build.DEVICE) + "|"
                + safe(Build.MODEL) + "|" + safe(Build.BOARD) + "|"
                + safe(Build.HARDWARE)).toLowerCase(Locale.US);
        sb.append("识别键值(product|device|model|board|hardware)=").append(keys).append('\n');
        sb.append("isAvmHookDevice=").append(AppConfig.isAvmHookDevice())
                .append(" (命中 vf11/ihu518 视为 23 款)").append('\n');
        sb.append("isEvsModeEnabled=").append(new AppConfig(context).isEvsModeEnabled())
                .append('\n');

        // getprop：识别规则漏判时，靠这些键才能定位真实车型。
        Map<String, String> props = readProps();
        if (!props.isEmpty()) {
            sb.append("getprop:\n");
            for (String key : INTERESTING_PROPS) {
                String v = props.get(key);
                if (v != null && !v.trim().isEmpty()) {
                    sb.append("  ").append(key).append('=').append(v).append('\n');
                }
            }
        }
        sb.append('\n');
    }

    /**
     * 轻量模式下判断 root 通道：只做「能不能试」的判断，不执行会弹授权框的命令。
     *
     * <p>普通版启动时不希望一开机就弹 Magisk 授权，但又必须让日志说明这台车
     * 到底哪条通道可用，否则现场拿到日志也不知道卡在哪。
     */
    static String describeRootProspect() {
        int uid = android.os.Process.myUid();
        if (uid == 2000) return "平台版 shell 身份（无需 su）";
        if (uid == 0) return "已经是 root";
        if (suBinaryExists()) {
            return "su 存在，但本进程尚未授权（需要 Magisk 放行 EVCam）";
        }
        return "没有 su，只能依赖本地 ADB（127.0.0.1:5555）；"
                + "需要车机预先 adb tcpip 5555 并把本 App 公钥写入 /data/misc/adb/adb_keys";
    }

    /** su 二进制是否存在：只查文件，不执行。 */
    private static boolean suBinaryExists() {
        for (String p : new String[]{
                "/system/xbin/su", "/system/bin/su", "/sbin/su",
                "/su/bin/su", "/debug_ramdisk/su", "/system/sbin/su"}) {
            try {
                if (new java.io.File(p).exists()) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static void appendRootAndModule(StringBuilder sb, boolean withRoot) {
        sb.append("---------- Root / Magisk / 模块 ----------\n");
        sb.append("su 文件: ").append(suFiles()).append('\n');
        if (!withRoot) {
            sb.append("root 命令: 轻量模式未执行（避免弹 Magisk 授权）\n");
            sb.append("模块目录: ").append(dirExists("/data/adb/modules/evcam_avm_hook")).append('\n');
            // 轻量模式也要说清「能不能拿 root、缺什么」。
            // uid 是本进程的，不需要任何权限；不主动执行 su/adb，避免弹授权框。
            int uid = android.os.Process.myUid();
            sb.append("本进程 uid: ").append(uid)
                    .append(uid == 2000 ? "（平台版 shell 身份，可直接用 root）"
                            : (uid == 0 ? "（root）" : "（普通版，必须靠 su 或本地 ADB）"))
                    .append('\n');
            sb.append("root 通道: ").append(describeRootProspect()).append('\n');
            sb.append('\n');
            return;
        }
        String id = rootExec("id", 35_000);
        sb.append("id: ").append(oneLine(id)).append('\n');
        String magisk = rootExec(
                "for m in magisk /sbin/magisk /debug_ramdisk/magisk /system/bin/magisk; do "
                        + "if command -v $m >/dev/null 2>&1; then echo path=$m; $m -V 2>&1; break; fi; done",
                15_000);
        sb.append("magisk: ").append(oneLine(magisk)).append('\n');
        String module = rootExec(
                "echo DIR; ls -l /data/adb/modules/evcam_avm_hook 2>&1; "
                        + "echo PROP; cat /data/adb/modules/evcam_avm_hook/module.prop 2>&1; "
                        + "echo FLAGS; "
                        + "[ -f /data/adb/modules/evcam_avm_hook/disable ] && echo DISABLED; "
                        + "[ -f /data/adb/modules/evcam_avm_hook/remove ] && echo TO_REMOVE; "
                        + "[ -d /data/adb/modules/evcam_avm_hook/zygisk ] && echo ZYGISK; true",
                15_000);
        sb.append("模块: ").append(oneLine(module)).append('\n');
        String avmPid = rootExec("pidof ecarx_avm 2>/dev/null || ps -A 2>/dev/null | grep -i ecarx_avm", 10_000);
        sb.append("ecarx_avm 进程: ").append(oneLine(avmPid)).append('\n');
        // AVM 进程实际加载了哪些 vendor 库。
        // 「本批次不是 LiteCamera」这类结论必须能自证：这里直接把库列表打出来，
        // 判断 hook 该挂哪个 .so，不用再靠猜。
        String avmLibs = rootExec(
                "P=\"\"; for p in /proc/[0-9]*; do "
                        + "c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null); set -- $c; "
                        + "[ \"${1##*/}\" = ecarx_avm ] && P=\"$P ${p##*/}\"; done; "
                        + "if [ -z \"$P\" ]; then echo NO_PROCESS; exit 0; fi; "
                        + "PID=$(echo $P | cut -d' ' -f1); "
                        + "cat /proc/$PID/maps 2>/dev/null | awk '{print $6}' "
                        + "| grep -E '/vendor/lib|/system/lib|/odm/lib' | sort -u",
                15_000);
        sb.append("AVM 加载的库:\n");
        String libs = oneLine(avmLibs);
        if (libs.isEmpty() || libs.startsWith("(failed") || libs.contains("NO_PROCESS")) {
            sb.append("  ").append(libs.isEmpty() ? "（读不到，进程未运行或无权限）" : libs).append('\n');
        } else {
            for (String one : libs.split("\\s+")) {
                if (one.endsWith(".so")) {
                    sb.append("  ").append(one)
                            .append(one.contains("litecamdev") ? "   <-- hook 目标，存在" : "")
                            .append('\n');
                }
            }
        }
        String unix = rootExec("cat /proc/net/unix 2>/dev/null | grep -i evcam", 10_000);
        sb.append("/proc/net/unix: ").append(oneLine(unix)).append('\n');
        String selinux = rootExec("getenforce 2>&1", 5000);
        sb.append("selinux: ").append(oneLine(selinux)).append('\n');
        sb.append('\n');
    }

    private static void appendAvmPipeline(StringBuilder sb, Context context, boolean withRoot) {
        sb.append("---------- 采集链路 ----------\n");
        sb.append("hook 模式: ").append(AppConfig.isAvmHookDevice())
                .append(" (socket=").append(AppConfig.isAvmHookDevice()
                        ? EvsRawClient.SOCKET_AVM : EvsRawClient.SOCKET_EVS).append(')').append('\n');
        sb.append("socket @evcam_avm: ").append(canConnect(EvsRawClient.SOCKET_AVM)).append('\n');
        sb.append("socket @evcam_evs: ").append(canConnect(EvsRawClient.SOCKET_EVS)).append('\n');
        sb.append("ecarx_avm 进程: ").append(processMarker(withRoot)).append('\n');
        sb.append("EvsRecordingService: running=").append(EvsRecordingService.isRunning())
                .append(" connected=").append(EvsRecordingService.isEvsConnected())
                .append(" avmPaused=").append(EvsRecordingService.isAvmPaused()).append('\n');
        sb.append("累计帧 cam0/1/2/3=").append(EvsRecordingService.getEvsFrameCountSummary())
                .append(" 最后出帧=").append(lastFrameAgeText()).append('\n');
        sb.append("EVS daemon pid: ").append(EvsCaptureStarter.findDaemonPid()).append('\n');
        try {
            sb.append("360/倒车: ").append(AvmForegroundMonitor.describe(context)).append('\n');
        } catch (Throwable t) {
            sb.append("360/倒车: ").append(t).append('\n');
        }
        sb.append("最近状态: ").append(EvsCaptureStarter.getLastStatus()).append('\n');

        String daemonLog = EvsCaptureStarter.readDaemonLog(context);
        if (daemonLog != null && !daemonLog.trim().isEmpty()
                && !daemonLog.contains("(empty or not readable)")) {
            sb.append("daemon.log 末尾:\n").append(clip(daemonLog, 2500)).append('\n');
        }
        // 把最常见的失败直接翻译成「该怎么办」。
        // 现场日志里只出现一行英文异常，根本看不出是 ADB 没开还是签名不对。
        if (daemonLog != null && daemonLog.contains("AdbAuthenticationFailed")) {
            sb.append("诊断: 本地 ADB 认证被拒 → ")
                    .append(AdbLocalShell.explainAuthFailure().replace("\n", " "))
                    .append('\n');
        }
        sb.append('\n');
    }

    private static void appendConfigAndStorage(StringBuilder sb, Context context) {
        sb.append("---------- 配置与存储 ----------\n");
        try {
            AppConfig cfg = new AppConfig(context);
            sb.append("carModel=").append(cfg.getCarModel())
                    .append(" recordingMode=").append(cfg.getRecordingMode())
                    .append(" evsMode=").append(cfg.isEvsModeEnabled()).append('\n');
            sb.append("quality=").append(qualityName(cfg.getEvsQuality()))
                    .append(" segment=").append(cfg.getSegmentDurationMinutes()).append("min")
                    .append(" watermark=").append(cfg.isTimestampWatermarkEnabled())
                    .append(" autoStartRecording=").append(cfg.isAutoStartRecording())
                    .append('\n');
        } catch (Throwable t) {
            sb.append("读取配置失败: ").append(t).append('\n');
        }
        try {
            File dir = StorageHelper.getFinalVideoDir(context);
            sb.append("视频目录=").append(dir == null ? "null" : dir.getAbsolutePath()).append('\n');
            if (dir != null && dir.exists()) {
                android.os.StatFs stat = new android.os.StatFs(dir.getAbsolutePath());
                long free = stat.getAvailableBytes();
                long total = stat.getTotalBytes();
                sb.append("空间: free=").append(free / 1024 / 1024).append("MB")
                        .append(" total=").append(total / 1024 / 1024).append("MB").append('\n');
            }
        } catch (Throwable t) {
            sb.append("存储信息失败: ").append(t).append('\n');
        }
        File logDir = AppLog.getLogSessionDir(context);
        File[] logs = logDir.listFiles();
        if (logs != null) {
            sb.append("日志文件数=").append(logs.length).append('\n');
        }
        sb.append('\n');
    }

    private static void appendPermissions(StringBuilder sb, Context context) {
        sb.append("---------- 权限 ----------\n");
        sb.append("CAMERA=").append(perm(context, Manifest.permission.CAMERA)).append('\n');
        sb.append("RECORD_AUDIO=").append(perm(context, Manifest.permission.RECORD_AUDIO)).append('\n');
        if (Build.VERSION.SDK_INT >= 33) {
            sb.append("POST_NOTIFICATIONS=")
                    .append(perm(context, "android.permission.POST_NOTIFICATIONS")).append('\n');
        }
        sb.append("WRITE_EXTERNAL_STORAGE=")
                .append(perm(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)).append('\n');
        try {
            sb.append("SYSTEM_ALERT_WINDOW=")
                    .append(Settings.canDrawOverlays(context) ? "GRANTED" : "DENIED").append('\n');
        } catch (Throwable ignored) {
        }
        sb.append('\n');
    }

    private static void appendRecentWarnings(StringBuilder sb, Context context) {
        sb.append("---------- 最近告警/错误（会话日志尾部） ----------\n");
        try {
            AppLog.saveToPersistentLog(context);
        } catch (Throwable ignored) {
        }
        File current = new File(AppLog.getLogSessionDir(context), "current_session.log");
        List<String> picked = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(current), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains(" E/") || line.contains(" W/")) {
                    picked.add(line);
                    if (picked.size() > 80) picked.remove(0);
                }
            }
        } catch (Throwable t) {
            sb.append("读取会话日志失败: ").append(t).append('\n');
            return;
        }
        int start = Math.max(0, picked.size() - 40);
        if (picked.isEmpty()) {
            sb.append("(无)\n");
        } else {
            for (int i = start; i < picked.size(); i++) {
                sb.append(picked.get(i)).append('\n');
            }
        }
        sb.append('\n');
    }

    // ==================== 探测细节 ====================

    private static String rootMarker() {
        // 平台版：shell 身份本身就是特权身份，直接算可用（不依赖 su 二进制）
        // 平台版与 root 直接算可用。su 在平台版上本来就不可用，
        // 这里不能再去看 su 二进制，否则会与“平台版有权限”自相矛盾。
        int uid = android.os.Process.myUid();
        if (uid == 2000) return "✓";
        if (uid == 0) return "✓";
        boolean hasSuBinary = false;
        for (String su : SU_CANDIDATES) {
            try {
                if (new File(su).exists()) {
                    hasSuBinary = true;
                    if (new File(su).canExecute()) return "✓";
                }
            } catch (Throwable ignored) {
            }
        }
        // 区分“这台车没 root”和“App 没拿到 root”，两种处理方式完全不同
        if (!hasSuBinary) return "无su";
        return "需授权";
    }

    /**
     * 一句话说明「拿不到 root 该怎么办」，直接显示给车主。
     *
     * <p>现场最常见的情况就是这一条：装完 App 发现没画面，其实只是没做 root 授权。
     *
     * @return null 表示 root 正常，不需要提示
     */
    public static String rootHint() {
        String m = rootMarker();
        if ("✓".equals(m)) return null;
        if ("无su".equals(m)) {
            return "这台车没有可用的 su，EVCam 无法接管采集，需要先 root（Magisk）。";
        }
        if ("shell无su".equals(m)) {
            return "App 已是 shell 身份但 su 不可执行，请检查 Magisk 是否放行。";
        }
        return "App 没有拿到 root：请在 Magisk 里允许 EVCam 使用 root，"
                + "或给普通版做一次 ADB 授权。";
    }

    private static String suFiles() {
        StringBuilder sb = new StringBuilder();
        for (String su : SU_CANDIDATES) {
            File f = new File(su);
            if (f.exists()) sb.append(su).append(' ');
        }
        return sb.length() == 0 ? "(none)" : sb.toString().trim();
    }

    private static String moduleMarker(Context context) {
        boolean marked = false;
        try {
            marked = AvmHookInstaller.isMarkedInstalled(context);
        } catch (Throwable ignored) {
        }
        String dir = dirExists("/data/adb/modules/evcam_avm_hook");
        // dir=? 表示 Java 侧读不到（平台版读不了 /data/adb）。
        // 这时再问一次 shell，避免把“读不到”显示成“没装”。
        // 启动宽限期内不查：isModuleInstalled 要起一个 shell，会拖慢首屏。
        if ("?".equals(dir) && !inStartupGrace()) {
            try {
                dir = AvmHookInstaller.isModuleInstalled() ? "✓(shell)" : "?";
            } catch (Throwable ignored) {
            }
        }
        // mark 只是 App 自己记的「装过了」标记，重装/清理数据后会丢，
        // 但模块其实还在、hook 也照常加载。所以「模块在盘上」或「hook 已在运行」
        // 都算装好了，否则界面会一直显示 mark=false 让用户以为没装。
        boolean installed = marked
                || "✓".equals(dir) || "✓(shell)".equals(dir)
                || socketExists(EvsRawClient.SOCKET_AVM);
        return "mark=" + installed + " dir=" + dir;
    }

    private static String dirExists(String path) {
        try {
            File f = new File(path);
            if (f.exists()) return "✓";
            // 普通 App 可能因目录权限看不到 /data/adb；再试列举父目录
            File parent = f.getParentFile();
            if (parent != null && parent.exists()) return "空/不可见";
            return "?";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String processMarker(boolean withRoot) {
        String pid = findProcess("ecarx_avm");
        if (!"?".equals(pid)) return pid;
        // 自身进程读不到 /proc：用 root/shell 通道再确认一次，避免把
        // “读不到”报成“没在运行”。仅在允许执行 root 命令时尝试，
        // 普通版启动时不弹 Magisk 授权框。
        if (!withRoot) return "?（读不到，未确认）";
        // 车机上的真实进程名是 ecarx_avm.real（厂商二进制被 wrapper 改名后 exec），
        // 只查 ecarx_avm 会一直返回空，界面就会显示「not running」，
        // 进而让上层以为采集没起来。两个名字都要查。
        String out = rootExec("pidof ecarx_avm ecarx_avm.real 2>/dev/null", 8000);
        if (out != null && !out.trim().isEmpty() && !out.startsWith("(failed")) {
            return "pid=" + oneLine(out);
        }
        // root 通道也没查到：pidof 在部分固件上返回空可能是权限或 SELinux 问题，
        // 不能据此断言没在运行，明确说「未确认」而不是「not running」。
        // 启动宽限期内还没探测完，同样不能断言。
        return inStartupGrace() ? "检测中…" : "未确认";
    }

    /** 遍历 /proc 找进程名（无 root 时不一定成功）。 */
    private static String findProcess(String needle) {
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return "?";
            boolean anyReadable = false;
            for (File p : procs) {
                if (!p.getName().matches("\\d+")) continue;
                String cmd = readSmall(new File(p, "cmdline"));
                if (cmd != null && !cmd.isEmpty()) anyReadable = true;
                if (cmd != null && cmd.contains(needle)) {
                    return "pid=" + p.getName();
                }
                // cmdline 在进程 exec 后可能变化（wrapper 改名后 exec 厂商二进制），
                // 再看一眼 comm（内核记录的进程名），否则会把「在跑」误报成 not running。
                String comm = readSmall(new File(p, "comm"));
                if (comm != null && !comm.isEmpty()) {
                    anyReadable = true;
                    if (comm.contains(needle)) {
                        return "pid=" + p.getName();
                    }
                }
            }
            // 读不到任何进程信息，或该进程的 /proc 目录被 SELinux 隐藏。
            // App 读别的域的 /proc/<pid>/comm 会返回 "No such file or directory"，
            // 和「进程真的不存在」长得一模一样，所以不能据此断言没在运行，
            // 返回 ? 交给 root 通道再确认。
            if (!anyReadable || isHiddenBySelinux()) return "?";
            return "not running";
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * /proc 下是否所有进程信息都读不到（App 域被 SELinux 限制）。
     *
     * <p>正常情况下至少能看到自己的进程；连自己都读不到，说明整个 /proc 对
     * 这个域是隐藏的，此时任何「找不到某进程」的结论都不可信。
     */
    private static boolean isHiddenBySelinux() {
        try {
            String selfCmd = readSmall(new File("/proc/self/cmdline"));
            return selfCmd == null || selfCmd.isEmpty();
        } catch (Throwable t) {
            return true;
        }
    }

    private static String socketMarker() {
        boolean avm = socketExists(EvsRawClient.SOCKET_AVM);
        boolean evs = socketExists(EvsRawClient.SOCKET_EVS);
        if (AppConfig.isAvmHookDevice()) return avm ? "avm✓" : (evs ? "evs✓" : "✗");
        return evs ? "evs✓" : (avm ? "avm✓" : "✗");
    }

    /**
     * 只用 /proc/net/unix 判断 abstract socket 是否存在，<b>不建立连接</b>。
     *
     * <p>原来用 LocalSocket.connect() 探测：虽然 finally 里会 close，但每探测一次
     * 就会在 AVM 进程那边占用一个新客户端槽位，而周期探测每秒都跑，很快把
     * kMaxClients 顶满，真正的帧订阅连接反而被踢掉——表现为画面一直“正在连接”。
     */
    private static boolean socketExists(String name) {
        try {
            // /proc/net/unix 中 abstract socket 以 '@name' 形式列出
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/net/unix"));
            String line;
            String needle = "@" + name;
            while ((line = r.readLine()) != null) {
                int at = line.indexOf(needle);
                if (at < 0) continue;
                int end = at + needle.length();
                // 避免 @evcam_avm 误匹配 @evcam_avm_state
                if (end == line.length() || line.charAt(end) == ' '
                        || line.charAt(end) == '\t') {
                    r.close();
                    return true;
                }
            }
            r.close();
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String canConnect(String name) {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(name,
                    LocalSocketAddress.Namespace.ABSTRACT));
            return "✓";
        } catch (Throwable t) {
            return "✗";
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 启动后的宽限期：这段时间内采集链路还在建立，
     * 把「还没开始」显示成「检测中」，而不是容易被误读成故障的 not running / -/-/-/-。
     *
     * <p>实测冷启动到四路出帧约 1.4 秒，留 5 秒余量足够。
     */
    private static final long STARTUP_GRACE_MS = 5000;

    private static long sProcessStartedAt = 0;

    private static boolean inStartupGrace() {
        if (sProcessStartedAt == 0) {
            // 用进程启动时间近似：uptimeMillis 减去 Process 已运行时长
            long elapsed = android.os.SystemClock.elapsedRealtime()
                    - android.os.Process.getElapsedCpuTime();
            sProcessStartedAt = android.os.SystemClock.uptimeMillis();
        }
        return android.os.SystemClock.uptimeMillis() - sProcessStartedAt < STARTUP_GRACE_MS;
    }

    private static String framesMarker() {
        String frames = EvsRecordingService.getEvsFrameCountSummary();
        if (frames == null || frames.isEmpty()) {
            return inStartupGrace() ? "正在连接…" : "-/-/-/-";
        }
        return frames;
    }

    private static long lastFrameAgeMs() {
        long last = EvsRecordingService.getEvsLastFrameUptime();
        if (last <= 0) return Long.MAX_VALUE;
        return SystemClock.uptimeMillis() - last;
    }

    private static String lastFrameAgeText() {
        long age = lastFrameAgeMs();
        if (age == Long.MAX_VALUE) return "从未";
        return (age / 1000) + "s 前";
    }

    private static String qualityName(int q) {
        switch (q) {
            case AppConfig.EVS_QUALITY_STANDARD:
                return "标准(2Mbps)";
            case AppConfig.EVS_QUALITY_EVIDENCE:
                return "证据(6Mbps)";
            case AppConfig.EVS_QUALITY_CLEAR:
            default:
                return "清晰(3Mbps)";
        }
    }

    private static String perm(Context context, String permission) {
        try {
            return ContextCompat.checkSelfPermission(context, permission)
                    == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static Map<String, String> readProps() {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            Process p = new ProcessBuilder("getprop").redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int s = line.indexOf('[');
                    int e = line.indexOf(']');
                    int s2 = line.indexOf('[', e);
                    int e2 = line.indexOf(']', s2);
                    if (s < 0 || e < 0 || s2 < 0 || e2 < 0) continue;
                    String key = line.substring(s + 1, e);
                    String value = line.substring(s2 + 1, e2);
                    if (value.trim().isEmpty()) continue;
                    map.put(key, value);
                }
            }
            p.waitFor();
        } catch (Throwable ignored) {
        }
        return map;
    }

    private static String rootExec(String cmd, long timeoutMs) {
        try {
            return RootShell.run(cmd, timeoutMs);
        } catch (Throwable t) {
            return "ROOT_ERROR:" + t;
        }
    }

    private static String readSmall(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8).replace('\0', ' ').trim();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 只保留最近 20 份探测报告，避免长期使用后日志目录膨胀。 */
    private static void pruneOldReports(File dir) {
        try {
            File[] files = dir.listFiles((d, name) -> name.startsWith("capture_probe_"));
            if (files == null || files.length <= 20) return;
            java.util.Arrays.sort(files, (a, b) ->
                    Long.compare(a.lastModified(), b.lastModified()));
            int remove = files.length - 20;
            for (int i = 0; i < remove; i++) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void writeFile(File file, String content) {
        try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8)) {
            writer.write(content);
        } catch (Throwable t) {
            AppLog.w(TAG, "写诊断报告失败: " + t);
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String sanitize(String s) {
        if (s == null || s.trim().isEmpty()) return "probe";
        return s.trim().replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
