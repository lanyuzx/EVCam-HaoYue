package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Map;

/**
 * getprop 输出解析测试：按 key 解析，与行序无关，某条为空不导致整体错位。
 */
public class PropMapParseTest {

    @Test
    public void parsesAllKeys() {
        String out = "FP=ecarx/IHU518G/IHU518G:9/PQ/226:user/dev-keys\n"
                + "PR=ihu518g\n"
                + "DE=IHU518G\n"
                + "MO=Haoyue L\n";
        Map<String, String> m = CarProfileStore.parsePropMap(out);
        assertEquals("ecarx/IHU518G/IHU518G:9/PQ/226:user/dev-keys", m.get("FP"));
        assertEquals("ihu518g", m.get("PR"));
        assertEquals("IHU518G", m.get("DE"));
        assertEquals("Haoyue L", m.get("MO"));
    }

    @Test
    public void emptyValueIsOmitted() {
        // 某个属性为空时只缺这一项，其它项不会错位
        String out = "FP=abc\n"
                + "PR=\n"
                + "DE=DEV\n"
                + "MO=MODEL\n";
        Map<String, String> m = CarProfileStore.parsePropMap(out);
        assertEquals("abc", m.get("FP"));
        assertNull("空属性应缺失", m.get("PR"));
        assertEquals("DEV", m.get("DE"));
        assertEquals("MODEL", m.get("MO"));
    }

    @Test
    public void missingKeyDoesNotShiftOthers() {
        // getprop 对不存在的属性可能整行不输出
        String out = "FP=abc\n"
                + "DE=DEV\n"
                + "MO=MODEL\n";
        Map<String, String> m = CarProfileStore.parsePropMap(out);
        assertEquals("abc", m.get("FP"));
        assertNull(m.get("PR"));
        assertEquals("DEV", m.get("DE"));
        assertEquals("MODEL", m.get("MO"));
    }

    @Test
    public void failedCommandYieldsEmptyMap() {
        assertEquals(0, CarProfileStore.parsePropMap("(failed: java.io.IOException)").size());
        assertEquals(0, CarProfileStore.parsePropMap(null).size());
        assertEquals(0, CarProfileStore.parsePropMap("").size());
    }

    @Test
    public void handlesCrlf() {
        String out = "FP=abc\r\nPR=prod\r\n";
        Map<String, String> m = CarProfileStore.parsePropMap(out);
        assertEquals("abc", m.get("FP"));
        assertEquals("prod", m.get("PR"));
    }
}
