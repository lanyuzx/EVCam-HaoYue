package com.kooo.evcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 1 天试用期（离线，尽量防止卸载重装续期）。
 *
 * trial_start 同时写入：
 * 1. App 私有 SharedPreferences；
 * 2. App 外部 media 目录（卸载一般不会删除）；
 * 3. 公共存储根目录 .evcam_trial（有 MANAGE_EXTERNAL_STORAGE 时）；
 * 4. /data/local/tmp/evcam_trial（平台 shell 身份可写时）。
 *
 * 所有记录绑定设备指纹；读取时取最早的 start，任一有效记录都算已开始。
 * 用户同时删除所有外部文件并清除应用数据时仍可重置，这是离线方案的极限。
 */
public final class TrialManager {
    private static final String TAG = "TrialManager";
    private static final String PREFS = "trial";
    private static final String KEY_START = "start_at";
    private static final String KEY_LAST_SEEN = "last_seen";
    private static final String FILE_NAME = ".evcam_trial";
    private static final String RECORD_VERSION = "v1";

    /** 正式版试用 1 天。 */
    public static final long TRIAL_MS = 24L * 60L * 60L * 1000L;
    public static final String TRIAL_LABEL = "1 天";
    /** 试用到期检查间隔。 */
    public static final long CHECK_INTERVAL_MS = 30_000L;

    private static volatile long lastExternalWriteAt = 0;
    /** 高水位 last_seen 的落盘节流，避免每次 isActive 都写盘。 */
    private static volatile long lastHighWaterWriteAt = 0;
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    private TrialManager() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 首次启动记录试用开始时间；之后只推进 last_seen。 */
    public static void ensureStarted(Context context) {
        SharedPreferences prefs = prefs(context);
        long now = System.currentTimeMillis();
        long[] record = loadRecord(context, now);
        long start;
        long last;
        if (record == null) {
            start = now;
            last = now;
            AppLog.i(TAG, "trial started");
        } else {
            start = Math.min(record[0], now);
            last = Math.max(record[1], start);
        }
        boolean changed = prefs.getLong(KEY_START, 0) != start
                || prefs.getLong(KEY_LAST_SEEN, 0) != last;
        if (changed) {
            prefs.edit()
                    .putLong(KEY_START, start)
                    .putLong(KEY_LAST_SEEN, last)
                    .commit();
        }
        persistExternal(context, start, last, record == null || changed);
    }

    public static boolean isStarted(Context context) {
        return loadRecord(context, System.currentTimeMillis()) != null;
    }

    public static long getStartAt(Context context) {
        ensureStarted(context);
        return prefs(context).getLong(KEY_START, System.currentTimeMillis());
    }

    public static long getExpiresAt(Context context) {
        return getStartAt(context) + TRIAL_MS;
    }

    public static boolean isExpired(Context context) {
        long[] record = loadRecord(context, System.currentTimeMillis());
        if (record == null) return false;
        long now = Math.max(System.currentTimeMillis(),
                Math.max(record[1], record[0]));
        return now >= record[0] + TRIAL_MS;
    }

    public static boolean isActive(Context context) {
        return isStarted(context) && !isExpired(context);
    }

    public static long remainingMs(Context context) {
        long[] record = loadRecord(context, System.currentTimeMillis());
        if (record == null) return TRIAL_MS;
        long now = Math.max(System.currentTimeMillis(),
                Math.max(record[1], record[0]));
        return Math.max(0, record[0] + TRIAL_MS - now);
    }

    /** 例如：试用期剩余 23 小时 58 分钟。 */
    public static String describeRemaining(Context context) {
        long left = remainingMs(context);
        if (left <= 0) return "试用期已届满";
        long hours = left / 3_600_000L;
        long minutes = (left % 3_600_000L) / 60_000L;
        if (hours > 0) {
            return String.format(Locale.CHINA, "试用期剩余 %d 小时 %d 分钟", hours, minutes);
        }
        long seconds = Math.max(1, left / 1000L);
        return String.format(Locale.CHINA, "试用期剩余 %d 分钟 %d 秒", minutes, seconds % 60);
    }

