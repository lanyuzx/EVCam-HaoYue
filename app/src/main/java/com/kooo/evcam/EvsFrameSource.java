package com.kooo.evcam;

import android.content.Context;
import android.os.SystemClock;

import java.util.Locale;

/**
 * 双链路帧源仲裁（单写者）。
 *
 * <pre>
 *   evs_camera_daemon --@evcam_evs------┐
 *                                      ├─▶ EvsFrameSource ─▶ EvsRecordingManager ─▶ 4×MediaCodec
 *   evsrenderengine   --@evcam_evs_hook─┘        (500ms 评估)
 * </pre>
 *
 * 规则（与《方案_360与EVCam共存》§12.5 一致）：
 * <pre>
 *   hookFresh                              -> hook
 *   else AvmGate == IDLE && daemonFresh    -> daemon
 *   else                                   -> none（录制器保持运行，丢帧不封段）
 * </pre>
 *
 * 关键约束：
 * - 两条链路常连，切源**只改 activeLink 标志**，不 stop 录制器、不重连 socket；
 * - 非活动链路的帧在 {@link #dispatch} 里直接丢弃（EvsRawClient 会统一 release）；
 * - 引擎空闲就持相机（M2）时 hook 始终有帧 → daemon 永不被选中；
 * - 引擎空闲不出帧（M1）时 idle 走 daemon，360 期间 hook 有帧 → 立即切 hook。
 */
public final class EvsFrameSource {

    private static final String TAG = "EvsFrameSource";

    public static final int LINK_NONE = -1;
    public static final int LINK_DAEMON = 0;
    public static final int LINK_HOOK = 1;

    /** 多久没帧算"不新鲜"。 */
    public static final long FRESH_MS = 1500;
    /** 仲裁评估周期。 */
    public static final long EVAL_INTERVAL_MS = 500;

    public interface Output {
        void onFrame(int cameraId, EvsFrame frame);
    }

    private final Context context;
    private final Object lock = new Object();

    private volatile EvsRawClient daemonClient;
    private volatile EvsRawClient hookClient;
    private volatile Output output;

    private volatile int activeLink = LINK_NONE;
    private volatile boolean gateIdle = true;
    private volatile boolean running = false;
    private Thread thread;

    private volatile int switchCount = 0;
    private volatile long lastSwitchAt = 0;
    private volatile int lastSwitchFrom = LINK_NONE;
    private volatile int lastSwitchTo = LINK_NONE;
    private volatile String lastSwitchReason = "";

    public EvsFrameSource(Context context) {
        this.context = context == null ? null : context.getApplicationContext();
    }

