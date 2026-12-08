package com.kooo.evcam;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class EvsSegmentFileTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void publishesOnlyWhenFinalizedAndDoesNotOverwrite() throws IOException {
        File directory = folder.newFolder();
        String timestamp = "20261207_222500";
        File failed = StorageCleanupManager.reserveVideoFile(directory, timestamp, "left");
        assertNull(StorageCleanupManager.finishVideoFile(failed, false));
        assertTrue(failed.isFile());
        assertFalse(new File(directory, timestamp + "_left.mp4").exists());
        assertThrows(IOException.class,
                () -> StorageCleanupManager.reserveVideoFile(directory, timestamp, "left"));

        File temp = StorageCleanupManager.reserveVideoFile(directory, timestamp, "front");
        byte[] original = {1, 2, 3};
        Files.write(temp.toPath(), original);
        File published = StorageCleanupManager.finishVideoFile(temp, true);
        assertFalse(temp.exists());
        assertArrayEquals(original, Files.readAllBytes(published.toPath()));
        assertThrows(IOException.class,
                () -> StorageCleanupManager.reserveVideoFile(directory, timestamp, "front"));
    }

    @Test
    public void lateDestinationCollisionKeepsBothFiles() throws IOException {
        File directory = folder.newFolder();
        String timestamp = "20261207_222501";
        File temp = StorageCleanupManager.reserveVideoFile(directory, timestamp, "front");
        File existing = new File(directory, timestamp + "_front.mp4");
        byte[] original = {1, 2, 3};
        Files.write(existing.toPath(), original);
        assertNull(StorageCleanupManager.finishVideoFile(temp, true));
        assertTrue(temp.isFile());
        assertArrayEquals(original, Files.readAllBytes(existing.toPath()));
    }
}
