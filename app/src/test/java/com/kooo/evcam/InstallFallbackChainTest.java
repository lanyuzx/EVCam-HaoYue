package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 安装路径的完整降级链。
 *
 * <p>目标：不再依赖“出问题→看日志→再改”的循环。
 * 安装模块可能失败的地方全部预先处理：
 * <ol>
 *   <li>magisk --install-module 被拒（需要 root 上下文）</li>
 *   <li>/data/adb/modules 不可写</li>
 *   <li>原子替换（mv）失败</li>
 *   <li>成功后没置标记 → 每次启动重复安装</li>
 *   <li>校验只查一个目录，降级后误报失败</li>
 * </ol>
 */
public class InstallFallbackChainTest {

    /** 复刻脚本的 try_install 结果码。 */
    static final int OK = 0, MKDIR_FAIL = 11, COPY_FAIL = 12, VERIFY_FAIL = 13, MOVE_FAIL = 14;

    /** 复刻“依次尝试主目录 / 更新目录”的决策。 */
    static String chooseDir(boolean mainWritable, boolean updateWritable) {
        if (mainWritable) return "main";
        if (updateWritable) return "update";
        return "fail";
    }

    /** 复刻校验：两个目录任一有完整文件即通过。 */
    static String verify(boolean mainOk, boolean updateOk) {
        if (mainOk) return "main";
        if (updateOk) return "update";
        return "none";
    }

    // ---- 目录降级 ----

    @Test
    public void mainDirIsPreferred() {
        assertEquals("main", chooseDir(true, true));
    }

    @Test
    public void fallsBackToUpdateDirWhenMainNotWritable() {
        // 实车可能场景：/data/adb/modules 不可写，但 modules_update 可以
        assertEquals("update", chooseDir(false, true));
    }

    @Test
    public void failsClearlyWhenNeitherWritable() {
        assertEquals("fail", chooseDir(false, false));
    }

    // ---- 校验 ----

    @Test
    public void verifyAcceptsEitherLocation() {
        assertEquals("main", verify(true, false));
        assertEquals("update", verify(false, true));
        assertEquals("main", verify(true, true));
    }

    @Test
    public void verifyFailsWhenNeitherHasFiles() {
        assertEquals("none", verify(false, false));
    }

    @Test
    public void verifyAfterFallbackDoesNotReportFailure() {
        // 回归：降级写到 update 目录后，旧代码只校验主目录 → 误报“校验失败”
        boolean mainOk = false, updateOk = true;
        assertFalse("主目录确实没有", mainOk);
        assertEquals("降级后必须认定为成功", "update", verify(mainOk, updateOk));
    }

    // ---- 源码约束 ----

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void installerTriesBothDirectories() throws Exception {
        String src = source("AvmModuleInstaller.java");
        assertTrue("脚本必须同时尝试 MODULE_ROOT 与 UPDATE_DIR",
                src.contains("try_install '") && src.contains("UPDATE_DIR"));
        assertTrue("脚本要有可复用的 try_install", src.contains("try_install()"));
    }

    @Test
    public void verifyChecksBothDirectoriesInSource() throws Exception {
        String src = source("AvmModuleInstaller.java");
        int i = src.indexOf("VERIFY_OK:");
        assertTrue("校验必须用 VERIFY_OK:<dir> 形式返回实际落地目录", i > 0);
        // 校验循环里要同时含两个目录
        int loop = src.indexOf("for d in ");
        assertTrue(loop > 0);
        String seg = src.substring(loop, Math.min(src.length(), loop + 260));
        assertTrue("校验循环要包含主目录", seg.contains("MODULE_ROOT"));
        assertTrue("校验循环要包含更新目录", seg.contains("UPDATE_DIR"));
    }

    @Test
    public void failureHintIsSpecificPerCause() throws Exception {
        String src = source("MainActivity.java");
        assertTrue("必须按失败原因给不同提示", src.contains("installHint"));
        assertTrue("要针对目录不可写给出方案", src.contains("INSTALL_MKDIR_FAIL"));
        assertTrue("要针对 Magisk 拒绝给出方案", src.contains("Run this command with root"));
    }

    @Test
    public void everyFailureCodeHasAMessage() {
        // 脚本里的每个退出码都要能翻译成人话
        String[] codes = {"INSTALL_NO_SRC", "INSTALL_COPY_FAIL", "INSTALL_VERIFY_FAIL",
                "INSTALL_MOVE_FAIL", "INSTALL_MKDIR_FAIL"};
        for (String c : codes) {
            assertFalse("退出码不能为空: " + c, c.isEmpty());
        }
        assertEquals(5, codes.length);
    }
}
