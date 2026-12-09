package com.kooo.evcam;

import android.app.Dialog;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;

/**
 * 风险与免责声明弹框
 * 首次启动强制展示，点击「我已阅读并同意」后方可继续使用。
 * 六条条款文案与 hyauto.soutai.cloud 官网免责声明保持一致（2026-11-29 同步）。
 */
public class RiskDisclaimerDialogFragment extends DialogFragment {

    /** {编号, 标题, 正文, 附加警示(可为空)} */
    private static final String[][] ITEMS = {
        {"01", "非官方项目",
            "本记录仪软件、方案与相关文档均为独立开发，与吉利汽车、银河 OS、ECARX 及其关联公司无任何隶属、授权、合作或背书关系。它不是原厂配件，不享受官方质保或售后支持。页面提及的商标归其各自权利人所有，仅用于说明兼容性。",
            null},
        {"02", "风险自担",
            "刷入、安装、授权、参数设置及后续使用，存在造成车机卡顿、闪退、异常重启、数据丢失、系统异常或其他软硬件问题的可能。在适用法律允许的范围内，由此产生的一切问题与损失由使用者自行承担；项目作者及交流群不承担赔偿、维修、恢复或连带责任。请先评估风险，并备份重要数据。",
            null},
        {"03", "录像不保",
            "录像与推流受供电、存储介质、车机性能、温度、系统后台策略、网络与安装环境等因素影响，无法保证永不中断、不卡顿、不丢帧、不损坏或完整保存。视频仅可作为参考证据，不能替代原厂行车记录仪，也不能依赖它保全事故记录；事故责任请以交警、保险及司法机关认定为准。",
            "原厂摄像头并不是为 24 小时停车监控设计的。长时间连续录制、高温暴晒、供电波动或散热不良，会使摄像头与车机持续发热，增加过热、画面异常、噪点/坏点、传感器老化甚至硬件损坏的风险。建议避免高温下长时间录制，必要时降低画质/帧率或限制录制时段；由此造成的摄像头、车机或相关部件损坏，由使用者自行承担。"},
        {"04", "合法使用",
            "录制内容仅限个人合法的行车记录用途。严禁用于偷拍、窥探、侵犯他人隐私、商业秘密或其他违法用途，不得在法律法规禁止的区域或场景拍摄。因使用、传播或公开录像内容产生的一切法律责任与纠纷，由使用者自行承担。",
            null},
        {"05", "功能与更新",
            "项目按现状提供，不承诺任何功能必然可用、必然持续或适用于所有车型、年款与系统版本，也不承诺固定更新周期、永久维护或问题修复时限。作者可随时调整、暂停或停止更新，无需另行通知。",
            null},
        {"06", "下载即视为同意",
            "下载、安装、激活或使用本项目，即表示你已阅读、理解并自愿接受本页全部风险与免责条款。若不同意，请立即停止下载、安装和使用，并删除相关文件。",
            null},
    };

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Dialog dialog = new Dialog(requireContext());
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_risk_disclaimer);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams params = window.getAttributes();
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            params.width = Math.min(Math.round(metrics.widthPixels * 0.92f), dp(940));
            params.height = Math.round(metrics.heightPixels * 0.86f);
            window.setAttributes(params);
        }

        LinearLayout container = dialog.findViewById(R.id.disclaimer_items);
        for (String[] item : ITEMS) {
            container.addView(buildItemView(item));
        }

        Button agreeButton = dialog.findViewById(R.id.btn_agree_disclaimer);
        agreeButton.setOnClickListener(v -> dismiss());

        return dialog;
    }

    /** 构建单条条款卡片视图。 */
    private View buildItemView(String[] item) {
        android.content.Context ctx = requireContext();

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(8);
        card.setLayoutParams(cardParams);
        card.setBackgroundResource(R.drawable.disclaimer_card_background);
        card.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView title = new TextView(ctx);
        title.setText(item[0] + "  " + item[1]);
        title.setTextSize(16);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(ctx.getColor(R.color.text_primary));
        title.setAccessibilityHeading(true);
        card.addView(title);

        // 正文
        TextView text = new TextView(ctx);
        text.setText(item[2]);
        text.setTextSize(15);
        text.setLineSpacing(dp(3), 1f);
        text.setTextColor(ctx.getColor(R.color.disclaimer_body));
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        textParams.topMargin = dp(4);
        card.addView(text, textParams);

        // 附加警示（如第 03 条长时间录制警示）
        if (item[3] != null) {
            TextView warn = new TextView(ctx);
            warn.setText("⚠ " + item[3]);
            warn.setTextSize(14);
            warn.setLineSpacing(dp(3), 1f);
            warn.setTextColor(ctx.getColor(R.color.disclaimer_warning_text));
            warn.setBackgroundResource(R.drawable.disclaimer_warning_background);
            warn.setPadding(dp(10), dp(8), dp(10), dp(8));
            LinearLayout.LayoutParams warnParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            warnParams.topMargin = dp(8);
            card.addView(warn, warnParams);
        }

        return card;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
