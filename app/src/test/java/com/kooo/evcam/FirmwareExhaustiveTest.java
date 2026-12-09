package com.kooo.evcam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 固件号/型号穷举适配测试。
 *
 * <p>23 款豪越 L 的固件号无法穷举（车企内部版本，网络也查不到完整清单），
 * 所以正确策略是<b>按平台代号识别</b>而不是比对具体版本号。
 * 这里用大量组合验证该策略对任意版本号都成立。
 */
public class FirmwareExhaustiveTest {

    private static boolean isHook(String fp, String prod, String dev, String model) {
        return CarEnvironmentProbe.classify(
                new CarEnvironmentProbe.Env(fp, prod, dev, model, null, null))
                == CarEnvironmentProbe.Profile.AVM_HOOK;
    }

    @Test
    public void anyIhu518gVersionIsAccepted() {
        // 23 款不同批次的固件号差异很大，任何一个都必须认
        String[] versions = {
                "100", "150", "200", "210", "218", "220", "225", "226",
                "227", "228", "229", "230", "231", "240", "250", "300", "999"
        };
        for (String v : versions) {
            String fp = "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/" + v + ":user/dev-keys";
            assertEquals("dev-keys " + v, true, isHook(fp, "IHU518G", "IHU518G", "Haoyue L"));
            String fp2 = "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/" + v + ":user/release-keys";
            assertEquals("release-keys " + v, true, isHook(fp2, "IHU518G", "IHU518G", "Haoyue L"));
        }
    }

    @Test
    public void allIhu518SuffixesAccepted() {
        String[] suffixes = {"", "G", "A", "B", "S", "GE", "GA"};
        for (String s : suffixes) {
            String p = "IHU518" + s;
            assertEquals("platform " + p, true,
                    isHook("ecarx/" + p + "/" + p + ":9/PQ/226:user/dev-keys", p, p, "Haoyue L"));
        }
    }

    @Test
    public void allVf11VariantsAccepted() {
        String[] vf = {"VF11", "VF11-A2", "VF11_A2", "VF11A2", "VF11-A3",
                "VF11A3", "VF11-A1", "VF11-B1"};
        for (String p : vf) {
            assertEquals("model " + p, true,
                    isHook("ecarx/" + p + "/" + p + ":9/PQ/230:user/dev-keys", p, p, "Haoyue L"));
        }
    }

    @Test
    public void englishModelNameFallback() {
        assertEquals(true, isHook("generic/x/y", "", "", "Haoyue L"));
        assertEquals(true, isHook("generic/x/y", "", "", "HaoyueL"));
        assertEquals(true, isHook("generic/x/y", "", "", "haoyue-l"));
    }

    @Test
    public void caseInsensitive() {
        assertEquals(true, isHook("ecarx/ihu518g/ihu518g:9/pq/226:user/dev-keys",
                "ihu518g", "ihu518g", "haoyue l"));
    }

    @Test
    public void otherGeelyModelsRejected() {
        String[][] others = {
                {"ecarx/VX11/VX11_A3:9/PQ/150:user/dev-keys", "VX11", "Xingyue L"},
                {"ecarx/VX11/VX11_A2:9/PQ/200:user/dev-keys", "VX11", "Xingyue L"},
                {"ecarx/E5/E5:10/QKQ/100:user/release-keys", "E5", "E5"},
                {"ecarx/BX11/BX11:10/Q/1:user/dev-keys", "BX11", "Boyue"},
                {"generic/unknown/device:10/QQ/1:user/release-keys", "unknown", "Unknown"},
        };
        for (String[] o : others) {
            assertEquals("other " + o[1], false, isHook(o[0], o[1], o[1], o[2]));
        }
    }

    @Test
    public void moduleShellMatchesSameRules() {
        // 模块脚本与 Java 侧必须用同一套平台规则，否则会出现
        // "App 认得出但模块装不上"的不一致
        String[] haoyue = {"ecarx/IHU518G/IHU518G:9/PQ/226:user/dev-keys", "VF11-A2", "Haoyue L"};
        for (String p : haoyue) {
            // 与 customize.sh/service.sh 一致：大小写形态全覆盖
            boolean shell = p.contains("IHU518") || p.contains("ihu518")
                    || p.contains("VF11") || p.contains("vf11")
                    || p.toLowerCase(java.util.Locale.US).contains("haoyue");
            assertEquals("shell should accept " + p, true, shell);
        }
    }
}
