package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Method;

@RunWith(AndroidJUnit4.class)
public class TrialAndLicenseTest {

    private Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @Test
    public void trialStartsAndExpires() {
        Context c = context();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);
        TrialManager.clearForTest(c);
        TrialManager.ensureStarted(c);
        assertTrue(TrialManager.isStarted(c));
        assertFalse(TrialManager.isExpired(c));
        assertTrue(TrialManager.remainingMs(c) > 23L * 60 * 60 * 1000);

        trial.edit()
                .putLong("start_at", System.currentTimeMillis() - TrialManager.TRIAL_MS - 1000)
                .putLong("last_seen", System.currentTimeMillis())
                .commit();
        assertTrue(TrialManager.isExpired(c));
        TrialManager.clearForTest(c);
    }

    @Test
    public void trialSurvivesPrefsClear() {
        Context c = context();
        TrialManager.clearForTest(c);
        TrialManager.ensureStarted(c);
        long firstStart = TrialManager.getStartAt(c);

        // 模拟卸载：只清私有 prefs，保留外部 media 文件。
        c.getSharedPreferences("trial", Context.MODE_PRIVATE).edit().clear().commit();
        TrialManager.ensureStarted(c);
        long secondStart = TrialManager.getStartAt(c);
        assertTrue(Math.abs(firstStart - secondStart) < 2000);
        TrialManager.clearForTest(c);
    }

    @Test
    public void trialHighWaterPreventsClockRollback() {
        Context c = context();
        TrialManager.clearForTest(c);
        long now = System.currentTimeMillis();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);
        // 已使用 18 小时，正常还剩约 6 小时。
        trial.edit()
                .putLong("start_at", now - 18L * 60 * 60 * 1000)
                .putLong("last_seen", now - 18L * 60 * 60 * 1000)
                .commit();
        assertTrue(TrialManager.isActive(c));
        // 读取一次后 last_seen 必须推进到当前时间，而不是停在 18 小时前。
        assertTrue("last_seen 未推进: " + trial.getLong("last_seen", 0),
                trial.getLong("last_seen", 0) >= now - 2000);

        // 模拟“把系统时间调回 6 小时前”：高水位已经记录到未来 6 小时，
        // 应按高水位直接到期，不能重新拿回 24 小时。
        trial.edit().putLong("last_seen", now + 6L * 60 * 60 * 1000).commit();
        assertTrue(TrialManager.isExpired(c));
        assertEquals(0, TrialManager.remainingMs(c));
        TrialManager.clearForTest(c);
    }

    @Test
    public void fixedAndLegacyCodesRejected() {
        Context c = context();
        SharedPreferences license = c.getSharedPreferences("license", Context.MODE_PRIVATE);
        license.edit().clear().commit();

        // 2026-11-28 决策：固定通用码与旧 6 位码已全部移除，任何安装上都必须拒绝。
        assertFalse(LicenseManager.activate(c, "132978465").ok);
        assertFalse(LicenseManager.activate(c, "687465687").ok);
        assertFalse(LicenseManager.activate(c, "687465").ok);
        assertFalse(LicenseManager.isActivated(c));

        // 历史上用旧 6 位码激活过的设备：升级后 6 位码校验已删除，不再被认可。
        license.edit().putString("short_license", "687465").commit();
        assertFalse(LicenseManager.isActivated(c));

        license.edit().clear().commit();
    }

    @Test
    public void generatedNineDigitCodeActivates() throws Exception {
        Context c = context();
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();

        // 复刻 tools/license/keygen.py 的算法：按当前安装码生成 9 位注册码后应能激活。
        String installCode = LicenseManager.getInstallCode(c);
        String expected = computeShortCodeForKeygen(installCode);
        LicenseManager.Result r = LicenseManager.activate(c, expected);
        assertTrue(r.message, r.ok);
        assertTrue(LicenseManager.isActivated(c));
        assertTrue(LicenseManager.describeLicense(c).contains("9 位注册码"));

        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
    }

    /** 复刻 keygen.py：9 位注册码 = HMAC-SHA256(secret, "evcam-short-v1|安装码") 前 4 字节 % 1e9。 */
    private static String computeShortCodeForKeygen(String installCode) throws Exception {
        StringBuilder normalizedBuilder = new StringBuilder();
        for (char ch : installCode.toCharArray()) {
            if (ch >= '0' && ch <= '9') normalizedBuilder.append(ch);
        }
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(
                hexToBytes(BuildConfig.LEGACY_LICENSE_SECRET),
                "HmacSHA256"));
        byte[] out = mac.doFinal(("evcam-short-v1|" + normalizedBuilder)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long v = ((long) (out[0] & 0xff) << 24)
                | ((long) (out[1] & 0xff) << 16)
                | ((long) (out[2] & 0xff) << 8)
                | (long) (out[3] & 0xff);
        return String.format(java.util.Locale.US, "%09d", v % 1_000_000_000L);
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    | Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    @Test
    public void expiredTrialShowsRegistrationPanel() throws Exception {
        Context c = context();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);
        TrialManager.clearForTest(c);
        trial.edit()
                .putLong("start_at", System.currentTimeMillis() - TrialManager.TRIAL_MS - 1000)
                .putLong("last_seen", System.currentTimeMillis())
                .commit();
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();

        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        Intent intent = new Intent(c, LicenseActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(LicenseActivity.EXTRA_TRIAL_EXPIRED, true);
        Activity activity = inst.startActivitySync(intent);
        inst.waitForIdleSync();
        View panel = activity.findViewById(R.id.trial_expired_panel);
        assertEquals(View.VISIBLE, panel.getVisibility());
        TextView subtitle = activity.findViewById(R.id.tv_license_subtitle);
        assertTrue(subtitle.getText().toString().contains(TrialManager.TRIAL_LABEL + "试用期限已届满"));
        activity.finish();
        trial.edit().clear().commit();
    }

    @Test
    public void trialIsExactlyOneDay() {
        Context c = context();
        TrialManager.clearForTest(c);
        long now = System.currentTimeMillis();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);

        // 还差 10 秒到期：仍可用。
        trial.edit()
                .putLong("start_at", now - TrialManager.TRIAL_MS + 10_000)
                .putLong("last_seen", now)
                .commit();
        assertFalse(TrialManager.isExpired(c));
        assertTrue(TrialManager.remainingMs(c) <= 10_000);

        // 超过 10 秒：必须到期。
        trial.edit()
                .putLong("start_at", now - TrialManager.TRIAL_MS - 10_000)
                .putLong("last_seen", now)
                .commit();
        assertTrue(TrialManager.isExpired(c));
        assertEquals(0, TrialManager.remainingMs(c));
        TrialManager.clearForTest(c);
    }

    @Test
    public void codeForAnotherInstallCodeIsRejected() throws Exception {
        Context c = context();
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();

        // 用同一算法给“另一个安装码”生成一个格式完全正确的 9 位码。
        Method compute = LicenseManager.class
                .getDeclaredMethod("computeShortCode", String.class);
        compute.setAccessible(true);
        String foreignCode = (String) compute.invoke(null, "999999999");
        String realCode = LicenseManager.getInstallCode(c);
        assertFalse("测试安装码恰好等于伪造安装码，换一个值重跑",
                foreignCode.equals(realCode));

        LicenseManager.Result r = LicenseManager.activate(c, foreignCode);
        assertFalse("别的安装码的注册码不能激活本机: " + r.message, r.ok);
        assertFalse(LicenseManager.isActivated(c));

        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void generatedCodeForThisInstallActivates() throws Exception {
        Context c = context();
        SharedPreferences license = c.getSharedPreferences("license", Context.MODE_PRIVATE);
        license.edit().clear().commit();
        Method compute = LicenseManager.class
                .getDeclaredMethod("computeShortCode", String.class);
        compute.setAccessible(true);
        String code = (String) compute.invoke(null, LicenseManager.getInstallCode(c));
        assertTrue(LicenseManager.activate(c, code).ok);
        assertTrue(LicenseManager.isActivated(c));
        license.edit().clear().commit();
    }

    @Test
    public void licenseRecoveryIsBoundToDeviceAndLicense() throws Exception {
        Context c = context();
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
        String installCode = LicenseManager.getInstallCode(c);
        Method compute = LicenseManager.class.getDeclaredMethod("computeShortCode", String.class);
        compute.setAccessible(true);
        String code = (String) compute.invoke(null, installCode);
        String device = "device-A";
        String record = LicenseManager.createRecoveryRecord(device, installCode, code);
        assertEquals(installCode, LicenseManager.verifyRecoveryRecord(device, record)[0]);
        assertEquals(null, LicenseManager.verifyRecoveryRecord("device-B", record));
        assertEquals(null, LicenseManager.verifyRecoveryRecord(device,
                LicenseManager.createRecoveryRecord(device, installCode, "000000000")));
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
    }

    @Test
    public void clockRollbackMarksTrialExpired() {
        Context c = context();
        TrialManager.clearForTest(c);
        long now = System.currentTimeMillis();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);
        trial.edit()
                .putLong("start_at", now - 60 * 60 * 1000L)
                .putLong("last_seen", now + 60 * 60 * 1000L)
                .commit();
        assertTrue(TrialManager.isExpired(c));

        // 把时间“恢复”后，篡改标记仍然生效，不能重新开始试用。
        trial.edit().putLong("last_seen", now).commit();
        assertTrue(TrialManager.isExpired(c));
        TrialManager.clearForTest(c);
    }

    @Test
    public void usageCapExpiresTrialEvenIfClockFrozen() {
        Context c = context();
        TrialManager.clearForTest(c);
        long now = System.currentTimeMillis();
        SharedPreferences trial = c.getSharedPreferences("trial", Context.MODE_PRIVATE);
        trial.edit()
                .putLong("start_at", now)
                .putLong("last_seen", now)
                .putLong("used_ms", TrialManager.TRIAL_MS)
                .commit();
        assertTrue(TrialManager.isExpired(c));
        assertEquals(0, TrialManager.remainingMs(c));
        TrialManager.clearForTest(c);
    }

    @Test
    public void wrongCodesLockAfterFiveAttempts() throws Exception {
        Context c = context();
        SharedPreferences license = c.getSharedPreferences("license", Context.MODE_PRIVATE);
        license.edit().clear().commit();

        Method compute = LicenseManager.class
                .getDeclaredMethod("computeShortCode", String.class);
        compute.setAccessible(true);
        String real = (String) compute.invoke(null, LicenseManager.getInstallCode(c));
        String wrong = (real.charAt(0) == '0' ? '1' : '0') + real.substring(1);

        for (int i = 0; i < 5; i++) {
            assertFalse(LicenseManager.activate(c, wrong).ok);
        }
        // 第 6 次应被锁定，而不是继续校验。
        LicenseManager.Result locked = LicenseManager.activate(c, wrong);
        assertFalse(locked.ok);
        assertTrue("应提示等待: " + locked.message,
                locked.message.contains("秒后再试") || locked.message.contains("过多"));

        license.edit().clear().commit();
    }

    @Test
    public void tamperedStoredCodeIsRejected() throws Exception {
        Context c = context();
        SharedPreferences license = c.getSharedPreferences("license", Context.MODE_PRIVATE);
        Method compute = LicenseManager.class
                .getDeclaredMethod("computeShortCode", String.class);
        compute.setAccessible(true);
        String real = (String) compute.invoke(null, LicenseManager.getInstallCode(c));
        char first = real.charAt(0) == '0' ? '1' : '0';
        String tampered = first + real.substring(1);

        license.edit().clear().putString("short_license", tampered).commit();
        assertFalse(LicenseManager.isActivated(c));
        license.edit().clear().commit();
    }
}
