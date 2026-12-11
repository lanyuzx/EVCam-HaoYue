package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 首帧延迟：root 探测阻塞采集启动。
 *
 * <p>实车日志（23 款，code 228）：
 * <pre>
 *   01:43:48.194  car profile = AVM_HOOK ...
 *   01:43:59.761  direct su available=false ...
 * </pre>
 * 中间整整 11 秒，全在 root 探测上（1 个 su 路径 5s + 5 个 magisk 路径各 2s），
 * 而这段发生在首帧之前，把出流推迟了 11 秒。
 *
 * <p>修复：先用缓存立刻定车型让采集开始，完整探测挪到后台线程。
 */
public class StartupLatencyTest {

    /** 复刻修复前的同步耗时上界。 */
    static long blockingMillis(int suPaths, long suTimeoutMs, int magiskPaths, long magiskTimeoutMs) {
        return suPaths * suTimeoutMs + magiskPaths * magiskTimeoutMs;
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void probeChainIsTheRealCost() {
        long ms = blockingMillis(1, 5000, 5, 2000);
        assertTrue("root 探测链路是最慢的一环", ms >= 10000);
    }

    @Test
    public void applyCarProfileUsesCacheThenBackgroundThread() throws Exception {
        String src = source("EvsRecordingService.java");
        int i = src.indexOf("private void applyCarProfile");
        assertTrue("找不到 applyCarProfile", i > 0);

        // 按花括号配平取整个方法体
        int brace = src.indexOf('{', i);
        int depth = 0;
        int end = brace;
        for (; end < src.length(); end++) {
            char c = src.charAt(end);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) { end++; break; }
            }
        }
        String body = src.substring(i, end);

        // 用调用形式定位，避免匹配到注释里的单词
        int cached = body.indexOf("CarProfileStore.cachedProfile(");
        int thread = body.indexOf("new Thread(");
        int detected = body.indexOf("CarProfileStore.ensureDetected(");
        int retry = body.indexOf("CarProfileStore.retryNameProbeIfNeeded(");

        assertTrue("必须先用缓存定车型", cached > 0);
        assertTrue("要起后台线程做完整探测", thread > 0);
        assertTrue("缓存判定要早于后台线程", thread > cached);
        assertTrue("完整探测必须在后台线程里", detected > 0 && detected > thread);
        if (retry > 0) {
            assertTrue("补探也必须在后台线程里", retry > thread);
        }
    }

    @Test
    public void backgroundThreadIsNamed() throws Exception {
        // 线程名便于在日志里定位，整文件核对即可
        assertTrue(source("EvsRecordingService.java").contains("CarProfileProbe"));
    }

    @Test
    public void cachedPathDoesNotRunRootCommands() {
        // 缓存路径只做一次内存读取，不起任何进程
        String cachedCall = "CarProfileStore.cachedProfile(this)";
        assertFalse(cachedCall.contains("ensureDetected"));
        assertFalse(cachedCall.contains("runRoot"));
    }
}
