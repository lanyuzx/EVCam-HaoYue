package com.kooo.evcam;

import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.EOFException;
import java.net.SocketTimeoutException;

/**
 * 23 款 VF11-A2：读取注入 ecarx_avm 的 hook 回传的车辆状态。
 *
 * <p>hook 监听抽象 socket {@code @evcam_avm_state}，以 24 字节小端定长记录
 * 广播挡位与转向灯（来自 {@code AvmStateManger::onVehicleEventGear /
 * onVehicleEventTurnLight}，即原厂进程内解码后的信号，不依赖 gRPC 桥或
 * ecarxcar_service）：
 *
 * <pre>
 *   0  magic        uint32  'EVST' = 0x45565354
 *   4  version      uint32  1
 *   8  sequence     uint32  递增序号
 *  12  gear         uint32  原厂 Vehicle_Gear 原始字节（0x05 = P）
 *  16  indicators   uint32  Vehicle_TurnLight 原始字节
 *  20  uptime_ms    uint64  CLOCK_BOOTTIME
 * </pre>
 *
 * 连接保持到 hook 进程退出；hook 每 500ms 心跳一次，所以超过
 * {@link #READ_TIMEOUT_MS} 没有任何记录就视为断线重连。
 */
public class AvmStateClient {

    public static final String SOCKET = "evcam_avm_state";
    private static final String TAG = "AvmStateClient";
    /**
     * 记录长度：源码版本为 24 字节，车机上实际运行的 hook 版本发送 28 字节。
     * 两种都兼容，按 magic + 递增 sequence 自动识别，避免按错长度读导致反复重连。
     */
    private static final int RECORD_SIZE_V1 = 24;
    private static final int RECORD_SIZE_V2 = 28;
    private static final int MAGIC = 0x45565354;
    private static final int VERSION = 1;
    private static final long RETRY_DELAY_MS = 2000;
    private static final int READ_TIMEOUT_MS = 4000;

    /** 尚未收到有效记录（原厂信号还没推上来）。 */
    public static final int INDICATOR_UNKNOWN = -1;

    public interface Listener {
        /** 每次收到记录。gear / indicators 为原厂原始字节，未就绪时为 -1。 */
        void onAvmState(int gear, int indicators);

        default void onConnectionChanged(boolean connected) {}
    }

    private final Listener listener;
    private volatile boolean running;
    private volatile boolean connected;
    private volatile int lastGear = -1;
    private volatile int lastIndicators = INDICATOR_UNKNOWN;
    private volatile long lastRecordUptime;
    private Thread thread;
    private volatile android.net.LocalSocket socket;

    private int lastNotifiedGear = Integer.MIN_VALUE;
    private int lastNotifiedIndicators = Integer.MIN_VALUE;

    public AvmStateClient(Listener listener) {
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::connectLoop, "AvmStateClient");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        closeSocket();
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    public boolean isConnected() {
        return connected;
    }

    /** 最近一次收到记录的 uptimeMillis，0 表示从未收到。 */
    public long getLastRecordUptime() {
        return lastRecordUptime;
    }

    /** 连接后多久内没有新记录就视为断线（比 hook 的 500ms 心跳宽松得多）。 */
    private static final long STALE_MS = 3000;

    /**
     * 是否收到了有效的原厂信号。
     *
     * <p>注意：hook 连上后就会以 2Hz 心跳推送，即使原厂 AVM 还没把
     * {@code onVehicleEventGear / onVehicleEventTurnLight} 调起来，挡位和转向灯
     * 也仍是未知值。心跳只能证明通道活着，不能证明信号可用，因此这里要求
     * 通道新鲜 **且** 至少有一个字段脱离了未知态。
     */
    public boolean isSignalReady() {
        long now = SystemClock.uptimeMillis();
        if (lastRecordUptime == 0 || now - lastRecordUptime > STALE_MS) return false;
        return lastGear >= 0 || lastIndicators >= 0;
    }

    /** 通道是否新鲜（心跳仍在到达），用于区分“hook 没了”和“信号还没来”。 */
    public boolean isChannelFresh() {
        long now = SystemClock.uptimeMillis();
        return lastRecordUptime != 0 && now - lastRecordUptime <= STALE_MS;
    }

    /** 最近一次收到的挡位原始字节，-1 表示未知。 */
    public int getGear() {
        return lastGear;
    }

    /** 最近一次收到的转向灯原始字节，{@link #INDICATOR_UNKNOWN} 表示未知。 */
    public int getIndicators() {
        return lastIndicators;
    }

    /** 左转灯是否亮（原厂 Vehicle_TurnLight：0x01 左，0x03 双闪）。 */
    public boolean isLeftIndicatorOn() {
        int v = lastIndicators;
        return v == 0x01 || v == 0x03;
    }

    /** 右转灯是否亮（原厂 Vehicle_TurnLight：0x02 右，0x03 双闪）。 */
    public boolean isRightIndicatorOn() {
        int v = lastIndicators;
        return v == 0x02 || v == 0x03;
    }

