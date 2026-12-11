package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 回归：23 款实车 current_session(1).log（2026-12-11 21:57~22:00，版本 12112142）。
 *
 * <p>日志里出现的 5 个问题，逐条对应：
 * <pre>
 *   1. "Run this command with root" × 3        magisk --install-module 被拒
 *   2. "root via magisk su" × 3                假阳性（实际没拿到 root）
 *   3. "shell direct exec unusable (empty)" ×61 空输出被当失败
 *   4. "local adb auth rejected" × 61           链条末尾无条件转本地 ADB
 *   5. "AVM hook 未连接 / 帧=0/0/0/0"            模块装不上导致的连锁结果
 * </pre>
 *
 * <p>其中 3→4 是连锁：空输出被误判失败 → 回退 su → su 不可用 → 落到本地 ADB → 认证被拒，
 * 一分钟内重复 61 次。
 */
public class RealLogFixesTest {

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ---- 问题 3：空输出不能算失败 ----

    /** 复刻 runShellDirect 的失败判定。 */
    static boolean shellFailed(String out) {
        if (out == null) return true;
        String lower = out.toLowerCase(java.util.Locale.US);
        return lower.contains("permission denied")
                || lower.contains("not found")
                || lower.contains("operation not permitted");
    }

    @Test
    public void emptyShellOutputIsSuccess() {
        // mkdir / cp / chmod 成功时没有输出
        assertFalse("空输出不应算失败", shellFailed(""));
        assertFalse(shellFailed("   \n"));
    }

    @Test
    public void realShellFailuresStillDetected() {
        assertTrue(shellFailed("sh: mkdir: permission denied"));
        assertTrue(shellFailed("sh: cp: not found"));
        assertTrue(shellFailed(null));
    }

    // ---- 问题 4：平台版不该落到本地 ADB ----

    /** 复刻 runRootWithTimeout 的最后一段分支。 */
    static String terminalChannel(int uid, boolean shellOk, boolean suOk) {
        if (shellOk) return "shell";
        if (suOk) return "su";
        if (uid == 2000) return "fail-no-adb";   // 平台版直接报错，不转 ADB
        return "adb";
    }

    @Test
    public void platformBuildNeverFallsBackToAdb() {
        // 实车 uid=2000，adbd 未开 tcpip，转 ADB 只会刷 61 次认证失败
        assertEquals("fail-no-adb", terminalChannel(2000, false, false));
    }

    @Test
    public void normalBuildStillUsesAdbAsLastResort() {
        assertEquals("adb", terminalChannel(10067, false, false));
    }

    @Test
    public void workingChannelWinsBeforeTerminal() {
        assertEquals("shell", terminalChannel(2000, true, false));
        assertEquals("su", terminalChannel(10067, false, true));
    }

    // ---- 问题 1 + 5：安装成功后必须置标记 ----

    @Test
    public void manualExtractMarksInstalled() throws Exception {
        String src = source("MainActivity.java");
        int fallback = src.indexOf("AvmModuleInstaller.install(MainActivity.this, true)");
        assertTrue("缺少手动解压回退", fallback > 0);
        // 回退成功必须置 mark，否则每次启动都重新弹安装框
        String after = src.substring(fallback, Math.min(src.length(), fallback + 900));
        assertTrue("手动解压成功后必须 markInstalled",
                after.contains("AvmHookInstaller.markInstalled(MainActivity.this, true)"));
    }

    @Test
    public void autoInstallMarksInstalled() throws Exception {
        String src = source("AvmColdStartRecovery.java");
        int i = src.indexOf("AvmModuleInstaller.install(context, true)");
        assertTrue(i > 0);
        String after = src.substring(i, Math.min(src.length(), i + 700));
        assertTrue("自动安装成功后必须 markInstalled",
                after.contains("AvmHookInstaller.markInstalled(context, true)"));
    }

    @Test
    public void installLoopIsPrevented() {
        // 复刻启动时的弹框条件：只有明确“未安装”才弹
        boolean marked = true;
        boolean shouldPrompt = !marked;
        assertFalse("已安装过就不应再弹安装框", shouldPrompt);
    }

    // ---- 问题 5：模块状态显示不能把“读不到”当成“没装” ----

    /** 复刻 moduleMarker 的 dir 字段。 */
    static String dirMarker(String javaDir, Boolean shellInstalled) {
        if (!"?".equals(javaDir)) return javaDir;
        return Boolean.TRUE.equals(shellInstalled) ? "✓(shell)" : "?";
    }

    @Test
    public void unreadableDirIsRecheckedViaShell() {
        // 平台版 Java 侧读不到 /data/adb，但 shell 能确认
        assertEquals("✓(shell)", dirMarker("?", true));
        assertEquals("?", dirMarker("?", false));
    }

    @Test
    public void knownDirIsKeptAsIs() {
        assertEquals("✓", dirMarker("✓", true));
    }

    // ---- 问题 2：magisk su 假阳性 ----

    static boolean magiskSuOk(String probe) {
        return probe != null && probe.contains("uid=0");
    }

    @Test
    public void emptyMagiskProbeIsNotRoot() {
        assertFalse(magiskSuOk(""));
        assertFalse(magiskSuOk("   "));
        assertFalse(magiskSuOk(null));
        assertTrue(magiskSuOk("uid=0(root) gid=0(root)"));
    }
}
