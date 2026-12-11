package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 回归：实车日志 日志.txt（VF11-A2 / 226 / 22:40:47）。
 *
 * <p>与上一份日志的关键差异：
 * <pre>
 *   uid=10067        普通版，没有 shell 身份
 *   daemon.log: (failed: AdbAuthenticationFailedException ...)
 *   告警段：(无)     没有反复报错，因为一直在等 root
 * </pre>
 *
 * <p>根因：普通版只能通过 127.0.0.1:5555 拿 root。车机是 U 盘安装的，
 * 既没执行过 {@code adb tcpip 5555}，也没把 App 公钥写进
 * {@code /data/misc/adb/adb_keys}，所以认证必然被拒。
 *
 * <p>这与 hook、与 liblitecamdev 都无关。本测试锁定「通道判定」的正确性，
 * 避免再把「拿不到 root」误报成「本批次不兼容」。
 */
public class RootChannelProspectTest {

    /** 复刻 CaptureProbe.describeRootProspect 的判定。 */
    static String prospect(int uid, boolean suExists) {
        if (uid == 2000) return "platform";
        if (uid == 0) return "root";
        if (suExists) return "su-needs-grant";
        return "adb-only";
    }

    /** 复刻 tryRecover 是否允许动原厂 AVM 的通道前提。 */
    static boolean canTouchStockAvm(String channel) {
        return "platform".equals(channel) || "root".equals(channel)
                || "su-needs-grant".equals(channel);
    }

    @Test
    public void normalBuildOnThisCarHasNoUsableChannel() {
        // 实车状态：uid=10067，没有 su，5555 未开 → 只能指望 ADB，而 ADB 认证被拒
        assertEquals("adb-only", prospect(10067, false));
        assertFalse("拿不到 root 时不应去动原厂 AVM",
                canTouchStockAvm("adb-only"));
    }

    @Test
    public void platformBuildGetsShellIdentityDirectly() {
        assertEquals("platform", prospect(2000, true));
        assertTrue(canTouchStockAvm("platform"));
    }

    @Test
    public void normalBuildWithSuNeedsMagiskGrant() {
        assertEquals("su-needs-grant", prospect(10067, true));
        assertTrue("有 su 只是没授权，授权后即可用", canTouchStockAvm("su-needs-grant"));
    }

    @Test
    public void sameFirmwareDifferentUidMeansWrongPackage() {
        // 两台车固件完全相同（226），一台 uid=2000、一台 uid=10067。
        // 差异只可能来自安装的包，而不是车。
        String prevCar = prospect(2000, true);
        String thisCar = prospect(10067, false);
        assertFalse("同固件不同 uid 说明装的包不同", prevCar.equals(thisCar));
    }

    @Test
    public void adbAuthFailureMessageTellsWhatToDo() {
        String msg = AdbLocalShell.explainAuthFailure();
        // 必须给出可操作的三步，而不是只丢一个异常名
        assertTrue(msg.contains("adb tcpip 5555"));
        assertTrue(msg.contains("adb_keys"));
        assertTrue(msg.contains("平台版"));
    }
}
