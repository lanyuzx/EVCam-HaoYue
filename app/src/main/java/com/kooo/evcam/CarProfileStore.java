package com.kooo.evcam;

import android.content.Context;
import android.os.Build;

/**
 * 采集车辆环境并持久化识别结果（{@link CarEnvironmentProbe} 的 Android 侧）。
 *
 * <p>流程：读 getprop / ps / pm → 交给 {@link CarEnvironmentProbe#classify} → 结果写 SharedPreferences。
 * 下次启动直接用缓存，避免每次都跑 root 命令。
 *
 * <p><b>只读原则</b>：本类只做查询，绝不重启或 kill 任何原厂进程。
 * 是否允许动原厂 AVM 由 {@link CarEnvironmentProbe#mayTouchStockAvm} 决定。
 */
public final class CarProfileStore {

    private static final String TAG = "CarProfile";
    private static final String PREFS = "car_profile";

    private static final String KEY_PROFILE = "profile";
    private static final String KEY_FINGERPRINT = "fingerprint";
    private static final String KEY_DETECTED_AT = "detected_at";
    /** 用户手动强制时记录的 profile，优先级高于自动识别。 */
    private static final String KEY_FORCED = "forced";
    /** 实测可用的原厂 AVM 进程名。 */
    private static final String KEY_AVM_PROCESS = "avm_process";
    /** 实测可用的 hook socket 名。 */
    private static final String KEY_SOCKET = "socket";
    /** 实测安装的原厂 360 包名。 */
    private static final String KEY_FACTORY_PKG = "factory_pkg";

    private CarProfileStore() {}

