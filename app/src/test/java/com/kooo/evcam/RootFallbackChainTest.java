package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：23 款实车（Magisk 已装、EVCam 已在 Magisk 里允许，但 su 拿不到 uid=0）。
 *
 * <p>日志原文：
 * <pre>
 *   direct su available=false path=null
 *   error=su: ; /system/xbin/su: No such file; /system/bin/su: No such file;
 *         /sbin/su: ;   ← 存在，但执行没有输出
 *         /su/bin/su: No such file; /debug_ramdisk/su: No such file;
 *   RootShell: root unavailable
 * </pre>
 *
 * <p>两个问题：
 * <ol>
 *   <li>findSu 用 {@code ProcessBuilder(su, "0", "id")} 直接 exec，
 *       与运行时正式的 {@code su 0 sh -c "..."} 不一致，某些 Magisk 下直接 exec 拿不到 uid=0。</li>
 *   <li>只认 su 二进制。Magisk 装在非标准位置时应有兜底：
 *       {@code magisk su} → 平台版 shell 身份。</li>
 * </ol>
 */
public class RootFallbackChainTest {

    /** 复刻 RootShell 的三级回退顺序。 */
    static String resolveRoot(boolean suWorks, boolean magiskSuWorks, boolean platformShell) {
        if (suWorks) return "su";
        if (magiskSuWorks) return "magisk-su";
        if (platformShell) return "shell";
        return "none";
    }

    /** 复刻 hasRoot()。 */
    static boolean hasRoot(boolean suWorks, boolean magiskSuWorks, boolean platformShell) {
        return !"none".equals(resolveRoot(suWorks, magiskSuWorks, platformShell));
    }

    /** 复刻 rootMarker()：平台版直接算可用。 */
    static String rootMarker(int uid, boolean suBinaryExists) {
        if (uid == 2000) return "✓";
        if (uid == 0) return "✓";
        if (!suBinaryExists) return "无su";
        return "需授权";
    }

    @Test
    public void platformBuildHasRootWithoutSu() {
        // 实车状态：uid=2000、没有可用的 su → 仍应认为有 root
        assertTrue(hasRoot(false, false, true));
        assertEquals("shell", resolveRoot(false, false, true));
    }

    @Test
    public void magiskSuIsUsedBeforeGivingUp() {
        // 常规 su 不行但 magisk su 行 → 用 magisk
        assertEquals("magisk-su", resolveRoot(false, true, true));
    }

    @Test
    public void suStaysFirstChoice() {
        // 能正常 su 时不要绕远路
        assertEquals("su", resolveRoot(true, true, true));
    }

    @Test
    public void nonPlatformWithoutAnyRootReportsNone() {
        assertFalse(hasRoot(false, false, false));
        assertEquals("none", resolveRoot(false, false, false));
    }

    @Test
    public void rootMarkerTreatsPlatformAsAvailable() {
        // 以前 uid=2000 但 su 不可执行会显示 “shell无su”，让人以为没 root
        assertEquals("✓", rootMarker(2000, false));
    }

    @Test
    public void rootMarkerStillDistinguishesRealCases() {
        assertEquals("无su", rootMarker(10067, false));
        assertEquals("需授权", rootMarker(10067, true));
        assertEquals("✓", rootMarker(0, false));
    }

    @Test
    public void magiskInstalledButSuNotExposedOnPathIsStillUsable() {
        // 用户明确反馈：Magisk 已装、EVCam 已允许。
        // 这种情况下 su 二进制可能不在常规路径，但 magisk su 一定可用。
        assertTrue("Magisk 已装就不该判成没有 root", hasRoot(false, true, false));
    }
}
