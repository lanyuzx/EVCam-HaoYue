package com.kooo.evcam;

import java.util.concurrent.ArrayBlockingQueue;

/**
 * 固定上限的 EVS 帧池。
 *
 * 4 路 × (录制队列 6 + 预览 1 + 在读 1 + 编码中 1) 约 36 块；
 * 上限 40 块，单块 2MB，约 80MB，和原来的录制缓冲池相当。
 */
final class EvsFramePool {
    private static final String TAG = "EvsFramePool";
    private static final int MAX_FRAMES = 40;
    private static final int DEFAULT_FRAME_BYTES = 1280 * 800 * 2;

    private final ArrayBlockingQueue<EvsFrame> free =
            new ArrayBlockingQueue<>(MAX_FRAMES);
    private volatile int allocated = 0;
    private volatile long dropped = 0;
    private volatile long lastLogAt = 0;

    EvsFrame obtain(int size) {
        EvsFrame frame = free.poll();
        if (frame == null) {
            synchronized (this) {
                if (allocated >= MAX_FRAMES) {
                    dropped++;
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastLogAt > 10000) {
                        lastLogAt = now;
                        AppLog.w(TAG, "frame pool exhausted, dropped=" + dropped);
                    }
                    return null;
                }
                allocated++;
            }
            int cap = Math.max(size, DEFAULT_FRAME_BYTES);
            frame = new EvsFrame(cap, this);
        } else if (frame.data.length < size) {
            frame.data = new byte[size];
        }
        frame.prepare(size, 0, 0, 0, 0, 0);
        return frame;
    }

    void recycle(EvsFrame frame) {
        if (frame == null) return;
        if (!free.offer(frame)) {
            // 理论上不会满；满了就丢掉，避免死锁。
            synchronized (this) {
                if (allocated > 0) allocated--;
            }
        }
    }
}
