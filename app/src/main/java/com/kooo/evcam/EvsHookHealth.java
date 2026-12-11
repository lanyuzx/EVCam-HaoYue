package com.kooo.evcam;

/**
 * 原厂引擎接管后的健康判定（纯函数，便于 JVM 单测锁死）。
 *
 * <p>实车 2026-12-11：{@code /proc/net/unix} 会同时列出监听端和每个已连接客户端，
 * 有客户端时 {@code grep -c '@evcam_evs_hook'} 是 2、3……而不是 1。
 * 旧代码要求等于 1，导致接管成功后仍被判 unhealthy，随后 deferred restore
 * 把刚接管的引擎杀掉。这里只要求 socket 计数 {@code > 0}。
 */
public final class EvsHookHealth {

    private EvsHookHealth() {
    }

    /**
     * @param engineCount {@code pidof evsrenderengine} 的进程数，必须恰好 1
     * @param appCount    {@code pidof evsapp} 的进程数，必须恰好 1
     * @param socketCount {@code grep -c '@evcam_evs_hook' /proc/net/unix} 的结果，
     *                    监听端 + 任意客户端都算，必须 &gt; 0
     */
    public static boolean isHealthy(int engineCount, int appCount, int socketCount) {
        return engineCount == 1 && appCount == 1 && socketCount > 0;
    }
}
