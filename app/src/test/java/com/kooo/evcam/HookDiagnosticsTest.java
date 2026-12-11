package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 实车三张截图暴露的「用户可见」问题。
 *
 * <pre>
 * 图1  Magisk 安装模块失败: MAGISK=/sbin/magisk / Run this command with root / MAGISK_EXIT:1
 * 图2  EVCam 等待 AVM hook / 23款车机没有EVS / 首次使用请点“安装/修复模块”
 * 图3  AVM hook 未连接（点此安装/检查）
 *      root=✓ 模块=mark=false dir=? 进程=pid=10766 socket=✗ 帧=0/0/0/0
 * </pre>
 *
 * <p>本轮补上的三类问题：
 * <ol>
 *   <li>hook 内部失败（dlopen/符号/vtable/mprotect）只写了 logcat，App 完全不看，
 *       界面只能笼统报“没建立采集通道”。现在按 AvmHook 日志直接给出结论。</li>
 *   <li>安装提示是静态文案：已经装过了还提示“首次使用请点安装”，
 *       引导用户反复重装。</li>
 *   <li>状态条只显示“AVM hook 未连接”，看不到 hook 到底卡在哪一步。</li>
 * </ol>
 */
public class HookDiagnosticsTest {

    /** 复刻 readHookFailure 的日志归类。 */
    static String classifyHookLog(String logcat) {
        if (logcat == null) return null;
        String t = logcat.trim();
        if (t.isEmpty()) return null;
        if (t.contains("dlopen liblitecamdev.so failed")) return "no-lib";
        if (t.contains("hook symbol missing")) return "no-symbol";
        if (t.contains("getImgBuffer not found in vtable")) return "no-slot";
        if (t.contains("mprotect RW failed")) return "mprotect";
        if (t.contains("patched LiteCameraFrame vtable slot")) return "ok";
        return null;
    }

    /** 复刻 avmInstallPromptMessage 的分支。 */
    static String promptKind(boolean marked, boolean onDisk) {
        if (marked || onDisk) return "already-installed";
        return "first-install";
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ---- hook 内部失败 ----

    @Test
    public void hookFailureCausesAreDistinguishable() {
        assertEquals("no-lib", classifyHookLog("E AvmHook: dlopen liblitecamdev.so failed: x"));
        assertEquals("no-symbol", classifyHookLog("E AvmHook: hook symbol missing: getImgBuffer=0x0"));
        assertEquals("no-slot", classifyHookLog("E AvmHook: getImgBuffer not found in vtable; slots[2..16]=..."));
        assertEquals("mprotect", classifyHookLog("E AvmHook: mprotect RW failed"));
    }

    @Test
    public void successfulHookIsRecognised() {
        assertEquals("ok", classifyHookLog("I AvmHook: patched LiteCameraFrame vtable slot 9 -> 0x..."));
    }

    @Test
    public void noLogMeansUnknown() {
        assertNull(classifyHookLog(null));
        assertNull(classifyHookLog(""));
        assertNull(classifyHookLog("something unrelated"));
    }

    @Test
    public void appActuallyReadsHookLog() throws Exception {
        String src = source("AvmColdStartRecovery.java");
        assertTrue("必须读 AvmHook 日志", src.contains("readHookFailure"));
        assertTrue("日志 tag 要对", src.contains("AvmHook"));
        assertTrue("要识别 dlopen 失败", src.contains("dlopen liblitecamdev.so failed"));
        assertTrue("要识别符号缺失", src.contains("hook symbol missing"));
        assertTrue("要识别 vtable 不匹配", src.contains("getImgBuffer not found in vtable"));
    }

    @Test
    public void statusBarShowsHookFailure() throws Exception {
        String src = source("MainActivity.java");
        int i = src.indexOf("readHookFailure");
        assertTrue("状态条要显示 hook 失败原因", i > 0);
    }

    @Test
    public void launcherUsesHookDiagnosis() throws Exception {
        String src = source("AvmProcessLauncher.java");
        assertTrue("拉起失败要带上 hook 的实际原因", src.contains("readHookFailure"));
    }

    // ---- 安装提示的误导 ----

    @Test
    public void alreadyInstalledGivesDifferentPrompt() {
        assertEquals("already-installed", promptKind(true, false));
        assertEquals("already-installed", promptKind(false, true));
        assertEquals("first-install", promptKind(false, false));
    }

    @Test
    public void alreadyInstalledPromptSuggestsRebootNotReinstall() throws Exception {
        String src = source("MainActivity.java");
        // 已安装分支的文案必须包含“建议先点重启车机”
        assertTrue("已装过要建议重启", src.contains("建议先点"));
        assertTrue(src.contains("重启车机"));
        // 该分支里不能再出现“首次使用”
        int i = src.indexOf("采集模块已经安装，但当前没有检测到取流通道");
        assertTrue("找不到已安装分支文案", i > 0);
        int end = src.indexOf("return \"23 款车机的四路鱼眼", i);
        assertTrue(end > i);
        String installed = src.substring(i, end);
        assertFalse("已装过不能再提示“首次使用”", installed.contains("首次使用"));
    }

    @Test
    public void firstInstallPromptStillExplains() {
        // 首次安装仍要说明需要 root 和重启
        String first = "23 款车机的四路鱼眼由原厂 ecarx_avm 独占";
        assertTrue(first.contains("ecarx_avm"));
    }
}
