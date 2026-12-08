package com.kooo.evcam;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.widget.RemoteViews;

import com.kooo.evcam.service.PreviewCardService;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 桌面四路预览小部件。
 *
 * <p>Windows 不支持在世界面上更新视频；小部件只能用 RemoteViews 推送静态图，
 * 且系统限制更新频率。所以这里做的是：
 * <ul>
 *   <li>低频刷新四路缩略图（约 1.5 秒），让桌面能大致看到现场；</li>
 *   <li>点击整个小部件 → 拉起实时悬浮卡片，得到 10fps 的流畅预览。</li>
 * </ul>
 */
public class PreviewCardWidgetProvider extends AppWidgetProvider {

    private static final String TAG = "PreviewCardWidget";
    /** 小部件刷新间隔：降低位图尺寸和跳过未变帧后，可以做到接近源帧率。 */
    private static final long MIN_REFRESH_MS = 400;

    private static final AtomicBoolean sRegistered = new AtomicBoolean(false);
    private static long sLastRefreshAt;

    /** 最近一帧（由订阅回调更新，供 pushFrame 使用）。 */
    private static final Bitmap[] sLatest = new Bitmap[4];
    private static final long[] sFrameAt = new long[4];

    private static final EvsRawClient.Listener FRAME_LISTENER = new EvsRawClient.Listener() {
        @Override public void onFrame(int cameraId, Bitmap bitmap) {
            if (bitmap == null || cameraId < 0 || cameraId > 3) return;
            sLatest[cameraId] = bitmap;
            sFrameAt[cameraId] = android.os.SystemClock.uptimeMillis();
        }

        @Override public void onConnectionChanged(boolean connected) {
        }
    };

    @Override
    public void onEnabled(Context context) {
        super.onEnabled(context);
        AppLog.i(TAG, "小部件已添加");
        ensureSubscribed(context);
        triggerRefresh(context);
    }

    @Override
    public void onDisabled(Context context) {
        super.onDisabled(context);
        AppLog.i(TAG, "所有小部件已移除");
        stopRefreshLoop();
        if (sRegistered.compareAndSet(true, false)) {
            EvsRecordingService.setWidgetListener(null);
        }
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager mgr, int[] widgetIds) {
        super.onUpdate(context, mgr, widgetIds);
        ensureSubscribed(context);
        refreshAll(context);
    }

    /**
     * App 启动时调用：桌面上已有小部件就恢复订阅和刷新循环。
     *
     * <p>小部件的 onUpdate 只在添加或系统重启时触发；App 进程重启后
     * 静态监听会丢失，需要主动接上，否则小部件会停在旧画面上。
     */
    public static void onAppStarted(Context context) {
        if (!hasWidgets(context)) return;
        AppLog.i(TAG, "App 启动，恢复小部件订阅");
        ensureSubscribed(context);
        refreshAll(context);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager mgr,
                                          int widgetId, Bundle newOptions) {
        super.onAppWidgetOptionsChanged(context, mgr, widgetId, newOptions);
        refreshAll(context);
    }

