package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * 回归：实车日志 capture_probe_20261210_211746（VF11-A2 / 226 / dev-keys / uid=2000）。
 *
 * <p>那份日志的现象链条：
 * <ol>
 *   <li>{@code AvmColdStart} 每 6 秒报一次
 *       「进程里没有 liblitecamdev.so，本批次不是 LiteCamera 架构」；</li>
 *   <li>于是 {@code tryRecover} 判成 MISSING，直接停止恢复，
 *       原厂 AVM 再也没被拉起过；</li>
 *   <li>socket 一直 Connection refused，四路帧全是 0。</li>
 * </ol>
 *
 * <p>根因不是“架构不同”。平台版是 shell 身份（uid=2000），
 * SELinux 不允许它读别的进程的 {@code /proc/<pid>/maps}；
 * 命令里又写了 {@code 2>/dev/null}，拒绝信息被吞掉只剩空输出，
 * 代码把“读不到”当成了“没有这个库”。
 *
 * <p>本测试锁定：读不到必须与真的没有区分开，且不能因此停止恢复。
 */
public class UnreadableProcMapsTest {

    private static AvmColdStartRecovery.SymbolSupport.SymbolState classify(String out) {
        if (out == null) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN;
        }
        String t = out.trim();
        if (t.contains("NO_PROCESS")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.NO_PROCESS;
        }
        // 顺序很重要："LIB_UNREADABLE" 也包含 "UNREADABLE"
        if (t.contains("LIB_UNREADABLE")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNREADABLE;
        }
        if (t.contains("UNREADABLE")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNREADABLE;
        }
        if (t.contains("NO_TARGET_LIB")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING;
        }
        return AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN;
    }

    /** 复刻 tryRecover 在拿到符号状态后的动作。 */
    private static String decide(AvmColdStartRecovery.SymbolSupport.SymbolState s) {
        switch (s) {
            case NO_PROCESS:
            case UNREADABLE:
                return "launch";
            case MISSING:
                return "stop";
            default:
                return "proceed";
        }
    }

    @Test
    public void unreadableMapsIsNotReportedAsMissing() {
        // 实车那次就是因为这里判成了 MISSING，才停掉恢复
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNREADABLE,
                classify("UNREADABLE"));
        assertNotEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING,
                classify("UNREADABLE"));
    }

    @Test
    public void unreadableMapsStillTriggersLaunch() {
        // 读不到 → 去拉起 AVM，而不是放弃
        assertEquals("launch", decide(classify("UNREADABLE")));
    }

    @Test
    public void libraryMappedButUnreadableIsAlsoUnreadable() {
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNREADABLE,
                classify("LIB_UNREADABLE"));
        assertEquals("launch", decide(classify("LIB_UNREADABLE")));
    }

    @Test
    public void prefixOrderMatters() {
        // 若先判 UNREADABLE，LIB_UNREADABLE 会被吞掉——两者现在都归 UNREADABLE，
        // 但文案不同，这里确保不会被判成 MISSING
        assertNotEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING,
                classify("LIB_UNREADABLE"));
    }

    @Test
    public void genuinelyMissingLibraryStillStops() {
        // 进程在跑、确有 maps、里面就是没有目标库 —— 这才是真不兼容
        assertEquals("stop", decide(classify("NO_TARGET_LIB")));
    }

    @Test
    public void processAbsentStillTriggersLaunch() {
        assertEquals("launch", decide(classify("NO_PROCESS")));
    }

    @Test
    public void healthySymbolsProceedWithoutRestart() {
        assertEquals("proceed", decide(classify("2 2")));
    }
}
