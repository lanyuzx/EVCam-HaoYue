package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 23 款补盲转向灯解析的纯逻辑回归测试（不依赖车机）。
 * 对应实车日志：avm_service_adatper 的 turnLight=0/1/2/3。
 */
public class AvmTurnLightParseTest {

    @Test
    public void parsesRealHeadUnitLine() {
        String line = "D/avm_service_adatper(  306): vehicle_boot_ga10.cpp(727):"
                + "paramVehicleTurnLight ===========-----------------"
                + "ecpData.src[0]=2,turnLight=2,mTurnningEnter = 0;";
        assertEquals(2, AvmTurnLightLogObserver.parseValue(extract(line)));
        assertTrue(line.contains("turnLight="));
    }

    @Test
    public void rightTurnValues() {
        assertEquals(2, AvmTurnLightLogObserver.parseValue("2"));
        assertEquals(1, AvmTurnLightLogObserver.parseValue("1"));
        assertEquals(3, AvmTurnLightLogObserver.parseValue("3"));
        assertEquals(0, AvmTurnLightLogObserver.parseValue("0"));
    }

    @Test
    public void rejectsInvalidValues() {
        assertEquals(-1, AvmTurnLightLogObserver.parseValue(""));
        assertEquals(-1, AvmTurnLightLogObserver.parseValue("x"));
        assertEquals(-1, AvmTurnLightLogObserver.parseValue("7"));
        assertEquals(-1, AvmTurnLightLogObserver.parseValue(null));
    }

    /** 模拟日志行中 turnLight=N 的提取，与观察者正则一致。 */
    private static String extract(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("turnLight=(\\d+)").matcher(line);
        return m.find() ? m.group(1) : "";
    }
}
