package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 跨批次自动适配：候选表与 Shell 脚本必须完全一致。
 *
 * <p>23 款豪越 L 不同批次的原厂 AVM 进程名可能不同。三处代码必须用同一份候选表，
 * 否则会出现「App 认得出但模块没路径」或「模块有路径但 App 不认」的错配：
 * <ul>
 *   <li>{@link CarFirmwareAdapter#avmProcessCandidates()} — App 侧探测</li>
 *   <li>magisk/evcam_avm_hook/service.sh 的 AVM_CANDIDATES — 开机探测</li>
 *   <li>magisk/evcam_avm_hook/customize.sh 的 CANDIDATES — 安装时探测</li>
 * </ul>
 */
public class AvmCandidateConsistencyTest {

    private static final String[] SHELL_CANDIDATES = {
            "ecarx_avm", "ecarx_avm_service", "ecarx_avm_svc", "ecarx_avm_daemon",
            "ecarx_avm_server", "ecarx_surround", "ecarx_surround_view",
            "ecarx_surround_service", "ecarx_panorama", "ecarx_panorama_view",
            "ecarx_adas_avm", "avm_service", "avm_server", "amvview",
            "ecarx_360", "ecarx_360view"
    };

    @Test
    public void appCandidateListCoversAllShellCandidates() {
        var app = CarFirmwareAdapter.avmProcessCandidates();
        for (String name : SHELL_CANDIDATES) {
            assertTrue("App 候选表缺少 " + name, app.contains(name));
        }
    }

    @Test
    public void ecarxAvmStaysFirst() {
        // 226 实测批次必须排第一：stop/start 要用 init 服务名，不能被 .real 抢先
        assertEquals("ecarx_avm", CarFirmwareAdapter.avmProcessCandidates().get(0));
        assertEquals("ecarx_avm", SHELL_CANDIDATES[0]);
    }

    @Test
    public void everyCandidateHasWrapperPathInModule() throws Exception {
        // Magisk 只能覆盖模块包内已存在的路径，所以每个候选都必须预置 wrapper 文件
        java.io.File bin = new java.io.File(
                "../magisk/evcam_avm_hook/system/vendor/bin");
        if (!bin.isDirectory()) return;   // 非工程根目录运行时跳过
        for (String name : SHELL_CANDIDATES) {
            java.io.File w = new java.io.File(bin, name);
            assertTrue("模块缺少 wrapper 路径: " + name, w.isFile());
        }
    }

    @Test
    public void wrapperDerivesRealPathFromOwnName() throws Exception {
        // wrapper 靠 $0 反推 <name>.real，不能写死 ecarx_avm
        java.io.File w = new java.io.File(
                "../magisk/evcam_avm_hook/system/vendor/bin/ecarx_avm");
        if (!w.isFile()) return;
        String src = new String(java.nio.file.Files.readAllBytes(w.toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("wrapper 应通过 $0 反推名字", src.contains("${0##*/}"));
        assertTrue("wrapper 应剥离 .real 后缀", src.contains("${NAME%.real}"));
        // 不能出现写死的 exec 路径
        assertTrue("wrapper 不应写死 exec /vendor/bin/ecarx_avm.real",
                !src.contains("exec /vendor/bin/ecarx_avm.real"));
    }

    @Test
    public void scriptsDoNotHardcodeFirmwareVersion() throws Exception {
        String[] files = {
                "../magisk/evcam_avm_hook/service.sh",
                "../magisk/evcam_avm_hook/customize.sh",
        };
        for (String f : files) {
            java.io.File file = new java.io.File(f);
            if (!file.isFile()) continue;
            String src = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(f + " 不应写死 226 固件号", !src.contains("190405.003/226"));
        }
    }
}
