package com.kooo.evcam.service;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.AppConfig;
import com.kooo.evcam.EvsRecordingService;
import com.kooo.evcam.PreviewCardFloatingWindow;

/**
 * 桌面四路预览卡片服务。
 *
 * <p>独立于录制服务与普通悬浮按钮：卡片只是「多一个预览窗口」，
 * 订阅录制服务已有的 AVM 帧，不新开采集通道，因此不影响录像和原车 360。
 *
 * <p>开关状态保存在 {@link AppConfig#isPreviewCardEnabled()}，App 下次启动时自动恢复。
 */
public class PreviewCardService extends Service {

    private static final String TAG = "PreviewCardService";
    public static final String ACTION_SHOW = "com.kooo.evcam.preview_card.SHOW";
    public static final String ACTION_HIDE = "com.kooo.evcam.preview_card.HIDE";
    public static final String ACTION_TOGGLE = "com.kooo.evcam.preview_card.TOGGLE";

    private PreviewCardFloatingWindow card;
    private static volatile boolean sRunning;
    private boolean foregroundStarted;
    /** 前台服务通知 id，与录制服务的通知区分开。 */
    private static final int LEVEL_CARD_NOTIFICATION_ID = 13828;

    public static boolean isRunning() {
        return sRunning;
    }

    public static void toggle(Context context) {
        Intent i = new Intent(context, PreviewCardService.class);
        i.setAction(ACTION_TOGGLE);
        context.startService(i);
    }

    public static void show(Context context) {
        Intent i = new Intent(context, PreviewCardService.class);
        i.setAction(ACTION_SHOW);
        context.startService(i);
    }

    public static void hide(Context context) {
        Intent i = new Intent(context, PreviewCardService.class);
        i.setAction(ACTION_HIDE);
        context.startService(i);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        AppConfig config = new AppConfig(this);

        if (ACTION_HIDE.equals(action)) {
            hideCard();
            config.setPreviewCardEnabled(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE.equals(action)) {
            if (card != null && card.isShowing()) {
                hideCard();
                config.setPreviewCardEnabled(false);
                stopSelf();
                return START_NOT_STICKY;
            }
        }

        // SHOW / TOGGLE（当前未显示）/ 系统重启后恢复：都走显示流程。
        // 卡片要在任意界面常驻，必须以前台服务运行，否则切到后台会被系统回收。
        startForegroundWithNotification();
        showCard(config);
        config.setPreviewCardEnabled(true);
        // 被系统杀掉后重启：需要预览帧，确保录制服务在跑。
        EvsRecordingService.start(this);
        sRunning = true;
        return START_STICKY;
    }

    /** 前台服务通知：保持卡片在后台存活。 */
    private void startForegroundWithNotification() {
        if (foregroundStarted) return;
        String channelId = "preview_card_channel";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    channelId, "桌面预览卡片", android.app.NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        android.app.Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new android.app.Notification.Builder(this, channelId)
                : new android.app.Notification.Builder(this);
        b.setContentTitle("EVCam 桌面预览")
                .setContentText("四路预览卡片显示中")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true);
        try {
            startForeground(LEVEL_CARD_NOTIFICATION_ID, b.build());
            foregroundStarted = true;
        } catch (Throwable t) {
            AppLog.w(TAG, "startForeground failed: " + t);
        }
    }

    private void showCard(AppConfig config) {
        if (card == null) {
            card = new PreviewCardFloatingWindow(this);
            // 用户点 ✕ 视为关闭卡片，但不停止录像。
            card.setOnCloseListener(() -> {
                hideCard();
                new AppConfig(this).setPreviewCardEnabled(false);
                stopSelf();
            });
        }
        if (!card.show()) {
            AppLog.w(TAG, "预览卡片显示失败（可能没有悬浮窗权限）");
        }
    }

    private void hideCard() {
        if (card != null) card.hide();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        hideCard();
        card = null;
        sRunning = false;
        if (foregroundStarted) {
            try {
                stopForeground(true);
            } catch (Throwable ignored) {
            }
            foregroundStarted = false;
        }
        AppLog.i(TAG, "预览卡片服务已停止");
    }
}
