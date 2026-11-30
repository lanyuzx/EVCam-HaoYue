package com.kooo.evcam;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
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

    /**
     * 立即触发一次清理（供 EVS 分段录制在换段时调用）。
     * 只清视频目录、静默执行（不弹 Toast），放到后台线程避免阻塞调用方。
     */
    public void cleanupNow() {
        cleanupNow(null);
    }

    /**
     * 换段清理：只清视频、静默，并显式保护当前正在写的分段。
     * @param protectedSegment 当前正在写的时间戳，例如 20261121_193000
     */
    public void cleanupNow(final String protectedSegment) {
        NOW_EXECUTOR.execute(() -> performVideoCleanupQuiet(protectedSegment));
    }

    private void performVideoCleanupQuiet(String protectedSegment) {
        try {
            int limitGb = appConfig.getVideoStorageLimitGb();
            if (limitGb <= 0) return;
            cleanupDirectory(getVideoQuotaDirectory(),
                    limitGb * GB_TO_BYTES, "视频", protectedSegment);
        } catch (Throwable t) {
            AppLog.w(TAG, "静默视频清理失败: " + t.getMessage());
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
        AppLog.d(TAG, "开始执行存储清理检测...");
        
        // 首先检测内部存储低空间情况（强制清理）
        performLowSpaceCleanupIfNeeded();
        
        int videoLimitGb = appConfig.getVideoStorageLimitGb();
        int photoLimitGb = appConfig.getPhotoStorageLimitGb();
        
        // 检测并清理视频
        if (videoLimitGb > 0) {
            CleanupResult videoResult = cleanupDirectory(
                getVideoQuotaDirectory(),
                videoLimitGb * GB_TO_BYTES,
                "视频",
                null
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
                null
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
    private void performLowSpaceCleanupIfNeeded() {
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
        File videoDir = StorageHelper.getVideoDir(context, false);
        CleanupResult videoResult = cleanupByPercentage(videoDir, LOW_SPACE_CLEANUP_RATIO, "视频");
        if (videoResult.deletedCount > 0) {
            showLowSpaceCleanupNotification(videoResult, "视频");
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
        File[] files = directory.listFiles(StorageCleanupManager::isCleanupFile);
        if (files == null || files.length == 0) {
            return new CleanupResult();
        }
        long totalSize = 0;
        for (File file : files) totalSize += file.length();
        if (totalSize == 0) return new CleanupResult();
        long targetSize = totalSize - (long) (totalSize * deleteRatio);
        AppLog.d(TAG, typeName + "强制清理：当前占用 " + StorageHelper.formatSize(totalSize)
                + "，目标 " + StorageHelper.formatSize(targetSize));
        return deleteSegments(directory, targetSize, typeName, null);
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
                                            String typeName, String protectedSegment) {
        CleanupResult result = new CleanupResult();
        if (directory == null || !directory.exists() || !directory.isDirectory()) {
            AppLog.w(TAG, typeName + "目录不存在: " + (directory != null ? directory.getAbsolutePath() : "null"));
            return result;
        }
        File[] files = directory.listFiles(StorageCleanupManager::isCleanupFile);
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
        return deleteSegments(directory, targetSize, typeName, protectedSegment);
    }

    /**
     * 同一时间戳的 4 路文件视为一个分段。清理时整段删除，
     * 避免只删掉某一路导致回放缺通道。
     *
     * 保护规则：
     *  - protectedSegment（当前正在写）永不删除；
     *  - 至少保留最近 MIN_KEEP_SEGMENTS 段；
     *  - 按时间戳字符串升序（即时间顺序）删除，遇到最近 60 秒仍在写的段就停止。
     */
    private CleanupResult deleteSegments(File directory, long targetBytes,
                                         String typeName, String protectedSegment) {
        final int MIN_KEEP_SEGMENTS = 2;
        CleanupResult result = new CleanupResult();
        File[] files = directory.listFiles(StorageCleanupManager::isCleanupFile);
        if (files == null || files.length == 0) return result;

        long current = 0;
        for (File file : files) current += file.length();
        result.originalSize = current;

        java.util.LinkedHashMap<String, List<File>> groups = new java.util.LinkedHashMap<>();
        for (File file : files) {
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

        long now = System.currentTimeMillis();
        long deletedSize = 0;
        int deletedCount = 0;
        int remainingAllowed = keys.size() - MIN_KEEP_SEGMENTS;
        for (String key : keys) {
            if (current <= targetBytes) break;
            if (remainingAllowed <= 0) break;
            if (key.equals(protectedSegment)) continue;

            List<File> group = groups.get(key);
            boolean active = false;
            for (File f : group) {
                if (now - f.lastModified() < 60_000L) {
                    active = true;
                    break;
                }
            }
            // 已经到最近正在写的段，继续删会删到更新的录像。
            if (active) break;

            for (File f : group) {
                long size = f.length();
                if (f.delete()) {
                    current -= size;
                    deletedSize += size;
                    deletedCount++;
                }
            }
            remainingAllowed--;
        }

        result.deletedSize = deletedSize;
        result.deletedCount = deletedCount;
        result.finalSize = current;
        AppLog.d(TAG, typeName + "整段清理完成：删除 " + deletedCount + " 个文件，释放 "
                + StorageHelper.formatSize(deletedSize) + "，剩余 "
                + StorageHelper.formatSize(current));
        return result;
    }

    private File getVideoQuotaDirectory() {
        return appConfig.isEvsModeEnabled()
                ? StorageHelper.getVideoDir(context, false) : StorageHelper.getVideoDir(context);
    }

    private static boolean isCleanupFile(File file) {
        return file.isFile() && !file.getName().endsWith(EvsUsbRelay.PART_SUFFIX);
    }

    /** 四路文件按时间戳分组，其它文件各自成组。 */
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
        return getDirectorySize(StorageHelper.getVideoDir(context));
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
        if (directory == null || !directory.exists() || !directory.isDirectory()) {
            return 0;
        }
        
        File[] files = directory.listFiles(File::isFile);
        
        if (files == null) {
            return 0;
        }
        
        long totalSize = 0;
        for (File file : files) {
            totalSize += file.length();
        }
        return totalSize;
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
