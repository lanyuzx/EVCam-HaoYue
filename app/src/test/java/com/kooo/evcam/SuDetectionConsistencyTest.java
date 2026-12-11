package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 回归：23 款实车日志 current_session.log（2026-12-11 21:16~21:20）。
 *
 * <p>日志里同时存在两套 su 检测的报错：
 * <pre>
 *   132: EvsCaptureStarter: direct su available=false path=null
 *        error=su: ; /system/xbin/su: Cannot run program...;
 *              /sbin/su: ;              ← 存在、能启动，但没有输出 uid=0
 *              /su/bin/su: Cannot run program...
 *   163/203/268/303/348/390: RootShell: root unavailable
 * </pre>
 *
 * <p>关键事实：<b>{@code /sbin/su: ;} 后面是空的</b>，说明进程能启动但拿不到 uid=0，
 * 而另外四个路径是 {@code Cannot run program}（根本不存在）。两种情况成因不同。
 *
 * <p>实车用户已确认：Magisk 已安装、EVCam 已在 Magisk 里允许。
 * 所以“su 不可用”不是权限问题，而是调用方式问题——代码自己也注释了
 * “Magisk 的 su 是非标准入口，App 直接 exec 会被拒绝”。
 *
 * <p>本测试锁住两点：
 * <ol>
 *   <li>两套检测必须用同一种调用方式（经 sh，而不是直接 exec）；</li>
 *   <li>常规 su 失败后必须有 magisk 兜底。</li>
 * </ol>
 */
public class SuDetectionConsistencyTest {

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void rootShellMustInvokeSuThroughShell() throws Exception {
        String src = source("RootShell.java");
        assertFalse("RootShell 不能用直接 exec 的方式调 su",
                src.contains("new ProcessBuilder(su, \"0\", \"id\")"));
        assertTrue("RootShell 必须经 sh 调用 su",
                src.contains("new ProcessBuilder(\"sh\", \"-c\", su + \" 0 id\")"));
    }

    @Test
    public void captureStarterMustInvokeSuThroughShell() throws Exception {
        // 这条是实车日志第 132 行的来源。之前只改了 RootShell，
        // 这一套仍然是直接 exec，所以日志里依旧报 su 不可用。
        String src = source("EvsCaptureStarter.java");
        assertFalse("EvsCaptureStarter 不能用直接 exec 的方式调 su",
                src.contains("new ProcessBuilder(su, \"0\", \"id\")"));
        assertTrue("EvsCaptureStarter 必须经 sh 调用 su",
                src.contains("new ProcessBuilder(\"sh\", \"-c\", su + \" 0 id\")"));
    }

    @Test
    public void bothDetectionPathsAgree() throws Exception {
        // 两套检测的调用方式必须一致，否则会出现“一个说有 root、一个说没有”
        String rootShell = source("RootShell.java");
        String starter = source("EvsCaptureStarter.java");
        String pattern = "new ProcessBuilder(\"sh\", \"-c\", su + \" 0 id\")";
        assertTrue("RootShell 缺少统一的 su 调用方式", rootShell.contains(pattern));
        assertTrue("EvsCaptureStarter 缺少统一的 su 调用方式", starter.contains(pattern));
    }

    @Test
    public void magiskFallbackExistsInBoth() throws Exception {
        String rootShell = source("RootShell.java");
        String starter = source("EvsCaptureStarter.java");
        assertTrue("RootShell 需要 magisk su 兜底", rootShell.contains("runViaMagisk"));
        assertTrue("EvsCaptureStarter 需要 magisk su 兜底",
                starter.contains("su 0 id") && starter.contains("magisk"));
    }

    /** 复刻“su 结果 -> 是否可用”的判定。 */
    static boolean suUsable(String output) {
        return output != null && output.contains("uid=0");
    }

    @Test
    public void emptyOutputMeansNotUsable() {
        // 日志里 /sbin/su 的实际表现
        assertFalse("空输出不能当作拿到了 root", suUsable(""));
        assertFalse(suUsable("   "));
        assertFalse(suUsable(null));
    }

    @Test
    public void realRootOutputIsUsable() {
        assertTrue(suUsable("uid=0(root) gid=0(root) groups=0(root)"));
    }

    @Test
    public void cannotRunProgramMeansPathMissing() {
        // 与“空输出”区分开：这四个是路径根本不存在
        String missing = "Cannot run program \"/system/xbin/su\": error=2, No such file or directory";
        assertTrue(missing.contains("Cannot run program"));
        assertFalse("路径不存在不代表 su 启动过", suUsable(missing));
    }
}