    private void connectLoop() {
        AppLog.i(TAG, "connect loop start");
        while (running) {
            android.net.LocalSocket local = null;
            try {
                local = new android.net.LocalSocket();
                socket = local;
                if (!running) break;
                local.connect(new android.net.LocalSocketAddress(SOCKET,
                        android.net.LocalSocketAddress.Namespace.ABSTRACT));
                local.setSoTimeout(READ_TIMEOUT_MS);
                if (!running) break;
                setConnected(true);
                AppLog.i(TAG, "connected to @" + SOCKET);

                parseRecords(local);
            } catch (EOFException eof) {
                AppLog.w(TAG, "state socket closed by hook");
            } catch (SocketTimeoutException timeout) {
                if (running) AppLog.w(TAG, "state read timeout; reconnecting");
            } catch (Throwable t) {
                if (running) AppLog.w(TAG, "state read loop: " + t);
            } finally {
                closeSocket();
                setConnected(false);
            }
            if (!running) break;
            try {
                Thread.sleep(RETRY_DELAY_MS);
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    /**
     * 解析状态记录流。hook 版本不同，记录可能是 24 或 28 字节，
     * 因此按 magic 重新对齐，而不是假设固定长度（假设错长度会与下一记录错位并反复重连）。
     */
    private void parseRecords(android.net.LocalSocket local) throws java.io.IOException {
        java.io.InputStream in = local.getInputStream();
        byte[] buf = new byte[RECORD_SIZE_V2 * 8];
        int filled = 0;
        boolean lengthLogged = false;
        while (running) {
            // 至少需要 24 字节才能解析一条记录头。
            while (filled < RECORD_SIZE_V1) {
                int n = in.read(buf, filled, buf.length - filled);
                if (n < 0) throw new EOFException();
                filled += n;
            }
            if (readInt(buf, 0) != MAGIC) {
                // 错位：向后找最近的 magic 起点重新对齐。
                int shift = findMagic(buf, filled);
                if (shift <= 0) {
                    // 当前缓冲里没有 magic，丢掉除尾部 3 字节外的数据继续找。
                    int keep = Math.min(3, filled);
                    System.arraycopy(buf, filled - keep, buf, 0, keep);
                    filled = keep;
                    continue;
                }
                System.arraycopy(buf, shift, buf, 0, filled - shift);
                filled -= shift;
                AppLog.w(TAG, "state stream resync, skipped=" + shift);
                continue;
            }
            // 记录长度：先尽量把缓冲填到 28 字节，再看第 25~28 字节是否是下一条 magic。
            // 若对端是 24 字节记录，这 4 字节就是下条记录头；是 28 字节记录则是扩展字段。
            while (filled < RECORD_SIZE_V2) {
                int n = in.read(buf, filled, buf.length - filled);
                if (n < 0) {
                    if (filled >= RECORD_SIZE_V1) break;  // 流结束前的最后一条
                    throw new EOFException();
                }
                filled += n;
            }
            boolean nextAtRecordSizeV1 = filled >= RECORD_SIZE_V2
                    && readInt(buf, RECORD_SIZE_V1) == MAGIC;
            int used = nextAtRecordSizeV1 || filled < RECORD_SIZE_V2
                    ? RECORD_SIZE_V1 : RECORD_SIZE_V2;
            if (!lengthLogged) {
                lengthLogged = true;
                AppLog.i(TAG, "state record length=" + used);
            }
            int version = readInt(buf, 4);
            if (version != VERSION) {
                throw new java.io.IOException("bad state version " + version);
            }
            long uptime = readLong(buf, 20);
            int gear = readInt(buf, 12);
            int indicators = readInt(buf, 16);
            handleRecord(gear, indicators, uptime);

            System.arraycopy(buf, used, buf, 0, Math.max(0, filled - used));
            filled -= used;
        }
    }

    private static int findMagic(byte[] buf, int len) {
        for (int i = 1; i + 3 < len; i++) {
            if (readInt(buf, i) == MAGIC) return i;
        }
        return -1;
    }

    private void handleRecord(int gear, int indicators, long uptime) {
        lastRecordUptime = SystemClock.uptimeMillis();
        lastGear = gear;
        lastIndicators = indicators;
        // 只在变化时回调，避免 2Hz 心跳驱动 UI 重绘。
        if (gear == lastNotifiedGear && indicators == lastNotifiedIndicators) return;
        lastNotifiedGear = gear;
        lastNotifiedIndicators = indicators;
        Listener l = listener;
        if (l != null) {
            l.onAvmState(gear, indicators);
        }
    }

    private void setConnected(boolean value) {
        if (connected == value) return;
        connected = value;
        AppLog.i(TAG, "state connected=" + value);
        Listener l = listener;
        if (l != null) l.onConnectionChanged(value);
    }

    private void closeSocket() {
        android.net.LocalSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xff)
                | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16)
                | ((data[offset + 3] & 0xff) << 24);
    }

    private static long readLong(byte[] data, int offset) {
        long low = readInt(data, offset) & 0xffffffffL;
        long high = readInt(data, offset + 4) & 0xffffffffL;
        return low | (high << 32);
    }
}
