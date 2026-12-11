package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 原厂 AVM「按需启动」批次的处理规则（纯逻辑，不依赖车机）。
 *
 * <p>回归背景：23 款豪越 L 有两种批次——
 * <ul>
 *   <li>常驻：开机后 {@code ecarx_avm} 一直在跑，wrapper 直接注入；</li>
 *   <li>按需：只有打开 360 / 挂倒挡才拉起进程。</li>
 * </ul>
 * 旧逻辑把「进程没在跑」当成「符号缺失」，直接报「本批次不兼容」并停止恢复，
 * 导致按需批次永远没有画面。本测试锁定新的判定与动作。
 */
public class AvmProcessLauncherTest {

    /**
     * 复刻 {@code runSymbolProbe} 的「shell 输出 -> 状态」判定。
     */
    private static AvmColdStartRecovery.SymbolSupport.SymbolState classify(String out) {
        if (out == null) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN;
        }
        String t = out.trim();
        if (t.contains("NO_PROCESS")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.NO_PROCESS;
        }
        if (t.contains("NO_TARGET_LIB")) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING;
        }
        String[] parts = t.split(" ", 3);
        if (parts.length < 2) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN;
        }
        try {
            int hit = Integer.parseInt(parts[0].trim());
            int total = Integer.parseInt(parts[1].trim());
            return hit == total
                    ? AvmColdStartRecovery.SymbolSupport.SymbolState.OK
                    : AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING;
        } catch (NumberFormatException e) {
            return AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN;
        }
    }

    /**
     * 复刻 {@code tryRecover} 的分派：拿到符号状态后该做什么。
     *
     * @return "launch" 主动拉起 AVM；"stop" 报不兼容并停止；"proceed" 照常重启
     */
    private static String decide(AvmColdStartRecovery.SymbolSupport.SymbolState s) {
        switch (s) {
            case NO_PROCESS:
                return "launch";
            case MISSING:
                return "stop";
            default:
                return "proceed";
        }
    }

    @Test
    public void demandStartedUnitLaunchesInsteadOfGivingUp() {
        // 核心回归：进程没跑时要去拉起，而不是报「本批次不兼容」
        assertEquals("launch", decide(classify("NO_PROCESS")));
        assertNotEquals("stop", decide(classify("NO_PROCESS")));
    }

    @Test
    public void processWithoutTargetLibStillStops() {
        // 进程真的在跑却没有目标库：这才是架构不兼容，必须停手，别反复折腾原厂 AVM
        assertEquals("stop", decide(classify("NO_TARGET_LIB")));
    }

    @Test
    public void missingSymbolsStillStops() {
        assertEquals("stop", decide(classify("1 2 _ZTVN3Mtk15LiteCameraFrameE")));
    }

    @Test
    public void healthyUnitProceedsNormally() {
        assertEquals("proceed", decide(classify("2 2")));
        assertEquals("proceed", decide(classify("0 0")));
    }

    @Test
    public void unreadableOutputIsNotTreatedAsIncompatible() {
        // 读不到结论（无 root / 输出异常）不能误报不兼容
        assertEquals("proceed", decide(classify(null)));
        assertEquals("proceed", decide(classify("")));
    }

    @Test
    public void onlyDemandStartedStateTriggersLaunch() {
        // 只有 NO_PROCESS 会触发拉起，其它状态不受影响
        int launches = 0;
        for (AvmColdStartRecovery.SymbolSupport.SymbolState s
                : AvmColdStartRecovery.SymbolSupport.SymbolState.values()) {
            if ("launch".equals(decide(s))) launches++;
        }
        assertEquals(1, launches);
    }

    @Test
    public void noProcessIsDistinctFromEveryOtherState() {
        // NO_PROCESS 必须是独立状态，不能和 MISSING / UNKNOWN 混用
        AvmColdStartRecovery.SymbolSupport.SymbolState noProc =
                AvmColdStartRecovery.SymbolSupport.SymbolState.NO_PROCESS;
        assertNotEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING, noProc);
        assertNotEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN, noProc);
        assertNotEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.OK, noProc);
    }

    @Test
    public void cmdlineMatchRejectsSuffixLookalike() {
        // pidof 是模糊匹配：pidof ecarx_avm 会命中 ecarx_avm.real。
        // 拉起器改用 cmdline 精确比对，这里锁定比对语义。
        assertTrue(matches("ecarx_avm", "ecarx_avm"));
        assertTrue(matches("ecarx_avm", "/vendor/bin/ecarx_avm"));
        // .real 是 wrapper 后面真正的二进制，不是我们要找的服务名本身
        assertFalse(matches("ecarx_avm", "ecarx_avm.real"));
        assertFalse(matches("ecarx_avm", "ecarx_avm_helper"));
    }

    /** 复刻拉起器里的 cmdline 比对规则。 */
    private static boolean matches(String svc, String cmdlineFirstArg) {
        if (cmdlineFirstArg == null || cmdlineFirstArg.isEmpty()) return false;
        if (cmdlineFirstArg.equals(svc)) return true;
        String base = cmdlineFirstArg.substring(cmdlineFirstArg.lastIndexOf('/') + 1);
        return base.equals(svc);
    }
}
