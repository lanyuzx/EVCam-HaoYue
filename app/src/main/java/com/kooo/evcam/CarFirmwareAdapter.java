package com.kooo.evcam;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 23 款豪越 L 车机参数适配器。
 *
 * <p><b>问题</b>：以前 AVM 进程名（{@code ecarx_avm}）、socket 名（{@code evcam_avm}）、
 * 原厂 360 包名（{@code ecarx.pdc}）都写死在代码各处。不同批次/固件的 23 款豪越 L
 * 这些名字可能不同，写死就导致某些车「AVM 一直加载不了」。
 *
 * <p><b>做法</b>：把「候选名」集中到这里，运行时按优先级自动探测实际在用的那个，
 * 探测结果由 {@link CarProfileStore} 持久化。探测永远不修改原厂进程。
 *
 * <p>本类只做纯字符串运算，不访问 Android API，便于单元测试。
 */
public final class CarFirmwareAdapter {

    private CarFirmwareAdapter() {}

    /**
     * 23 款可能的原厂 AVM 进程名，按优先级排列。
     *
     * <p>第一个是这台车（固件 226）实测可用的 init 服务名；调用方需用这个名字
     * 执行 {@code stop/start <name>}，所以必须排在 {@code .real} 前面。
     * 后面是其它批次/其它固件可能出现的变体，用 {@code pidof} 逐个探测。
     */
    private static final String[] AVM_PROCESS_CANDIDATES = {
            "ecarx_avm",            // 226 实测的 init 服务名
            "ecarx_avm.real",       // wrapper 生效后的真实进程
            "ecarx_avm_service",
            "ecarx_avm_svc",
            "ecarx_avm_daemon",
            "ecarx_avm_server",
            "ecarx_surround",
            "ecarx_surround_view",
            "ecarx_surround_service",
            "ecarx_panorama",
            "ecarx_panorama_view",
            "ecarx_adas_avm",
            "avm_service",
            "avm_server",
            "amvview",
            "ecarx_360",
            "ecarx_360view"
    };

    /**
     * 23 款可能的 AVM hook 数据 socket 名，按优先级排列。
     * socket 由 hook `.so` 创建，名字改动需要模块同步，所以这里主要用第一个。
     */
    private static final String[] AVM_SOCKET_CANDIDATES = {
            "evcam_avm"             // 现有模块统一使用
    };

    /**
     * 23 款可能的原厂 360 / 泊车界面包名。
     * 用于补盲避让检测和原厂占用判断。
     */
    private static final String[] FACTORY_AVM_PACKAGES = {
            "ecarx.pdc",            // 226 实测
            "ecarx.avm",
            "ecarx.surround",
            "ecarx.panorama",
            "com.ecarx.pdc",
            "com.ecarx.avm"
    };

    /** 原厂 360 主 Activity 类名（去掉包名后）。 */
    private static final String[] FACTORY_AVM_ACTIVITY_CLASSES = {
            ".MainActivity",
            ".AvmActivity",
            ".SurroundActivity"
    };

    // ---- 候选查询 ----

    public static List<String> avmProcessCandidates() {
        return toList(AVM_PROCESS_CANDIDATES);
    }

    public static List<String> avmSocketCandidates() {
        return toList(AVM_SOCKET_CANDIDATES);
    }

    public static List<String> factoryAvmPackages() {
        return toList(FACTORY_AVM_PACKAGES);
    }

