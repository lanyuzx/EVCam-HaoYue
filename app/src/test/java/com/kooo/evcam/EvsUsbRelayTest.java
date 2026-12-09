package com.kooo.evcam;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class EvsUsbRelayTest {
    private static final String NAME = "20261130_195800_front.mp4";
    private static final byte[] ORIGINAL = {1, 2, 3};

    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void publishesCompleteFileAndRemovesSource() throws IOException {
        File source = writeSource();
        File usb = folder.newFolder("usb");
        EvsUsbRelay.transfer(source, usb, () -> true);
        assertArrayEquals(ORIGINAL, Files.readAllBytes(new File(usb, NAME).toPath()));
        assertFalse(source.exists());
        assertFalse(new File(usb, NAME + EvsUsbRelay.PART_SUFFIX).exists());
    }

    @Test
    public void volumeLostBeforePublishKeepsSource() throws IOException {
        File source = writeSource();
        File usb = folder.newFolder("usb");
        AtomicInteger checks = new AtomicInteger();
        assertThrows(IOException.class,
                () -> EvsUsbRelay.transfer(source, usb, () -> checks.incrementAndGet() == 1));
        assertTrue(source.exists());
        assertFalse(new File(usb, NAME).exists());
        assertFalse(new File(usb, NAME + EvsUsbRelay.PART_SUFFIX).exists());
    }

    @Test
    public void volumeLostAfterPublishKeepsSourceUntilRetry() throws IOException {
        File source = writeSource();
        File usb = folder.newFolder("usb");
        AtomicInteger checks = new AtomicInteger();
        assertThrows(IOException.class,
                () -> EvsUsbRelay.transfer(source, usb, () -> checks.incrementAndGet() < 3));
        assertTrue(source.exists());
        assertArrayEquals(ORIGINAL, Files.readAllBytes(new File(usb, NAME).toPath()));
        EvsUsbRelay.transfer(source, usb, () -> true);
        assertFalse(source.exists());
    }

    @Test
    public void retryChecksContentsBeforeRemovingSource() throws IOException {
        File source = writeSource();
        File usb = folder.newFolder("usb");
        File target = new File(usb, NAME);
        byte[] conflicting = {1, 2, 4};
        Files.write(target.toPath(), conflicting);
        assertThrows(FileAlreadyExistsException.class, () -> EvsUsbRelay.transfer(source, usb, () -> true));
        assertTrue(source.exists());
        assertArrayEquals(conflicting, Files.readAllBytes(target.toPath()));
        Files.write(target.toPath(), ORIGINAL);
        EvsUsbRelay.transfer(source, usb, () -> true);
        assertFalse(source.exists());
    }

    private File writeSource() throws IOException {
        File source = folder.newFile(NAME);
        Files.write(source.toPath(), ORIGINAL);
        return source;
    }

    @Test
    public void spaceRecoveryRemovesOnlyOldestEligibleGroup() throws IOException {
        File usb = folder.newFolder("usb");
        File protectedLane = writeFile(usb, "20261130_190000_left.mp4");
        File oldestFront = writeFile(usb, "20261130_190100_front.mp4");
        File oldestBack = writeFile(usb, "20261130_190100_back.mp4");
        File latest = writeFile(usb, NAME);
        File photo = writeFile(usb, "20261130_190100_front.jpg");
        File other = writeFile(usb, "personal.mp4");
        File partial = writeFile(usb, NAME + EvsUsbRelay.PART_SUFFIX);

        assertTrue(EvsUsbRelay.ensureSpace(usb, 4, Collections.singleton("20261130_190000"),
                () -> oldestFront.exists() || oldestBack.exists() ? 0 : 6, () -> true));
        assertFalse(oldestFront.exists());
        assertFalse(oldestBack.exists());
        assertTrue(protectedLane.exists());
        assertTrue(latest.exists());
        assertTrue(photo.exists());
        assertTrue(other.exists());
        assertTrue(partial.exists());
    }

    @Test
    public void insufficientReclaimableSpaceKeepsExistingRecording() throws IOException {
        File usb = folder.newFolder("usb");
        File existing = writeFile(usb, NAME);
        assertFalse(EvsUsbRelay.ensureSpace(usb, 5, Collections.emptySet(), () -> 1, () -> true));
        assertTrue(existing.exists());
        assertTrue(EvsUsbRelay.ensureSpace(usb, 5, Collections.emptySet(), () -> 5, () -> true));
        assertTrue(existing.exists());
    }

    private File writeFile(File directory, String name) throws IOException {
        return Files.write(new File(directory, name).toPath(), ORIGINAL).toFile();
    }
}
