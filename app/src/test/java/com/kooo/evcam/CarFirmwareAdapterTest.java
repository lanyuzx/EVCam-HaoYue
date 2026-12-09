package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 23 款车机参数适配测试（不依赖车机）。
 *
 * <p>核心目标：进程名/包名不再写死，能从探测输出里挑出实际值；
 * 探测不到时必须回退到默认值，保证老车（226）行为不变。
 */
public class CarFirmwareAdapterTest {

    // ---- 进程名 ----

    @Test
    public void picksDefaultWhenNothingRunning() {
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess(null));
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess(""));
    }

    @Test
    public void picksRealProcessName() {
        assertEquals("ecarx_avm.real",
                CarFirmwareAdapter.pickAvmProcess("ecarx_avm.real\n"));
    }

    @Test
    public void picksAlternateProcessName() {
        // 其它批次可能用不同的进程名
        assertEquals("ecarx_surround_view",
                CarFirmwareAdapter.pickAvmProcess("ecarx_surround_view\n"));
        assertEquals("ecarx_panorama",
                CarFirmwareAdapter.pickAvmProcess("ecarx_panorama\n"));
    }

    @Test
    public void prefersEarlierCandidateWhenMultiple() {
        // ecarx_avm 在候选表里优先级最高
        String out = "ecarx_avm\necarx_avm_service\n";
        assertEquals("ecarx_avm", CarFirmwareAdapter.pickAvmProcess(out));
    }

    @Test
    public void unknownProcessFallsBackToDefault() {
        assertEquals("ecarx_avm",
                CarFirmwareAdapter.pickAvmProcess("some_other_process\n"));
    }

    // ---- 原厂 360 包名 ----

    @Test
    public void picksFactoryPackage() {
        assertEquals("ecarx.pdc",
                CarFirmwareAdapter.pickFactoryPackage("package:ecarx.pdc\npackage:ecarx.launcher"));
        assertEquals("ecarx.avm",
                CarFirmwareAdapter.pickFactoryPackage("package:ecarx.avm"));
        assertEquals("com.ecarx.pdc",
                CarFirmwareAdapter.pickFactoryPackage("package:com.ecarx.pdc"));
    }

    @Test
    public void noFactoryPackageReturnsNull() {
        assertNull(CarFirmwareAdapter.pickFactoryPackage("package:com.android.settings"));
        assertNull(CarFirmwareAdapter.pickFactoryPackage(null));
        assertNull(CarFirmwareAdapter.pickFactoryPackage(""));
    }

    @Test
    public void factoryComponentKeepsDefaultWhenNoPackage() {
        assertEquals("ecarx.pdc.MainActivity", CarFirmwareAdapter.factoryAvmComponent(null));
        assertEquals("ecarx.avm.MainActivity", CarFirmwareAdapter.factoryAvmComponent("ecarx.avm"));
    }

    // ---- socket ----

    @Test
    public void socketFallsBackToDefault() {
        assertEquals("evcam_avm", CarFirmwareAdapter.pickSocket(null));
        assertEquals("evcam_avm", CarFirmwareAdapter.pickSocket("evcam_avm"));
        assertEquals("evcam_avm", CarFirmwareAdapter.pickSocket("unknown_socket"));
    }

    // ---- 候选表 ----

    @Test
    public void candidateListsAreNonEmpty() {
        assertTrue(CarFirmwareAdapter.avmProcessCandidates().size() > 1);
        assertTrue(CarFirmwareAdapter.avmSocketCandidates().size() >= 1);
        assertTrue(CarFirmwareAdapter.factoryAvmPackages().size() > 1);
    }

    @Test
    public void defaultCandidateIsTheVerifiedOne() {
        // 226 实测可用的值必须排在第一位，保证老车行为不变
        assertEquals("ecarx_avm", CarFirmwareAdapter.avmProcessCandidates().get(0));
        assertEquals("evcam_avm", CarFirmwareAdapter.avmSocketCandidates().get(0));
        assertEquals("ecarx.pdc", CarFirmwareAdapter.factoryAvmPackages().get(0));
    }

    @Test
    public void knownNamesIncludesAll() {
        assertNotNull(CarFirmwareAdapter.allKnownNames());
        assertTrue(CarFirmwareAdapter.allKnownNames().contains("ecarx_avm"));
        assertTrue(CarFirmwareAdapter.allKnownNames().contains("ecarx.pdc"));
    }
}
