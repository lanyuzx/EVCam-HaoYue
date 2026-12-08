package com.kooo.evcam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * 桌面四路预览悬浮卡片。
 *
 * <p>在桌面上以悬浮窗形式实时显示四路画面，订阅录制服务已有的 AVM 预览帧，
 * 不额外打开采集通道，因此不影响录像和原车 360。
 *
 * <p>特点：
 * <ul>
 *   <li>2x2 四路预览，布局与主界面一致（左上前后、右上左、左下后、右下右）；</li>
 *   <li>可拖动，位置持久化；</li>
 *   <li>限频刷新（源约 10fps，UI 再快没有意义）；</li>
 *   <li>关闭按钮只隐藏卡片，不停止录像。</li>
 * </ul>
 */
public class PreviewCardFloatingWindow {

    private static final String TAG = "PreviewCard";

    /** 卡片与屏幕边缘的最小间距（dp）。 */
    private static final int EDGE_MARGIN_DP = 8;
    /** 单路刷新最小间隔：源约 10fps，85ms 略小于 100ms 避免抖动丢帧。 */
    private static final long FRAME_INTERVAL_MS = 85;

    private final Context context;
    private final WindowManager windowManager;
    private final AppConfig appConfig;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private View rootView;
    private WindowManager.LayoutParams params;
    private ImageView[] slotViews;
    private TextView statusView;
    private View statusDot;

    /** 每路待渲染的最新帧与上次渲染时间。 */
    private final Bitmap[] pending = new Bitmap[4];
    private final long[] lastDrawAt = new long[4];
    private final boolean[] scheduled = new boolean[4];

    private boolean attached;
    private Runnable onCloseListener;

    private final EvsRawClient.Listener frameListener = new EvsRawClient.Listener() {
        @Override public void onFrame(int cameraId, Bitmap bitmap) {
            if (bitmap == null || cameraId < 0 || cameraId > 3) return;
            // 只保留最新一帧，UI 忙时直接丢弃旧帧。
            pending[cameraId] = bitmap;
            scheduleDraw(cameraId);
        }

        @Override public void onConnectionChanged(boolean connected) {
            mainHandler.post(() -> updateStatus(connected));
        }
    };

    public PreviewCardFloatingWindow(Context context) {
        this.context = context.getApplicationContext();
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
        this.appConfig = new AppConfig(this.context);
    }

    /** 设置关闭回调（点右上角 ✕ 时调用，默认只隐藏）。 */
    public void setOnCloseListener(Runnable listener) {
        this.onCloseListener = listener;
    }

    public boolean isShowing() {
        return attached;
    }

    /**
     * 显示卡片。
     *
     * @return true 表示已显示（悬浮窗权限不足会返回 false）
     */
    public boolean show() {
        if (attached) return true;
        if (!WakeUpHelper.hasOverlayPermission(context)) {
            AppLog.w(TAG, "无悬浮窗权限，无法显示预览卡片");
            return false;
        }
        try {
            if (rootView == null) {
                rootView = LayoutInflater.from(context)
                        .inflate(R.layout.view_preview_card_floating, null);
                bindViews();
            }
            params = buildLayoutParams();
            windowManager.addView(rootView, params);
            attached = true;
            updateStatus(EvsRecordingService.isEvsConnected());
            // 订阅录制服务已有的预览帧，不新开采集通道。
            EvsRecordingService.setPreviewCardListener(frameListener);
            AppLog.i(TAG, "预览卡片已显示 " + params.width + "x" + params.height);
            return true;
        } catch (Throwable t) {
            AppLog.e(TAG, "显示预览卡片失败", t);
            attached = false;
            return false;
        }
    }

    /** 隐藏卡片并退订预览帧。 */
    public void hide() {
        EvsRecordingService.setPreviewCardListener(null);
        if (!attached || rootView == null) {
            attached = false;
            return;
        }
        try {
            windowManager.removeView(rootView);
        } catch (Throwable ignored) {
        }
        attached = false;
        AppLog.i(TAG, "预览卡片已隐藏");
    }

    private void bindViews() {
        slotViews = new ImageView[4];
        slotViews[0] = rootView.findViewById(R.id.preview_card_back);
        slotViews[1] = rootView.findViewById(R.id.preview_card_right);
        slotViews[2] = rootView.findViewById(R.id.preview_card_left);
        slotViews[3] = rootView.findViewById(R.id.preview_card_front);
        statusView = rootView.findViewById(R.id.preview_card_status);
        statusDot = rootView.findViewById(R.id.preview_card_dot);

        View close = rootView.findViewById(R.id.preview_card_close);
        if (close != null) {
            close.setOnClickListener(v -> {
                if (onCloseListener != null) onCloseListener.run();
                else hide();
            });
        }
        rootView.setOnTouchListener(new DragTouchListener());
    }

