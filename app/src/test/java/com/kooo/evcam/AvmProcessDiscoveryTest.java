package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * AVM 进程名动态发现测试。
 *
 * <p>实车验证不了，所以这里覆盖"候选表外的批次"：只要进程名里带 avm/surround/panorama，
 * 即使不在候选表里也要能被发现；同时绝不能把本 App 或探测工具当成 AVM。
 */
public class AvmProcessDiscoveryTest {

    @Test
    public void candidateNamesWinInOrder() {
        // 同时存在 init 服务名和 .real 时，必须返回 init 服务名（stop/start 要用它）
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess("ecarx_avm\necarx_avm.real"));
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess("ecarx_avm.real\necarx_avm"));
    }

    @Test
    public void realOnlyStillPicked() {
        assertEquals("ecarx_avm.real", CarFirmwareAdapter.pickAvmProcess("ecarx_avm.real"));
    }

    @Test
    public void discoversNameOutsideCandidateTable() {
        // 某个未预料的批次，进程名完全没在候选表里，但带 avm
        assertEquals("ecarx_avm_v2", CarFirmwareAdapter.pickAvmProcess("ecarx_avm_v2"));
        assertEquals("vendor_surround", CarFirmwareAdapter.pickAvmProcess("vendor_surround"));
        assertEquals("panorama_hd", CarFirmwareAdapter.pickAvmProcess("panorama_hd"));
    }

    @Test
    public void skipsNoiseThenDiscovers() {
        // 混入本 App 和探测工具时，跳过它们，发现真正的 AVM
        String out = "com.kooo.evcam\nsh\ngrep\necarx_avm_new\n";
        assertEquals("ecarx_avm_new", CarFirmwareAdapter.pickAvmProcess(out));
    }

    @Test
    public void noiseOnlyFallsBackToDefault() {
        // 只有干扰项时退回默认值，绝不返回 com.kooo.evcam
        assertEquals("ecarx_avm",
                CarFirmwareAdapter.pickAvmProcess("com.kooo.evcam\nsh\ngrep"));
    }

    @Test
    public void looksLikeAvmFiltersCorrectly() {
        assertTrue(CarFirmwareAdapter.looksLikeAvmName("ecarx_avm"));
        assertTrue(CarFirmwareAdapter.looksLikeAvmName("my_surround_view"));
        assertTrue(CarFirmwareAdapter.looksLikeAvmName("PANORAMA"));

        assertFalse(CarFirmwareAdapter.looksLikeAvmName("com.kooo.evcam"));
        assertFalse(CarFirmwareAdapter.looksLikeAvmName("evcam_avm"));
        assertFalse(CarFirmwareAdapter.looksLikeAvmName("grep"));
        assertFalse(CarFirmwareAdapter.looksLikeAvmName("sh"));
        assertFalse(CarFirmwareAdapter.looksLikeAvmName(null));
        assertFalse(CarFirmwareAdapter.looksLikeAvmName("ab"));
    }

    @Test
    public void candidateTableCoversKnownVariants() {
        // 常见变体都应该在候选表里，保证 service check 时能按顺序快速命中
        assertTrue(CarFirmwareAdapter.avmProcessCandidates().contains("ecarx_avm_svc"));
        assertTrue(CarFirmwareAdapter.avmProcessCandidates().contains("ecarx_surround_service"));
        assertTrue(CarFirmwareAdapter.avmProcessCandidates().contains("ecarx_360"));
    }

    // ---- init 服务列表解析 ----

    @Test
    public void parsesAvmServiceFromServiceList() {
        String list = "Found 3 services:\n"
                + "    0 cycle: [android.hardware.cycleservice.ICycle]\n"
                + "   12 ecarx_avm: [vendor.ecarx.avm.IAvm]\n"
                + "   13 media.camera: [android.hardware.ICameraService]\n";
        assertEquals("ecarx_avm", EvsCaptureStarter.pickAvmServiceName(list));
    }

    @Test
    public void discoversUnexpectedServiceName() {
        String list = "Found 2 services:\n"
                + "    5 ven_surround_view_svc: [vendor.surround.IService]\n";
        assertEquals("ven_surround_view_svc", EvsCaptureStarter.pickAvmServiceName(list));
    }

    @Test
    public void ignoresRealAndAppInServiceList() {
        String list = "Found 3 services:\n"
                + "    7 ecarx_avm.real: [x]\n"
                + "    8 com.kooo.evcam: [y]\n"
                + "    9 evcam_avm: [z]\n";
        // .real 不是服务；.evcam 是本 App；evcam_avm 是 hook 的 socket 不是 init 服务
        assertEquals(null, EvsCaptureStarter.pickAvmServiceName(list));
    }

    @Test
    public void noAvmServiceReturnsNull() {
        assertEquals(null, EvsCaptureStarter.pickAvmServiceName(
                "Found 1 services:\n    0 cycle: [x]\n"));
        assertEquals(null, EvsCaptureStarter.pickAvmServiceName(null));
        assertEquals(null, EvsCaptureStarter.pickAvmServiceName("(failed)"));
    }

    // ---- 原厂 360 包名识别（补盲避让用） ----

    @Test
    public void recognizesHaoyueFactoryPackage() {
        // 23 款实测包名必须被识别，否则补盲会和原厂 360 抢画面
        assertTrue(AvmForegroundMonitor.matchesAvmPackage("ecarx.pdc"));
        assertTrue(AvmForegroundMonitor.matchesAvmPackage("com.ecarx.parking"));
        assertTrue(AvmForegroundMonitor.matchesAvmPackage("com.geely.avm_app"));
    }

    @Test
    public void recognizesOtherBatchPackages() {
        // 候选表里的其它批次包名也要识别
        assertTrue(AvmForegroundMonitor.matchesAvmPackage("ecarx.surround"));
        assertTrue(AvmForegroundMonitor.matchesAvmPackage("ecarx.panorama"));
    }

    @Test
    public void rejectsUnrelatedPackages() {
        assertTrue(!AvmForegroundMonitor.matchesAvmPackage("com.android.settings"));
        assertTrue(!AvmForegroundMonitor.matchesAvmPackage("com.kooo.evcam"));
        assertTrue(!AvmForegroundMonitor.matchesAvmPackage(null));
        assertTrue(!AvmForegroundMonitor.matchesAvmPackage(""));
    }

    // ---- service check 判断（root 失败不能被当成服务存在） ----

    @Test
    public void serviceExistsOnlyOnExplicitFound() {
        assertTrue(EvsCaptureStarter.serviceExists("Service ecarx_avm: found"));
        assertTrue(EvsCaptureStarter.serviceExists("Service ecarx_avm: found\n"));
    }

    @Test
    public void serviceCheckFailureIsNotExists() {
        // root 命令失败时 runRootCommand 返回 "(failed: ...)"，不含 not found，
        // 以前会被误判为"服务存在"，导致 stop/start 执行失败。
        assertTrue(!EvsCaptureStarter.serviceExists("(failed: java.io.IOException)"));
        assertTrue(!EvsCaptureStarter.serviceExists("(failed)"));
        assertTrue(!EvsCaptureStarter.serviceExists(""));
        assertTrue(!EvsCaptureStarter.serviceExists(null));
    }

    @Test
    public void serviceNotFoundIsNotExists() {
        assertTrue(!EvsCaptureStarter.serviceExists("Service ecarx_avm: not found"));
        assertTrue(!EvsCaptureStarter.serviceExists("Could not find service ecarx_avm"));
    }
}
