package com.kooo.evcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.kooo.evcam.camera.CameraManagerHolder;
import com.kooo.evcam.camera.MultiCameraManager;
import com.kooo.evcam.transfer.QrTransferDialog;

import java.io.File;
import java.util.Collections;

/**
 * 车机端摄像头诊断页面。
 *
 * 用户点“软件设置/系统 → 摄像头诊断”进入后：
 * 1. 自动扫描设备、权限、Camera2 ID、能力清单、当前运行状态；
 * 2. 可“逐个探测”每个摄像头 ID，确认到底哪个 ID 能打开；
 * 3. 报告自动保存到应用外部目录，并可分享/复制。
 */
public class CameraDiagnosticsActivity extends Activity {

    private static final String TAG = "CameraDiagActivity";

    private TextView statusView;
    private TextView reportView;
    private Button scanButton;
    private Button probeButton;
    private Button saveButton;
    private Button shareButton;
    private Button qrButton;
    private Button closeButton;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String currentReport = "";
    private File currentReportFile;
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_camera_diagnostics);

        statusView = findViewById(R.id.tv_diag_status);
        reportView = findViewById(R.id.tv_diag_report);
        scanButton = findViewById(R.id.btn_diag_scan);
        probeButton = findViewById(R.id.btn_diag_probe);
        saveButton = findViewById(R.id.btn_diag_save);
        shareButton = findViewById(R.id.btn_diag_share);
        qrButton = findViewById(R.id.btn_diag_qr);
        closeButton = findViewById(R.id.btn_diag_close);

        scanButton.setOnClickListener(v -> runScan());
        probeButton.setOnClickListener(v -> confirmProbe());
        saveButton.setOnClickListener(v -> saveCurrentReport(true));
        shareButton.setOnClickListener(v -> shareCurrentReport());
        qrButton.setOnClickListener(v -> showQrReport());
        closeButton.setOnClickListener(v -> finish());

        // 从桌面「摄像头诊断」图标直接进入时，包可能还没授予 CAMERA 权限。
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, 1001);
        }

        runScan();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1001) {
            // 授权结果直接反映到下一次报告里；这里再扫一次。
            runScan();
        }
    }

    private void runScan() {
        if (busy) {
            return;
        }
        busy = true;
        statusView.setText("正在扫描设备/Camera2/权限...");
        reportView.setText("");
        scanButton.setEnabled(false);

        new Thread(() -> {
            String report;
            File file = null;
            try {
                report = CameraDiagnostics.buildReport(getApplicationContext());
                CameraDiagnostics.logReportText(report);
                file = CameraDiagnostics.saveReport(getApplicationContext(), report);
            } catch (Exception e) {
                report = "生成诊断报告失败:\n" + android.util.Log.getStackTraceString(e);
            }
            final String finalReport = report;
            final File finalFile = file;
            mainHandler.post(() -> {
                currentReport = finalReport;
                currentReportFile = finalFile;
                reportView.setText(finalReport);
                statusView.setText(finalFile == null
                        ? "扫描完成（报告文件保存失败，可直接复制屏幕内容）"
                        : "扫描完成，已自动保存:\n" + finalFile.getAbsolutePath());
                busy = false;
                scanButton.setEnabled(true);
            });
        }, "CameraDiagScan").start();
    }

    private void confirmProbe() {
        if (busy) {
            return;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("逐个探测摄像头")
                .setMessage("会先关闭当前预览/录制，然后依次尝试打开每个 Camera2 ID（每个最多 3 秒），"
                        + "用来确认哪些 ID 在当前车上真正可用。\n\n探测完成后请退出并重新打开 App 以恢复预览。\n\n继续吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("开始探测", (d, w) -> runProbe())
                .show();
    }

    private void runProbe() {
        if (busy) {
            return;
        }
        busy = true;
        probeButton.setEnabled(false);
        scanButton.setEnabled(false);
        statusView.setText("正在关闭现有预览并逐个探测摄像头...");

        try {
            MultiCameraManager manager = CameraManagerHolder.getInstance().getCameraManager();
            if (manager != null) {
                manager.closeAllCameras();
            }
        } catch (Exception ignored) {
        }

        new Thread(() -> {
            // 给 CameraService 一点时间释放上一个 session。
            try {
                Thread.sleep(900);
            } catch (InterruptedException ignored) {
            }

            CameraDiagnostics.probeAll(getApplicationContext(), report -> {
                String combined = currentReport + "\n" + report;
                File file = CameraDiagnostics.saveReport(getApplicationContext(), combined);
                mainHandler.post(() -> {
                    currentReport = combined;
                    currentReportFile = file;
                    reportView.setText(combined);
                    statusView.setText("探测完成。请退出并重新打开 App 恢复预览。\n报告: "
                            + (file == null ? "保存失败" : file.getAbsolutePath()));
                    busy = false;
                    probeButton.setEnabled(true);
                    scanButton.setEnabled(true);
                });
            });
        }, "CameraDiagProbe").start();
    }

    private void saveCurrentReport(boolean toast) {
        if (currentReport == null || currentReport.isEmpty()) {
            if (toast) {
                Toast.makeText(this, "报告为空，请先扫描", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        currentReportFile = CameraDiagnostics.saveReport(getApplicationContext(), currentReport);
        if (toast) {
            String path = currentReportFile == null ? "保存失败" : currentReportFile.getAbsolutePath();
            Toast.makeText(this, "报告已保存:\n" + path, Toast.LENGTH_LONG).show();
            statusView.setText("报告已保存:\n" + path);
        }
    }

    private void shareCurrentReport() {
        if (currentReport == null || currentReport.isEmpty()) {
            Toast.makeText(this, "报告为空，请先扫描", Toast.LENGTH_SHORT).show();
            return;
        }
        saveCurrentReport(false);
        if (currentReportFile == null || !currentReportFile.exists()) {
            Toast.makeText(this, "报告保存失败，无法分享", Toast.LENGTH_SHORT).show();
            return;
        }

        try {
            Uri uri = FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", currentReportFile);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.putExtra(Intent.EXTRA_SUBJECT, "EVCam 摄像头诊断报告");
            intent.putExtra(Intent.EXTRA_TEXT,
                    "车型: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                            + "\n请把附件诊断报告发给开发者。");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "分享诊断报告"));
        } catch (Exception e) {
            Toast.makeText(this, "分享失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void showQrReport() {
        if (currentReport == null || currentReport.isEmpty()) {
            Toast.makeText(this, "报告为空，请先扫描", Toast.LENGTH_SHORT).show();
            return;
        }
        saveCurrentReport(false);
        if (currentReportFile == null || !currentReportFile.exists()) {
            Toast.makeText(this, "报告保存失败，无法生成二维码", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            QrTransferDialog dialog = new QrTransferDialog(this,
                    Collections.singletonList(currentReportFile), true);
            dialog.show();
        } catch (Exception e) {
            Toast.makeText(this, "二维码启动失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
