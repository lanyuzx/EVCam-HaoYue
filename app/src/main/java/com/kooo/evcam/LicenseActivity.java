package com.kooo.evcam;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 离线授权激活页。
 *
 * - 首次启动或未激活时由 MainActivity 拉起；
 * - 显示安装码，用户把安装码发给作者换取授权码；
 * - 激活成功后进入 MainActivity；
 * - 从侧边栏“授权激活”进入时（EXTRA_MANAGE）只展示状态，可重新输入授权码。
 */
public class LicenseActivity extends AppCompatActivity {
    private static final String TAG = "LicenseActivity";

    public static final String EXTRA_MANAGE = "manage";
    public static final String EXTRA_TRIAL_EXPIRED = "trial_expired";

    private TextView tvInstallCode;
    private TextView tvStatus;
    private TextView tvTitle;
    private TextView tvSubtitle;
    private TextView tvSwitchLong;
    private View trialExpiredPanel;
    private EditText etLicense;
    private Button btnActivate;
    private Button btnCopy;
    private Button btnPaste;
    private Button btnBack;

    private boolean manageMode = false;
    private boolean longMode = false;
    private boolean trialExpired = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLog.init(this);
        TrialManager.ensureStarted(this);

        manageMode = getIntent().getBooleanExtra(EXTRA_MANAGE, false);
        boolean activated = LicenseManager.isActivated(this);
        trialExpired = getIntent().getBooleanExtra(EXTRA_TRIAL_EXPIRED, false)
                || (!activated && TrialManager.isExpired(this));

        // 正常启动且已激活：不显示激活页，直接进主界面。
        if (!manageMode && activated) {
            openMain();
            return;
        }

        setContentView(R.layout.activity_license);

        tvTitle = findViewById(R.id.tv_license_title);
        tvSubtitle = findViewById(R.id.tv_license_subtitle);
        tvInstallCode = findViewById(R.id.tv_install_code);
        tvStatus = findViewById(R.id.tv_license_status);
        tvSwitchLong = findViewById(R.id.tv_switch_long);
        trialExpiredPanel = findViewById(R.id.trial_expired_panel);
        etLicense = findViewById(R.id.et_license);
        btnActivate = findViewById(R.id.btn_activate);
        btnCopy = findViewById(R.id.btn_copy_install_code);
        btnPaste = findViewById(R.id.btn_paste_license);
        btnBack = findViewById(R.id.btn_license_back);

        applyLicenseInputMode();
        tvSwitchLong.setOnClickListener(v -> {
            longMode = !longMode;
            applyLicenseInputMode();
        });

        String installCode = LicenseManager.getInstallCode(this);
        tvInstallCode.setText(installCode);

        if (trialExpired && !LicenseManager.isActivated(this)) {
            tvTitle.setText("试用期已届满");
            tvSubtitle.setText(TrialManager.TRIAL_LABEL + "试用期限已届满。本软件开发投入大量时间精力，诚邀您赞助支持，输入注册码激活使用。");
            if (trialExpiredPanel != null) trialExpiredPanel.setVisibility(View.VISIBLE);
        } else if (manageMode) {
            tvTitle.setText("授权管理");
            tvSubtitle.setText("覆盖安装不会失效；卸载或清除应用数据后需要重新激活。");
            if (trialExpiredPanel != null) trialExpiredPanel.setVisibility(View.GONE);
        } else {
            tvTitle.setText("应用激活");
            tvSubtitle.setText("把上方安装码发给作者获取 9 位注册码。");
            if (trialExpiredPanel != null) trialExpiredPanel.setVisibility(View.GONE);
        }

        refreshStatus();

        btnCopy.setOnClickListener(v -> copyInstallCode(installCode));
        btnPaste.setOnClickListener(v -> pasteLicense());
        btnActivate.setOnClickListener(v -> doActivate());
        if (btnBack != null) {
            btnBack.setOnClickListener(v -> goBack());
        }

