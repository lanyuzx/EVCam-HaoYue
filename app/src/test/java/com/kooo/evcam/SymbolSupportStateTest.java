package com.kooo.evcam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 符号探测的状态判定（纯逻辑，不依赖车机）。
 *
 * <p>回归背景：早先 {@code probeSymbolSupport} 靠中文文案前缀判断状态，
 * 而「进程里没有 liblitecamdev.so」这条文案不以「不完整」开头，会被判成
 * UNKNOWN，于是 {@code tryRecover} 不拦截、继续重启原厂 AVM——
 * 对架构完全不同的批次就是无限重试。现在改成结构化返回。
 */
public class SymbolSupportStateTest {

    /** 复刻 runSymbolProbe 里「shell 输出 -> 状态」的判定。 */
    static AvmColdStartRecovery.SymbolSupport classify(String shellOutput) {
        if (shellOutput == null) {
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN,
                    "无法检测（root 命令无输出）");
        }
        String t = shellOutput.trim();
        if (t.contains("NO_PROCESS")) {
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN,
                    "原厂 AVM 没在跑，无法检测");
        }
        if (t.contains("NO_TARGET_LIB")) {
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING,
                    "进程里没有 liblitecamdev.so");
        }
        String[] parts = t.split(" ", 3);
        if (parts.length < 2) {
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN, "解析失败");
        }
        try {
            int hit = Integer.parseInt(parts[0].trim());
            int total = Integer.parseInt(parts[1].trim());
            if (hit == total) {
                return new AvmColdStartRecovery.SymbolSupport(
                        AvmColdStartRecovery.SymbolSupport.SymbolState.OK, "完整");
            }
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING, "不完整");
        } catch (NumberFormatException e) {
            return new AvmColdStartRecovery.SymbolSupport(
                    AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN, "解析失败");
        }
    }

    @Test
    public void fullSymbolsIsOk() {
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.OK,
                classify("2 2").state);
    }

    @Test
    public void partialSymbolsIsMissing() {
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING,
                classify("1 2 _ZN3Mtk15LiteCameraFrame12getImgBufferEv").state);
    }

    @Test
    public void noTargetLibraryIsMissingNotUnknown() {
        // 关键回归：这条以前被判成 UNKNOWN，导致无限重启
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.MISSING,
                classify("NO_TARGET_LIB").state);
    }

    @Test
    public void noProcessIsUnknownNotMissing() {
        // 进程没起是"暂时不知道"，不能当成不兼容拦下来
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN,
                classify("NO_PROCESS").state);
    }

    @Test
    public void emptyOutputIsUnknown() {
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN,
                classify(null).state);
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.UNKNOWN,
                classify("").state);
    }

    @Test
    public void zeroOfZeroIsOk() {
        // 边界：符号表为空时不应报不兼容
        assertEquals(AvmColdStartRecovery.SymbolSupport.SymbolState.OK,
                classify("0 0").state);
    }
}
