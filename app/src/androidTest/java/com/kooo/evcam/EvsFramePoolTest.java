package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * 共享帧池引用计数：44 块上限，release 后必须能复用。
 */
@RunWith(AndroidJUnit4.class)
public class EvsFramePoolTest {

    @Test
    public void refCountAndReuse() {
        EvsFramePool pool = new EvsFramePool();
        EvsFrame first = pool.obtain(1280 * 800 * 2);
        assertNotNull(first);
        first.retain();          // 模拟录制队列
        first.release();         // 录制消费完
        first.release();         // 读线程消费完
        EvsFrame reused = pool.obtain(1280 * 800 * 2);
        assertSame(first, reused);
        reused.release();
    }

    @Test
    public void poolLimit() {
        EvsFramePool pool = new EvsFramePool();
        EvsFrame[] frames = new EvsFrame[40];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = pool.obtain(1024);
            assertNotNull("frame " + i, frames[i]);
            frames[i].retain(); // 全部被占用
        }
        assertNull(pool.obtain(1024));
        for (EvsFrame frame : frames) {
            frame.release();
            frame.release();
        }
        EvsFrame again = pool.obtain(1024);
        assertNotNull(again);
        again.release();
    }
}
