package com.kooo.evcam;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 存储清理管理器
 * 自动删除超过限制的旧视频和图片文件
 * 
 * 功能：
 * - 冷启动30秒后执行首次检测
 * - 每隔1小时执行定期检测
 * - 支持分别设置视频和图片的存储限制（GB）
 * - 删除时额外删除20%，避免频繁删除
 */
public class StorageCleanupManager {
    private static final String TAG = "StorageCleanupManager";
    
    // 定时任务延迟
    private static final long INITIAL_DELAY_MS = 30 * 1000;  // 冷启动后30秒
    private static final long PERIODIC_INTERVAL_MS = 60 * 60 * 1000;  // 每1小时
    
    // 额外删除比例（20%）
    private static final double EXTRA_DELETE_RATIO = 0.20;
    
    // GB 转 字节
    private static final long GB_TO_BYTES = 1024L * 1024L * 1024L;

    private static final java.util.concurrent.ExecutorService NOW_EXECUTOR =
            Executors.newSingleThreadExecutor();
    private static final Object CLEANUP_LOCK = new Object();
    private static final Set<File> ACTIVE_FILES = new HashSet<>();
    
    // 内部存储低空间阈值（3GB）
    private static final long LOW_SPACE_THRESHOLD_BYTES = 3L * GB_TO_BYTES;
    
    // 低空间强制清理比例（删除20%的已用空间，保留80%）
    private static final double LOW_SPACE_CLEANUP_RATIO = 0.20;
    
    private final Context context;
    private final AppConfig appConfig;
    private ScheduledExecutorService scheduler;
    private Handler mainHandler;
    private boolean isRunning = false;
    
