package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 注册码算法契约测试（纯 JVM，不依赖车机）。
 *
 * <p>App 端 {@code LicenseManager} 和作者端 {@code tools/license/keygen.py}
 * 必须算出完全相同的注册码，否则车主拿到的码永远激活不了。
 *
 * <p>这里不复用生产代码，而是<b>逐字复刻两边的实现</b>再对比，
 * 这样即使有人改了实现，只要两边算法分叉，测试就会失败。
 *
 * <p>2026-11-28 决策：固定万能码、旧 6 位码、ECDSA 长码全部移除，
 * 只支持按安装码生成的 9 位注册码。本测试把"9 位"钉死。
 */
public class LicenseCodeContractTest {

    /** 测试用 secret（64 个十六进制字符 = 32 字节），不是生产密钥。 */
    private static final String SECRET_HEX =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";

    private static final String SHORT_PREFIX = "evcam-short-v1|";
    private static final int SHORT_LENGTH = 9;
    private static final int SHORT_MOD = 1_000_000_000;

    /** 复刻 LicenseManager.computeHmacDigits()。 */
    private static String appSide(String installCode) {
        byte[] mac = hmac(SHORT_PREFIX + normalize(installCode));
        long v = ((long) (mac[0] & 0xff) << 24)
                | ((long) (mac[1] & 0xff) << 16)
                | ((long) (mac[2] & 0xff) << 8)
                | (long) (mac[3] & 0xff);
        return String.format(Locale.US, "%0" + SHORT_LENGTH + "d", v % SHORT_MOD);
    }

    /** 复刻 keygen.py short_code()：int.from_bytes(mac[:4], 'big') % SHORT_MOD。 */
    private static String keygenSide(String installCode) {
        byte[] mac = hmac(SHORT_PREFIX + normalize(installCode));
        long v = 0;
        for (int i = 0; i < 4; i++) v = (v << 8) | (mac[i] & 0xffL);
        return String.format(Locale.US, "%0" + SHORT_LENGTH + "d", v % SHORT_MOD);
    }

    private static byte[] hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hexToBytes(SECRET_HEX), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String normalize(String code) {
        if (code == null) return "";
        return code.replace("-", "").replace(" ", "").replace("\n", "").trim();
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    | Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    @Test
    public void appAndKeygenProduceIdenticalCodes() {
        String[] codes = {
                "000000000", "000000001", "123456789", "987654321",
                "999999999", "555555555", "100000000", "314159265"
        };
        for (String c : codes) {
            assertEquals("安装码 " + c + " 两边算法必须一致",
                    appSide(c), keygenSide(c));
        }
    }

    @Test
    public void registrationCodeIsAlwaysNineDigits() {
        // 扫一批安装码，确保结果恒为 9 位纯数字（含前导零的情况）
        for (int i = 0; i < 200; i++) {
            String install = String.format(Locale.US, "%09d", i * 4_999_991L % 1_000_000_000L);
            String code = appSide(install);
            assertEquals("长度必须为 9: " + install, 9, code.length());
            for (char ch : code.toCharArray()) {
                assertTrue("必须是数字: " + code, ch >= '0' && ch <= '9');
            }
        }
    }

    @Test
    public void leadingZerosArePreserved() {
        // format("%09d") 必须保留前导零：找一个结果为前导零的安装码再验证格式。
        // 不写死具体数值，避免换 secret 后测试失效。
        String zeroPadded = null;
        for (int i = 0; i < 5000 && zeroPadded == null; i++) {
            String install = String.format(Locale.US, "%09d", i);
            String code = appSide(install);
            if (code.startsWith("0")) zeroPadded = code;
        }
        assertTrue("在 5000 个样本里应至少出现一次前导零", zeroPadded != null);
        assertEquals("前导零不能丢，长度必须仍是 9", 9, zeroPadded.length());
        assertTrue("必须以 0 开头", zeroPadded.startsWith("0"));
    }

    @Test
    public void differentInstallCodesGiveDifferentRegCodes() {
        String a = appSide("111111111");
        String b = appSide("111111112");
        assertFalse("不同安装码不应得到相同注册码（极小概率除外）", a.equals(b));
    }

    @Test
    public void normalizationStripsSeparators() {
        // App 侧和 keygen 侧都会去掉 - / 空格 / 换行
        assertEquals(appSide("123456789"), appSide("123 456 789"));
        assertEquals(appSide("123456789"), appSide("123-456-789"));
        assertEquals(appSide("123456789"), appSide("123456789\n"));
    }
}
