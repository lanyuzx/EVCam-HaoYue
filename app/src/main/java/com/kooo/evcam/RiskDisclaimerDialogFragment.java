package com.kooo.evcam;

import android.app.Dialog;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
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

    private static final String TAG = "RiskDisclaimer";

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
            params.width = (int) (requireContext().getResources().getDisplayMetrics().widthPixels * 0.88);
            params.height = (int) (requireContext().getResources().getDisplayMetrics().heightPixels * 0.80);
            window.setAttributes(params);
        }

        LinearLayout container = dialog.findViewById(R.id.disclaimer_items);
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        for (String[] item : ITEMS) {
            container.addView(buildItemView(inflater, container, item));
        }

        Button agreeButton = dialog.findViewById(R.id.btn_agree_disclaimer);
        agreeButton.setOnClickListener(v -> dismiss());

        return dialog;
    }

    /** 构建单条条款卡片视图。 */
    private View buildItemView(LayoutInflater inflater, ViewGroup parent, String[] item) {
        android.content.Context ctx = requireContext();
        float dp = ctx.getResources().getDisplayMetrics().density;

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.topMargin = (int) (8 * dp);
        card.setLayoutParams(cardParams);
        int pad = (int) (12 * dp);
        card.setPadding(pad, pad, pad, pad);
        card.setBackgroundResource(R.drawable.camera_label_background_multiview);

        // 第一行：编号 + 标题
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView no = new TextView(ctx);
        no.setText(item[0]);
        no.setTextSize(13);
        no.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        no.setTextColor(0xFFEF6C00);
        header.addView(no);

        TextView title = new TextView(ctx);
        title.setText("  " + item[1]);
        title.setTextSize(15);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(ctx.getResources().getColor(R.color.text_primary, null));
        header.addView(title);

        // 正文
        TextView text = new TextView(ctx);
        text.setText(item[2]);
        text.setTextSize(13);
        text.setLineSpacing(0, 1.15f);
        text.setTextColor(ctx.getResources().getColor(R.color.text_secondary, null));
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        textParams.topMargin = (int) (4 * dp);
        card.addView(text, textParams);

        // 附加警示（如第 03 条长时间录制警示）
        if (item[3] != null) {
            TextView warn = new TextView(ctx);
            warn.setText("⚠ " + item[3]);
            warn.setTextSize(12);
            warn.setLineSpacing(0, 1.15f);
            warn.setTextColor(0xFFC62828);
            LinearLayout.LayoutParams warnParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            warnParams.topMargin = (int) (6 * dp);
            card.addView(warn, warnParams);
        }

        return card;
    }
}
