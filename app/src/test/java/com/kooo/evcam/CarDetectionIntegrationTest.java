package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 用真实车机命令输出格式做端到端识别验证。
 *
 * <p>车不在，所以这里模拟 `ps -A`、`pm list packages`、`getprop` 的实际输出格式，
 * 覆盖已确认的 226 车机和推定的其它批次，验证从原始命令输出到最终 profile 的完整链路。
 */
public class CarDetectionIntegrationTest {

    /** 模拟 226 车机的真实输出（已在实车上确认）。 */
    private static final String PS_226 =
            "root       812     1   1234  5678  hrtimer_nanosleep ecarx_avm\n"
                    + "root       1204    1   2345  6789  binder_thread_read ecarx_avm.real\n"
                    + "system    2301  812   100   200   binder_thread_read ecarx.pdc\n";

    private static final String PM_226 =
            "package:ecarx.pdc\n"
                    + "package:ecarx.launcher\n"
                    + "package:com.kooo.evcam\n"
                    + "package:com.android.settings\n";

    private static final String GETPROP_226 =
            "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys\n"
                    + "ihu518g\n"
                    + "IHU518G\n"
                    + "Haoyue L\n";

    @Test
    public void firmware226EndToEnd() {
        String[] props = GETPROP_226.split("\n");
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(
                props[0], props[1], props[2], props[3], PS_226, PM_226);
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env));
        // 进程名应挑到 226 实测值
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess(PS_226));
        // 包名应挑到 ecarx.pdc，而不是 ecarx.launcher
        assertEquals("ecarx.pdc", CarFirmwareAdapter.pickFactoryPackage(PM_226));
    }

    @Test
    public void firmware218RecognizedEvenWithoutRuntime() {
        // 其它批次：即使 ps/pm 都取不到，也要靠产品代号认出来
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(
                "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/218:user/dev-keys",
                "IHU518G", "IHU518G", "Haoyue L", null, null);
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env));
    }

    @Test
    public void firmware230WithReleaseKeys() {
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(
                "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/230:user/release-keys",
                "IHU518G", "IHU518G", "Haoyue L", null, null);
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env));
    }

    @Test
    public void unknownFirmwareButHasPdcPackageStillWorks() {
        // 万一某个批次固件号完全认不出，但只要装着 ecarx.pdc 且没有 EVS 特征，仍然可用
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(
                "ecarx/unknown/unknown:9/X/1:user/dev-keys",
                "unknown", "unknown", "unknown", null, "package:ecarx.pdc");
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK,
                CarEnvironmentProbe.classify(env));
    }

    @Test
    public void psOutputWithNoiseStillPicksCorrect() {
        // ps 输出里混入 grep 自身、EVCam、以及无关进程
        String noisy = "root 11 1 x grep\n"
                + "u0_a1 22 1 x com.kooo.evcam\n"
                + "root 33 1 x ecarx_avm\n"
                + "system 44 1 x com.android.settings\n";
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess(noisy));
    }

    @Test
    public void alternativeBatchWithDifferentProcessName() {
        String ps = "root 512 1 x ecarx_surround_view\n";
        assertEquals("ecarx_surround_view", CarFirmwareAdapter.pickAvmProcess(ps));
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(
                null, "VF11", "VF11", "Haoyue L", ps, null);
        assertEquals(CarEnvironmentProbe.Profile.AVM_HOOK, CarEnvironmentProbe.classify(env));
    }

    @Test
    public void emptyEverythingIsUnknownAndReadOnly() {
        CarEnvironmentProbe.Env env = new CarEnvironmentProbe.Env(null, null, null, null, null, null);
        assertEquals(CarEnvironmentProbe.Profile.UNKNOWN, CarEnvironmentProbe.classify(env));
        assertTrue(!CarEnvironmentProbe.mayTouchStockAvm(CarEnvironmentProbe.Profile.UNKNOWN));
    }

    @Test
    public void candidatesCoverRealisticNames() {
        // 候选表至少要覆盖到实测名字，否则回退就错了
        assertTrue(CarFirmwareAdapter.avmProcessCandidates().contains("ecarx_avm"));
        assertTrue(CarFirmwareAdapter.factoryAvmPackages().contains("ecarx.pdc"));
        assertTrue(CarFirmwareAdapter.avmSocketCandidates().contains("evcam_avm"));
    }
}
