package com.kooo.evcam;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * 开机后的“先打开原车 360，再使用 EVCam”流程。
 *
 * <p>车主要求的启动顺序是：安装模块 → 重启车机 → 先打开原厂 360 → 再打开 EVCam。
 * 本类把“先开一次原厂 360”自动化，实际动作只有两条原厂公开广播：
 * {@code com.ecarx.action.avm.open} 与 {@code com.ecarx.action.avm.close}。
 *
 * <p>明确不做的事：
 * <ul>
 *   <li>不调用 init stop/start，也不 kill 原厂 AVM —— 运行时重启 AVM 会破坏原厂
 *       取流管线，导致原车 360/倒车黑屏直到重启车机（2026-12-05 已三次复现）。</li>
 *   <li>已经连上采集端时什么都不做。</li>
 *   <li>每次开机最多执行一次，结果记录在 AppConfig 里。</li>
 * </ul>
 */
final class StockAvmPrimer {

    private static final String TAG = "StockAvmPrime";
    private static final String ACTION_OPEN = "com.ecarx.action.avm.open";
    private static final String ACTION_CLOSE = "com.ecarx.action.avm.close";
    /** 原厂 360 打开多久后关闭。够 AVM 完成一次显示，又不至于留在前台。 */
    private static final long OPEN_HOLD_MS = 5000;

    private StockAvmPrimer() {
    }

    /** 仅在应用的开机自启动且已激活时返回可执行任务。 */
    static Runnable create(final Context context, final AppConfig config) {
        return () -> {
            if (config.getStockAvmPrimeDoneUptime() > 0) {
                AppLog.i(TAG, "skip: already primed this boot");
                return;
            }
            if (EvsRecordingService.isEvsConnected()) {
                AppLog.i(TAG, "skip: capture already connected");
                return;
            }
            try {
                Thread.sleep(1500);
                if (EvsRecordingService.isEvsConnected()) return;
                AppLog.i(TAG, "open stock 360 for priming");
                context.sendBroadcast(new Intent(ACTION_OPEN));
                Thread.sleep(OPEN_HOLD_MS);
                AppLog.i(TAG, "close stock 360 after priming");
                context.sendBroadcast(new Intent(ACTION_CLOSE));
                config.setStockAvmPrimeDoneUptime(SystemClock.elapsedRealtime());
                AppLog.i(TAG, "prime finished, capture connected="
                        + EvsRecordingService.isEvsConnected());
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                AppLog.w(TAG, "prime failed: " + t.getMessage());
            }
        };
    }
}