    /** 已缓存（或刚刚识别）的 profile；没有缓存时返回 UNKNOWN，不触发探测。 */
    public static CarEnvironmentProbe.Profile cachedProfile(Context context) {
        String forced = prefs(context).getString(KEY_FORCED, null);
        if (forced != null) {
            try {
                return CarEnvironmentProbe.Profile.valueOf(forced);
            } catch (IllegalArgumentException ignored) {
            }
        }
        String v = prefs(context).getString(KEY_PROFILE, null);
        if (v != null) {
            try {
                return CarEnvironmentProbe.Profile.valueOf(v);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return CarEnvironmentProbe.Profile.UNKNOWN;
    }

    /** 上次识别时的固件号，仅用于展示和排查，不参与判断。 */
    public static String cachedFingerprint(Context context) {
        return prefs(context).getString(KEY_FINGERPRINT, null);
    }

    public static long detectedAt(Context context) {
        return prefs(context).getLong(KEY_DETECTED_AT, 0L);
    }

    /** 实测可用的原厂 AVM 进程名；未探测过时返回 null。 */
    public static String avmProcess(Context context) {
        return prefs(context).getString(KEY_AVM_PROCESS, null);
    }

    /** 实测可用的 hook socket 名；未探测过时返回 null。 */
    public static String avmSocket(Context context) {
        return prefs(context).getString(KEY_SOCKET, null);
    }

    /** 实测安装的原厂 360 包名；未探测过时返回 null。 */
    public static String factoryPackage(Context context) {
        return prefs(context).getString(KEY_FACTORY_PKG, null);
    }

    /** 原厂 AVM 进程名：优先用实测值，否则第一个候选。 */
    public static String effectiveAvmProcess(Context context) {
        String detected = avmProcess(context);
        return detected != null ? detected : CarFirmwareAdapter.avmProcessCandidates().get(0);
    }

    /** hook socket 名：优先用实测值，否则第一个候选。 */
    public static String effectiveAvmSocket(Context context) {
        String detected = avmSocket(context);
        return detected != null ? detected : CarFirmwareAdapter.avmSocketCandidates().get(0);
    }

    /** 原厂 360 组件名：优先用实测包名，否则默认值。 */
    public static String effectiveFactoryComponent(Context context) {
        return CarFirmwareAdapter.factoryAvmComponent(factoryPackage(context));
    }

    /**
     * 执行一次完整探测并持久化。读不到 root 时用 Build.* 兜底。
     *
     * @return 识别结果；探测不到运行时信息时可能是 UNKNOWN
     */
    public static CarEnvironmentProbe.Profile detect(Context context) {
        CarEnvironmentProbe.Env env = readEnv(context);
        CarEnvironmentProbe.Profile profile = CarEnvironmentProbe.classify(env);
        AppLog.i(TAG, "detect -> " + profile + " " + env);
        save(context, profile, env);
        if (profile == CarEnvironmentProbe.Profile.AVM_HOOK) {
            probeNames(context);
        }
        return profile;
    }

    /**
     * 探测实际在用的进程名 / socket 名 / 原厂包名并持久化。
     *
     * <p><b>只在真正探测到的时候才写缓存</b>：首次安装时 hook 可能还没起来，
     * 此时 pidof 全空，如果把候选表默认值当成"探测成功"写进去，
     * 之后 ensureDetected 就再也不重探，错误结果被永久固化。
     */
    private static void probeNames(Context context) {
        try {
            String rawProcesses = scanAvmProcesses(context);
            String rawPackages = scanAvmPackages(context);
            String socket = detectSocket();

            // 进程名：只有 pidof 真有输出才算探测到
            String process = rawProcesses == null
                    ? null : CarFirmwareAdapter.pickAvmProcess(rawProcesses);
            // 包名：只有 pm 真有匹配才算探测到
            String pkg = rawPackages == null
                    ? null : CarFirmwareAdapter.pickFactoryPackage(rawPackages);

            android.content.SharedPreferences.Editor e = prefs(context).edit();
            boolean changed = false;
            if (process != null && !process.equals(avmProcess(context))) {
                e.putString(KEY_AVM_PROCESS, process);
                changed = true;
            }
            if (pkg != null && !pkg.equals(factoryPackage(context))) {
                e.putString(KEY_FACTORY_PKG, pkg);
                changed = true;
            }
            if (socket != null && !socket.equals(avmSocket(context))) {
                e.putString(KEY_SOCKET, socket);
                changed = true;
            }
            if (changed) {
                e.apply();
                AppLog.i(TAG, "probed names: process=" + process + " pkg=" + pkg + " socket=" + socket);
            } else if (process == null && pkg == null && socket == null) {
                AppLog.i(TAG, "probeNames: nothing detected yet (hook not up?), will retry next start");
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "probeNames failed: " + t);
        }
    }

    /**
     * 名字是否还没探测成功（需要下次启动重试）。
     * socket 一定会随 hook 起来，拿它作为"探测完成"的标志。
     */
    public static boolean needsNameProbe(Context context) {
        return avmSocket(context) == null || avmProcess(context) == null;
    }

    /**
     * 启动时补探一次名字：如果之前 hook 没起来导致没探到，这里再试。
     * 已有完整结果时直接返回，不跑 root。
     */
    public static void retryNameProbeIfNeeded(Context context) {
        if (cachedProfile(context) != CarEnvironmentProbe.Profile.AVM_HOOK) return;
        if (!needsNameProbe(context)) return;
        AppLog.i(TAG, "retryNameProbe: names incomplete, probing again");
        probeNames(context);
    }

    /** 依次尝试候选 socket，返回第一个能连上的。 */
    private static String detectSocket() {
        for (String name : CarFirmwareAdapter.avmSocketCandidates()) {
            if (EvsCaptureStarter.canConnectAbstract(name)) {
                return CarFirmwareAdapter.pickSocket(name);
            }
        }
        return null;
    }

    /**
     * 确保已识别：有缓存直接用；没有则探测一次。
     * 这避免了每次启动都跑 ps / pm。
     */
    public static CarEnvironmentProbe.Profile ensureDetected(Context context) {
        CarEnvironmentProbe.Profile p = cachedProfile(context);
        if (p != CarEnvironmentProbe.Profile.UNKNOWN) {
            applyOverride(p);
            return p;
        }
        return detect(context);
    }

    /**
     * App 启动早期调用：只读缓存、不跑 root，尽快把结论写给 {@link AppConfig}。
     *
     * <p>这样 MainActivity 在录制服务起来之前查询 {@code isAvmHookDevice()} 时
     * 也能拿到上次识别的结果，避免只靠 Build 字段判断而漏掉某些批次。
     */
    public static void applyCachedOverride(Context context) {
        CarEnvironmentProbe.Profile p = cachedProfile(context);
        if (p != CarEnvironmentProbe.Profile.UNKNOWN) {
            applyOverride(p);
            AppLog.i(TAG, "applyCachedOverride -> " + p);
        }
    }

    private static void applyOverride(CarEnvironmentProbe.Profile p) {
        AppConfig.setAvmHookOverride(p == CarEnvironmentProbe.Profile.AVM_HOOK);
    }

    /**
     * 用户手动强制某 profile（即使自动识别不到也允许）。
     *
     * @param profile 要强制使用的 profile；null 表示取消强制
     */
    public static void setForced(Context context, CarEnvironmentProbe.Profile profile) {
        if (profile == null) {
            prefs(context).edit().remove(KEY_FORCED).apply();
            AppLog.i(TAG, "forced profile cleared");
            // 取消强制后回到缓存/自动识别的结论
            applyCachedOverride(context);
        } else {
            prefs(context).edit().putString(KEY_FORCED, profile.name()).apply();
            AppLog.i(TAG, "forced profile = " + profile);
            // 强制立即生效：否则 isAvmHookDevice() 还是旧值，界面和行为不一致。
            applyOverride(profile);
        }
    }

    public static CarEnvironmentProbe.Profile forcedProfile(Context context) {
        String v = prefs(context).getString(KEY_FORCED, null);
        if (v == null) return null;
        try {
            return CarEnvironmentProbe.Profile.valueOf(v);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 强制识别后重新探测一次，清除缓存。 */
    public static void clear(Context context) {
        prefs(context).edit().clear().apply();
        AppLog.i(TAG, "profile cache cleared");
    }

    // ---- 内部 ----

    private static void save(Context context, CarEnvironmentProbe.Profile profile,
                             CarEnvironmentProbe.Env env) {
        prefs(context).edit()
                .putString(KEY_PROFILE, profile.name())
                .putString(KEY_FINGERPRINT, env.fingerprint)
                .putLong(KEY_DETECTED_AT, System.currentTimeMillis())
                .apply();
    }

    private static CarEnvironmentProbe.Env readEnv(Context context) {
        // 一次 root 调用取回全部 getprop，避免 4 次往返（每次 ~200ms）。
        // 每条都带 key 前缀，按 key 解析而不是按行序——某条为空时不至于整体错位。
        String props = EvsCaptureStarter.runRootCommand(context,
                "echo FP=$(getprop ro.build.fingerprint); "
                        + "echo PR=$(getprop ro.product.name); "
                        + "echo DE=$(getprop ro.product.device); "
                        + "echo MO=$(getprop ro.product.model)");
        java.util.Map<String, String> map = parsePropMap(props);

        String fingerprint = orBuild(map.get("FP"), Build.FINGERPRINT);
        String product = orBuild(map.get("PR"), Build.PRODUCT);
        String device = orBuild(map.get("DE"), Build.DEVICE);
        String model = orBuild(map.get("MO"), Build.MODEL);

        String processes = scanAvmProcesses(context);
        String packages = scanAvmPackages(context);
        return new CarEnvironmentProbe.Env(fingerprint, product, device, model, processes, packages);
    }

    /**
     * 解析 `KEY=value` 形式的输出，与行序无关。
     * {@code KEY=} 后为空表示该属性为空，会保留为 null 让调用方回退 Build。
     */
    static java.util.Map<String, String> parsePropMap(String out) {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        if (out == null || out.startsWith("(failed")) return map;
        for (String line : out.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (!key.isEmpty() && !value.isEmpty()) {
                map.put(key, value);
            }
        }
        return map;
    }

    private static String orBuild(String value, String fallback) {
        return (value == null || value.isEmpty()) ? fallback : value;
    }

    /**
     * 逐个 `pidof` 候选进程名，返回实际在跑的那些（每行一个）。
     *
     * <p>不用 `ps | awk`：ps 输出的是完整命令行，带参数时最后一列不是进程名，
     * 格式还随 Android 版本变化。`pidof` 精确按进程名匹配，最可靠。
     */
    private static String scanAvmProcesses(Context context) {
        StringBuilder cmd = new StringBuilder();
        for (String name : CarFirmwareAdapter.avmProcessCandidates()) {
            // pidof 返回非空即说明该进程存在
            cmd.append("p=$(pidof ").append(name).append(" 2>/dev/null); ")
                    .append("[ -n \"$p\" ] && echo ").append(name).append("; ");
        }
        String out = EvsCaptureStarter.runRootCommand(context, cmd.toString().trim());
        if (out == null || out.startsWith("(failed")) return null;
        String t = out.trim();
        return t.isEmpty() ? null : t;
    }

    /** `pm list packages` 里匹配 pdc/avm 的包名，空格分隔；失败返回 null。 */
    private static String scanAvmPackages(Context context) {
        String out = EvsCaptureStarter.runRootCommand(context,
                "pm list packages 2>/dev/null | grep -iE 'pdc|avm' "
                        + "| grep -viE 'kooo|evcam' "
                        + "| sed 's/^package://' | sort -u");
        if (out == null || out.startsWith("(failed")) return null;
        String t = out.trim();
        return t.isEmpty() ? null : t;
    }

    private static android.content.SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
