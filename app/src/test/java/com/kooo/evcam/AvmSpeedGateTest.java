package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 转向灯补盲车速门槛的回归测试（不依赖车机）。
 *
 * <p>23 款原车 360 在低速自己弹出，补盲窗要和它错开：
 * 车速 &gt; 30 km/h 才弹补盲。
 */
public class AvmSpeedGateTest {

    /** 门槛判断：只有严格大于阈值才放行；阈值为 0 表示不限制；数据过期按未知处理。 */
    private static boolean shouldShow(int speedKmh, boolean speedKnown, int minKmh) {
        return shouldShow(speedKmh, speedKnown, minKmh, 0);
    }

    private static boolean shouldShow(int speedKmh, boolean speedKnown, int minKmh, long ageMs) {
        if (minKmh <= 0) return true;
        if (!speedKnown) return true;
        // 超过 5 秒没更新就当作未知
        if (ageMs > 5000) return true;
        return speedKmh > minKmh;
    }

    @Test
    public void lowerBoundShowsBlindSpot() {
        assertTrue(shouldShow(31, true, 30));
        assertTrue(shouldShow(80, true, 30));
    }

    @Test
    public void upperBoundDefersToStockAvm() {
        assertFalse(shouldShow(30, true, 30));
        assertFalse(shouldShow(20, true, 30));
        assertFalse(shouldShow(0, true, 30));
    }

    @Test
    public void unknownSpeedDoesNotBlock() {
        // 刚启动还没读到车速时不能整体失效。
        assertTrue(shouldShow(0, false, 30));
    }

    @Test
    public void staleSpeedDoesNotBlock() {
        // 日志断流后旧值过期，按未知放行。
        assertTrue(shouldShow(20, true, 30, 6000));
        assertFalse(shouldShow(20, true, 30, 1000));
    }

    @Test
    public void zeroThresholdDisablesGate() {
        assertTrue(shouldShow(0, true, 0));
        assertTrue(shouldShow(5, true, 0));
    }

    /** 实车行驶数据（00:52 抓取）：speed= 就是 km/h 整数。 */
    @Test
    public void parsesRealSpeedSamples() {
        assertEquals(59, extract("D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=59"));
        assertEquals(34, extract("D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=34"));
        assertEquals(30, extract("D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=30"));
        assertEquals(15, extract("D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=15"));
        assertEquals(0, extract("D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=0"));
    }

    /** 实车日志：D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=42 */
    @Test
    public void parsesRealSpeedLine() {
        String line = "D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=42";
        assertEquals(42, extract(line));
    }

    @Test
    public void parsesZeroSpeed() {
        String line = "D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=0";
        assertEquals(0, extract(line));
    }

    @Test
    public void rejectsUnrelatedLine() {
        String line = "D/ecarx_avm_state: AvmStateManger::recvVehicleCmd(231) value=0x00";
        assertEquals(-1, extract(line));
    }

    /** 只接受 0..300，异常值视为无效。 */
    @Test
    public void clampsInvalidSpeedValues() {
        assertEquals(-1, AvmTurnLightLogObserver.parseSpeed(""));
        assertEquals(-1, AvmTurnLightLogObserver.parseSpeed("x"));
        assertEquals(-1, AvmTurnLightLogObserver.parseSpeed("999"));
        assertEquals(120, AvmTurnLightLogObserver.parseSpeed("120"));
    }

    private static int extract(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("setEventIpkSpeed\\(\\d+\\)\\s+speed=(-?\\d+)").matcher(line);
        return m.find() ? AvmTurnLightLogObserver.parseSpeed(m.group(1)) : -1;
    }
}
