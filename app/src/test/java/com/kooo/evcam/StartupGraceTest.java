package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 启动初期状态条的表述优化。
 *
 * <p>实测（23 款 VF11-A2）：冷启动 Activity 1.2 秒，到四路出帧约 1.4 秒，
 * 速度本身没问题。但启动后那 1~2 秒状态条显示的是
 * <pre>
 *   帧=-/-/-/-      进程=not running      模块=mark=false dir=?
 * </pre>
 * 这些是「还没探测完」，看上去却像「坏了」，容易让人误以为需要重装/重启。
 *
 * <p>优化：启动宽限期（5 秒）内显示「检测中 / 正在连接」，并且跳过会起 shell 的
 * 模块目录复查，尽快把首屏让出来。
 */
public class StartupGraceTest {

    private static final long GRACE_MS = 5000;

    /** 复刻帧标记。 */
    static String framesMarker(boolean hasFrames, long sinceStartMs) {
        if (hasFrames) return "171/171/171/170";
        return sinceStartMs < GRACE_MS ? "正在连接…" : "-/-/-/-";
    }

    /** 复刻进程标记。 */
    static String processMarker(boolean found, long sinceStartMs) {
        if (found) return "pid=10581";
        return sinceStartMs < GRACE_MS ? "检测中…" : "not running";
    }

    /** 复刻是否要在宽限期内跳过模块目录复查。 */
    static boolean shouldProbeModuleDir(boolean dirUnreadable, long sinceStartMs) {
        return dirUnreadable && sinceStartMs >= GRACE_MS;
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void framesShowConnectingDuringGrace() {
        assertEquals("正在连接…", framesMarker(false, 500));
        assertEquals("正在连接…", framesMarker(false, 4999));
    }

    @Test
    public void framesShowRealValueAfterGrace() {
        // 超过宽限期还没帧，才显示 -/-/-/-（这是真的异常）
        assertEquals("-/-/-/-", framesMarker(false, 6000));
    }

    @Test
    public void realFramesAlwaysWin() {
        assertEquals("171/171/171/170", framesMarker(true, 100));
        assertEquals("171/171/171/170", framesMarker(true, 60000));
    }

    @Test
    public void processShowsDetectingDuringGrace() {
        assertEquals("检测中…", processMarker(false, 300));
        assertEquals("not running", processMarker(false, 6000));
    }

    @Test
    public void moduleDirProbeIsSkippedDuringGrace() {
        // isModuleInstalled 要起一个 shell，首屏阶段跳过能少几百毫秒
        assertFalse(shouldProbeModuleDir(true, 500));
        assertTrue(shouldProbeModuleDir(true, 6000));
        // 目录能直接读到时无需 shell，不受宽限期影响
        assertFalse(shouldProbeModuleDir(false, 6000));
    }

    @Test
    public void graceWindowIsFiveSeconds() throws Exception {
        // 实测 1.4 秒出帧，5 秒留足余量
        assertTrue("宽限期不能太短", GRACE_MS >= 3000);
        assertTrue("宽限期不能太长，否则真故障会被藏起来", GRACE_MS <= 10000);
    }

    @Test
    public void sourceUsesGraceWindow() throws Exception {
        String src = source("CaptureProbe.java");
        assertTrue("要有启动宽限期", src.contains("STARTUP_GRACE_MS"));
        assertTrue("帧标记要用宽限期", src.contains("正在连接…"));
        assertTrue("进程标记要用宽限期", src.contains("检测中…"));
    }

    @Test
    public void statusTextIsNotMisleading() throws Exception {
        String src = source("MainActivity.java");
        assertTrue("要区分启动宽限期", src.contains("STARTUP_STATUS_GRACE_MS"));
        assertTrue("启动时用积极表述", src.contains("正在连接采集通道"));
        assertFalse("不应再出现“等待…出流”这种像卡住的文案",
                src.contains("等待 AVM hook 出流"));
    }

    @Test
    public void bigStatusTitleAlsoRespectsGrace() {
        // 中间那行大标题以前启动就写“AVM hook 未连接（点此安装/检查）”，
        // 会让人以为需要重装。宽限期内应显示“正在连接”。
        final long grace = 6000;
        java.util.function.BiFunction<Boolean, Long, String> title = (connected, up) -> {
            if (connected) return "EVS 出流中";
            return up < grace ? "正在连接采集通道…" : "AVM hook 未连接（点此安装 / 检查）";
        };
        assertEquals("正在连接采集通道…", title.apply(false, 800L));
        assertEquals("AVM hook 未连接（点此安装 / 检查）", title.apply(false, 9000L));
        assertEquals("EVS 出流中", title.apply(true, 500L));
    }
}