    // ---------------- 生命周期 ----------------

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::evalLoop, "EvsFrameSource");
        thread.setDaemon(true);
        thread.start();
        AppLog.i(TAG, "arbiter started");
    }

    public synchronized void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
        detachAll();
        activeLink = LINK_NONE;
        AppLog.i(TAG, "arbiter stopped");
    }

    private void evalLoop() {
        while (running) {
            try {
                Thread.sleep(EVAL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                break;
            }
            if (!running) break;
            try {
                evaluate(SystemClock.uptimeMillis());
            } catch (Throwable t) {
                AppLog.w(TAG, "evaluate failed: " + t.getMessage());
            }
        }
    }

    // ---------------- 链路注册 ----------------

    public void attachDaemon(EvsRawClient client) {
        attach(LINK_DAEMON, client);
    }

    public void attachHook(EvsRawClient client) {
        attach(LINK_HOOK, client);
    }

    private void attach(int link, EvsRawClient client) {
        EvsRawClient old;
        synchronized (lock) {
            if (link == LINK_DAEMON) {
                old = daemonClient;
                daemonClient = client;
            } else {
                old = hookClient;
                hookClient = client;
            }
        }
        if (old != null && old != client) old.setRawListener(null);
        if (client != null) {
            client.setRawListener((cam, frame) -> dispatch(link, cam, frame));
            AppLog.i(TAG, "link " + linkName(link) + " attached, socket="
                    + client.getSocketName());
        } else {
            AppLog.i(TAG, "link " + linkName(link) + " detached");
        }
    }

    public void detachDaemon(EvsRawClient client) {
        detach(LINK_DAEMON, client);
    }

    public void detachHook(EvsRawClient client) {
        detach(LINK_HOOK, client);
    }

    private void detach(int link, EvsRawClient client) {
        synchronized (lock) {
            if (link == LINK_DAEMON) {
                if (daemonClient == client) daemonClient = null;
            } else {
                if (hookClient == client) hookClient = null;
            }
        }
        if (client != null) client.setRawListener(null);
        if (activeLink == link) {
            // 主动摘链：立即失效，避免旧链路残留帧被当成新帧。
            activeLink = LINK_NONE;
        }
    }

    private void detachAll() {
        EvsRawClient d = daemonClient;
        EvsRawClient h = hookClient;
        daemonClient = null;
        hookClient = null;
        if (d != null) d.setRawListener(null);
        if (h != null) h.setRawListener(null);
    }

    // ---------------- 仲裁 ----------------

    /** Service 每 100ms 更新一次；避免仲裁线程自己重复做 AVM 检测。 */
    public void setGateIdle(boolean idle) {
        gateIdle = idle;
    }

    public void setOutput(Output next) {
        output = next;
    }

    public int evaluate(long now) {
        EvsRawClient h = hookClient;
        EvsRawClient d = daemonClient;
        boolean hookFresh = isFresh(h, now);
        boolean daemonFresh = isFresh(d, now);

        int next;
        String reason;
        if (hookFresh) {
            next = LINK_HOOK;
            reason = "hook-fresh";
        } else if (gateIdle && daemonFresh) {
            next = LINK_DAEMON;
            reason = "daemon-fresh";
        } else {
            next = LINK_NONE;
            reason = gateIdle ? "no-fresh-link" : "avm-active";
        }

        int prev = activeLink;
        if (next != prev) {
            activeLink = next;
            switchCount++;
            lastSwitchAt = now;
            lastSwitchFrom = prev;
            lastSwitchTo = next;
            lastSwitchReason = reason;
            AppLog.i(TAG, "source " + linkName(prev) + " -> " + linkName(next)
                    + " (" + reason + ") hookFresh=" + hookFresh
                    + " daemonFresh=" + daemonFresh
                    + " gate=" + (gateIdle ? "IDLE" : "BUSY"));
        }
        return next;
    }

    private void dispatch(int link, int cameraId, EvsFrame frame) {
        if (link != activeLink) return;
        Output o = output;
        if (o == null) return;
        o.onFrame(cameraId, frame);
    }

    private static boolean isFresh(EvsRawClient c, long now) {
        if (c == null || !c.isConnected()) return false;
        long last = c.getLastFrameUptime();
        return last > 0 && now - last <= FRESH_MS;
    }

    // ---------------- 状态查询 ----------------

    public int getActiveLink() {
        return activeLink;
    }

    public boolean isHookActive() {
        return activeLink == LINK_HOOK;
    }

    public boolean isDaemonActive() {
        return activeLink == LINK_DAEMON;
    }

    public boolean isHookFreshNow() {
        EvsRawClient h = hookClient;
        return isFresh(h, SystemClock.uptimeMillis());
    }

    public boolean isDaemonFreshNow() {
        EvsRawClient d = daemonClient;
        return isFresh(d, SystemClock.uptimeMillis());
    }

    public boolean hasHookLink() {
        return hookClient != null;
    }

    public boolean hasDaemonLink() {
        return daemonClient != null;
    }

    public EvsRawClient getHookClient() {
        return hookClient;
    }

    public EvsRawClient getDaemonClient() {
        return daemonClient;
    }

    public int getSwitchCount() {
        return switchCount;
    }

    public long getLastSwitchAt() {
        return lastSwitchAt;
    }

    public String getSwitchSummary() {
        return String.format(Locale.US, "active=%s switch=%d last=%s->%s(%s)",
                linkName(activeLink), switchCount,
                linkName(lastSwitchFrom), linkName(lastSwitchTo), lastSwitchReason);
    }

    public static String linkName(int link) {
        switch (link) {
            case LINK_DAEMON: return "daemon";
            case LINK_HOOK: return "hook";
            default: return "none";
        }
    }
}