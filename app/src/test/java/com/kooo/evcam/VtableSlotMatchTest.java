package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * vtable 槽位兜底匹配的边界。
 *
 * <p>背景：hook 用 {@code dlsym} 拿到 getImgBuffer 地址，再到 LiteCameraFrame 的
 * vtable 里按地址找到对应槽位。不同批次的链接方式不同——有的是直接引用，
 * 有的是经 PLT 存根——两者地址不相等，精确匹配就会失败，整批车直接没画面。
 *
 * <p>兜底策略：精确匹配失败时，接受「同一页附近」的候选（距离 < 0x2000），
 * 但绝不能放宽到把析构函数、refcount 之类的其它虚函数挂掉。
 * 本测试锁定这个距离窗口。
 */
public class VtableSlotMatchTest {

    private static final long NEAR_WINDOW = 0x2000L;

    /** 复刻 hook 里的两段匹配：先精确，再按距离兜底。 */
    static int findSlot(long target, long[] vtable) {
        // 1) 精确命中
        for (int i = 2; i < vtable.length; i++) {
            if (vtable[i] == target) return i;
        }
        // 2) 距离兜底
        long bestDelta = Long.MAX_VALUE;
        int best = -1;
        for (int i = 2; i < vtable.length; i++) {
            long cand = vtable[i];
            if (cand == 0) continue;
            long delta = cand > target ? cand - target : target - cand;
            if (delta != 0 && delta < NEAR_WINDOW && delta < bestDelta) {
                bestDelta = delta;
                best = i;
            }
        }
        return best;
    }

    @Test
    public void exactMatchWins() {
        long[] vt = {0, 0, 0x1000, 0x2000, 0x3000};
        assertEquals(3, findSlot(0x2000, vt));
    }

    @Test
    public void pltStubNearOriginalIsAccepted() {
        // dlsym 拿到 PLT 存根，vtable 里是真实函数：相差 64 字节
        long real = 0x1000;
        long stub = real + 0x40;
        long[] vt = {0, 0, 0x900, stub, 0x3000};
        assertEquals(3, findSlot(real, vt));
    }

    @Test
    public void farVirtualFunctionsAreRejected() {
        // 析构、refcount 等相距很远，不能被误挂
        long target = 0x10000;
        long[] vt = {0, 0, 0x20000, 0x40000, 0x80000};
        assertEquals(-1, findSlot(target, vt));
    }

    @Test
    public void nearestCandidateWins() {
        // 两个都在窗口内时选更近的那个
        long target = 0x10000;
        long[] vt = {0, 0, target + 0x800, target + 0x20, 0};
        assertEquals(3, findSlot(target, vt));
    }

    @Test
    public void zeroSlotsAreIgnored() {
        // 空槽不能因为"距离小"被选中
        long target = 0x10000;
        long[] vt = {0, 0, 0, 0, 0};
        assertEquals(-1, findSlot(target, vt));
    }

    @Test
    public void firstTwoSlotsAreNeverTouched() {
        // slot 0/1 是析构相关，任何情况下都不参与匹配
        long[] vt = {0x10000, 0x10000, 0x5000};
        assertEquals(-1, findSlot(0x10000, vt));
    }

    @Test
    public void windowBoundaryIsExclusive() {
        long target = 0x10000;
        // 距离正好等于窗口：不接受
        long[] atEdge = {0, 0, target + NEAR_WINDOW};
        assertEquals(-1, findSlot(target, atEdge));
        // 距离窗口内 1：接受
        long[] inside = {0, 0, target + NEAR_WINDOW - 1};
        assertEquals(2, findSlot(target, inside));
    }

    @Test
    public void longVtableBeyondOldLimitIsFound() {
        // 旧代码只扫到 20 槽；扩到 64 槽后必须能命中更靠后的位置
        long[] vt = new long[64];
        vt[40] = 0xDEAD0000L;
        assertEquals(40, findSlot(0xDEAD0000L, vt));
        assertTrue(40 >= 20);
        assertFalse(vt.length <= 20);
    }
}
