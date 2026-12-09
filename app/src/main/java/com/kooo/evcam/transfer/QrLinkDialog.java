package com.kooo.evcam.transfer;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.R;

/**
 * 扫码链接对话框：用于「扫码看日志」「扫码看回放」等只展示一个入口 URL 的场景。
 * 启动 FileTransferServer，二维码直接指向指定路径（如 /logs、/videos）。
 * 与 QrTransferDialog（按选中文件分享）区分。
 */
public class QrLinkDialog extends Dialog {

    private static final String TAG = "QrLinkDialog";

    private ImageView qrImage;
    private ProgressBar qrLoading;
    private TextView statusText;
    private TextView urlText;

    private FileTransferServer server;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final String startPath;
    private int currentPort;

    /**
     * @param activity  宿主 Activity
     * @param startPath 二维码指向的路径（如 "/logs"、"/videos"）
     * @param title     弹框标题（如 "扫码看日志"）
     * @param subtitle  副标题提示
     */
    public QrLinkDialog(@NonNull Activity activity, @NonNull String startPath,
                        @NonNull String title, @NonNull String subtitle) {
        super(activity);
        this.startPath = startPath;

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCancelable(true);
        setCanceledOnTouchOutside(false);
        setContentView(R.layout.dialog_qr_link);

        TextView titleView = findViewById(R.id.qr_link_title);
        TextView subtitleView = findViewById(R.id.qr_link_subtitle);
        qrImage = findViewById(R.id.qr_link_image);
        qrLoading = findViewById(R.id.qr_link_loading);
        statusText = findViewById(R.id.qr_link_status);
        urlText = findViewById(R.id.qr_link_url);
        Button btnClose = findViewById(R.id.btn_qr_link_close);

        titleView.setText(title);
        subtitleView.setText(subtitle);

        // 弹框宽度：紧凑窗口，小屏设备按屏宽比例缩窄
        if (getWindow() != null) {
            float density = activity.getResources().getDisplayMetrics().density;
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int width = (int) Math.min(screenWidth * 0.62f, 408 * density);
            getWindow().setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT);
        }

        btnClose.setOnClickListener(v -> dismiss());
        setOnDismissListener(d -> stopServer());

        startServer();
    }

    private void startServer() {
        try {
            server = new FileTransferServer(getContext());
            server.setStartPath(startPath);
            server.setCallback(new FileTransferServer.TransferCallback() {
                @Override
                public void onServerStarted(String ipAddress, int port, String qrUrl) {
                    mainHandler.post(() -> {
                        if (!isShowing()) return;
                        currentPort = port;
                        qrLoading.setVisibility(View.GONE);
                        statusText.setText("服务已启动，等待扫码");
                        // 直接使用服务器检测到的局域网 IP 生成二维码
                        updateQrCode(ipAddress);
                    });
                }

                @Override
                public void onServerStopped() {
                }

                @Override
                public void onFileRequested(String fileName) {
                }

                @Override
                public void onFileTransferred(String fileName, boolean success) {
                }

                @Override
                public void onError(String error) {
                    mainHandler.post(() -> {
                        if (isShowing() && statusText != null) {
                            statusText.setText("出错: " + error);
                        }
                    });
                }
            });
            server.start();
        } catch (Exception e) {
            AppLog.e(TAG, "启动服务失败", e);
            qrLoading.setVisibility(View.GONE);
            statusText.setText("服务启动失败: " + e.getMessage());
        }
    }

    private void updateQrCode(String ip) {
        if (ip == null || server == null || !server.isRunning()) return;
        String qrUrl = "http://" + ip + ":" + currentPort + startPath;
        urlText.setText(qrUrl);

        int density = (int) (getContext().getResources().getDisplayMetrics().density * 180);
        Bitmap bitmap = QrCodeGenerator.generateQRCode(qrUrl, density, density);
        if (bitmap != null) {
            qrImage.setImageBitmap(bitmap);
            qrLoading.setVisibility(View.GONE);
        }
    }

    private void stopServer() {
        if (server != null) {
            try {
                server.stop();
            } catch (Exception e) {
                AppLog.e(TAG, "停止服务失败", e);
            }
            server = null;
        }
    }
}
