package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.junit.Test;

/**
 * 授权码算法与 keygen.py 的一致性测试。
 * 276169 是 tools/license/keygen.py 对安装码 123456789 的输出。
 */
public class LicenseCodeTest {

    @Test
    public void shortCodeMatchesKeygenOutput() {
        assertEquals("276169", LicenseManager.computeShortCode("123456789"));
    }

    @Test
    public void differentInstallCodeGetsDifferentShortCode() {
        assertNotEquals(LicenseManager.computeShortCode("123456789"),
                LicenseManager.computeShortCode("987654321"));
    }

    @Test
    public void removedMasterCodeIsNotUniversal() {
        assertNotEquals("687465", LicenseManager.computeShortCode("123456789"));
        assertNotEquals("687465", LicenseManager.computeShortCode("987654321"));
    }
}
