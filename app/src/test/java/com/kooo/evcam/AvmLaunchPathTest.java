package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 23 款取流链路末端的三个隐患（实车日志之外的预判修复）。
 *
 * <p>日志里反复出现这一串之后就断了：
 * <pre>
 *   stock AVM state=NO_PROCESS, launching it
 *   sent AVM launch intents: 2
 *   stock AVM process is up, waiting for hook socket
 *   （没有下文，socket 始终 ✗）
 * </pre>
 *
 * <p>三个隐患：
 * <ol>
 *   <li><b>拉起方式错了</b>：用广播 / startService 叫起来的是原厂后端，
 *       绕过了 init 的 /vendor/bin/&lt;name&gt; → wrapper 这条链，hook 永远注入不进去。
 *       必须先走 init 服务 stop/start。</li>
 *   <li><b>overlay 检测只认一个进程名</b>：模块预置了 17 个候选 wrapper，
 *       只查 ecarx_avm 会误判“模块没生效”，导致反复提示重启。</li>
 *   <li><b>失败原因笼统</b>：一律报“wrapper 未生效或符号不匹配”，
 *       分不清是没走 wrapper、库没加载、还是真不兼容。</li>
 * </ol>
 */
public class AvmLaunchPathTest {

    /** 复刻 doLaunch 的通道选择顺序。 */
    static String launchPath(boolean initReloadOk, boolean processRunning) {
        if (initReloadOk) return "init-reload";     // 唯一能走到 wrapper 的路径
        if (!processRunning) return "broadcast";     // 兜底，保证原车 360 可用
        return "skip";
    }

    /** 复刻 overlay 检测。 */
    static boolean overlayActive(String headBytesOfAnyWrapper) {
        if (headBytesOfAnyWrapper == null) return false;
        return headBytesOfAnyWrapper.startsWith("#!");
    }

    /** 复刻 socket 超时后的诊断分类。 */
    static String diagnose(boolean viaWrapper, boolean preloaded) {
        if (!viaWrapper) return "not-wrapper";
        if (!preloaded) return "preload-missing";
        return "symbol-or-internal";
    }

    // ---- 隐患 1：拉起方式 ----

    @Test
    public void initReloadIsPrefered() {
        // 只有 init stop/start 会走 /vendor/bin/<name> 这个 wrapper
        assertEquals("init-reload", launchPath(true, false));
        assertEquals("init-reload", launchPath(true, true));
    }

    @Test
    public void broadcastIsOnlyAFallback() {
        // init 不可用且进程没在跑时才用广播（保证原车 360 能用）
        assertEquals("broadcast", launchPath(false, false));
        // 进程已在跑就不再多此一举
        assertEquals("skip", launchPath(false, true));
    }

    @Test
    public void broadcastAloneCanNeverInjectHook() {
        // 说明为什么必须优先 init：广播路径拿不到 hook
        String path = launchPath(false, false);
        assertEquals("broadcast", path);
        assertFalse("广播路径不可能加载 hook", "init-reload".equals(path));
    }

    // ---- 隐患 2：overlay 检测 ----

    @Test
    public void overlayDetectedOnAnyCandidateWrapper() {
        // 模块预置了 17 个候选，任意一个变成脚本都说明 overlay 生效
        assertTrue(overlayActive("#!/system/bin/sh\n"));
        assertFalse(overlayActive("\u007fELF..."));
        assertFalse(overlayActive(null));
    }

    @Test
    public void overlayCheckMustScanAllCandidates() throws Exception {
        String src = source("AvmColdStartRecovery.java");
        int i = src.indexOf("static boolean isOverlayActive");
        assertTrue(i > 0);
        // 方法体到下一个方法声明为止
        int end = src.indexOf("\n    private static", i + 10);
        if (end < 0) end = src.length();
        String body = src.substring(i, end);
        assertTrue("必须遍历候选 wrapper，不能只查 ecarx_avm",
                body.contains("avmProcessCandidates"));
        assertTrue("要报告命中的是哪个 wrapper", body.contains("OVERLAY_OK:"));
    }

    // ---- 隐患 3：失败诊断 ----

    @Test
    public void diagnosisDistinguishesThreeCauses() {
        assertEquals("not-wrapper", diagnose(false, false));
        assertEquals("preload-missing", diagnose(true, false));
        assertEquals("symbol-or-internal", diagnose(true, true));
    }

    @Test
    public void notWrapperHasADifferentFixThanSymbolMismatch() {
        // 两者的处置完全不同：一个是重启车机，一个是重装模块
        assertFalse(diagnose(false, false).equals(diagnose(true, true)));
    }

    @Test
    public void launcherDiagnosesBeforeGivingUp() throws Exception {
        String src = source("AvmProcessLauncher.java");
        assertTrue("socket 超时后要分类诊断", src.contains("not-wrapper")
                || src.contains("不是由模块 wrapper 启动"));
        assertTrue("要检查 LD_PRELOAD 是否生效", src.contains("LD_PRELOAD"));
    }

    // ---- 源码约束 ----

    @Test
    public void launchTriesInitBeforeBroadcast() throws Exception {
        String src = source("AvmProcessLauncher.java");
        int init = src.indexOf("reloadAvmHook");
        int broadcast = src.indexOf("sendLaunchIntents(context)");
        assertTrue("必须调用 init 重启", init > 0);
        assertTrue("必须有广播兜底", broadcast > 0);
        assertTrue("init 重启必须在广播之前", init < broadcast);
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