    /** 测试用：清掉私有和外部试用记录。 */
    static void clearForTest(Context context) {
        try {
            WRITER.submit(() -> { }).get(2, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
        prefs(context).edit().clear().commit();
        for (File file : candidateFiles(context)) {
            try {
                if (file != null) file.delete();
            } catch (Throwable ignored) {
            }
        }
        lastExternalWriteAt = 0;
        lastHighWaterWriteAt = 0;
    }

    // ==================== 多位置持久化 ====================

    private static long[] loadRecord(Context context, long now) {
        String fingerprint = deviceFingerprint(context);
        String legacyTag = legacyDeviceTag(context);
        long bestStart = Long.MAX_VALUE;
        long bestLast = 0;

        SharedPreferences prefs = prefs(context);
        long pStart = prefs.getLong(KEY_START, 0);
        long pLast = prefs.getLong(KEY_LAST_SEEN, 0);
        if (pStart > 0) {
            bestStart = pStart;
            bestLast = Math.max(bestLast, pLast);
        }

        // 26 款 v153 试用记录迁移：旧 prefs 在 license 里，旧标记是 3 段格式。
        try {
            SharedPreferences old = context.getSharedPreferences("license", Context.MODE_PRIVATE);
            long oStart = old.getLong("trial_start", 0);
            long oLast = old.getLong("trial_last_seen", 0);
            String oDevice = old.getString("trial_device", "");
            if (oStart > 0 && legacyTag.equals(oDevice)) {
                bestStart = Math.min(bestStart, oStart);
                bestLast = Math.max(bestLast, oLast);
            }
        } catch (Throwable ignored) {
        }

        for (File file : candidateFiles(context)) {
            long[] r = readRecord(file, fingerprint, legacyTag, now);
            if (r == null) continue;
            bestStart = Math.min(bestStart, r[0]);
            bestLast = Math.max(bestLast, r[1]);
        }
        if (bestStart == Long.MAX_VALUE) return null;
        // 时间被调到未来：不要让它延长试用。
        bestStart = Math.min(bestStart, now);
        // 墙上时钟高水位：每次读取都推进 last_seen。
        // 不推进的话，把系统时间调回试用期内就能重新拿回完整 1 天。
        if (now > bestLast) {
            bestLast = now;
            persistHighWater(context, bestStart, now);
        }
        bestLast = Math.max(bestLast, bestStart);
        return new long[]{bestStart, bestLast};
    }

    /** 高水位最多 60 秒落盘一次；返回的记录本身已经用 now 参与判断。 */
    private static void persistHighWater(Context context, long start, long now) {
        if (now - lastHighWaterWriteAt < 60_000) return;
        lastHighWaterWriteAt = now;
        prefs(context).edit().putLong(KEY_LAST_SEEN, now).apply();
        persistExternal(context, start, now, false);
    }

    private static List<File> candidateFiles(Context context) {
        List<File> files = new ArrayList<>();
        try {
            File[] dirs = context.getExternalMediaDirs();
            if (dirs != null) {
                for (File dir : dirs) {
                    if (dir != null) files.add(new File(dir, FILE_NAME));
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            File root = Environment.getExternalStorageDirectory();
            files.add(new File(root, FILE_NAME));
            // v153 旧标记可能只写在这两个公共目录
            files.add(new File(new File(root, Environment.DIRECTORY_DCIM), FILE_NAME));
            files.add(new File(new File(root, Environment.DIRECTORY_DOWNLOADS), FILE_NAME));
        } catch (Throwable ignored) {
        }
        files.add(new File("/data/local/tmp/evcam_trial"));
        files.add(new File("/data/local/tmp/.evcam_trial"));
        return files;
    }

    private static long[] readRecord(File file, String fingerprint, String legacyTag,
                                     long now) {
        if (file == null || !file.isFile() || file.length() > 4096) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line = r.readLine();
            if (line == null) return null;
            String[] parts = line.split("\\|", -1);
            long start;
            long last;
            if (parts.length == 4) {
                if (!RECORD_VERSION.equals(parts[0])) return null;
                if (!fingerprint.equals(parts[1])) return null;
                start = Long.parseLong(parts[2]);
                last = Long.parseLong(parts[3]);
            } else if (parts.length == 3) {
                // 26 款 v153 旧标记：<base64 设备指纹>|<start>|<last>
                if (!legacyTag.equals(parts[0])) return null;
                start = Long.parseLong(parts[1]);
                last = Long.parseLong(parts[2]);
            } else {
                return null;
            }
            if (start <= 0 || last < start) return null;
            start = Math.min(start, now);
            return new long[]{start, Math.max(last, start)};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void persistExternal(Context context, long start, long last,
                                        boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastExternalWriteAt < 60_000) return;
        lastExternalWriteAt = now;
        String fingerprint = deviceFingerprint(context);
        String record = RECORD_VERSION + "|" + fingerprint + "|" + start + "|" + last + "\n";
        final List<File> files = candidateFiles(context);
        if (force) {
            // 首次/变化时同步写一次，保证紧接着卸载也不会丢；量很小。
            writeFiles(files, record);
        } else {
            WRITER.execute(() -> writeFiles(files, record));
        }
    }

    private static void writeFiles(List<File> files, String record) {
        for (File file : files) {
            try {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (FileOutputStream out = new FileOutputStream(file, false)) {
                    out.write(record.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (Throwable ignored) {
                // 没有权限或不可写的位置直接跳过。
            }
        }
    }

    private static String deviceFingerprint(Context context) {
        String androidId = "";
        try {
            androidId = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Throwable ignored) {
        }
        String serial = "";
        try {
            serial = Build.SERIAL;
        } catch (Throwable ignored) {
        }
        String raw = (androidId == null ? "" : androidId)
                + "|" + serial
                + "|" + Build.MODEL
                + "|" + Build.MANUFACTURER;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 26 款 v153 旧试用标记的设备指纹：SHA-256 前 4 字节的 Base64URL。 */
    private static String legacyDeviceTag(Context context) {
        String androidId = "";
        try {
            androidId = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Throwable ignored) {
        }
        String serial = "";
        try {
            serial = Build.SERIAL;
        } catch (Throwable ignored) {
        }
        String raw = (androidId == null ? "" : androidId)
                + "|" + serial
                + "|" + Build.MODEL
                + "|" + Build.MANUFACTURER;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            byte[] first4 = new byte[]{hash[0], hash[1], hash[2], hash[3]};
            return Base64.encodeToString(first4,
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        } catch (Throwable t) {
            return "unknown";
        }
    }
}
