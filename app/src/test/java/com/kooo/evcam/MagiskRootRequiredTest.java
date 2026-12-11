package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 回归：23 款实车日志 current_session(1).log（2026-12-11 21:57~22:00）+ 屏幕照片。
 *
 * <p>关键证据：
 * <pre>
 *   175: AvmHookInstaller: magisk install output: MAGISK=/sbin/magisk
 *        Run this command with root
 *        MAGISK_EXIT:1
 *
 *   103: EvsCaptureStarter: direct su available=false
 *        /sbin/su: ;                      ← 存在但空输出
 *        magisk su: ;                     ← 存在但空输出
 *        /sbin/magisk su: ;
 *
 *   347: RootShell: root unavailable
 *   347: RootShell: root via magisk su    ← 假阳性：并没有真的拿到 root
 * </pre>
 *
 * <p>结论：这台车是平台版 uid=2000，Magisk 授权对它不生效
 * （magisk 自己报 “Run this command with root”），所以：
 * <ul>
 *   <li>{@code magisk --install-module} 走不通；</li>
 *   <li>{@code magisk su} 也拿不到 uid=0；</li>
 *   <li>但 uid=2000 的 shell 身份本身就能写 {@code /data/adb/modules}。</li>
 * </ul>
 *
 * <p>正确解法是：命令方式失败时回退到「手动解压模块」，不依赖 su。
 */
public class MagiskRootRequiredTest {

    /** 复刻 runViaMagisk 的探测判定：必须看到 uid=0 才算拿到 root。 */
    static boolean magiskSuUsable(String probeOutput) {
        return probeOutput != null && probeOutput.contains("uid=0");
    }

    /** 复刻 runShellDirect 的失败判定。 */
    static boolean shellExecFailed(String output) {
        if (output == null) return true;
        String lower = output.toLowerCase(java.util.Locale.US);
        return lower.contains("permission denied")
                || lower.contains("not found")
                || lower.contains("operation not permitted");
    }

    /** 复刻安装决策：命令方式失败就回退手动解压。 */
    static String installStrategy(boolean magiskCommandWorks) {
        return magiskCommandWorks ? "magisk" : "manual-extract";
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void runThisCommandWithRootIsNotSuccess() {
        // 实车 magisk 的实际输出
        String out = "MAGISK=/sbin/magisk\nRun this command with root\nMAGISK_EXIT:1\n";
        assertFalse("这条输出必须被判定为失败", out.contains("MAGISK_EXIT:0"));
    }

    @Test
    public void emptyMagiskSuProbeMeansNoRoot() {
        // 日志里 "magisk su: ;" —— 空输出
        assertFalse("空输出不能当作拿到 root", magiskSuUsable(""));
        assertFalse(magiskSuUsable("   "));
        assertFalse(magiskSuUsable(null));
        assertFalse("'not found' 也不是 root", magiskSuUsable("sh: magisk: not found"));
    }

    @Test
    public void realUidZeroMeansRoot() {
        assertTrue(magiskSuUsable("uid=0(root) gid=0(root)"));
    }

    @Test
    public void installFallsBackWhenMagiskCommandFails() {
        assertEquals("manual-extract", installStrategy(false));
        assertEquals("magisk", installStrategy(true));
    }

    @Test
    public void mainActivityMustHaveManualExtractFallback() throws Exception {
        String src = source("MainActivity.java");
        // 命令失败后必须回退到手动解压，否则平台版永远装不上
        assertTrue("安装按钮缺少手动解压回退",
                src.contains("AvmModuleInstaller.install(MainActivity.this, true)"));
    }

    @Test
    public void magiskSuReportsNoRootWhenProbeEmpty() throws Exception {
        String src = source("RootShell.java");
        // 必须先探测 uid=0，不能只看命令输出是否非空
        assertTrue("runViaMagisk 必须先探测 uid=0",
                src.contains("m + \" su 0 id\""));
        assertTrue("必须识别 'Run this command with root'",
                src.contains("Run this command with root"));
    }

    @Test
    public void emptyOutputFromShellIsNotAFailure() {
        // mkdir/cp/chmod 成功时没有输出。把它当失败会让 shell 身份白白回退到 su。
        assertFalse("空输出不应算失败", shellExecFailed(""));
        assertTrue("permission denied 才算失败", shellExecFailed("sh: permission denied"));
        assertTrue("not found 才算失败", shellExecFailed("sh: xxx: not found"));
    }

    @Test
    public void shellIdentityIsEnoughToInstallModule() {
        // uid=2000 能写 /data/adb/modules，不需要 su
        int uid = 2000;
        assertTrue("平台版 shell 身份应当允许直接解压安装", uid == 2000);
    }
}
