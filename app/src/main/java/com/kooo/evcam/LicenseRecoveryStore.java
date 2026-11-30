package com.kooo.evcam;

import android.os.Environment;
import android.os.Process;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** Small, device-bound authorization record in local storage that can survive uninstall. */
public final class LicenseRecoveryStore {
    private static final String NAME = ".evcam-license-v1";
    private static final String TEMP_PREFIX = NAME + ".";
    private static final int MAX_BYTES = 256;

    private LicenseRecoveryStore() {}

    private static List<File> candidates() {
        List<File> files = new ArrayList<>(2);
        // Only the platform build shares the shell UID. No su or ADB is called here.
        if (Process.myUid() == 2000) files.add(new File("/data/local/tmp", NAME));
        if (Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())
                && !Environment.isExternalStorageRemovable()) {
            files.add(new File(Environment.getExternalStorageDirectory(), NAME));
        }
        return files;
    }

    static List<String> read() {
        List<String> records = new ArrayList<>(2);
        for (File file : candidates()) {
            try {
                String record = readRecord(file);
                if (record != null) records.add(record);
            } catch (IOException | SecurityException ignored) {
                // Storage access can differ between builds or before permission is granted.
            }
        }
        return records;
    }

    private static String readRecord(File file) throws IOException {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile()) return null;
        byte[] buffer = new byte[MAX_BYTES];
        try (FileInputStream in = new FileInputStream(file)) {
            int length = 0;
            while (length < buffer.length) {
                int count = in.read(buffer, length, buffer.length - length);
                if (count == -1) return new String(buffer, 0, length, StandardCharsets.US_ASCII);
                length += count;
            }
        }
        return null;
    }

    static boolean write(String record) {
        for (File file : candidates()) {
            try {
                if (record.equals(readRecord(file))) return true;
                File temporary = File.createTempFile(TEMP_PREFIX, ".tmp", file.getParentFile());
                try {
                    try (FileOutputStream out = new FileOutputStream(temporary)) {
                        out.write(record.getBytes(StandardCharsets.US_ASCII));
                        out.getFD().sync();
                    }
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary.toPath());
                }
                if (record.equals(readRecord(file))) return true;
            } catch (IOException | SecurityException ignored) {
                // Keep the private activation and try another local location.
            }
        }
        return false;
    }

    /** For QR file browsing/download, including canonical aliases to the same file. */
    public static boolean isRecoveryFile(File file) {
        if (isRecoveryName(file.getName())) return true;
        try {
            return isRecoveryName(file.getCanonicalFile().getName());
        } catch (IOException | SecurityException e) {
            return true;
        }
    }

    private static boolean isRecoveryName(String name) {
        return NAME.equalsIgnoreCase(name)
                || name.regionMatches(true, 0, TEMP_PREFIX, 0, TEMP_PREFIX.length());
    }
}
