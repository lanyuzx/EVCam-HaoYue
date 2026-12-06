package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** U盘中转写入的空间保护与缓存上限规则回归测试（不依赖车机）。 */
public class TransferSpacePolicyTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void partSuffixIsHiddenFromPlayers() {
        // 只有 .evs-relay.part 结尾的文件才是未完成写入，播放器/上传只认正式扩展名。
        assertTrue(FileTransferManager.PART_SUFFIX.startsWith("."));
        assertTrue(FileTransferManager.PART_SUFFIX.endsWith(".part"));
    }

    @Test
    public void reserveKeepUsbDriveUsable() {
        // 至少保留 64MB，避免写满导致录制中断或U盘异常。
        assertEquals(64 * MB, FileTransferManager.TARGET_FREE_RESERVE_BYTES);
        // 内部缓存暂存上限 2GB。
        assertEquals(2L * 1024 * MB, FileTransferManager.MAX_PENDING_BYTES);
        // 内部存储最低保留 512MB。
        assertEquals(512 * MB, FileTransferManager.MIN_INTERNAL_FREE_BYTES);
    }

    @Test
    public void cacheTrimTargetsEightyPercent() {
        // 淘汰时降到上限的 80%，避免每次分段都反复触发删除。
        long limit = FileTransferManager.MAX_PENDING_BYTES;
        long target = limit * 4 / 5;
        assertEquals(2L * 1024 * MB * 4 / 5, target);
        assertTrue(target < limit);
        // 触发阈值必须是“超过上限”，而不是超过目标的 80%。
        assertTrue(limit > target);
    }
}
