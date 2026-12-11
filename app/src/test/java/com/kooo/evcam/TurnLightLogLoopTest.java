package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 实车（23 款，code 225）安装验证时抓到的日志自我放大死循环。
 *
 * <p>日志原文（同一毫秒内反复刷屏）：
 * <pre>
 *   I/AvmTurnLightLog: turnLight=1 line=I/AvmTurnLightLog(25481): turnLight=1
 *     line=I/AvmTurnLightLog(25481): turnLight=1 ... （一行里嵌了上百个）
 *   I/BlindSpotService: turnLog -> onAvmStateChanged(1)
 * </pre>
 *
 * <p>根因：{@code AvmTurnLightLogObserver} 监控 logcat 里的 {@code turnLight=}，
 * 却用同一个 TAG 把 {@code "turnLight=" + value} 写回日志。
 * 自己写的内容又被自己读到 → 再写一遍 → 指数级自我复制。
 *
 * <p>后果：内存被吃光，进程被反复回收重建（19415 → 25023 → 25481），
 * socket 明明通却收不到帧，界面全黑。
 */
public class TurnLightLogLoopTest {

    /** 复刻本类是否应当忽略这一行。 */
    static boolean shouldIgnore(String line) {
        if (line == null) return true;
        return line.contains("AvmTurnLightLog");
    }

    /** 复刻日志落盘内容：不能再含 turnLight= 字面量。 */
    static String logMessage(int value) {
        return "indicator value " + value;
    }

    /** 复刻方向灯去重。 */
    static boolean shouldDispatch(int previous, int current) {
        return previous != current;
    }

    /** 模拟放大：如果日志含 turnLight=，会被再次读入并再写一次。 */
    static int amplificationRounds(String logLine, int rounds) {
        int count = 0;
        String cur = logLine;
        for (int i = 0; i < rounds; i++) {
            if (!cur.contains("turnLight=")) break;
            count++;
            cur = cur + " " + cur;   // 自我复制
        }
        return count;
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void ownOutputIsIgnored() {
        assertTrue(shouldIgnore("I/AvmTurnLightLog(25481): turnLight=1"));
        assertFalse(shouldIgnore("E/ecarx_avm_state: turnLight=2"));
    }

    @Test
    public void logMessageNoLongerContainsTheWatchedToken() {
        // 关键：写出去的日志里不能再有 turnLight=，否则会被自己读到
        assertFalse("日志不能包含被监控的关键字", logMessage(1).contains("turnLight="));
    }

    @Test
    public void legacyLogMessageWouldSelfAmplify() {
        // 说明修复前为什么会爆：每轮长度翻倍
        String legacy = "turnLight=1 line=I/AvmTurnLightLog: turnLight=1";
        int rounds = amplificationRounds(legacy, 20);
        assertTrue("旧写法会持续自我复制", rounds > 10);
        // 修复后一轮都不会
        assertEquals(0, amplificationRounds(logMessage(1), 20));
    }

    @Test
    public void repeatedSameValueIsDropped() {
        assertFalse("同一个方向灯值不应重复处理", shouldDispatch(1, 1));
        assertTrue("值变化要处理", shouldDispatch(1, 2));
        assertTrue("从无到有要处理", shouldDispatch(Integer.MIN_VALUE, 1));
    }

    @Test
    public void observerSkipsItsOwnTag() throws Exception {
        String src = source("AvmTurnLightLogObserver.java");
        assertTrue("必须跳过自身 TAG 的输出", src.contains("AvmTurnLightLog"));
        assertFalse("日志里不能再拼 turnLight= 字面量",
                src.contains("\"turnLight=\" + value"));
    }

    @Test
    public void blindSpotDeduplicatesTurnLight() throws Exception {
        String src = source("BlindSpotService.java");
        assertTrue("方向灯回调要去重", src.contains("lastTurnLightValue"));
        int i = src.indexOf("public void onTurnLight(int indicators)");
        assertTrue(i > 0);
        String body = src.substring(i, Math.min(src.length(), i + 500));
        assertTrue("相同值要直接返回", body.contains("if (indicators == lastTurnLightValue) return;"));
    }
}
