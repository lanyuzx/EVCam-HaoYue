package com.kooo.evcam;

import org.junit.Test;
import org.junit.Before;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assume.assumeFalse;

public class LicenseRecoveryTest {
    @Before
    public void needsLegacyBuildKey() {
        assumeFalse(BuildConfig.LEGACY_LICENSE_SECRET.isEmpty());
    }

    private static final String DEVICE = "com.kooo.evcam|1234|cert-a";
    private static final String INSTALL_CODE = "123456789";
    // Existing tools/license/keygen.py output for INSTALL_CODE.
    private static final String REGISTRATION_CODE = "350276169";

    @Test
    public void restoresExistingCodeOnSameDeviceAndSignature() {
        String record = LicenseManager.createRecoveryRecord(DEVICE, INSTALL_CODE, REGISTRATION_CODE);
        assertArrayEquals(new String[]{INSTALL_CODE, REGISTRATION_CODE},
                LicenseManager.verifyRecoveryRecord(DEVICE, record));
        assertNull(LicenseManager.verifyRecoveryRecord("com.kooo.evcam|5678|cert-a", record));
        assertNull(LicenseManager.verifyRecoveryRecord("com.kooo.evcam|1234|cert-b", record));
    }

    @Test
    public void rejectsTamperedAndTruncatedRecords() {
        String record = LicenseManager.createRecoveryRecord(DEVICE, INSTALL_CODE, REGISTRATION_CODE);
        assertNull(LicenseManager.verifyRecoveryRecord(DEVICE, record.replace(INSTALL_CODE, "123456780")));
        assertNull(LicenseManager.verifyRecoveryRecord(DEVICE, record.substring(0, record.length() - 1)));
    }
}
