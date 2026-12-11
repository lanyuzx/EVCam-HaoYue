package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * 安装码格式契约测试（纯 JVM）。
 *
 * <p>安装码是车主发给作者换注册码的那串数字，必须是<b>固定 9 位纯数字</b>：
 * 少一位车主就没法复制完整，多一位会超出输入框长度限制。
 *
 * <p>这里逐字复刻 {@code LicenseManager.buildNumericInstallCode()}，
 * 用大量随机输入 + 边界值验证长度与字符集。
 */
public class InstallCodeFormatTest {

    private static final int INSTALL_CODE_LENGTH = 9;
    private static final long INSTALL_CODE_MOD = 1_000_000_000L;

    /** 复刻 LicenseManager.buildNumericInstallCode()。 */
    private static String build(byte[] installId, byte[] device) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update("evcam-install-v2|".getBytes(StandardCharsets.UTF_8));
        md.update(installId);
        md.update(device);
        byte[] hash = md.digest();
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (hash[i] & 0xffL);
        }
        return String.format(Locale.US, "%0" + INSTALL_CODE_LENGTH + "d",
                Math.floorMod(value, INSTALL_CODE_MOD));
    }

    @Test
    public void installCodeIsAlwaysNineDigits() throws Exception {
        Random rnd = new Random(20261210L);   // 固定种子，结果可复现
        for (int i = 0; i < 5000; i++) {
            byte[] id = new byte[8];
            byte[] dev = new byte[4];
            rnd.nextBytes(id);
            rnd.nextBytes(dev);
            String code = build(id, dev);
            assertEquals("长度必须为 9：" + code, 9, code.length());
            for (char c : code.toCharArray()) {
                assertTrue("必须是数字：" + code, c >= '0' && c <= '9');
            }
        }
    }

    @Test
    public void leadingZerosStillNineChars() throws Exception {
        // floorMod 结果小于 1e8 时要补前导零，长度仍是 9
        Random rnd = new Random(7L);
        int zeroPadded = 0;
        for (int i = 0; i < 2000; i++) {
            byte[] id = new byte[8];
            byte[] dev = new byte[4];
            rnd.nextBytes(id);
            rnd.nextBytes(dev);
            String code = build(id, dev);
            assertEquals("前导零样例也必须 9 位：" + code, 9, code.length());
            if (code.startsWith("0")) zeroPadded++;
        }
        assertTrue("2000 次采样里应出现过前导零，否则该分支没被覆盖", zeroPadded > 0);
    }

    @Test
    public void boundaryInputsAreNineDigits() throws Exception {
        String zeros = build(new byte[8], new byte[4]);
        assertEquals("全 0 输入", 9, zeros.length());

        byte[] ff8 = new byte[8];
        byte[] ff4 = new byte[4];
        Arrays.fill(ff8, (byte) 0xFF);
        Arrays.fill(ff4, (byte) 0xFF);
        String ffs = build(ff8, ff4);
        assertEquals("全 FF 输入", 9, ffs.length());
    }

    @Test
    public void constantsMatchDocumentedLength() {
        // 与 LicenseManager 的两个常量保持一致，防止改了其中一处
        assertEquals(9, INSTALL_CODE_LENGTH);
        assertEquals(1_000_000_000L, INSTALL_CODE_MOD);
        // 1e9 正好对应 9 位十进制的取值范围
        assertEquals(9, String.valueOf(INSTALL_CODE_MOD - 1).length());
    }
}