    /**
     * 从 `ps`/`pidof` 输出里挑出实际在用的 AVM 进程名。
     *
     * <p>按整词匹配，避免短名吃到长名：`ecarx_avm` 是 `ecarx_avm.real` 的前缀，
     * 用子串匹配会永远命中短名，导致漏判 wrapper 进程。
     *
     * @param runningOutput 探测命令输出，每行一个名字（可为空或 null）
     * @return 命中的候选名；没有命中返回第一个候选（保持向后兼容）
     */
    /**
     * 从任意 `pidof`/`ps` 输出里挑出 AVM 进程名。
     * 候选表命中优先；没命中则按“名字里有 avm/surround/panorama”动态发现。
     *
     * @param runningOutput 每行一个进程名
     * @return 命中的候选名；都没有则返回第一个候选（向后兼容）
     */
    public static String pickAvmProcess(String runningOutput) {
        if (runningOutput == null) return AVM_PROCESS_CANDIDATES[0];
        List<String> names = new ArrayList<>();
        for (String line : splitNonEmpty(runningOutput)) {
            String[] parts = line.trim().split("\\s+");
            names.add(parts[parts.length - 1]);
        }
        // 1. 整词命中候选表，按候选顺序返回（保证 init 服务名优先于 .real）
        for (String c : AVM_PROCESS_CANDIDATES) {
            for (String n : names) {
                if (n.equalsIgnoreCase(c)) return c;
            }
        }
        // 2. 候选表没命中：动态发现，取第一个像 AVM 的进程名
        for (String n : names) {
            if (looksLikeAvmName(n)) return n;
        }
        return AVM_PROCESS_CANDIDATES[0];
    }

    /** 名字看起来像原厂 AVM 进程（用于候选表未覆盖的批次）。 */
    static boolean looksLikeAvmName(String name) {
        if (name == null) return false;
        String s = name.toLowerCase(Locale.US);
        if (s.length() < 3) return false;
        // 排除本 App 自己和探测工具
        if (s.contains("kooo") || s.contains("evcam") || s.equals("grep")
                || s.equals("sh") || s.equals("su")) {
            return false;
        }
        return s.contains("avm") || s.contains("surround") || s.contains("panorama");
    }

    /**
     * 从 socket 探测结果里挑出实际可用名。
     *
     * @param connectedName 已成功连上的 socket 名；null 表示都没连上
     */
    public static String pickSocket(String connectedName) {
        if (connectedName == null) return AVM_SOCKET_CANDIDATES[0];
        for (String c : AVM_SOCKET_CANDIDATES) {
            if (c.equals(connectedName)) return c;
        }
        return AVM_SOCKET_CANDIDATES[0];
    }

    /**
     * 从 `pm list packages` 输出里挑出实际安装的原厂 360 包名。
     *
     * @return 命中的包名；没有命中返回 null
     */
    public static String pickFactoryPackage(String installedPackages) {
        if (installedPackages == null || installedPackages.isEmpty()) return null;
        List<String> lines = splitNonEmpty(installedPackages);
        // 整词匹配优先：`ecarx.pdc` 是 `com.ecarx.pdc` 的后缀，子串匹配会选错。
        for (String p : FACTORY_AVM_PACKAGES) {
            for (String line : lines) {
                String clean = line.startsWith("package:") ? line.substring(8) : line;
                if (clean.equalsIgnoreCase(p)) return p;
            }
        }
        // 再按“最长优先”做包含匹配
        String out = installedPackages.toLowerCase(Locale.US);
        String best = null;
        for (String p : FACTORY_AVM_PACKAGES) {
            if (out.contains(p) && (best == null || p.length() > best.length())) {
                best = p;
            }
        }
        return best;
    }

    /**
     * 根据包名给出原厂 360 的组件名（包名 + Activity 类）。
     * 找不到包时返回默认值，保证补盲避让逻辑仍能工作。
     */
    public static String factoryAvmComponent(String pkg) {
        String p = (pkg == null || pkg.isEmpty()) ? FACTORY_AVM_PACKAGES[0] : pkg;
        return p + FACTORY_AVM_ACTIVITY_CLASSES[0];
    }

    // ---- 工具 ----

    private static List<String> toList(String[] arr) {
        List<String> list = new ArrayList<>(arr.length);
        for (String s : arr) list.add(s);
        return list;
    }

    /** 按行拆分并去掉空行和首尾空白。 */
    private static List<String> splitNonEmpty(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String line : s.split("[\\r\\n]+")) {
            String t = line.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** 去重后的候选集合，用于日志展示。 */
    public static Set<String> allKnownNames() {
        Set<String> s = new LinkedHashSet<>();
        for (String x : AVM_PROCESS_CANDIDATES) s.add(x);
        for (String x : FACTORY_AVM_PACKAGES) s.add(x);
        return s;
    }
}
