package com.kooo.evcam;

import java.util.Locale;

/**
 * 车辆环境自适应：自动识别当前车机属于哪一类采集方案。
 *
 * <p><b>为什么需要它</b>：23 款豪越 L 的不同批次固件号不同（226 / 218 / 230 …），
 * 以前把 {@code ro.build.fingerprint} 写死成某个具体版本，其它批次直接判定为
 * “unsupported firmware”，表现为 AVM 一直加载不了。
 *
 * <p><b>做法</b>：不再比较固件号，而是按 <em>平台特征</em> 归类：
 * <ul>
 *   <li>看 {@code ro.product.*} / {@code ro.build.fingerprint} 里的产品代号；</li>
 *   <li>看系统里实际跑着的原厂进程名（ecarx_avm 等）；</li>
 *   <li>看原厂 360 的包名（ecarx.pdc 等）。</li>
 * </ul>
 * 三者任意一个命中已知特征即可归类，固件版本号只作为记录，不参与放行判断。
 *
 * <p>本类只做纯字符串判断，不访问 Android API，方便单元测试。
 */
public final class CarEnvironmentProbe {

    private CarEnvironmentProbe() {}

    /** 采集方案类别。 */
    public enum Profile {
        /** 23 款豪越 L：AVM hook @evcam_avm，走 ecarx_avm 注入。 */
        AVM_HOOK,
        /** 其它 EVS 车机：evs_camera_daemon @evcam_evs。 */
        EVS,
        /** 认不出来：保持只读，不主动重启原厂进程。 */
        UNKNOWN
    }

    /** 探测到的原始环境。任一字段可为 null 表示没取到。 */
    public static final class Env {
        public final String fingerprint;
        public final String product;
        public final String device;
        public final String model;
        /** `ps -A` 里匹配 avm 的进程名，空格分隔；null 表示没探测。 */
        public final String avmProcesses;
        /** `pm list packages` 里匹配 pdc/avm 的包名，空格分隔；null 表示没探测。 */
        public final String avmPackages;

        public Env(String fingerprint, String product, String device, String model,
                   String avmProcesses, String avmPackages) {
            this.fingerprint = fingerprint;
            this.product = product;
            this.device = device;
            this.model = model;
            this.avmProcesses = avmProcesses;
            this.avmPackages = avmPackages;
        }

        @Override
        public String toString() {
            return "Env{fp=" + fingerprint + ", product=" + product + ", device=" + device
                    + ", model=" + model + ", proc=" + avmProcesses
                    + ", pkg=" + avmPackages + "}";
        }
    }

    // ---- 已知特征（平台级，不含版本号） ----

    /**
     * 23 款豪越 L 的产品代号片段（归一化后比较，大小写/分隔符不敏感）。
     *
     * <p>覆盖已知与合理变体：
     * <ul>
     *   <li>{@code ihu518}：车机平台代号（IHU518G / IHU518 / IHU518A …）</li>
     *   <li>{@code vf11}：豪越车型代号（VF11 / VF11-A2 / VF11A3 …）</li>
     *   <li>{@code haoyue}：英文名兜底（Haoyue / HaoyueL）</li>
     *   <li>{@code ecarxihn}：部分 ECARX 固件的产品段写法</li>
     * </ul>
     */
    private static final String[] HAOYUE_TOKENS = {
            "ihu518", "vf11", "haoyue", "ecarxihn"
    };

    /**
     * 23 款原厂 AVM 进程名特征。
     *
     * <p>与 {@link CarFirmwareAdapter#avmProcessCandidates()} 保持一致：
     * 不同批次可能用不同进程名，这里只做"有没有任何一个在跑"的粗判，
     * 具体用哪个由适配器决定。
     */
    private static final String[] AVM_PROCESS_TOKENS = {
            "avm", "surround", "panorama"
    };

    /**
     * 23 款原厂 360 包名片段（归一化后比较）。
     *
     * <p>只保留 23 款实测的 {@code ecarx.pdc}：其它 ECARX 车型也可能装了
     * {@code ecarx.avm} 之类，放进来会把它们误判成 23 款而动了原厂进程。
     */
    private static final String[] AVM_PACKAGE_TOKENS = {
            "ecarx.pdc"
    };

    /** EVS 车机特征（星越 L 等）。 */
    private static final String[] EVS_TOKENS = {
            "vx11"
    };

    /**
     * 根据环境判定采集方案。
     *
     * <p>优先级：进程/包名这类“运行时事实”比固件字符串更可靠，所以先看它们；
     * 固件字符串只在两者都探测不到时兜底。
     */
    public static Profile classify(Env env) {
        if (env == null) return Profile.UNKNOWN;

        // 0. 先认产品代号里的“明确非 23 款”平台，
        //    避免其它 ECARX 车型也装着 ecarx_avm 之类被误判成 23 款。
        String productFields = normalize(env.product) + "|" + normalize(env.device)
                + "|" + normalize(env.model) + "|" + normalize(env.fingerprint);
        boolean explicitEvs = containsAny(productFields, EVS_TOKENS);
        boolean explicitHaoyue = containsAny(productFields, HAOYUE_TOKENS);

        // 1. 运行时事实：ecarx_avm 在跑 → 必然是 AVM hook 车机。
        //    但已明确是 EVS 平台时不信运行时（其它车型也可能有同名进程）。
        if (!explicitEvs && containsAny(normalize(env.avmProcesses), AVM_PROCESS_TOKENS)) {
            return Profile.AVM_HOOK;
        }
        if (!explicitEvs && containsAny(normalize(env.avmPackages), AVM_PACKAGE_TOKENS)) {
            return Profile.AVM_HOOK;
        }

        // 2. 产品代号：固件里的平台段
        if (explicitHaoyue) {
            return Profile.AVM_HOOK;
        }
        if (explicitEvs) {
            return Profile.EVS;
        }

        return Profile.UNKNOWN;
    }

    /** 固件是否属于 23 款豪越 L 平台（忽略版本号）。 */
    public static boolean isSupportedFirmware(String fingerprint) {
        return containsAny(normalize(fingerprint), HAOYUE_TOKENS);
    }

    /**
     * 是否允许对原厂 AVM 进程动作（重启 / 注入）。
     *
     * <p>只有确实归类为 AVM_HOOK 才允许；UNKNOWN 一律只读，
     * 避免误伤其它车型导致原厂 360 或倒车影像出问题。
     */
    public static boolean mayTouchStockAvm(Profile profile) {
        return profile == Profile.AVM_HOOK;
    }

    // ---- 工具 ----

    /** 小写 + 去掉分隔符，兼容 vf11-a2 / VF11_A2 / vf11a2 等写法。 */
    static String normalize(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.US).replace("-", "").replace("_", "").replace(" ", "");
    }

    private static boolean containsAny(String haystack, String[] tokens) {
        if (haystack == null || haystack.isEmpty()) return false;
        for (String t : tokens) {
            // token 同样归一化，否则 ecarx_avm 在去下划线后匹配不上。
            if (haystack.contains(normalize(t))) return true;
        }
        return false;
    }
}