    public StorageCleanupManager(Context context) {
        this.context = context.getApplicationContext();
        this.appConfig = new AppConfig(context);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    void prepareEvsSegment(boolean useUsb, File previousDirectory, long requiredBytes,
                           BiConsumer<File, String> completion) {
        NOW_EXECUTOR.execute(() -> {
            File directory = null;
            String error = useUsb ? "U 盘不可用或不可写，录像暂停" : "内置存储不可写，录像暂停";
            try {
                synchronized (CLEANUP_LOCK) {
                    directory = StorageHelper.getEvsVideoDir(context, useUsb);
                    if (previousDirectory != null && !previousDirectory.equals(directory)) {
                        applyEvsVideoLimit(previousDirectory);
                    }
                    if (directory != null) {
                        applyEvsVideoLimit(directory);
                        File parent = directory.getParentFile();
                        if (useUsb && (parent == null
                                || !"DCIM".equals(parent.getName())
                                || !StorageHelper.canWriteProbe(parent))) {
                            directory = null;
                        }
                    }
                    if (directory != null) {
                        long available = StorageHelper.getAvailableSpace(directory);
                        if (available >= 0 && available < requiredBytes) {
                            long target = getEvsVideoSize(directory) - (requiredBytes - available);
                            deleteSegments(directory, target, "视频", true, true);
                            available = StorageHelper.getAvailableSpace(directory);
                        }
                        AppLog.i(TAG, "EVS storage preflight: path=" + directory
                                + " available=" + available + " required=" + requiredBytes);
                        if (available >= requiredBytes) {
                            error = null;
                        } else if (available >= 0) {
                            error = (useUsb ? "U 盘" : "内置存储") + "空间不足，录像暂停";
                        }
                    }
                }
            } catch (RuntimeException e) {
                AppLog.e(TAG, "EVS storage preflight failed", e);
            }
            completion.accept(directory, error);
        });
    }

    static File reserveVideoFile(File directory, String timestamp, String position) throws IOException {
        synchronized (CLEANUP_LOCK) {
            File dest = new File(directory, timestamp + "_" + position + ".mp4");
            File temp = new File(directory, dest.getName() + ".tmp");
            if (dest.exists() || !temp.createNewFile()) {
                throw new IOException("EVS segment filename collision: " + temp);
            }
            ACTIVE_FILES.add(temp);
            return temp;
        }
    }

    static File finishVideoFile(File temp, boolean publish) {
        synchronized (CLEANUP_LOCK) {
            try {
                String name = temp.getName();
                File dest = new File(temp.getParentFile(), name.substring(0, name.length() - 4));
                return publish && !dest.exists() && temp.renameTo(dest) ? dest : null;
            } finally {
                ACTIVE_FILES.remove(temp);
            }
        }
    }

    private void applyEvsVideoLimit(File directory) {
        File[] stale = directory.listFiles((dir, name) -> isEvsVideoFile(name)
                && name.endsWith(".mp4.tmp"));
        if (stale != null) {
            long cutoff = System.currentTimeMillis() - 10 * 60_000L;
            for (File file : stale) {
                if (file.isFile() && !ACTIVE_FILES.contains(file) && file.lastModified() < cutoff
                        && file.delete()) {
                    AppLog.w(TAG, "delete stale temp " + file);
                }
            }
        }
        int limitGb = appConfig.getVideoStorageLimitGb();
        if (limitGb > 0) {
            long videoSize = getEvsVideoSize(directory);
            if (videoSize > limitGb * GB_TO_BYTES) {
                cleanupDirectory(directory, limitGb * GB_TO_BYTES, "视频", true);
            }
        }
    }
    
    /**
     * 启动存储清理任务
     * 冷启动30秒后执行首次检测，之后每隔1小时执行一次
     * 注意：即使清理功能未启用，也会启动以检测内部存储低空间情况
     */
    public void start() {
        if (isRunning) {
            AppLog.d(TAG, "存储清理任务已在运行");
            return;
        }
        
        isRunning = true;
        scheduler = Executors.newSingleThreadScheduledExecutor();
        
        // 30秒后执行首次检测
        scheduler.schedule(this::performCleanup, INITIAL_DELAY_MS, TimeUnit.MILLISECONDS);
        
        // 每1小时执行一次定期检测
        scheduler.scheduleAtFixedRate(
            this::performCleanup,
            INITIAL_DELAY_MS + PERIODIC_INTERVAL_MS,  // 首次定期检测在首次检测后1小时
            PERIODIC_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );
        
        AppLog.d(TAG, "存储清理任务已启动：30秒后首次检测，之后每1小时检测一次");
        AppLog.d(TAG, "视频限制: " + appConfig.getVideoStorageLimitGb() + " GB, 图片限制: " + appConfig.getPhotoStorageLimitGb() + " GB");
    }
    
    /**
     * 停止存储清理任务
     */
    public void stop() {
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdown();
            scheduler = null;
        }
        isRunning = false;
        AppLog.d(TAG, "存储清理任务已停止");
    }
    
    /**
     * 执行清理任务
     */
    private void performCleanup() {
        synchronized (CLEANUP_LOCK) {
            performCleanupLocked();
        }
    }

    private void performCleanupLocked() {
        AppLog.d(TAG, "开始执行存储清理检测...");
        
        // 首先检测内部存储低空间情况（强制清理）
        boolean evs = appConfig.isEvsModeEnabled() || !ACTIVE_FILES.isEmpty();
        performLowSpaceCleanupIfNeeded(evs);
        
        int videoLimitGb = appConfig.getVideoStorageLimitGb();
        int photoLimitGb = appConfig.getPhotoStorageLimitGb();
        
        // 检测并清理视频
        // EVS 在实际落盘的卷上执行配额清理，避免设置切换时清到别的卷。
        if (videoLimitGb > 0 && !evs) {
            CleanupResult videoResult = cleanupDirectory(
                StorageHelper.getVideoDir(context),
                videoLimitGb * GB_TO_BYTES,
                "视频",
                false
            );
            if (videoResult.deletedCount > 0) {
                showCleanupNotification(videoResult, "视频");
            }
        }
        
        // 检测并清理图片
        if (photoLimitGb > 0) {
            CleanupResult photoResult = cleanupDirectory(
                StorageHelper.getPhotoDir(context),
                photoLimitGb * GB_TO_BYTES,
                "图片",
                false
            );
            if (photoResult.deletedCount > 0) {
                showCleanupNotification(photoResult, "图片");
            }
        }
        
        AppLog.d(TAG, "存储清理检测完成");
    }
    
