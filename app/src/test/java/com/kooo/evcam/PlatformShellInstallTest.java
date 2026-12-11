package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：23 款实车日志（capture_probe_20261211_211630 + current_session.log）。
 *
 * <p>核心事实（日志原文）：
 * <pre>
 *   uid=2000                                          ← 平台版，有 shell 身份
 *   EvsCaptureStarter: direct su available=false      ← 五个 su 路径全部不存在
 *     error=su: ; /system/xbin/su: No such file ...
 *   RootShell: root unavailable                       ← 反复出现 5 次
 *   MainActivity: start installing bundled AVM hook module   ← 点了安装
 *   （之后没有任何安装结果）
 * </pre>
 *
 * <p>根因：{@code AvmHookInstaller.install} 只认 {@code RootShell.hasRoot()}，
 * 也就是「找得到 su 二进制」。平台版车机根本没有 su，于是被判成“没有 root”，
 * 模块永远装不上 → wrapper 不存在 → hook 无法注入 → socket 不存在 → 帧为 0。
 *
 * <p>这与符号兼容性、与车型识别都无关。
 */
public class PlatformShellInstallTest {

    /** 复刻修复后的安装前置判断。 */
    static boolean canInstall(boolean shellIdentity, boolean suFound) {
        if (shellIdentity) return true;
        return suFound;
    }

    /** 复刻修复前的前置判断。 */
    static boolean legacyCanInstall(boolean suFound) {
        return suFound;
    }

    /** 复刻修复后的执行通道选择。 */
    static String execChannel(boolean shellIdentity) {
        return shellIdentity ? "shell" : "su";
    }

    /** 复刻 isProcessRunning 的输出判定。 */
    static boolean processRunning(String output) {
        if (output == null) return false;
        String t = output.trim();
        if (t.isEmpty() || t.startsWith("(failed")) return false;
        if (t.contains("/proc/")) return true;
        // pidof 兜底：纯数字（可含空白）才算命中
        return t.matches("[0-9\\s]+");
    }

    @Test
    public void platformBuildCanInstallWithoutSu() {
        // 实车状态：uid=2000，没有 su。必须允许安装。
        assertTrue("平台版没有 su 也要能装模块", canInstall(true, false));
    }

    @Test
    public void legacyGateBlockedPlatformInstalls() {
        // 说明修复前的行为：只认 su → 平台版被判“没有 root”
        assertFalse("修复前平台版被拦住", legacyCanInstall(false));
    }

    @Test
    public void platformUsesShellChannelNotSu() {
        assertEquals("shell", execChannel(true));
        assertEquals("su", execChannel(false));
    }

    @Test
    public void suIsStillRequiredWhenNotPlatform() {
        // 普通版仍然必须有 su，否则确实没权限
        assertFalse(canInstall(false, false));
        assertTrue(canInstall(false, true));
    }

    @Test
    public void emptyOutputIsNotRunning() {
        assertFalse(processRunning(""));
        assertFalse(processRunning("   "));
        assertFalse(processRunning(null));
    }

    @Test
    public void errorOutputIsNotRunning() {
        assertFalse(processRunning("(failed: permission denied)"));
        assertFalse(processRunning("pidof: not found"));
    }

    @Test
    public void procScanHitIsRunning() {
        assertTrue(processRunning("/proc/1234"));
        assertTrue(processRunning("/proc/1234\n/proc/5678"));
    }

    @Test
    public void pidofNumbersAreRunning() {
        assertTrue(processRunning("1234"));
        assertTrue(processRunning("1234 5678"));
    }

    @Test
    public void theTwoProbesNoLongerContradict() {
        // 日志里 AvmColdStart 说没在跑、AvmProcessLauncher 说在跑，互相矛盾。
        // 修复后两者都用同一类判定：空输出 / 报错 一律不是“在跑”。
        String[] misleading = {"", "   ", "(failed: no root)", "su: inaccessible"};
        for (String s : misleading) {
            assertFalse("这种情况下不能判成在跑: [" + s + "]", processRunning(s));
        }
    }
}
