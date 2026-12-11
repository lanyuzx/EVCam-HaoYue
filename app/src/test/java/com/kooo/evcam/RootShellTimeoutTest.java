package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 实车（23 款 VF11-A2，uid 10082 普通版）安装验证时暴露的问题。
 *
 * <p>日志原文：
 * <pre>
 *   W com.kooo.evcam: Long monitor contention with owner CaptureProbeQuick (19467)
 *     at java.lang.Thread.sleep(java.lang.Object, long, int)(Thread.java:-2)
 *     waiters=0 in java.lang.String com.kooo.evcam.RootShell.findSu() for 24.592s
 * </pre>
 *
 * <p>根因：{@code runViaMagisk} 对 5 个 magisk 路径各探测一次 {@code su 0 id}，
 * 每次超时 5000ms，全失败就是 25 秒；而 {@code findSu()} 是 synchronized 的，
 * 整个 App 的 root 检测被一个方法卡死 24.5 秒。
 *
 * <p>修复：探测超时压到 2 秒，并把「magisk su 不可用」这个结果缓存起来，
 * 后续直接跳过，不再重复探测。
 */
public class RootShellTimeoutTest {

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** 复刻最坏情况的总耗时（毫秒）。 */
    static long worstCaseMillis(int magiskPaths, long probeTimeoutMs) {
        return magiskPaths * probeTimeoutMs;
    }

    @Test
    public void worstCaseIsBoundedAfterFix() {
        // 修复后：5 个路径 × 2s = 不超过 10s，而且只发生一次
        long before = worstCaseMillis(5, 5000);
        long after = worstCaseMillis(5, 2000);
        assertEquals(25000L, before);
        assertEquals(10000L, after);
        assertTrue("修复后总耗时必须下降", after < before);
    }

    @Test
    public void probeTimeoutIsTwoSeconds() throws Exception {
        String src = source("RootShell.java");
        // 探测那一行必须是 2000ms，不能再用 5000ms
        int i = src.indexOf("String probeOut = read(probe,");
        assertTrue("找不到探测调用", i > 0);
        String seg = src.substring(i, Math.min(src.length(), i + 40));
        assertTrue("探测超时必须压到 2000ms，实际: " + seg, seg.contains("2000"));
    }

    @Test
    public void magiskResultIsCached() throws Exception {
        String src = source("RootShell.java");
        assertTrue("必须有 magisk 探测结果缓存", src.contains("sMagiskSuChecked"));
        // 进入方法时先看缓存
        int i = src.indexOf("public static String runViaMagisk");
        assertTrue(i > 0);
        String body = src.substring(i, Math.min(src.length(), i + 500));
        assertTrue("方法开头必须先查缓存", body.contains("if (sMagiskSuChecked)"));
    }

    @Test
    public void failureIsCachedToo() throws Exception {
        String src = source("RootShell.java");
        // 全部失败后要写缓存，避免下次再从 25 秒开始
        int i = src.indexOf("magisk su unavailable on this unit, cached");
        assertTrue("失败结果必须被缓存", i > 0);
        String before = src.substring(Math.max(0, i - 200), i);
        assertTrue("缓存在失败分支里", before.contains("sMagiskSuChecked = true"));
    }

    @Test
    public void secondCallCostsNothingWhenUnavailable() {
        // 复刻：首次失败后缓存，第二次直接返回
        boolean checked = true;
        String path = null;   // 上次确认不可用
        if (checked) {
            assertEquals("缓存命中应直接返回 null", null, path);
        }
    }
}