    /** 窗口阴影与圆角裁切（Android 9 支持阴影，低版本忽略）。 */
    private void applyWindowDecor(WindowManager.LayoutParams lp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 让窗口按轮廓投射阴影，视觉上像浮在桌面之上。
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        // 半透明背景 + 圆角自身由 drawable 提供；这里保证窗口本身不做黑色填充。
        lp.format = PixelFormat.TRANSLUCENT;
    }

    private WindowManager.LayoutParams buildLayoutParams() {
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        // 窗口化样式：占屏幕宽度 45%、高度 90%，四路格子比例最接近源画面。
        int width = (int) (screenW * 0.45f);
        int height = (int) (screenH * 0.90f);
        // 高度留边后宽度也收一收，避免超出屏幕。
        int maxH = screenH - dp(EDGE_MARGIN_DP * 2);
        int maxW = screenW - dp(EDGE_MARGIN_DP * 2);
        height = Math.min(height, maxH);
        width = Math.min(width, maxW);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width, height, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        // 桌面窗口化悬浮：不要求焦点，让下方应用（地图等）仍能正常操作。
        lp.setTitle("EVCamPreviewCard");
        applyWindowDecor(lp);

        // 恢复保存的位置；首次默认贴右侧，避免遮挡地图等主要内容。
        Integer savedX = appConfig.getPreviewCardX();
        Integer savedY = appConfig.getPreviewCardY();
        // 默认贴右边：地图、导航这类内容通常居中或偏左，卡片放右侧最不挡事。
        lp.x = savedX != null ? savedX : Math.max(0, screenW - width - dp(EDGE_MARGIN_DP));
        lp.y = savedY != null ? savedY : dp(EDGE_MARGIN_DP);
        // 保证不超出屏幕
        lp.x = Math.max(0, Math.min(lp.x, screenW - width));
        lp.y = Math.max(0, Math.min(lp.y, screenH - height));
        return lp;
    }

    private void scheduleDraw(int cameraId) {
        if (scheduled[cameraId]) return;
        long now = SystemClock.uptimeMillis();
        long wait = FRAME_INTERVAL_MS - (now - lastDrawAt[cameraId]);
        if (wait < 0) wait = 0;
        scheduled[cameraId] = true;
        mainHandler.postDelayed(() -> drawSlot(cameraId), wait);
    }

    private void drawSlot(int cameraId) {
        scheduled[cameraId] = false;
        ImageView view = slotViews != null ? slotViews[cameraId] : null;
        Bitmap bmp = pending[cameraId];
        if (view == null || bmp == null || bmp.isRecycled()) return;
        lastDrawAt[cameraId] = SystemClock.uptimeMillis();
        try {
            view.setImageBitmap(bmp);
        } catch (Throwable t) {
            AppLog.w(TAG, "渲染失败 cam=" + cameraId + ": " + t.getMessage());
        }
    }

    private void updateStatus(boolean connected) {
        if (statusView == null) return;
        // 标题栏显示应用名 + 状态，和地图小窗的标题栏一致。
        statusView.setText(connected ? "23豪越L四眼卫士 · 录制中" : "23豪越L四眼卫士 · 预览中断");
        if (statusDot != null) {
            statusDot.setBackgroundColor(connected ? 0xFFFF3B30 : 0xFF8E8E93);
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /** 拖动 + 松手保存位置。 */
    private final class DragTouchListener implements View.OnTouchListener {
        private int startX, startY;
        private float downX, downY;
        private boolean dragging;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = params.x;
                    startY = params.y;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    dragging = false;
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    int dx = (int) (event.getRawX() - downX);
                    int dy = (int) (event.getRawY() - downY);
                    if (!dragging && Math.abs(dx) < dp(6) && Math.abs(dy) < dp(6)) return false;
                    dragging = true;
                    int newX = startX + dx;
                    int newY = startY + dy;
                    android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
                    newX = Math.max(0, Math.min(newX, dm.widthPixels - params.width));
                    newY = Math.max(0, Math.min(newY, dm.heightPixels - params.height));
                    params.x = newX;
                    params.y = newY;
                    try {
                        if (attached && rootView != null) {
                            windowManager.updateViewLayout(rootView, params);
                        }
                    } catch (Throwable ignored) {
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        appConfig.setPreviewCardPosition(params.x, params.y);
                        dragging = false;
                        return true;
                    }
                    return false;
                default:
                    return false;
            }
        }
    }
}
