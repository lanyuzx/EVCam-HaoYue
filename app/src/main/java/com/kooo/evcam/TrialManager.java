package com.kooo.evcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;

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
 * 1 天试用期（离线，尽量防止卸载重装 / 回拨时钟续期）。
 *
 * trial_start 同时写入：
 * 1. App 私有 SharedPreferences；
 * 2. App 外部 media 目录；
 * 3. 公共存储根目录 .evcam_trial（有存储权限时）；
 * 4. /data/local/tmp/evcam_trial（23 款装模块后由 root 写入）。
 *
 * 记录绑定设备指纹，读取时取最早的 start、最大的 used。
 *
 * 防绕过：
 * - last_seen 墙上时钟高水位：回拨时间不会多拿一天；
 * - 回拨超过 10 分钟直接判定时钟被篡改，试用到期；
 * - used_ms 累计真实运行时长（SystemClock.elapsedRealtime），
 *   即使把时钟冻住，累计使用满 24 小时也会到期；
 * - 23 款通过 root 把记录写到 /data/local/tmp，卸载/清数据后仍能恢复。
 *
 * 仍有离线极限：root 用户同时删除所有记录、改文件或直接改系统时钟，
 * 仍可绕过；需要绝对保证时必须依赖服务器时间或硬件安全时钟。
 */
public final class TrialManager {
    private static final String TAG = "TrialManager";
    private static final String PREFS = "trial";
    private static final String KEY_START = "start_at";
    private static final String KEY_LAST_SEEN = "last_seen";
    private static final String KEY_USED_MS = "used_ms";
    private static final String KEY_ELAPSED_ANCHOR = "elapsed_anchor";
    private static final String KEY_BOOT_ID = "boot_id";
    private static final String KEY_TAMPERED = "clock_tampered";
    private static final String FILE_NAME = ".evcam_trial";
    private static final String RECORD_VERSION = "v2";
    private static final String LEGACY_RECORD_VERSION = "v1";
    private static final String ROOT_FILE = "/data/local/tmp/evcam_trial";

    /** 正式版试用 1 天。 */
    public static final long TRIAL_MS = 24L * 60L * 60L * 1000L;
    public static final String TRIAL_LABEL = "1 天";
    /** 试用到期检查间隔。 */
    public static final long CHECK_INTERVAL_MS = 30_000L;
    /** 允许的时钟回拨误差；超过即视为篡改。 */
    private static final long ROLLBACK_TOLERANCE_MS = 10L * 60L * 1000L;

    private static volatile long lastExternalWriteAt = 0;
    /** 高水位 last_seen 的落盘节流，避免每次 isActive 都写盘。 */
    private static volatile long lastHighWaterWriteAt = 0;
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    private TrialManager() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 首次启动记录试用开始时间；之后只推进 last_seen / used_ms。 */
    public static void ensureStarted(Context context) {
        SharedPreferences prefs = prefs(context);
        long now = System.currentTimeMillis();
        long[] record = loadRecord(context, now);
        long start;
        long last;
        long used;
        if (record == null) {
            start = now;
            last = now;
            used = 0;
            AppLog.i(TAG, "trial started");
        } else {
            start = Math.min(record[0], now);
            last = Math.max(record[1], start);
            used = Math.max(0, record[2]);
        }
        boolean changed = prefs.getLong(KEY_START, 0) != start
                || prefs.getLong(KEY_LAST_SEEN, 0) != last
                || prefs.getLong(KEY_USED_MS, 0) != used;
        if (changed) {
            prefs.edit()
                    .putLong(KEY_START, start)
                    .putLong(KEY_LAST_SEEN, last)
                    .putLong(KEY_USED_MS, used)
                    .commit();
        }
        persistExternal(context, start, last, used, record == null || changed);

        // 23 款装过模块后，root 记录是卸载/清数据后的最后一道保险。
        if (AppConfig.isAvmHookDevice() && AvmHookInstaller.isMarkedInstalled(context)) {
            WRITER.execute(() -> mergeRootRecord(context));
        }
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
        return record[2] >= TRIAL_MS || now >= record[0] + TRIAL_MS;
    }

    public static boolean isActive(Context context) {
        return isStarted(context) && !isExpired(context);
    }

