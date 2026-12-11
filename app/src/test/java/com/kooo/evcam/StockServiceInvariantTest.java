package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * G-09：源级不变量。
 *
 * <p>行为测试只能覆盖"这一次没触发"，覆盖不了"以后有人把 destructive 分支写回来"。
 * 这里直接扫源码，把"停原厂服务"这条能力挡在 starter / 录制服务之外：
 * 只有 hook 接管（EvsHookShareController，需显式开关 + 空闲 10s）允许换引擎。
 */
public class StockServiceInvariantTest {

    private static final String[] FORBIDDEN = {
            "stop evsapp",
            "stop evsrenderengine",
            "killall evsapp evsrenderengine",
            "writeForceScript",
            "force_evs_daemon",
            "try force",
    };

    @Test
    public void captureStarter_neverStopsStockServices() throws IOException {
        String src = readSource("EvsCaptureStarter.java");
        for (String token : FORBIDDEN) {
            assertFalse("EvsCaptureStarter 不得包含破坏性命令: " + token,
                    src.contains(token));
        }
        assertTrue("force 兜底必须显式记录为已禁用",
                src.contains("force path disabled"));
    }

    @Test
    public void recordingService_neverStopsStockServices() throws IOException {
        String src = readSource("EvsRecordingService.java");
        for (String token : FORBIDDEN) {
            assertFalse("EvsRecordingService 不得包含破坏性命令: " + token,
                    src.contains(token));
        }
    }

    @Test
    public void hookTakeover_keepsItsOwnGates() throws IOException {
        String src = readSource("EvsHookShareController.java");
        // 换引擎是唯一允许停 stock 的地方，必须同时具备：空闲 10s 门控 + 恢复策略。
        assertTrue("接管前必须过 AvmGate.mayTouchEngine",
                src.contains("mayTouchEngine("));
        assertTrue("恢复必须走统一策略 EvsStockGuard.mayRestoreStock",
                src.contains("EvsStockGuard.mayRestoreStock("));
        assertTrue("被推迟的恢复必须有重试，不能永久搁置",
                src.contains("scheduleDeferredRestore"));
    }

    @Test
    public void hookRestore_isProcessWideAndRunsOnce() throws IOException {
        String src = readSource("EvsHookShareController.java");
        // 台架实测：服务重建会让每个旧 controller 各跑一次恢复脚本。
        // stock 服务是进程级唯一资源，恢复状态与重试线程必须 static。
        assertTrue("恢复状态必须是进程级 static",
                src.contains("private static volatile boolean needsRestore"));
        assertTrue("恢复重试线程必须是进程级 static",
                src.contains("private static volatile Thread restoreRetry"));
        assertTrue("恢复执行必须有进程级互斥",
                src.contains("private static final Object RESTORE_LOCK"));
        assertFalse("恢复状态不得退回实例级",
                src.contains("private volatile boolean needsRestore"));
        assertFalse("恢复重试线程不得退回实例级",
                src.contains("private volatile Thread restoreRetry"));
    }

    @Test
    public void daemonRestart_isSerialized() throws IOException {
        String src = readSource("EvsCaptureStarter.java");
        // watchdog 与 AVM 恢复是不同线程：必须共用一把锁，否则两个脚本互相
        // stop/start（实测 cp: Text file busy，刚起来的 daemon 会被打掉）。
        assertTrue("daemon 启停必须有进程级锁",
                src.contains("static final Object DAEMON_LOCK"));
        assertTrue("ensure 必须串行化",
                src.contains("synchronized (DAEMON_LOCK)"));
        assertTrue("restart 必须串行化",
                src.contains("private static Result restartDaemonLocked("));
        assertTrue("重复 restart 必须有去重窗口",
                src.contains("MIN_RESTART_INTERVAL_MS"));
        assertTrue("版本升级必须绕过去重",
                src.contains("restartDaemon(context, false)"));
    }

    @Test
    public void destroyDuringAvm_stillSchedulesRestore() throws IOException {
        String service = readSource("EvsRecordingService.java");
        String controller = readSource("EvsHookShareController.java");
        // 服务销毁时如果 360 还开着，不能只打日志就走人：必须挂推迟恢复。
        assertTrue("onDestroy 的 360 分支必须挂推迟恢复",
                service.contains("hs.deferRestore()"));
        assertTrue("controller 必须提供 deferRestore()",
                controller.contains("public void deferRestore()"));
    }

    @Test
    public void deferredRestore_usesPolicyAndIsInjectable() throws IOException {
        String src = readSource("EvsHookShareController.java");
        assertTrue("复查间隔必须走 EvsStockGuard 策略",
                src.contains("EvsStockGuard.restoreRetryIntervalMs("));
        assertTrue("复查次数必须走 EvsStockGuard 策略",
                src.contains("EvsStockGuard.restoreRetryMaxAttempts("));
        assertTrue("重试次数必须有统一预算判断",
                src.contains("EvsStockGuard.hasRestoreRetryBudget("));
        assertTrue("恢复失败必须可注入（台架故障注入）",
                src.contains("debug.evcam.restore_fail"));
        assertTrue("恢复失败必须继续重试，不能吞掉",
                src.contains("stock restore failed, will retry"));
    }

    @Test
    public void controlFailuresCannotClearRestoreState() throws IOException {
        String src = readSource("EvsHookShareController.java");
        assertTrue(src.contains("if (!result.ok) throw"));
        assertTrue(src.contains("restore not confirmed:"));
        assertTrue(src.indexOf("restore not confirmed:") < src.indexOf("needsRestore = false;"));
        assertTrue(src.contains("private static final Object lock"));
        assertTrue(src.contains("if (needsRestore) return false;"));
        assertTrue(src.contains("return !needsRestore;"));
    }

    @Test
    public void takeoverRequiresRootAndDurableMarker() throws IOException {
        String src = readSource("EvsHookShareController.java");
        int probe = src.indexOf("EvsCommandResult preflight");
        int marker = src.indexOf("markTakeover();", probe);
        int script = src.indexOf("writeStartScript(so)", probe);
        assertTrue(probe >= 0 && marker > probe && script > marker);
        assertTrue(src.contains("getprop init.svc.evsrenderengine"));
        assertTrue(src.contains("getprop init.svc.evsapp"));
    }

    // ==================== helpers ====================

    private static String readSource(String simpleName) throws IOException {
        File f = locate(simpleName);
        assertTrue("找不到源文件: " + simpleName + " (cwd="
                + new File(".").getAbsolutePath() + ")", f != null);
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static File locate(String simpleName) {
        // 单测 cwd 通常是 app/，但不同 Gradle/IDE 可能不同，向上找 6 层。
        File dir = new File(".").getAbsoluteFile();
        for (int i = 0; i < 6 && dir != null; i++) {
            File direct = new File(dir,
                    "app/src/main/java/com/kooo/evcam/" + simpleName);
            if (direct.isFile()) return direct;
            File module = new File(dir,
                    "src/main/java/com/kooo/evcam/" + simpleName);
            if (module.isFile()) return module;
            dir = dir.getParentFile();
        }
        return null;
    }
}