        if (manageMode && LicenseManager.isActivated(this)) {
            btnActivate.setText("重新激活");
        }
    }

    private void refreshStatus() {
        boolean activated = LicenseManager.isActivated(this);
        if (activated) {
            tvStatus.setTextColor(Color.parseColor("#2E7D32"));
            tvStatus.setText("状态：已激活\n" + LicenseManager.describeLicense(this));
            etLicense.setHint(longMode ? "粘贴长授权码" : "输入 9 位数字注册码");
            if (trialExpiredPanel != null) trialExpiredPanel.setVisibility(View.GONE);
        } else if (trialExpired || TrialManager.isExpired(this)) {
            trialExpired = true;
            tvStatus.setTextColor(Color.parseColor("#C62828"));
            tvStatus.setText("状态：试用期已届满\n请输入 9 位注册码激活。");
            etLicense.setHint(longMode ? "粘贴长授权码" : "输入 9 位数字注册码");
            if (trialExpiredPanel != null) trialExpiredPanel.setVisibility(View.VISIBLE);
        } else {
            tvStatus.setTextColor(Color.parseColor("#EF6C00"));
            tvStatus.setText("状态：试用中\n" + TrialManager.describeRemaining(this));
            etLicense.setHint(longMode ? "粘贴长授权码" : "输入 9 位数字注册码");
        }
    }

    /** 9 位注册码用数字键盘；长码用多行文本框。 */
    private void applyLicenseInputMode() {
        if (etLicense == null) return;
        etLicense.setText("");
        etLicense.setSingleLine(!longMode);
        if (longMode) {
            etLicense.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            etLicense.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4096)});
            etLicense.setGravity(Gravity.TOP | Gravity.START);
            etLicense.setMinLines(3);
            etLicense.setMaxLines(8);
            etLicense.setTextSize(15);
            etLicense.setHint("在这里粘贴长授权码");
            if (tvSwitchLong != null) tvSwitchLong.setText("使用 9 位注册码");
        } else {
            etLicense.setInputType(InputType.TYPE_CLASS_NUMBER);
            etLicense.setFilters(new InputFilter[]{new InputFilter.LengthFilter(9)});
            etLicense.setGravity(Gravity.CENTER);
            etLicense.setMinLines(1);
            etLicense.setMaxLines(1);
            etLicense.setTextSize(26);
            etLicense.setHint("输入 9 位数字注册码");
            if (tvSwitchLong != null) tvSwitchLong.setText("使用长授权码（旧版）");
        }
    }

    private void copyInstallCode(String code) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("EVCam 安装码", code));
                Toast.makeText(this, "安装码已复制", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败，请手动长按选择", Toast.LENGTH_SHORT).show();
        }
    }

    private void pasteLicense() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || cm.getPrimaryClip() == null
                    || cm.getPrimaryClip().getItemCount() == 0) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
                return;
            }
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (TextUtils.isEmpty(text)) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
                return;
            }
            String value = text.toString().trim();
            // 短码模式下粘贴到长授权码时，自动切到长码模式。
            if (!longMode && value.length() > 9) {
                longMode = true;
                applyLicenseInputMode();
            }
            etLicense.setText(value);
            etLicense.setSelection(etLicense.getText().length());
        } catch (Throwable t) {
            Toast.makeText(this, "粘贴失败，请手动输入", Toast.LENGTH_SHORT).show();
        }
    }

    private void doActivate() {
        String input = etLicense.getText() == null ? "" : etLicense.getText().toString().trim();
        if (input.isEmpty()) {
            Toast.makeText(this, "请先输入授权码", Toast.LENGTH_SHORT).show();
            return;
        }
        LicenseManager.Result result = LicenseManager.activate(this, input);
        if (!result.ok) {
            Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
            tvStatus.setTextColor(Color.parseColor("#C62828"));
            tvStatus.setText("激活失败：" + result.message);
            return;
        }
        Toast.makeText(this, "激活成功", Toast.LENGTH_SHORT).show();
        refreshStatus();
        if (!manageMode) {
            openMain();
        } else {
            btnActivate.setText("重新激活");
        }
    }

    private void openMain() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        } catch (Throwable t) {
            AppLog.e(TAG, "openMain failed", t);
        }
        finish();
    }

    private void goBack() {
        if (manageMode) {
            finish();
            return;
        }
        // 未激活时不允许进入主界面，直接退到桌面。
        moveTaskToBack(true);
    }

    @Override
    public void onBackPressed() {
        goBack();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统设置/剪贴板返回后刷新状态。
        if (tvStatus != null) {
            refreshStatus();
        }
    }
}