    public static long remainingMs(Context context) {
        long[] record = loadRecord(context, System.currentTimeMillis());
        if (record == null) return TRIAL_MS;
        long now = Math.max(System.currentTimeMillis(),
                Math.max(record[1], record[0]));
        long byWall = Math.max(0, record[0] + TRIAL_MS - now);
        long byUsage = Math.max(0, TRIAL_MS - record[2]);
        return Math.min(byWall, byUsage);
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

    /**
     * 23 款模块安装成功后调用：把当前试用记录写进 /data/local/tmp。
     * 调用方已经在后台线程。
     */
    public static void persistRootRecordNow(Context context) {
        if (!AppConfig.isAvmHookDevice()) return;
        if (!RootShell.hasRoot()) return;
        long[] record = loadRecord(context, System.currentTimeMillis());
        if (record == null) return;
        writeRootRecord(context, buildRecord(context, record[0], record[1], record[2]));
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
        if (AppConfig.isAvmHookDevice() && RootShell.hasRoot()) {
            RootShell.run("rm -f " + ROOT_FILE, 5000);
        }
        lastExternalWriteAt = 0;
        lastHighWaterWriteAt = 0;
    }

    // ==================== 多位置持久化 ====================

    private static long[] loadRecord(Context context, long now) {
        SharedPreferences prefs = prefs(context);
        String fingerprint = deviceFingerprint(context);

        if (prefs.getBoolean(KEY_TAMPERED, false)) {
            return expiredRecord(now);
        }

        long bestStart = Long.MAX_VALUE;
        long bestLast = 0;
        long bestUsed = 0;

        long pStart = prefs.getLong(KEY_START, 0);
        long pLast = prefs.getLong(KEY_LAST_SEEN, 0);
        long pUsed = prefs.getLong(KEY_USED_MS, 0);
        if (pStart > 0) {
            bestStart = pStart;
            bestLast = Math.max(bestLast, pLast);
            bestUsed = Math.max(bestUsed, pUsed);
        }

        for (File file : candidateFiles(context)) {
            long[] r = readRecord(file, fingerprint, now);
            if (r == null) continue;
            bestStart = Math.min(bestStart, r[0]);
            bestLast = Math.max(bestLast, r[1]);
            bestUsed = Math.max(bestUsed, r[2]);
        }
        if (bestStart == Long.MAX_VALUE) return null;

        // 回拨超过容差：判定为篡改，直接到期，防止“把时间冻住”。
        if (bestLast > now + ROLLBACK_TOLERANCE_MS) {
            prefs.edit().putBoolean(KEY_TAMPERED, true).commit();
            AppLog.w(TAG, "clock rollback detected: now=" + now
                    + " last=" + bestLast);
            return expiredRecord(now);
        }

        // 时间被调到未来：不要让它延长试用。
        bestStart = Math.min(bestStart, now);
        // 墙上时钟高水位：每次读取都推进 last_seen。
        if (now > bestLast) {
            bestLast = now;
            persistHighWater(context, bestStart, now, bestUsed);
        }
        bestLast = Math.max(bestLast, bestStart);

        long used = accumulateUsage(context, bestUsed);
        return new long[]{bestStart, bestLast, used};
    }

    /** 累计真实运行时长；SystemClock 不受用户改墙上时钟影响。 */
    private static long accumulateUsage(Context context, long bestUsed) {
        SharedPreferences prefs = prefs(context);
        long used = Math.max(prefs.getLong(KEY_USED_MS, 0), bestUsed);
        long anchor = prefs.getLong(KEY_ELAPSED_ANCHOR, 0);
        String boot = readBootId();
        String lastBoot = prefs.getString(KEY_BOOT_ID, "");
        long elapsed = SystemClock.elapsedRealtime();
        if (boot.equals(lastBoot) && anchor > 0 && elapsed > anchor) {
            used += elapsed - anchor;
        }
        used = Math.min(used, TRIAL_MS);
        boolean changed = used != prefs.getLong(KEY_USED_MS, 0)
                || elapsed != anchor
                || !boot.equals(lastBoot);
        if (changed) {
            prefs.edit()
                    .putLong(KEY_USED_MS, used)
                    .putLong(KEY_ELAPSED_ANCHOR, elapsed)
                    .putString(KEY_BOOT_ID, boot)
                    .apply();
        }
        return used;
    }

    private static long[] expiredRecord(long now) {
        return new long[]{now - TRIAL_MS - 1000L, now, TRIAL_MS};
    }

    /** 高水位最多 60 秒落盘一次；返回的记录本身已经用 now 参与判断。 */
    private static void persistHighWater(Context context, long start, long now,
                                         long used) {
        if (now - lastHighWaterWriteAt < 60_000) return;
        lastHighWaterWriteAt = now;
        prefs(context).edit().putLong(KEY_LAST_SEEN, now).apply();
        persistExternal(context, start, now, used, false);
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
            files.add(new File(Environment.getExternalStorageDirectory(), FILE_NAME));
        } catch (Throwable ignored) {
        }
        files.add(new File(ROOT_FILE));
        return files;
    }

