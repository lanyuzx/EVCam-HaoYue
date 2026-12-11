package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 补盲车速门槛必须保持在 30 km/h。
 *
 * <p>实车验证时为了在停车场原地拨转向灯触发补盲窗，临时把默认值改成 0，
 * 测完必须改回来——否则停车打转向灯也会弹补盲窗，与设计意图相反
 * （补盲只服务于「变道」，车速 ≥ 30 才算真正的变道场景）。
 *
 * <p>本测试锁住这个默认值，防止测试用的临时改动被带进正式包。
 */
public class BlindSpotSpeedGateTest {

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** 复刻补盲触发判定。 */
    static boolean shouldShow(int speedKmh, int minKmh) {
        return speedKmh >= minKmh;
    }

    @Test
    public void defaultThresholdIsThirty() throws Exception {
        String src = source("AppConfig.java");
        int i = src.indexOf("getBlindSpotMinSpeedKmh");
        assertTrue("找不到车速门槛读取", i > 0);
        // 取该方法内的默认值
        int end = src.indexOf("}", i);
        String body = src.substring(i, end);
        assertTrue("默认值必须恢复为 30，实际: " + body.trim(),
                body.contains("getInt(KEY_BLIND_SPOT_MIN_SPEED, 30)"));
    }

    @Test
    public void parkingDoesNotTriggerBlindSpot() {
        // 车速 0 低于门槛：不弹窗
        assertEquals(false, shouldShow(0, 30));
        assertEquals(false, shouldShow(29, 30));
    }

    @Test
    public void drivingTriggersBlindSpot() {
        assertEquals(true, shouldShow(30, 30));
        assertEquals(true, shouldShow(80, 30));
    }

    @Test
    public void tempZeroThresholdIsGone() throws Exception {
        String src = source("AppConfig.java");
        assertTrue("不应残留测试用的临时注释",
                !src.contains("临时测试值"));
    }
}
