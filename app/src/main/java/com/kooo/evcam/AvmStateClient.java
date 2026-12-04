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
    private static final int RECORD_SIZE = 24;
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

                DataInputStream in = new DataInputStream(local.getInputStream());
                byte[] record = new byte[RECORD_SIZE];
                while (running) {
                    in.readFully(record);
                    int magic = readInt(record, 0);
                    if (magic != MAGIC) {
                        throw new java.io.IOException("bad state magic 0x"
                                + Integer.toHexString(magic));
                    }
                    int version = readInt(record, 4);
                    if (version != VERSION) {
                        throw new java.io.IOException("bad state version " + version);
                    }
                    long uptime = readLong(record, 20);
                    int gear = readInt(record, 12);
                    int indicators = readInt(record, 16);
                    handleRecord(gear, indicators, uptime);
                }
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