    /**
     * 内部存储低空间时强制清理
     * 当使用内部存储且可用空间低于3GB时，强制清理20%的已用空间
     */
    private void performLowSpaceCleanupIfNeeded(boolean evs) {
        // 检测当前是否使用内部存储
        boolean usingInternal = !appConfig.isUsingExternalSdCard() || StorageHelper.isSdCardFallback(context);
        
        if (!usingInternal) {
            // 使用U盘，不需要强制清理
            return;
        }
        
        // 获取内部存储可用空间
        File internalDir = android.os.Environment.getExternalStorageDirectory();
        long availableSpace = StorageHelper.getAvailableSpace(internalDir);
        
        AppLog.d(TAG, "内部存储可用空间: " + StorageHelper.formatSize(availableSpace));
        
        if (availableSpace < 0 || availableSpace >= LOW_SPACE_THRESHOLD_BYTES) {
            // 空间充足，不需要清理
            return;
        }
        
        AppLog.w(TAG, "内部存储空间不足（<3GB），开始强制清理...");
        
        // 强制清理视频（删除20%的已用空间）
        if (!evs) {
            File videoDir = StorageHelper.getVideoDir(context, false);
            CleanupResult videoResult = cleanupByPercentage(videoDir, LOW_SPACE_CLEANUP_RATIO, "视频");
            if (videoResult.deletedCount > 0) {
                showLowSpaceCleanupNotification(videoResult, "视频");
            }
        }
        
        // 强制清理图片（删除20%的已用空间）
        File photoDir = StorageHelper.getPhotoDir(context, false);
        CleanupResult photoResult = cleanupByPercentage(photoDir, LOW_SPACE_CLEANUP_RATIO, "图片");
        if (photoResult.deletedCount > 0) {
            showLowSpaceCleanupNotification(photoResult, "图片");
        }
    }
    
    /**
     * 按比例清理目录（删除指定比例的已用空间）
     * @param directory 目标目录
     * @param deleteRatio 删除比例（0.0-1.0）
     * @param typeName 类型名称
     * @return 清理结果
     */
    private CleanupResult cleanupByPercentage(File directory, double deleteRatio, String typeName) {
        if (directory == null || !directory.exists() || !directory.isDirectory()) {
            return new CleanupResult();
        }
        File[] files = directory.listFiles(File::isFile);
        if (files == null || files.length == 0) {
            return new CleanupResult();
        }
        long totalSize = 0;
        for (File file : files) totalSize += file.length();
        if (totalSize == 0) return new CleanupResult();
        long targetSize = totalSize - (long) (totalSize * deleteRatio);
        AppLog.d(TAG, typeName + "强制清理：当前占用 " + StorageHelper.formatSize(totalSize)
                + "，目标 " + StorageHelper.formatSize(targetSize));
        return deleteSegments(directory, targetSize, typeName, false, false);
    }
    
    /**
     * 显示低空间强制清理通知
     */
    private void showLowSpaceCleanupNotification(CleanupResult result, String typeName) {
        mainHandler.post(() -> {
            String message = "内部存储空间不足，已清理" + typeName + " " + 
                    result.deletedCount + "个文件（" + StorageHelper.formatSize(result.deletedSize) + "）";
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        });
    }
    
