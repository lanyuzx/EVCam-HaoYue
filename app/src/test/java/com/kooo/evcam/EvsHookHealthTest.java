package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 2026-12-11 实车回归：socket 计数不能要求恰好 1。
 *
 * <p>hook 引擎的抽象 socket 在 {@code /proc/net/unix} 里：
 * 只有监听端 = 1；有 1 个客户端 = 2；两个客户端 = 3。
 * 接管成功后客户端已连上，旧的 {@code "1".equals(socket)} 必然假失败，
 * 进而触发 deferred restore 杀掉刚接管的引擎。
 */
public class EvsHookHealthTest {

    @Test
    public void healthy_requiresOneEngineOneAppAndAnySocket() {
        assertTrue(EvsHookHealth.isHealthy(1, 1, 1));
        assertTrue("有客户端时 socket 计数是 2", EvsHookHealth.isHealthy(1, 1, 2));
        assertTrue("多个客户端/探测连接时是 3+", EvsHookHealth.isHealthy(1, 1, 3));
    }

    @Test
    public void unhealthy_whenEngineOrAppNotExactlyOne() {
        assertFalse(EvsHookHealth.isHealthy(0, 1, 1));
        assertFalse(EvsHookHealth.isHealthy(2, 1, 1));
        assertFalse(EvsHookHealth.isHealthy(1, 0, 1));
        assertFalse(EvsHookHealth.isHealthy(1, 2, 1));
    }

    @Test
    public void unhealthy_whenSocketMissing() {
        assertFalse("引擎/App 都在但 socket 没了，不能算接管成功",
                EvsHookHealth.isHealthy(1, 1, 0));
        assertFalse(EvsHookHealth.isHealthy(1, 1, -1));
    }
}
