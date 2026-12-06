package com.kooo.evcam;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** EVS 成片本身就是待转存队列，重启后无需恢复内存任务。 */
public final class EvsUsbRelay {
    private static final String TAG = "EvsUsbRelay";
    private static final long GIB = 1L << 30;
    private static final long MAX_PENDING_BYTES = 2 * GIB;
    private static final long MIN_INTERNAL_FREE_BYTES = GIB;
    private static final long USB_FREE_RESERVE_BYTES = 64L * 1024 * 1024;
    private static final Pattern VIDEO_NAME = Pattern.compile("[0-9]{8}_[0-9]{6}_(front|back|left|right)\\.mp4");
    private static final int BUFFER_SIZE = 64 * 1024;
    // 服务快速重启时，旧 worker 可能还在等 U 盘返回；避免两个 worker 同写一份文件。
    private static final Object COPY_LOCK = new Object();
    static final String PART_SUFFIX = ".evs-relay.part";

    private final Context context;
    private final AppConfig config;
    private final ScheduledExecutorService worker;
    private String lastIssue;

    EvsUsbRelay(Context context) {
        this.context = context.getApplicationContext();
        this.config = new AppConfig(this.context);
        worker = Executors.newSingleThreadScheduledExecutor(task -> new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            task.run();
        }, TAG));
        worker.scheduleWithFixedDelay(this::processPending, 5, 5, TimeUnit.SECONDS);
    }

    void stop() {
        worker.shutdownNow();
    }

    public static File getPendingDirectory(Context context) {
        return new File(StorageHelper.getVideoDir(context, false), "UsbPending");
    }

    private void processPending() {
        synchronized (COPY_LOCK) {
            if (worker.isShutdown()) return;
            try {
                File pending = getPendingDirectory(context);
                File[] files = pending.listFiles(EvsUsbRelay::isRecording);
                if (files == null || files.length == 0) {
                    reportIssue(null);
                    return;
                }
                Arrays.sort(files, Comparator.comparing(File::getName));
                String issue = null;
                if (config.isUsingExternalSdCard()) {
                    File target = getMountedVideoDirectory();
                    if (target == null) {
                        issue = StorageHelper.describeExternalStorageStatus(context)
                                + "，录像暂存车机";
                    } else {
                        Set<String> pendingGroups = new HashSet<>();
                        for (File file : files) pendingGroups.add(segmentKey(file));
                        BooleanSupplier ready = () -> !worker.isShutdown()
                                && config.isUsingExternalSdCard() && isMounted(target);
                        for (File file : files) {
                            if (!ready.getAsBoolean()) {
                                issue = StorageHelper.describeExternalStorageStatus(context)
                                        + "，录像暂存车机";
                                break;
                            }
                            try {
                                if (!new File(target, file.getName()).exists()
                                        && !ensureSpace(target, file.length() + USB_FREE_RESERVE_BYTES,
                                        pendingGroups, target::getUsableSpace, ready)) {
                                    issue = "U盘空间不足，录像暂存车机";
                                    break;
                                }
                                transfer(file, target, ready);
                                AppLog.i(TAG, "录像已转存到U盘: " + file.getName());
                            } catch (IOException e) {
                                issue = "U盘转存失败，录像暂存车机";
                                AppLog.w(TAG, "保留待转存录像 " + file.getName() + ": " + e.getMessage());
                                // 同名冲突只影响这一个文件；其他 I/O 错误稍后重试。
                                if (!(e instanceof java.nio.file.FileAlreadyExistsException)) break;
                            }
                        }
                    }
                }
                if (!worker.isShutdown()) trimPending(pending, files);
                reportIssue(issue);
            } catch (Exception e) {
                AppLog.w(TAG, "U盘中转检查失败: " + e.getMessage());
                reportIssue("U盘转存失败，录像暂存车机");
            }
        }
    }

    private void reportIssue(String issue) {
        if (worker.isShutdown() || Objects.equals(lastIssue, issue)) return;
        lastIssue = issue;
        if (issue != null) {
            AppLog.w(TAG, issue);
            new Handler(Looper.getMainLooper()).post(() -> {
                if (!worker.isShutdown() && config.isUsingExternalSdCard()) {
                    Toast.makeText(context, issue, Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private static boolean isRecording(File file) {
        return VIDEO_NAME.matcher(file.getName()).matches()
                && file.isFile() && !Files.isSymbolicLink(file.toPath());
    }

    private static String segmentKey(File file) {
        return file.getName().substring(0, 15);
    }

    static boolean ensureSpace(File directory, long requiredBytes, Set<String> protectedGroups,
                               LongSupplier usableSpace, BooleanSupplier destinationReady) {
        if (!destinationReady.getAsBoolean()) return false;
        long available = usableSpace.getAsLong();
        if (available >= requiredBytes) return true;

        File[] recordings = directory.listFiles(EvsUsbRelay::isRecording);
        if (recordings == null) return false;
        TreeMap<String, List<File>> groups = new TreeMap<>();
        long reclaimable = 0;
        for (File recording : recordings) {
            String key = segmentKey(recording);
            if (protectedGroups.contains(key)) continue;
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(recording);
            reclaimable += recording.length();
        }
        // 清光候选也放不下时，不牺牲已有录像。
        if (reclaimable < requiredBytes - available) return false;
        for (List<File> group : groups.values()) {
            for (File recording : group) {
                if (!destinationReady.getAsBoolean()) return false;
                if (!recording.delete() && recording.exists()) return false;
            }
            if (usableSpace.getAsLong() >= requiredBytes) return true;
        }
        return false;
    }

    private File getMountedVideoDirectory() throws IOException {
        File root = StorageHelper.getExternalSdCardRoot(context);
        if (root == null) return null;
        root = root.getCanonicalFile();
        if (!isMounted(root)) return null;
        File dir = new File(root, "DCIM/" + StorageHelper.VIDEO_DIR_NAME);
        if (!dir.equals(dir.getCanonicalFile())) return null;
        if ((!dir.isDirectory() && !dir.mkdirs()) || !dir.canWrite() || !isMounted(dir)) return null;
        return dir;
    }

    private static boolean isMounted(File path) {
        try {
            return Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(path))
                    && Environment.isExternalStorageRemovable(path)
                    && !Environment.isExternalStorageEmulated(path);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // 先发布完整目标，再清理源文件；断在两步之间时，下次按内容确认已有副本。
    static void transfer(File source, File directory, BooleanSupplier destinationReady) throws IOException {
        if (!destinationReady.getAsBoolean()) throw new IOException("U盘不可用");
        File target = new File(directory, source.getName());
        File partial = new File(directory, source.getName() + PART_SUFFIX);
        if (target.exists()) {
            if (!sameContents(source, target)) {
                throw new java.nio.file.FileAlreadyExistsException(target.getName());
            }
        } else {
            try {
                long expectedBytes = source.length();
                byte[] buffer = new byte[BUFFER_SIZE];
                try (FileInputStream input = new FileInputStream(source);
                     FileOutputStream output = new FileOutputStream(partial)) {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new IOException("复制已暂停");
                        output.write(buffer, 0, count);
                    }
                    output.getFD().sync();
                }
                if (partial.length() != expectedBytes) throw new IOException("文件大小不一致");
                if (!destinationReady.getAsBoolean()) throw new IOException("转存已暂停");
                // 同目录发布；默认 move 不替换已有成片。
                java.nio.file.Files.move(partial.toPath(), target.toPath());
            } finally {
                if (partial.exists() && !partial.delete()) {
                    AppLog.w(TAG, "未能清理U盘临时文件: " + partial.getName());
                }
            }
        }
        if (!destinationReady.getAsBoolean() || !target.isFile() || target.length() != source.length()) {
            throw new IOException("目标无法确认，保留内部录像");
        }
        if (!source.delete()) throw new IOException("已转存，内部副本暂未删除");
    }

    private static boolean sameContents(File source, File target) throws IOException {
        if (!target.isFile() || source.length() != target.length()) return false;
        try (java.io.DataInputStream input = new java.io.DataInputStream(new FileInputStream(source));
             java.io.DataInputStream existing = new java.io.DataInputStream(new FileInputStream(target))) {
            byte[] sourceBuffer = new byte[BUFFER_SIZE];
            byte[] targetBuffer = new byte[BUFFER_SIZE];
            long remaining = source.length();
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("核对已暂停");
                int count = (int) Math.min(remaining, BUFFER_SIZE);
                input.readFully(sourceBuffer, 0, count);
                existing.readFully(targetBuffer, 0, count);
                for (int i = 0; i < count; i++) {
                    if (sourceBuffer[i] != targetBuffer[i]) return false;
                }
                remaining -= count;
            }
            return input.read() == -1 && existing.read() == -1;
        }
    }

    private void trimPending(File directory, File[] sorted) {
        long bytes = 0;
        for (File file : sorted) bytes += file.length();
        for (File file : sorted) {
            if (bytes <= MAX_PENDING_BYTES && directory.getUsableSpace() >= MIN_INTERNAL_FREE_BYTES) break;
            if (worker.isShutdown()) break;
            long size = file.length();
            if (!file.isFile()) continue;
            if (file.delete()) {
                bytes -= size;
                AppLog.w(TAG, "内部待转存空间达到保留线，循环清理最旧录像: " + file.getName());
            }
        }
    }
}