    /**
     * 清理指定目录
     * @param directory 目标目录
     * @param limitBytes 限制大小（字节）
     * @param typeName 类型名称（用于日志）
     * @return 清理结果
     */
    private CleanupResult cleanupDirectory(File directory, long limitBytes,
                                            String typeName, boolean evs) {
        CleanupResult result = new CleanupResult();
        if (directory == null || !directory.exists() || !directory.isDirectory()) {
            AppLog.w(TAG, typeName + "目录不存在: " + (directory != null ? directory.getAbsolutePath() : "null"));
            return result;
        }
        File[] files = directory.listFiles(File::isFile);
        if (files == null || files.length == 0) {
            AppLog.d(TAG, typeName + "目录为空");
            return result;
        }
        long totalSize = 0;
        for (File file : files) totalSize += file.length();
        result.originalSize = totalSize;
        result.finalSize = totalSize;
        AppLog.d(TAG, typeName + "当前占用: " + StorageHelper.formatSize(totalSize)
                + " / 限制: " + StorageHelper.formatSize(limitBytes));
        if (totalSize <= limitBytes) {
            AppLog.d(TAG, typeName + "未超过限制，无需清理");
            return result;
        }
        long targetSize = (long) (limitBytes * (1 - EXTRA_DELETE_RATIO));
        AppLog.d(TAG, typeName + "超过限制，目标大小: " + StorageHelper.formatSize(targetSize));
        return deleteSegments(directory, targetSize, typeName, evs, false);
    }

    /**
     * 同一时间戳的 4 路文件视为一个分段。清理时整段删除，
     * 避免只删掉某一路导致回放缺通道。
     *
     * 保护规则：
     * EVS 跳过整个活动段及未封片文件；配额清理保留最近两段。
     */
    private CleanupResult deleteSegments(File directory, long targetBytes,
                                          String typeName, boolean evs, boolean emergency) {
        CleanupResult result = new CleanupResult();
        File[] files = directory.listFiles(File::isFile);
        if (files == null || files.length == 0) return result;

        long current = 0;
        for (File file : files) {
            if (!evs || (isEvsVideoFile(file.getName()) && file.getName().endsWith(".mp4"))) {
                current += file.length();
            }
        }
        result.originalSize = current;
        result.finalSize = current;

        java.util.LinkedHashMap<String, List<File>> groups = new java.util.LinkedHashMap<>();
        for (File file : files) {
            if (evs && (!isEvsVideoFile(file.getName()) || !file.getName().endsWith(".mp4"))) continue;
            String key = segmentKey(file.getName());
            List<File> group = groups.get(key);
            if (group == null) {
                group = new ArrayList<>();
                groups.put(key, group);
            }
            group.add(file);
        }

        List<String> keys = new ArrayList<>(groups.keySet());
        // 时间戳文件名按字典序就是时间顺序，比 mtime 更稳定（避免时钟回拨）。
        keys.sort(Comparator.naturalOrder());

        Set<String> activeSegments = new HashSet<>();
        for (File active : ACTIVE_FILES) {
            if (directory.equals(active.getParentFile())) activeSegments.add(segmentKey(active.getName()));
        }
        int eligibleCount = Math.max(0, keys.size() - 2);
        if (emergency) {
            long reclaimable = 0;
            for (String key : keys.subList(0, eligibleCount)) {
                if (activeSegments.contains(key)) continue;
                List<File> group = groups.get(key);
                if (evs && !isCompleteEvsSegment(group)) continue;
                for (File file : group) reclaimable += file.length();
            }
            // 删除所有完整旧段仍达不到空间目标时，保留现有录像。
            if (current - reclaimable > targetBytes) return result;
        }
        long deletedSize = 0;
        int deletedCount = 0;
        for (int index = 0; index < eligibleCount; index++) {
            if (current <= targetBytes) break;
            String key = keys.get(index);
            if (activeSegments.contains(key)) continue;

            List<File> group = groups.get(key);
            if (evs && !isCompleteEvsSegment(group)) continue;
            boolean recentlyModified = false;
            if (!evs) {
                long now = System.currentTimeMillis();
                for (File file : group) {
                    if (now - file.lastModified() < 60_000L) {
                        recentlyModified = true;
                        break;
                    }
                }
            }
            if (recentlyModified) break;

            boolean deletedWholeGroup = true;
            for (File f : group) {
                long size = f.length();
                if (f.delete()) {
                    current -= size;
                    deletedSize += size;
                    deletedCount++;
                } else {
                    deletedWholeGroup = false;
                }
            }
            if (evs && !deletedWholeGroup) {
                AppLog.e(TAG, "incomplete EVS segment deletion: " + key);
                break;
            }
            if (emergency && current <= targetBytes) break;
        }

        result.deletedSize = deletedSize;
        result.deletedCount = deletedCount;
        result.finalSize = current;
        AppLog.d(TAG, typeName + "整段清理完成：删除 " + deletedCount + " 个文件，释放 "
                + StorageHelper.formatSize(deletedSize) + "，剩余 "
                + StorageHelper.formatSize(current));
        return result;
    }