    private static long[] readRecord(File file, String fingerprint, long now) {
        if (file == null || !file.isFile() || file.length() > 4096) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            return parseRecord(r.readLine(), fingerprint, now);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long[] parseRecord(String line, String fingerprint, long now) {
        if (line == null) return null;
        try {
            String[] parts = line.trim().split("\\|", -1);
            if (parts.length < 4) return null;
            boolean legacy = LEGACY_RECORD_VERSION.equals(parts[0]);
            boolean current = RECORD_VERSION.equals(parts[0]);
            if (!legacy && !current) return null;
            if (parts.length != (current ? 5 : 4)) return null;
            if (!fingerprint.equals(parts[1])) return null;
            long start = Long.parseLong(parts[2]);
            long last = Long.parseLong(parts[3]);
            long used = current ? Long.parseLong(parts[4]) : 0;
            if (start <= 0 || last < start || used < 0) return null;
            start = Math.min(start, now);
            used = Math.min(used, TRIAL_MS);
            return new long[]{start, Math.max(last, start), used};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String buildRecord(Context context, long start, long last,
                                      long used) {
        return RECORD_VERSION + "|" + deviceFingerprint(context) + "|"
                + start + "|" + last + "|" + used + "\n";
    }

    private static void persistExternal(Context context, long start, long last,
                                        long used, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastExternalWriteAt < 60_000) return;
        lastExternalWriteAt = now;
        String record = buildRecord(context, start, last, used);
        final List<File> files = candidateFiles(context);
        if (force) {
            // 首次/变化时同步写一次，保证紧接着卸载也不会丢；量很小。
            writeFiles(files, record);
        } else {
            WRITER.execute(() -> writeFiles(files, record));
        }

        // 23 款：装过模块说明已经拿到 root，后台补一份卸载也不丢的记录。
        if (force && AppConfig.isAvmHookDevice()
                && AvmHookInstaller.isMarkedInstalled(context)) {
            final String copy = record;
            WRITER.execute(() -> writeRootRecord(context, copy));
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

    private static void writeRootRecord(Context context, String record) {
        if (!AppConfig.isAvmHookDevice()) return;
        String cmd = "printf '%s' '" + record + "' > " + ROOT_FILE
                + " && chmod 644 " + ROOT_FILE;
        String out = RootShell.run(cmd, 15000);
        AppLog.i(TAG, "write root trial record: " + (out == null ? "" : out.trim()));
    }

    /** 直接读 /data/local/tmp 失败时，用 root 再读一次并合并。 */
    private static void mergeRootRecord(Context context) {
        try {
            String out = RootShell.run("cat " + ROOT_FILE + " 2>/dev/null", 10000);
            long[] r = parseRecord(out, deviceFingerprint(context),
                    System.currentTimeMillis());
            if (r == null) return;
            SharedPreferences prefs = prefs(context);
            long start = prefs.getLong(KEY_START, 0);
            long last = prefs.getLong(KEY_LAST_SEEN, 0);
            long used = prefs.getLong(KEY_USED_MS, 0);
            long newStart = start > 0 ? Math.min(start, r[0]) : r[0];
            long newLast = Math.max(Math.max(last, r[1]), newStart);
            long newUsed = Math.max(used, r[2]);
            prefs.edit()
                    .putLong(KEY_START, newStart)
                    .putLong(KEY_LAST_SEEN, newLast)
                    .putLong(KEY_USED_MS, newUsed)
                    .commit();
            persistExternal(context, newStart, newLast, newUsed, true);
        } catch (Throwable t) {
            AppLog.w(TAG, "merge root record failed: " + t.getMessage());
        }
    }

    private static String readBootId() {
        try (BufferedReader r = new BufferedReader(
                new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String line = r.readLine();
            if (line != null && !line.trim().isEmpty()) return line.trim();
        } catch (Throwable ignored) {
        }
        return "unknown";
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
}
