package com.kooo.evcam;

/** 恢复由帧进展决定，socket 存在不能永久掩盖无帧。 */
public final class EvsFrameRecoveryPolicy {
    private EvsFrameRecoveryPolicy() { }

    public static boolean shouldRecover(boolean idle, boolean fresh, long missingSince,
                                        long now, long graceMs) {
        return idle && !fresh && missingSince > 0 && now >= missingSince
                && now - missingSince >= graceMs;
    }
}