    private static long getEvsVideoSize(File directory) {
        File[] files = directory.listFiles(File::isFile);
        if (files == null) return 0;
        long size = 0;
        for (File file : files) {
            if (isEvsVideoFile(file.getName()) && file.getName().endsWith(".mp4")) {
                size += file.length();
            }
        }
        return size;
    }

    private static boolean isEvsVideoFile(String name) {
        return name.matches("[0-9]{8}_[0-9]{6}_(front|back|left|right)\\.mp4(\\.tmp)?");
    }

    private static boolean isCompleteEvsSegment(List<File> files) {
        if (files.size() != 4) return false;
        Set<String> positions = new HashSet<>();
        for (File file : files) {
            if (!file.getName().endsWith(".mp4") || !isEvsVideoFile(file.getName())) return false;
            String key = segmentKey(file.getName());
            String position = file.getName().substring(key.length() + 1,
                    file.getName().length() - ".mp4".length());
            positions.add(position);
        }
        return positions.size() == 4;
    }

    /**
     * 文件名 yyyyMMdd_HHmmss_front.mp4 -> yyyyMMdd_HHmmss 分段键。
     * 不是四路后缀的文件（例如照片）各自成组，避免把一整天的照片当成一段删掉。
     */
    private static String segmentKey(String name) {
        // 录制中的文件是 .mp4.tmp，先去掉 .tmp，再按四路后缀分组
        String base = name;
        if (base.endsWith(".tmp")) {
            base = base.substring(0, base.length() - 4);
        }
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        int us = base.lastIndexOf('_');
        if (us <= 0) return base;
        String suffix = base.substring(us + 1);
        if ("front".equals(suffix) || "back".equals(suffix)
                || "left".equals(suffix) || "right".equals(suffix)) {
            return base.substring(0, us);
        }
        return base;
    }
    
    /**
     * 显示清理通知
     */
    private void showCleanupNotification(CleanupResult result, String typeName) {
        mainHandler.post(() -> {
            String message = "已清理" + typeName + "：删除 " + result.deletedCount + " 个文件，释放 " + 
                    StorageHelper.formatSize(result.deletedSize);
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
            AppLog.d(TAG, "清理通知: " + message);
        });
    }
    
    /**
     * 手动触发清理（用于测试或用户手动清理）
     */
    public void manualCleanup() {
        new Thread(this::performCleanup).start();
    }
    
    /**
     * 获取当前视频占用大小
     * @return 占用大小（字节）
     */
    public long getVideoUsedSize() {
        File directory = appConfig.isEvsModeEnabled()
                ? StorageHelper.getEvsVideoDir(context, appConfig.isUsingExternalSdCard())
                : StorageHelper.getVideoDir(context);
        if (directory == null) directory = StorageHelper.getVideoDir(context, false);
        return getDirectorySize(directory);
    }
    
    /**
     * 获取当前图片占用大小
     * @return 占用大小（字节）
     */
    public long getPhotoUsedSize() {
        return getDirectorySize(StorageHelper.getPhotoDir(context));
    }
    
    /**
     * 获取目录中所有文件的总大小
     */
    private long getDirectorySize(File directory) {
        File[] files = directory == null ? null : directory.listFiles(File::isFile);
        if (files == null) return 0;
        long total = 0;
        for (File file : files) total += file.length();
        return total;
    }
    
    /**
     * 清理结果
     */
    private static class CleanupResult {
        long originalSize = 0;  // 清理前大小
        long deletedSize = 0;   // 删除的大小
        long finalSize = 0;     // 清理后大小
        int deletedCount = 0;   // 删除的文件数
    }
}
