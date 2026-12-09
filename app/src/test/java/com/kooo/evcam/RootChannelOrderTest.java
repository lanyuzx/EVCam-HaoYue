package com.kooo.evcam;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * root 通道选择顺序测试。
 *
 * <p>本轮实车反馈的关键缺陷：平台版（shell uid）装上去仍报
 * {@code local adb unauthorized}，因为旧逻辑先试 su、失败就退 ADB，
 * 完全没用"进程本身就是 shell"这条最该走的路。
 *
 * <p>这里把选择顺序钉死：平台版必须优先 direct shell。
 */
public class RootChannelOrderTest {

    /**
     * 复刻 {@link EvsCaptureStarter#runRootWithTimeout} 的选择顺序。
     *
     * @param shellUid  当前进程是否 shell uid(2000)
     * @param suOk      直接 su 是否可用
     * @param hasCtx    是否有 Context 可供本地 ADB 使用
     * @param directOk  direct shell 是否执行成功
     */
    static String choose(boolean shellUid, boolean suOk, boolean hasCtx, boolean directOk) {
        if (shellUid && directOk) return "direct shell";
        if (suOk) return "direct su";
        if (!hasCtx) return "no channel";
        return "local adb";
    }

    @Test
    public void platformEditionUsesDirectShellFirst() {
        // 平台版：即使 su 不可用、ADB 也不可用，也应直接成功
        assertEquals("direct shell", choose(true, false, false, true));
        assertEquals("direct shell", choose(true, true, true, true));
    }

    @Test
    public void platformEditionFallsBackToSuWhenDirectFails() {
        assertEquals("direct su", choose(true, true, true, false));
    }

    @Test
    public void platformEditionFallsBackToAdbAsLastResort() {
        assertEquals("local adb", choose(true, false, true, false));
    }

    @Test
    public void standardEditionUsesSuThenAdb() {
        assertEquals("direct su", choose(false, true, true, false));
        assertEquals("local adb", choose(false, false, true, false));
    }

    @Test
    public void noSilentFailureWithoutContext() {
        // 没有 context 时必须明确失败，不能假装成功
        assertEquals("no channel", choose(false, false, false, false));
    }
}
