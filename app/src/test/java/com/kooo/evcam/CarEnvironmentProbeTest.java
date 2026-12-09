package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 车辆环境自适应识别测试（不依赖车机）。
 *
 * <p>核心目标：不同批次 23 款豪越 L 的固件号不同，但都应识别为 AVM_HOOK；
 * 其它车型必须识别为 EVS 或 UNKNOWN，绝不能被误判成 AVM_HOOK 而动了原厂进程。
 */
public class CarEnvironmentProbeTest {

    private static CarEnvironmentProbe.Env env(String fp, String product,
                                               String proc, String pkg) {
        return new CarEnvironmentProbe.Env(fp, product, product, product, proc, pkg);
    }

    // ---- 固件号不同，平台相同 ----

    @Test
    public void differentFirmwareVersionsAllClassifiedAsAvmHook() {
        String[] versions = {"226", "218", "230", "240", "100"};
        for (String v : versions) {
            String fp = "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/" + v + ":user/dev-keys";
            assertEquals("firmware " + v,
                    CarEnvironmentProbe.Profile.AVM_HOOK,
                    CarEnvironmentProbe.classify(env(fp, "IHU518G", null, null)));
        }
    }

    @Test
    public void firmwareCheckIgnoresVersion() {
        assertTrue(CarEnvironmentProbe.isSupportedFirmware(
                "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys"));
        assertTrue(CarEnvironmentProbe.isSupportedFirmware(
                "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/218:user/dev-keys"));
        assertTrue(CarEnvironmentProbe.isSupportedFirmware(
                "ecarx/ihu518g/ihu518g:9/X/999:user/release-keys"));
    }

    @Test
    public void vf11VariantsRecognized() {
        String[] products = {"VF11", "VF11-A2", "vf11_a2", "VF11A2"};
        for (String p : products) {
            assertEquals("product " + p,
                    CarEnvironmentProbe.Profile.AVM_HOOK,
                    CarEnvironmentProbe.classify(env(null, p, null, null)));
        }
    }

    // ---- 运行时事实优先 ----

    @Test
    public void runningAvmProcessIsStrongestSignal() {
        // 即使固件字段全空，只要 ecarx_avm 在跑就是 AVM hook 车机
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env(null, null, "ecarx_avm.real\necarx_avm", null)));
    }

    @Test
    public void factoryAvmPackageIsSignal() {
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env(null, null, null, "ecarx.pdc")));
    }

    @Test
    public void genericEcarxAvmPackageIsNotEnough() {
        // 其它 ECARX 车型也可能有 ecarx.avm，不能据此判成 23 款
        assertEquals(CarEnvironmentProbe.Profile.UNKNOWN,
                CarEnvironmentProbe.classify(env(null, null, null, "ecarx.avm")));
    }

    @Test
    public void distinguishesAllKnownHaoyueVariants() {
        // 覆盖 "所有 23 款豪越 L 车机型号"：平台代号不同也都该识别为 AVM_HOOK
        String[][] variants = {
                {"ecarx/IHU518G/IHU518G:9/PQ/226:user/dev-keys", "IHU518G"},
                {"ecarx/IHU518G/IHU518G:9/PQ/218:user/dev-keys", "IHU518G"},
                {"ecarx/IHU518A/IHU518A:9/PQ/300:user/dev-keys", "IHU518A"},
                {"ecarx/VF11/VF11_A2:9/PQ/230:user/dev-keys", "VF11"},
                {"ecarx/VF11/VF11-A2:9/PQ/240:user/release-keys", "VF11-A2"},
                {"ecarx/haoyuel/haoyuel:9/PQ/1:user/dev-keys", "HaoyueL"},
        };
        for (String[] v : variants) {
            assertEquals("variant " + v[1], CarEnvironmentProbe.Profile.AVM_HOOK,
                    CarEnvironmentProbe.classify(env(v[0], v[1], null, null)));
        }
    }

    @Test
    public void otherGeelyModelsStayUnknownOrEvs() {
        // E5 等其它 ECARX 车型不能误判成 23 款
        assertEquals(CarEnvironmentProbe.Profile.UNKNOWN,
                CarEnvironmentProbe.classify(env(
                        "ecarx/E5/E5:10/QKQ/100:user/release-keys", "E5", null, null)));
    }

    @Test
    public void runtimeProcessTokensCoverSurroundAndPanorama() {
        // 进程名判断必须覆盖候选表里所有变体，不能只认 ecarx_avm
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env(null, "unknown", "ecarx_surround_view", null)));
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env(null, "unknown", "ecarx_panorama", null)));
    }

    @Test
    public void vx11WinsOverRuntimeProcess() {
        // 即使 VX11 车上也有 avm 进程，也必须判成 EVS，不能去动原厂进程
        assertEquals(CarEnvironmentProbe.Profile.EVS,
                CarEnvironmentProbe.classify(env(
                        "ecarx/VX11/VX11_A3:9/PQ2A.190405.003/150:user/dev-keys",
                        "VX11", "ecarx_avm", "ecarx.pdc")));
    }

    // ---- 其它车型必须区分 ----

    @Test
    public void xingyueTreatedAsEvs() {
        assertEquals(CarEnvironmentProbe.Profile.EVS,
                CarEnvironmentProbe.classify(env(
                        "ecarx/VX11/VX11_A3:9/PQ2A.190405.003/150:user/dev-keys",
                        "VX11", null, null)));
    }

    @Test
    public void unknownFirmwareIsUnknown() {
        assertEquals(CarEnvironmentProbe.Profile.UNKNOWN,
                CarEnvironmentProbe.classify(env(
                        "generic/unknown/device:10/QQ/1:user/release-keys",
                        "unknown", null, null)));
    }

    @Test
    public void nullEnvIsUnknown() {
        assertEquals(CarEnvironmentProbe.Profile.UNKNOWN, CarEnvironmentProbe.classify(null));
    }

    // ---- 安全护栏 ----

    @Test
    public void onlyAvmHookMayTouchStock() {
        assertTrue(CarEnvironmentProbe.mayTouchStockAvm(CarEnvironmentProbe.Profile.AVM_HOOK));
        assertFalse(CarEnvironmentProbe.mayTouchStockAvm(CarEnvironmentProbe.Profile.EVS));
        assertFalse(CarEnvironmentProbe.mayTouchStockAvm(CarEnvironmentProbe.Profile.UNKNOWN));
    }

    @Test
    public void otherFirmwareNotSupported() {
        assertFalse(CarEnvironmentProbe.isSupportedFirmware(
                "ecarx/VX11/VX11_A3:9/PQ2A.190405.003/150:user/dev-keys"));
        assertFalse(CarEnvironmentProbe.isSupportedFirmware(null));
        assertFalse(CarEnvironmentProbe.isSupportedFirmware(""));
    }
}
