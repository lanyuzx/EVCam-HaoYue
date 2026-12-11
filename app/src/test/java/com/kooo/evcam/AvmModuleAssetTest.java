package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 模块资源单源约束。
 *
 * <p>回归背景：工程里曾经有两个模块 zip——
 * <ul>
 *   <li>{@code assets/avm_hook/evcam_avm_hook.zip}：手工放的快照，
 *       只有 1 个 wrapper、旧 hook .so，界面点“安装模块”走的就是它；</li>
 *   <li>{@code assets/avm/evcam_avm_hook_selfheal.zip}：Gradle 现场打包，
 *       包含 16 个 wrapper 和当次编译的 .so，只在自动恢复时用到。</li>
 * </ul>
 * 结果是：自动恢复能拿到最新 hook，用户手动点安装反而装回几个月前的版本。
 * 现在统一成一份，本测试守住这个不变量。
 */
public class AvmModuleAssetTest {

    /** 从源码里读 ASSET_ZIP / MODULE_ASSET 常量，避免反射到 Android 类。 */
    private static String assetConstant(String fileName, String varName) throws IOException {
        File f = new File("src/main/java/com/kooo/evcam/" + fileName);
        if (!f.exists()) {
            f = new File("app/src/main/java/com/kooo/evcam/" + fileName);
        }
        assertTrue("找不到源码文件: " + f.getAbsolutePath(), f.exists());
        String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        // 形如：private static final String ASSET_ZIP = "avm/....zip";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(varName + "\\s*=\\s*\"([^\"]+)\"")
                .matcher(text);
        assertTrue("源码里没有常量 " + varName, m.find());
        return m.group(1);
    }

    @Test
    public void installerAndRecoveryShareOneModuleZip() throws IOException {
        String installer = assetConstant("AvmHookInstaller.java", "ASSET_ZIP");
        String recovery = assetConstant("AvmColdStartRecovery.java", "MODULE_ASSET");
        assertNotNull(installer);
        assertEquals("界面安装和自动恢复必须用同一个模块包，否则会装回旧 hook",
                recovery, installer);
    }

    @Test
    public void moduleZipIsTheGeneratedOne() throws IOException {
        // 必须是 Gradle 现场打包的那份；手工快照不再使用
        String installer = assetConstant("AvmHookInstaller.java", "ASSET_ZIP");
        assertEquals("avm/evcam_avm_hook_selfheal.zip", installer);
    }

    @Test
    public void legacyManualSnapshotIsGone() {
        // 手工快照目录删掉了，避免再次被误引用
        File legacyDir = new File("src/main/assets/avm_hook");
        if (!legacyDir.exists()) {
            legacyDir = new File("app/src/main/assets/avm_hook");
        }
        assertTrue("旧的 assets/avm_hook 快照不应再存在: " + legacyDir.getAbsolutePath(),
                !legacyDir.exists());
    }
}