    /** 定时刷新由系统 schedule 拉起；这里直接刷一帧。 */
    private void triggerRefresh(Context context) {
        if (!hasWidgets(context)) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sLastRefreshAt < MIN_REFRESH_MS) return;
        sLastRefreshAt = now;
        refreshAll(context);
    }

    /** 定时刷新：小部件不会自己更新，用一个后台线程按间隔推进。 */
    private static volatile Thread sRefreshThread;

    private static void startRefreshLoop(Context context) {
        // 线程可能已经自行退出（小部件被删后又加回来），这里要检查存活状态，
        // 不能只判断非空，否则会永远不再刷新。
        Thread existing = sRefreshThread;
        if (existing != null && existing.isAlive()) return;
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            AppLog.i(TAG, "小部件刷新循环启动");
            int rounds = 0;
            while (sRefreshThread != null) {
                try {
                    if (!hasWidgets(app)) {
                        AppLog.i(TAG, "没有小部件，刷新循环退出");
                        sRefreshThread = null;
                        break;
                    }
                    refreshAll(app);
                    rounds++;
                    if (rounds == 1 || rounds % 20 == 0) {
                        AppLog.d(TAG, "小部件刷新第 " + rounds + " 轮");
                    }
                    Thread.sleep(MIN_REFRESH_MS);
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable t2) {
                    try {
                        Thread.sleep(MIN_REFRESH_MS);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }, "PreviewWidgetRefresh");
        t.setDaemon(true);
        sRefreshThread = t;
        t.start();
    }

    private static void stopRefreshLoop() {
        sRefreshThread = null;
    }

    /** 订阅录制服务的预览帧（只需一次）。 */
    private static void ensureSubscribed(Context context) {
        if (!sRegistered.compareAndSet(false, true)) {
            startRefreshLoop(context);
            return;
        }
        try {
            EvsRecordingService.setWidgetListener(FRAME_LISTENER);
            EvsRecordingService.start(context);
            startRefreshLoop(context);
        } catch (Throwable t) {
            sRegistered.set(false);
            AppLog.w(TAG, "订阅预览失败: " + t);
        }
    }

    private static boolean hasWidgets(Context context) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            int[] ids = mgr.getAppWidgetIds(
                    new ComponentName(context, PreviewCardWidgetProvider.class));
            return ids != null && ids.length > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把四路最新帧推到所有小部件。 */
    public static void refreshAll(Context context) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            int[] ids = mgr.getAppWidgetIds(
                    new ComponentName(context, PreviewCardWidgetProvider.class));
            if (ids == null || ids.length == 0) return;
            for (int id : ids) {
                RemoteViews rv = buildViews(context, id);
                if (rv != null) mgr.updateAppWidget(id, rv);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "刷新小部件失败: " + t);
        }
    }

    private static RemoteViews buildViews(Context context, int widgetId) {
        RemoteViews rv = new RemoteViews(context.getPackageName(), R.layout.widget_preview_card);

        // 状态
        boolean connected = EvsRecordingService.isEvsConnected();
        rv.setTextViewText(R.id.widget_status,
                connected ? "23豪越L四眼卫士 · 录制中" : "23豪越L四眼卫士 · 预览中断");
        rv.setInt(R.id.widget_dot, "setBackgroundResource",
                connected ? R.drawable.bg_preview_card_dot : R.drawable.bg_preview_card_dot_off);

        // 四路缩略图：只推进 3 秒内的新帧，避免用很旧的画面误导。
        // 只用「有更新」的机位重新推位图，没变的保持上一次的，减少 Binder 传输。
        boolean anyFrame = false;
        for (int cam = 0; cam < 4; cam++) {
            Bitmap bmp = sLatest[cam];
            boolean fresh = bmp != null && !bmp.isRecycled()
                    && android.os.SystemClock.uptimeMillis() - sFrameAt[cam] < 3000;
            if (fresh) {
                anyFrame = true;
                // 同一帧已推送过就不重复推，这是主要的 Binder 开销来源。
                if (sPushedFrameAt[cam] == sFrameAt[cam]) continue;
                Bitmap scaled = scaleForWidget(cam, bmp);
                if (scaled != null) {
                    rv.setImageViewBitmap(imageIdFor(cam), scaled);
                    sPushedFrameAt[cam] = sFrameAt[cam];
                }
            }
        }
        if (!anyFrame) {
            rv.setTextViewText(R.id.widget_status,
                    connected ? "等待画面…" : "未连接采集端");
        }

        // 点击整个小部件：拉起实时悬浮卡片。
        // PendingIntent 缓存复用，避免每次刷新都重建。
        if (sClickIntent == null) {
            Intent open = new Intent(context, PreviewCardService.class);
            open.setAction(PreviewCardService.ACTION_SHOW);
            sClickIntent = PendingIntent.getService(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        rv.setOnClickPendingIntent(R.id.widget_dot, sClickIntent);
        rv.setOnClickPendingIntent(R.id.widget_status, sClickIntent);
        rv.setOnClickPendingIntent(R.id.widget_front, sClickIntent);
        rv.setOnClickPendingIntent(R.id.widget_left, sClickIntent);
        rv.setOnClickPendingIntent(R.id.widget_back, sClickIntent);
        rv.setOnClickPendingIntent(R.id.widget_right, sClickIntent);
        return rv;
    }

    /** 缓存的点击 PendingIntent，避免每次刷新都重建。 */
    private static volatile PendingIntent sClickIntent;
    /** 每路已推送到小部件的帧时间戳，用于跳过未变化的帧。 */
    private static final long[] sPushedFrameAt = new long[4];

    private static int imageIdFor(int cam) {
        switch (cam) {
            case 0: return R.id.widget_back;
            case 1: return R.id.widget_right;
            case 2: return R.id.widget_left;
            default: return R.id.widget_front;
        }
    }

    /**
     * 小部件格子通常只有 100~200dp，缩到 200px 宽足够清晰，
     * 同时把跨进程传输量降到原来的 1/4 左右。
     *
     * <p>复用固定尺寸的缓冲 Bitmap，避免每次刷新都 createScaledBitmap 分配新对象——
     * 2.5fps × 4 路下每秒会额外产生 10 个位图，GC 压力不小。
     */
    private static Bitmap scaleForWidget(int cam, Bitmap src) {
        try {
            int sw = src.getWidth(), sh = src.getHeight();
            if (sw <= 0 || sh <= 0) return null;
            int w = Math.min(WIDGET_BITMAP_MAX_W, sw);
            if (w == sw) return src;
            int h = Math.max(1, sh * w / sw);
            Bitmap dst = sScaled[cam];
            if (dst == null || dst.getWidth() != w || dst.getHeight() != h) {
                dst = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                sScaled[cam] = dst;
            }
            android.graphics.Canvas c = new android.graphics.Canvas(dst);
            c.drawBitmap(src, null,
                    new android.graphics.Rect(0, 0, w, h), null);
            return dst;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 每路复用的缩放缓冲。 */
    private static final Bitmap[] sScaled = new Bitmap[4];

    /** 推给小部件的单路位图最大宽度（px）。 */
    private static final int WIDGET_BITMAP_MAX_W = 200;
}
