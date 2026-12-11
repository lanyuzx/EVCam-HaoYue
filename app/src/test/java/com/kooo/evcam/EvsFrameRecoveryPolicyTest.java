package com.kooo.evcam;

import org.junit.Test;
import static org.junit.Assert.*;

/** socket 活着但无帧不能永久阻止恢复；BUSY 绝不能抢相机。 */
public class EvsFrameRecoveryPolicyTest {
    @Test public void busyNeverRecovers() {
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(false, false, 1, 100000, 5000));
    }
    @Test public void freshFramesNeverRecover() {
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, true, 1, 100000, 5000));
    }
    @Test public void missingFrameGetsGracePeriod() {
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, false, 1000, 5999, 5000));
        assertTrue(EvsFrameRecoveryPolicy.shouldRecover(true, false, 1000, 6000, 5000));
    }
    @Test public void unsetOrBackwardsClockDoesNotRestart() {
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, false, 0, 100000, 5000));
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, false, 1000, 999, 5000));
    }

    @Test public void reverseExitReconnectWithoutFramesEventuallyRecovers() {
        // 进入倒车：无 hook 帧也不允许抢相机；退出后独立开始缺帧计时。
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(false, false, 1000, 30000, 8000));
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, false, 30000, 35000, 8000));
        assertTrue(EvsFrameRecoveryPolicy.shouldRecover(true, false, 30000, 38000, 8000));
        // 新帧到达或再次挂 R 挡，立即取消恢复许可。
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(true, true, 30000, 40000, 8000));
        assertFalse(EvsFrameRecoveryPolicy.shouldRecover(false, false, 30000, 40000, 8000));
    }
}
