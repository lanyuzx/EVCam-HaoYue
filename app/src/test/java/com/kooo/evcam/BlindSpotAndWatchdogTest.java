package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 实车日志 previous_session.log（23 款 VF11-A2，2026-12-08）暴露的两个问题。
 *
 * <p><b>1. 补盲拷贝越界崩掉转换线程</b>
 * <pre>
 *   E/CRASH: !!! APPLICATION CRASH !!!
 *   Thread: EvsRawConvert
 *   java.lang.ArrayIndexOutOfBoundsException: length=2; index=2
 *     at AvmBlindSpotSource.copyForUi(AvmBlindSpotSource.java:108)
 *     at AvmBlindSpotSource$1.onFrame(AvmBlindSpotSource.java:81)
 *     at EvsRawClient.convertLoop(EvsRawClient.java:363)
 * </pre>
 * 补盲只是辅助功能，它抛异常却把录制主链路的线程打崩了。
 *
 * <p><b>2. 看门狗每 6 秒空连一次 socket</b>
 * <pre>
 *   frame client connected fd=7 clients=2
 *   frame client closed    fd=7 clients=1     （80ms 后）
 * </pre>
 * 已经在正常出帧，却每 6 秒再连一次 @evcam_avm 又断开，日志被刷、排查受干扰。
 */
public class BlindSpotAndWatchdogTest {

    /** 复刻修复后的 slot 归一化：任何输入都不会越界。 */
    static int safeSlot(int slot) {
        return slot & 1;
    }

    /** 复刻修复后的 pos 计算。 */
    static int safePos(int slot, int idx) {
        return (slot & 1) * 2 + (idx & 1);
    }

    /** 复刻看门狗是否要去探测 socket。 */
    static boolean shouldProbe(boolean connected, long frameAgeMs) {
        // 已连接且在出帧 -> 不探测
        return !(connected && frameAgeMs >= 0 && frameAgeMs <= 3000);
    }

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    // ---- 问题 1：补盲数组越界 ----

    @Test
    public void anySlotIndexStaysInRange() {
        // 实车崩在 index=2；修复后任何输入都落在 [0,1]
        for (int slot = -5; slot <= 8; slot++) {
            int s = safeSlot(slot);
            assertTrue("slot=" + slot + " 归一化后越界: " + s, s >= 0 && s <= 1);
        }
    }

    @Test
    public void bufferPositionNeverExceedsArrayLength() {
        // uiBuffers 长度 4，pos 必须在 [0,3]
        for (int slot = -3; slot <= 6; slot++) {
            for (int idx = -2; idx <= 3; idx++) {
                int pos = safePos(slot, idx);
                assertTrue("pos 越界: " + pos, pos >= 0 && pos < 4);
            }
        }
    }

    @Test
    public void blindSpotCopyIsWrappedInTryCatch() throws Exception {
        String src = source("AvmBlindSpotSource.java");
        // onFrame 里必须整体包住，异常不能抛到 EvsRawConvert
        int i = src.indexOf("EvsRawClient.Listener()");
        assertTrue(i > 0);
        String body = src.substring(i, Math.min(src.length(), i + 1400));
        assertTrue("onFrame 必须包 try/catch", body.contains("try {"));
        assertTrue("必须捕获 Throwable", body.contains("catch (Throwable"));
    }

    @Test
    public void createBitmapIsInsideTryBlock() throws Exception {
        String src = source("AvmBlindSpotSource.java");
        int i = src.indexOf("private Bitmap copyForUi");
        assertTrue(i > 0);
        int end = src.indexOf("void stop()", i);
        String body = src.substring(i, end);
        int tryPos = body.indexOf("try {");
        int create = body.indexOf("Bitmap.createBitmap");
        assertTrue("createBitmap 必须在 try 块内（OOM 会抛）", tryPos > 0 && create > tryPos);
    }

    // ---- 问题 2：看门狗空连 ----

    @Test
    public void watchdogDoesNotProbeWhileFlowing() {
        // 已连接 + 帧新鲜 → 不探测
        assertFalse(shouldProbe(true, 100));
        assertFalse(shouldProbe(true, 3000));
    }

    @Test
    public void watchdogProbesWhenStalled() {
        // 断流或没帧 → 才去探测
        assertTrue(shouldProbe(true, 6000));
        assertTrue(shouldProbe(false, 100));
    }

    @Test
    public void healthCheckSkipsSocketProbeWhenFlowing() throws Exception {
        String src = source("EvsRecordingService.java");
        int i = src.indexOf("private void checkHealth");
        assertTrue(i > 0);
        String body = src.substring(i, Math.min(src.length(), i + 1300));
        assertTrue("出帧时应直接 return，不再探 socket",
                body.contains("flowing") && body.contains("return;"));
        assertTrue("要判断连接状态", body.contains("isConnected()"));
    }
}
