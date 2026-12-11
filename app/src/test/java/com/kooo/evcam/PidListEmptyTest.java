package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：实车日志 capture_probe_20261210_211746 的真实根因。
 *
 * <p>日志里同时出现两条互相矛盾的信息：
 * <pre>
 *   ecarx_avm 进程: not running                       （第 45 行，CaptureProbe）
 *   hook symbols missing: 进程里没有 liblitecamdev.so  （第 70 行，AvmColdStart）
 * </pre>
 *
 * <p>矛盾来自旧版 shell 片段：
 * <pre>
 *   PIDS="$(pidof ecarx_avm) $(pidof ecarx_avm.real)"
 *   [ -z "$PIDS" ] &amp;&amp; { echo NO_PROCESS; exit 0; }
 * </pre>
 * 两个 pidof 都为空时，双引号里带着中间分隔空格，PIDS 实际是 {@code " "}，
 * 不是空串。于是 NO_PROCESS 永远进不去，后面 {@code cat /proc//maps} 读不到，
 * 直接输出 NO_TARGET_LIB，报成「本批次不是 LiteCamera 架构」。
 *
 * <p>也就是说：进程确实没在运行（第 45 行正确），第 70 行的结论是错的，
 * 根因是字符串拼接，而不是权限或架构差异。
 */
public class PidListEmptyTest {

    /**
     * 复刻旧代码的拼接：{@code "$(a) $(b)"}。
     * 两个参数都为空时结果是一个空格。
     */
    private static String legacyJoin(String a, String b) {
        return a + " " + b;
    }

    /** shell 的 {@code [ -z "$X" ]} 语义：长度是否为 0。 */
    private static boolean isShellEmpty(String s) {
        return s.length() == 0;
    }

    @Test
    public void twoEmptyPidofResultsAreNotShellEmpty() {
        String pids = legacyJoin("", "");
        // 这就是 bug：看着像空，实际长度为 1
        assertFalse("旧实现两个 pidof 都为空时仍被当成非空", isShellEmpty(pids));
        assertEquals(1, pids.length());
    }

    @Test
    public void legacyFlowFallsThroughToNoTargetLib() {
        // 按旧代码走一遍：PIDS 非空 → PID 取出来是空 → 读不到 maps → NO_TARGET_LIB
        String pids = legacyJoin("", "");
        boolean noProcessTaken = isShellEmpty(pids);
        assertFalse("NO_PROCESS 分支应当进不去（这正是 bug 的表现）", noProcessTaken);
        String pid = firstField(pids);
        assertEquals("", pid);
        String lib = readMapsForPid(pid);
        assertEquals("", lib);
        assertEquals("NO_TARGET_LIB", classifyLegacy(pid, lib));
    }

    @Test
    public void processReallyAbsentIsTheActualSituation() {
        // 第 45 行：进程真的没在运行。修复后必须报 NO_PROCESS，而不是 FALSE 不兼容。
        String pids = trimmedJoin("", "");
        assertTrue(isShellEmpty(pids));
        assertEquals("NO_PROCESS", classifyFixed(pids, ""));
    }

    @Test
    public void emptyMapsIsUnreadableNotNoTargetLib() {
        // 进程在跑但 maps 读不到：必须是 UNREADABLE，不能是 NO_TARGET_LIB
        String pids = trimmedJoin("1234", "");
        assertFalse(isShellEmpty(pids));
        assertEquals("UNREADABLE", classifyFixed(pids, ""));
    }

    @Test
    public void genuinelyMissingLibraryStaysNoTargetLib() {
        // maps 读得到，但里面确实没有目标库：这才是真不兼容
        String pids = trimmedJoin("1234", "");
        String maps = "/vendor/lib64/libbinder.so\n/vendor/lib64/libui.so\n";
        assertEquals("NO_TARGET_LIB", classifyFixed(pids, maps));
    }

    @Test
    public void wrapperAndRealBothRunningIsFine() {
        assertEquals("1234 5678", trimmedJoin("1234", "5678"));
    }

    // ---- 复刻的两套判定 ----

    /** 旧实现：PIDS 非空就往下走，maps 为空即 NO_TARGET_LIB。 */
    private static String classifyLegacy(String pid, String lib) {
        if (lib.isEmpty()) return "NO_TARGET_LIB";
        return "OK";
    }

    /** 新实现：PIDS 去空白后判空；maps 为空报 UNREADABLE。 */
    private static String classifyFixed(String pids, String maps) {
        if (isShellEmpty(pids)) return "NO_PROCESS";
        if (isShellEmpty(maps)) return "UNREADABLE";
        if (!maps.contains("liblitecamdev.so")) return "NO_TARGET_LIB";
        return "OK";
    }

    /** 修复后的拼接：各自 trim 后再拼，避免残留空格。 */
    private static String trimmedJoin(String a, String b) {
        StringBuilder sb = new StringBuilder();
        if (a != null && !a.trim().isEmpty()) sb.append(a.trim());
        if (b != null && !b.trim().isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(b.trim());
        }
        return sb.toString();
    }

    private static String firstField(String s) {
        String t = s.trim();
        if (t.isEmpty()) return "";
        int sp = t.indexOf(' ');
        return sp < 0 ? t : t.substring(0, sp);
    }

    /** 模拟 {@code cat /proc/$PID/maps}：PID 为空一定读不到。 */
    private static String readMapsForPid(String pid) {
        if (pid.isEmpty()) return "";
        return "";
    }
}
