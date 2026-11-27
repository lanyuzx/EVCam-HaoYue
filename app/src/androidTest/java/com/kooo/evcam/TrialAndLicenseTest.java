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
    public void nineDigitMasterActivates() {
        Context c = context();
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
        LicenseManager.Result r = LicenseManager.activate(c, "132978465");
        assertTrue(r.message, r.ok);
        assertTrue(LicenseManager.isActivated(c));
        assertTrue(LicenseManager.describeLicense(c).contains("9 位注册码"));
        c.getSharedPreferences("license", Context.MODE_PRIVATE).edit().clear().commit();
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
}
