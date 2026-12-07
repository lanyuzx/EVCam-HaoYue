package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 停车恢复 probe 的解析回归测试（不依赖车机）。
 *
 * <p>probe 改为一条 root 命令取回全部字段，避免多次 su 进程的开销。
 * 这里用实车抓到的真实输出锁定解析行为。
 */
public class AvmProbeParseTest {

    /** 实车安全停车状态的输出（22:5x 抓取）。 */
    private static final String SAFE = ""
            + "===DUMP===\n"
            + "AVM isAVMShowIng: 0\n"
            + "AVM isCameraOpen: 0\n"
            + "AVM isFactoryMode: 0\n"
            + "===PID===\n"
            + "11255\n"
            + "===LOG===\n"
            + "1765100000.123  100  200 I ecarx_avm_state: VehId=Vehicle_Gear value=0x05\n"
            + "1765100000.123  100  200 I ecarx_avm_state: VehId=Vehicle_IPK_Speed value=0x00\n"
            + "1765100000.200  100  200 I ecarx_avm_state: isReverseState=0,isSoftAvmState=0\n"
            + "===PROP===\n"
            + "openstate=0\n"
            + "display=0\n";

    @Test
    public void parsesSafeParkedState() {
        AvmColdStartRecovery.Probe p =
                AvmColdStartRecovery.parseProbe(fixTimestamps(SAFE), 60);
        assertNotNull(p);
        assertTrue("should be safe to restart: " + p, p.safe());
        assertEquals("value=0x05", p.gear);
        assertEquals("value=0x00", p.speed);
    }

    /** 倒车中不允许重启。 */
    @Test
    public void rejectsReverse() {
        String out = SAFE.replace("isReverseState=0", "isReverseState=1");
        AvmColdStartRecovery.Probe p =
                AvmColdStartRecovery.parseProbe(fixTimestamps(out), 60);
        assertNotNull(p);
        assertFalse(p.safe());
    }

    /** 车速非零不允许重启。 */
    @Test
    public void rejectsMoving() {
        String out = SAFE.replace("Vehicle_IPK_Speed value=0x00",
                "Vehicle_IPK_Speed value=0x14");
        AvmColdStartRecovery.Probe p =
                AvmColdStartRecovery.parseProbe(fixTimestamps(out), 60);
        assertNotNull(p);
        assertFalse(p.safe());
    }

    /** 原厂 360 正在显示时不允许重启。 */
    @Test
    public void rejectsWhenAvmShown() {
        String out = SAFE.replace("AVM isAVMShowIng: 0", "AVM isAVMShowIng: 1");
        AvmColdStartRecovery.Probe p =
                AvmColdStartRecovery.parseProbe(fixTimestamps(out), 60);
        assertNotNull(p);
        assertFalse(p.safe());
    }

    /** 系统属性 ecarx.avm.display 非 0 时视为可见，同样不允许重启。 */
    @Test
    public void rejectsWhenDisplayPropNonZero() {
        String out = SAFE.replace("display=0", "display=1");
        AvmColdStartRecovery.Probe p =
                AvmColdStartRecovery.parseProbe(fixTimestamps(out), 60);
        assertNotNull(p);
        assertFalse(p.safe());
    }

    /** 缺 AVM isAVMShowIng 说明 dumpsys 失败，不能当作“安全”。 */
    @Test
    public void returnsNullWhenDumpMissing() {
        String out = SAFE.replace("AVM isAVMShowIng: 0\n", "");
        assertNull(AvmColdStartRecovery.parseProbe(fixTimestamps(out), 60));
    }

    /**
     * 把样例里的固定 epoch 秒换成当前时间，避免「15 秒窗口」把行判成过期。
     * 窗口规则本身由 now - ts > window 判定，这里保持行是新鲜的。
     */
    private static String fixTimestamps(String text) {
        long now = System.currentTimeMillis() / 1000L;
        return text.replace("1765100000", String.valueOf(now));
    }
}
