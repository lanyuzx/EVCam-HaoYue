package com.kooo.evcam;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * EVS 原始帧缓冲（读线程、录制、预览共享）。
 *
 * 引用计数：
 * - 读线程持有一份；
 * - EvsVideoRecorder 入队时 retain 一份；
 * - 预览待转换帧 retain 一份；
 * 全部 release 后归还 EvsFramePool，避免每帧再拷贝 2MB。
 */
final class EvsFrame {
    byte[] data;
    int size;
    int width;
    int height;
    int format;
    int stride;
    long timestampNs;

    private final AtomicInteger refs = new AtomicInteger(0);
    private final EvsFramePool pool;

    EvsFrame(int capacity, EvsFramePool pool) {
        this.data = new byte[capacity];
        this.pool = pool;
    }

    void prepare(int size, int width, int height, int format, int stride,
                 long timestampNs) {
        this.size = size;
        this.width = width;
        this.height = height;
        this.format = format;
        this.stride = stride;
        this.timestampNs = timestampNs;
        refs.set(1);
    }

    void retain() {
        refs.incrementAndGet();
    }

    void release() {
        int left = refs.decrementAndGet();
        if (left == 0) {
            pool.recycle(this);
        } else if (left < 0) {
            AppLog.w("EvsFrame", "release underflow, refs=" + left);
        }
    }
}
