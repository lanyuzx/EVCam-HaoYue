package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.regex.Pattern;

/**
 * 补盲日志内容过滤验证（不依赖 tag 名）。
 *
 * <p>适配不同批次的关键：不再依赖 logcat tag（{@code avm_service_adatper}），
 * 而是按行内容匹配。这里验证 -e 用的正则在真实日志行格式下成立。
 */
public class TurnLightContentFilterTest {

    /** 与 AvmTurnLightLogObserver.CONTENT_FILTER 一致。 */
    private static final Pattern CONTENT = Pattern.compile("turnLight=|setEventIpkSpeed");

    @Test
    public void matchesTurnLightLine() {
        String line = "D/avm_service_adatper(  306): vehicle_boot_ga10.cpp(727):"
                + "paramVehicleTurnLight ===========-----------------"
                + "ecpData.src[0]=2,turnLight=2,mTurnningEnter = 0;";
        assertTrue(CONTENT.matcher(line).find());
    }

    @Test
    public void matchesSpeedLine() {
        String line = "D/ecarx_avm_state( 1204): NormalAvmState::setEventIpkSpeed(31) speed=42";
        assertTrue(CONTENT.matcher(line).find());
    }

    @Test
    public void matchesLineWithDifferentTag() {
        // 关键：即使 tag 名字完全不同，只要内容在就能收到
        assertTrue(CONTENT.matcher("D/SomeOtherTag(99): turnLight=1").find());
        assertTrue(CONTENT.matcher("I/AnyName(1): setEventIpkSpeed(3) speed=0").find());
    }

    @Test
    public void doesNotMatchUnrelatedLines() {
        assertFalse(CONTENT.matcher("D/Foo(1): something else").find());
        assertFalse(CONTENT.matcher("D/Bar(2): speed=42 but no marker").find());
    }

    @Test
    public void extractsTurnLightValue() {
        String line = "D/avm_service_adatper(306): turnLight=3,foo";
        java.util.regex.Matcher m = Pattern.compile("turnLight=(\\d+)").matcher(line);
        assertTrue(m.find());
        assertEquals("3", m.group(1));
    }

    @Test
    public void extractsSpeedValue() {
        String line = "D/ecarx_avm_state(1204): NormalAvmState::setEventIpkSpeed(31) speed=42";
        java.util.regex.Matcher m = Pattern.compile(
                "setEventIpkSpeed\\(\\d+\\)\\s+speed=(-?\\d+)").matcher(line);
        assertTrue(m.find());
        assertEquals("42", m.group(1));
    }
}
