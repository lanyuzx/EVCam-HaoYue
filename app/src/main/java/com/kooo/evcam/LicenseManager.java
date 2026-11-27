package com.kooo.evcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 离线授权（Install ID）。
 *
 * 安装码：
 * - v129 起：9 位数字，便于车主复制/口述；
 * - v128 及以前：Base64URL(installId + 设备指纹)，仅用于兼容旧授权。
 *
 * 支持两种授权码：
 *
 * 1. 6 位数字短码（默认，便于车机输入）
 *    code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1000000
 *    - 绑定安装码，换车/卸载重装后失效；
 *    - 永久有效；
 *    - 只有 100 万种组合，安全性低于长码，适合车友群；
 *    - 带失败次数限制，降低暴力尝试。
 *
 * 2. 长授权码（备用，支持有效期）
 *    Base64URL(payload) + "." + Base64URL(ECDSA 签名)
 *    payload = v1|安装码|到期秒（0=永久）
 *
 * 两种都只保存在 App 私有目录。卸载或清除数据后 installId 变化，旧授权失效。
 *
 * v153 起：
 * - 首次启动自动开始 24 小时试用，试用结束必须输入与安装码匹配的授权码；
 * - 移除固定通用码，任何授权码都必须绑定当前安装码；
 * - 试用开始时间同时写入 prefs、公共存储和 /data/local/tmp（可写时），
 *   清除应用数据不会重新获得一天试用；
 * - 记录 last_seen，发现系统时间回拨超过 5 分钟则结束试用。
 */
public final class LicenseManager {

    private static final String TAG = "LicenseManager";
    private static final String PREFS = "license";
    private static final String KEY_INSTALL_ID = "install_id";
    private static final String KEY_INSTALL_CODE_V2 = "install_code_v2";
    private static final String KEY_LICENSE = "license";
    private static final String KEY_SHORT = "short_license";
    private static final String KEY_SHORT_FAILS = "short_fail_count";
    private static final String KEY_SHORT_LOCK_UNTIL = "short_lock_until";

    /** ECDSA P-256 公钥（X.509 DER，Base64）。私钥只在作者电脑上。 */
    private static final String PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEizKtgiHf58/OXnepedBbyGY4rRq1lz1e5XdRYln9GldfJNfYkRh0mnOTEAErajJPTSfhh5EVlI+LJuLZ03riNA==";

    /** 6 位短码的 HMAC 密钥。keygen.py 里必须保持一致。 */
    private static final String SHORT_SECRET_HEX =
            "6f652a6e6ee35a4f447607e9be093e56dda2c06349943a44af00a0b537aef4a9";

    // ==================== 一天试用 ====================
    /** 首次启动开始计时，固定 24 小时；不提供“重置试用”入口。 */
    private static final long TRIAL_DURATION_MS = 24L * 60L * 60L * 1000L;
    /** 发现时钟回拨超过 5 分钟就判定试用失效。 */
    private static final long CLOCK_ROLLBACK_TOLERANCE_MS = 5L * 60L * 1000L;
    /** 早于 2020 年的时间视为车机时间未校准。 */
    private static final long MIN_VALID_TIME_MS = 1_577_836_800_000L;
    private static final String KEY_TRIAL_START = "trial_start";
    private static final String KEY_TRIAL_LAST_SEEN = "trial_last_seen";
    private static final String KEY_TRIAL_DEVICE = "trial_device";
    private static final String TRIAL_MARKER_NAME = ".evcam_trial";
    private static final String TRIAL_MARKER_TMP = "/data/local/tmp/.evcam_trial";

    private static final String VERSION = "v1";
    private static final String SHORT_PREFIX = "evcam-short-v1|";
    private static final int SHORT_LENGTH = 6;
    private static final int SHORT_MOD = 1000000;
    private static final int INSTALL_CODE_LENGTH = 9;
    private static final long INSTALL_CODE_MOD = 1_000_000_000L;
    private static final int B64_FLAGS =
            Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;

    // 失败限制：连续 5 次锁 30 秒，连续 10 次锁 5 分钟。
    private static final int SHORT_FAIL_LOCK_1 = 5;
    private static final int SHORT_FAIL_LOCK_2 = 10;
    private static final long SHORT_LOCK_MS_1 = 30_000L;
    private static final long SHORT_LOCK_MS_2 = 5 * 60_000L;

    private LicenseManager() {
    }

    public static final class Result {
        public final boolean ok;
        public final String message;

        public Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    /** 显示给用户的 9 位安装码，例如 123456789。 */
    public static String getInstallCode(Context context) {
        SharedPreferences prefs = prefs(context);
        byte[] installId = loadOrCreateInstallId(prefs);

        String stored = prefs.getString(KEY_INSTALL_CODE_V2, null);
        if (isNineDigits(stored)) return stored;

        byte[] device = deviceHash(context);
        String code = buildNumericInstallCode(installId, device);
        prefs.edit().putString(KEY_INSTALL_CODE_V2, code).commit();
        return code;
    }

    /**
     * v128 及以前的安装码：Base64URL(installId + 设备指纹)，带横线。
     * 仅用于兼容已经发出去的长码/短码。
     */
    public static String getLegacyInstallCode(Context context) {
        SharedPreferences prefs = prefs(context);
        byte[] installId = loadOrCreateInstallId(prefs);
        byte[] device = deviceHash(context);
        byte[] all = new byte[installId.length + device.length];
        System.arraycopy(installId, 0, all, 0, installId.length);
        System.arraycopy(device, 0, all, installId.length, device.length);
        String code = Base64.encodeToString(all, B64_FLAGS);
        return group(code);
    }

    /** 是否已激活（每次启动都重新校验，防止改 prefs 绕过）。 */
    public static boolean isActivated(Context context) {
        SharedPreferences prefs = prefs(context);

        String longLicense = prefs.getString(KEY_LICENSE, null);
        if (longLicense != null && !longLicense.trim().isEmpty() && verify(context, longLicense)) {
            return true;
        }

        String shortCode = prefs.getString(KEY_SHORT, null);
        return shortCode != null && verifyShortCode(context, shortCode);
    }

    /** 已激活或仍在 24 小时试用期内，才允许进入主界面和录制。 */
    public static boolean isUsable(Context context) {
        return isActivated(context) || isTrialActive(context);
    }

    /**
     * 首次启动开始 24 小时试用。可重复调用；从 prefs、公共存储、
     * /data/local/tmp 三处标记中取最早开始时间，避免清除数据重置试用。
     */
    public static void ensureTrialStarted(Context context) {
        try {
            SharedPreferences prefs = prefs(context);
            long now = System.currentTimeMillis();
            if (now < MIN_VALID_TIME_MS) return;

            String device = deviceTag(context);
            long start = prefs.getLong(KEY_TRIAL_START, 0);
            long lastSeen = prefs.getLong(KEY_TRIAL_LAST_SEEN, 0);
            String oldDevice = prefs.getString(KEY_TRIAL_DEVICE, "");
            if (!device.equals(oldDevice)) {
                // prefs 来自别的设备：不沿用其试用开始时间。
                start = 0;
                lastSeen = 0;
            }

            TrialMarker marker = readTrialMarker(context, device);
            if (marker != null) {
                if (marker.start > 0 && (start == 0 || marker.start < start)) {
                    start = marker.start;
                }
                if (marker.lastSeen > lastSeen) lastSeen = marker.lastSeen;
            }
            if (start <= 0) start = now;
            if (lastSeen < start) lastSeen = start;
            if (now > lastSeen) lastSeen = now;

            long oldStart = prefs.getLong(KEY_TRIAL_START, 0);
            long oldSeen = prefs.getLong(KEY_TRIAL_LAST_SEEN, 0);
            boolean changed = start != oldStart || lastSeen != oldSeen || !device.equals(oldDevice);
            if (changed) {
                prefs.edit()
                        .putLong(KEY_TRIAL_START, start)
                        .putLong(KEY_TRIAL_LAST_SEEN, lastSeen)
                        .putString(KEY_TRIAL_DEVICE, device)
                        .commit();
                writeTrialMarker(context, device, start, lastSeen);
                AppLog.i(TAG, "trial start=" + start + " lastSeen=" + lastSeen);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "ensureTrialStarted failed: " + t.getMessage());
        }
    }

    /** 试用是否仍然有效；每次检查时钟回拨。 */
    public static boolean isTrialActive(Context context) {
        SharedPreferences prefs = prefs(context);
        long start = prefs.getLong(KEY_TRIAL_START, 0);
        long lastSeen = prefs.getLong(KEY_TRIAL_LAST_SEEN, 0);
        String storedDevice = prefs.getString(KEY_TRIAL_DEVICE, "");
        String device = deviceTag(context);
        if (start > 0 && !device.equals(storedDevice)) {
            // prefs 被从别的设备恢复：本机重新按标记/首次启动计算。
            start = 0;
            lastSeen = 0;
        }
        if (start <= 0) {
            ensureTrialStarted(context);
            start = prefs.getLong(KEY_TRIAL_START, 0);
            lastSeen = prefs.getLong(KEY_TRIAL_LAST_SEEN, 0);
        }

        long now = System.currentTimeMillis();
        if (!isTrialWindowActive(now, start, lastSeen)) return false;

        // last_seen 最多每分钟落盘一次，避免看门狗频繁写存储。
        if (now > lastSeen + 60_000L) {
            prefs.edit().putLong(KEY_TRIAL_LAST_SEEN, now).commit();
            String markerDevice = prefs.getString(KEY_TRIAL_DEVICE, device);
            writeTrialMarker(context, markerDevice, start, now);
        }
        return true;
    }

    /** 纯时间判断，便于单元测试；不依赖 Android。 */
    static boolean isTrialWindowActive(long now, long start, long lastSeen) {
        if (start <= 0 || now < MIN_VALID_TIME_MS) return false;
        if (start > now + CLOCK_ROLLBACK_TOLERANCE_MS) return false;
        if (lastSeen > 0 && now + CLOCK_ROLLBACK_TOLERANCE_MS < lastSeen) return false;
        return now < start + TRIAL_DURATION_MS;
    }

    /** 纯时间计算，便于单元测试；不依赖 Android。 */
    static long trialRemaining(long now, long start) {
        long remaining = start + TRIAL_DURATION_MS - now;
        if (remaining < 0) return 0;
        if (remaining > TRIAL_DURATION_MS) return TRIAL_DURATION_MS;
        return remaining;
    }

    /** 剩余试用毫秒数；不在试用返回 0。 */
    public static long getTrialRemainingMs(Context context) {
        if (!isTrialActive(context)) return 0;
        long start = prefs(context).getLong(KEY_TRIAL_START, 0);
        return trialRemaining(System.currentTimeMillis(), start);
    }

    /** 给授权页显示的文字。 */
    public static String describeTrial(Context context) {
        if (isActivated(context)) return "已激活";
        if (System.currentTimeMillis() < MIN_VALID_TIME_MS) {
            return "系统时间未校准，请先联网校时";
        }
        long remaining = getTrialRemainingMs(context);
        if (remaining <= 0) return "试用已结束，请输入授权码";
        long totalMinutes = Math.max(1, remaining / 60_000L);
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (hours > 0) return "试用剩余 " + hours + " 小时 " + minutes + " 分钟";
        return "试用剩余 " + minutes + " 分钟";
    }

    private static final class TrialMarker {
        final String device;
        final long start;
        final long lastSeen;

        TrialMarker(String device, long start, long lastSeen) {
            this.device = device;
            this.start = start;
            this.lastSeen = lastSeen;
        }
    }

    private static String deviceTag(Context context) {
        byte[] hash = deviceHash(context);
        return Base64.encodeToString(hash, B64_FLAGS);
    }

    private static File[] trialMarkerFiles(Context context) {
        File publicFile = null;
        File dcimFile = null;
        File downloadFile = null;
        try {
            File root = Environment.getExternalStorageDirectory();
            publicFile = new File(root, TRIAL_MARKER_NAME);
            dcimFile = new File(new File(root, Environment.DIRECTORY_DCIM),
                    TRIAL_MARKER_NAME);
            downloadFile = new File(new File(root, Environment.DIRECTORY_DOWNLOADS),
                    TRIAL_MARKER_NAME);
        } catch (Throwable ignored) {
        }
        File appExt = null;
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir != null) appExt = new File(dir, TRIAL_MARKER_NAME);
        } catch (Throwable ignored) {
        }
        return new File[]{publicFile, dcimFile, downloadFile, appExt,
                new File(TRIAL_MARKER_TMP)};
    }

    private static TrialMarker readTrialMarker(Context context, String device) {
        TrialMarker best = null;
        for (File file : trialMarkerFiles(context)) {
            if (file == null || !file.isFile()) continue;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                if (line == null) continue;
                String[] parts = line.trim().split("\\|");
                if (parts.length != 3) continue;
                if (!device.equals(parts[0])) continue;
                long start = Long.parseLong(parts[1]);
                long lastSeen = Long.parseLong(parts[2]);
                if (start <= 0) continue;
                if (best == null || start < best.start) {
                    long mergedSeen = best == null ? lastSeen : Math.max(lastSeen, best.lastSeen);
                    best = new TrialMarker(parts[0], start, mergedSeen);
                } else if (lastSeen > best.lastSeen) {
                    best = new TrialMarker(best.device, best.start, lastSeen);
                }
            } catch (Throwable ignored) {
            }
        }
        return best;
    }

    private static void writeTrialMarker(Context context, String device,
                                         long start, long lastSeen) {
        String text = device + "|" + start + "|" + lastSeen + "\n";
        for (File file : trialMarkerFiles(context)) {
            if (file == null) continue;
            try {
                File parent = file.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) continue;
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
                // 公共存储/root 目录不可写时忽略，prefs 仍然有效。
            }
        }
    }

    /** 当前授权码（用于“授权”页展示；短码优先返回短码）。 */
    public static String getStoredLicense(Context context) {
        SharedPreferences prefs = prefs(context);
        String shortCode = prefs.getString(KEY_SHORT, null);
        if (shortCode != null && !shortCode.trim().isEmpty()) return shortCode;
        return prefs.getString(KEY_LICENSE, "");
    }

    /** 授权状态说明。 */
    public static String describeLicense(Context context) {
        SharedPreferences prefs = prefs(context);

        String shortCode = prefs.getString(KEY_SHORT, null);
        if (shortCode != null && verifyShortCode(context, shortCode)) {
            return "永久授权（6 位短码）";
        }

        String license = prefs.getString(KEY_LICENSE, "");
        if (license == null || license.trim().isEmpty()) return "未激活";
        try {
            int dot = license.indexOf('.');
            if (dot <= 0) return "授权信息异常";
            byte[] payload = Base64.decode(license.substring(0, dot), B64_FLAGS);
            String[] parts = new String(payload, StandardCharsets.UTF_8).split("\\|", -1);
            long expiresAt = Long.parseLong(parts[2]);
            if (expiresAt <= 0) return "永久授权";
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
            return "有效期至 " + fmt.format(new Date(expiresAt * 1000L));
        } catch (Throwable t) {
            return "授权信息异常";
        }
    }

    /** 是否是 6 位数字短码格式。 */
    public static boolean isShortCodeFormat(String value) {
        if (value == null) return false;
        String text = value.trim();
        if (text.length() != SHORT_LENGTH) return false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') return false;
        }
        return true;
    }

    /** 激活；返回失败原因。 */
    public static Result activate(Context context, String license) {
        if (license == null) return new Result(false, "授权码为空");

        String normalized = license.trim()
                .replace("\r", "")
                .replace("\n", "")
                .replace(" ", "");
        if (normalized.isEmpty()) return new Result(false, "授权码为空");

        if (isShortCodeFormat(normalized)) {
            return activateShort(context, normalized);
        }

        if (!verify(context, normalized)) {
            return new Result(false, "授权码无效，或与当前安装码不匹配");
        }
        prefs(context).edit()
                .putString(KEY_LICENSE, normalized)
                .remove(KEY_SHORT)
                .putInt(KEY_SHORT_FAILS, 0)
                .putLong(KEY_SHORT_LOCK_UNTIL, 0)
                .commit();
        AppLog.i(TAG, "long license activated, code=" + getInstallCode(context));
        return new Result(true, "激活成功");
    }

    private static Result activateShort(Context context, String code) {
        SharedPreferences prefs = prefs(context);

        long now = System.currentTimeMillis();
        long lockUntil = prefs.getLong(KEY_SHORT_LOCK_UNTIL, 0);
        if (lockUntil > now) {
            long seconds = Math.max(1, (lockUntil - now + 999) / 1000);
            return new Result(false, "尝试次数过多，请等待 " + seconds + " 秒后再试");
        }

        if (!verifyShortCode(context, code)) {
            int fails = prefs.getInt(KEY_SHORT_FAILS, 0) + 1;
            long newLock = 0;
            if (fails >= SHORT_FAIL_LOCK_2) {
                newLock = now + SHORT_LOCK_MS_2;
            } else if (fails >= SHORT_FAIL_LOCK_1) {
                newLock = now + SHORT_LOCK_MS_1;
            }
            prefs.edit()
                    .putInt(KEY_SHORT_FAILS, fails)
                    .putLong(KEY_SHORT_LOCK_UNTIL, newLock)
                    .commit();
            if (newLock > now) {
                long seconds = Math.max(1, (newLock - now + 999) / 1000);
                return new Result(false, "授权码错误，请 " + seconds + " 秒后再试");
            }
            return new Result(false, "6 位授权码错误，请核对安装码后重新生成");
        }

        prefs.edit()
                .putString(KEY_SHORT, code)
                .remove(KEY_LICENSE)
                .putInt(KEY_SHORT_FAILS, 0)
                .putLong(KEY_SHORT_LOCK_UNTIL, 0)
                .commit();
        AppLog.i(TAG, "short license activated, code=" + getInstallCode(context));
        return new Result(true, "激活成功");
    }

    /** 校验 6 位短码（兼容 v128 及以前的安装码）。 */
    public static boolean verifyShortCode(Context context, String code) {
        if (!isShortCodeFormat(code)) return false;
        try {
            byte[] input = code.trim().getBytes(StandardCharsets.US_ASCII);
            String current = computeShortCode(normalizeCode(getInstallCode(context)));
            if (MessageDigest.isEqual(input, current.getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
            // 兼容旧安装码，避免升级 v129 后已激活用户失效。
            String legacy = computeShortCode(normalizeCode(getLegacyInstallCode(context)));
            return MessageDigest.isEqual(input, legacy.getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable t) {
            AppLog.w(TAG, "verify short failed: " + t.getMessage());
            return false;
        }
    }

    static String computeShortCode(String normalizedInstallCode) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hexToBytes(SHORT_SECRET_HEX), "HmacSHA256"));
            byte[] out = mac.doFinal(
                    (SHORT_PREFIX + normalizedInstallCode).getBytes(StandardCharsets.UTF_8));
            long v = ((long) (out[0] & 0xff) << 24)
                    | ((long) (out[1] & 0xff) << 16)
                    | ((long) (out[2] & 0xff) << 8)
                    | (long) (out[3] & 0xff);
            return String.format(Locale.US, "%0" + SHORT_LENGTH + "d", v % SHORT_MOD);
        } catch (Throwable t) {
            throw new IllegalStateException("short code failed", t);
        }
    }

    /**
     * 长授权码格式：
     * Base64URL(payload) + "." + Base64URL(ECDSA 签名)
     * payload = v1|安装码|到期秒（0=永久）
     */
    public static boolean verify(Context context, String license) {
        try {
            String text = license.trim();
            int dot = text.indexOf('.');
            if (dot <= 0 || dot >= text.length() - 1) return false;

            byte[] payload = Base64.decode(text.substring(0, dot), B64_FLAGS);
            byte[] signature = Base64.decode(text.substring(dot + 1), B64_FLAGS);
            if (payload.length == 0 || signature.length == 0) return false;

            String payloadText = new String(payload, StandardCharsets.UTF_8);
            String[] parts = payloadText.split("\\|", -1);
            if (parts.length != 3 || !VERSION.equals(parts[0])) return false;

            String currentCode = normalizeCode(getInstallCode(context));
            String legacyCode = normalizeCode(getLegacyInstallCode(context));
            String licenseCode = normalizeCode(parts[1]);
            if (!currentCode.equals(licenseCode) && !legacyCode.equals(licenseCode)) return false;

            long expiresAt;
            try {
                expiresAt = Long.parseLong(parts[2]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (expiresAt > 0 && System.currentTimeMillis() / 1000L > expiresAt) {
                AppLog.w(TAG, "license expired at " + expiresAt);
                return false;
            }

            PublicKey publicKey = loadPublicKey();
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(payload);
            boolean ok = verifier.verify(signature);
            if (!ok) AppLog.w(TAG, "license signature mismatch");
            return ok;
        } catch (Throwable t) {
            AppLog.w(TAG, "verify failed: " + t.getMessage());
            return false;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static byte[] loadOrCreateInstallId(SharedPreferences prefs) {
        String stored = prefs.getString(KEY_INSTALL_ID, null);
        if (stored != null) {
            try {
                byte[] bytes = Base64.decode(stored, B64_FLAGS);
                if (bytes.length == 8) return bytes;
            } catch (Throwable ignored) {
            }
        }
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        prefs.edit().putString(KEY_INSTALL_ID,
                Base64.encodeToString(bytes, B64_FLAGS)).commit();
        AppLog.i(TAG, "new install id generated");
        return bytes;
    }

    private static byte[] deviceHash(Context context) {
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
            return new byte[]{hash[0], hash[1], hash[2], hash[3]};
        } catch (Throwable t) {
            return new byte[]{0, 0, 0, 0};
        }
    }

    private static String buildNumericInstallCode(byte[] installId, byte[] device) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("evcam-install-v2|".getBytes(StandardCharsets.UTF_8));
            md.update(installId);
            md.update(device);
            byte[] hash = md.digest();
            long value = 0;
            for (int i = 0; i < 8; i++) {
                value = (value << 8) | (hash[i] & 0xffL);
            }
            return String.format(Locale.US, "%0" + INSTALL_CODE_LENGTH + "d",
                    Math.floorMod(value, INSTALL_CODE_MOD));
        } catch (Throwable t) {
            throw new IllegalStateException("install code failed", t);
        }
    }

    private static boolean isNineDigits(String value) {
        if (value == null) return false;
        String text = value.trim();
        if (text.length() != INSTALL_CODE_LENGTH) return false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') return false;
        }
        return true;
    }

    private static PublicKey loadPublicKey() throws Exception {
        byte[] der = Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT);
        return KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(der));
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    | Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    private static String group(String code) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < code.length(); i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(code.charAt(i));
        }
        return sb.toString();
    }

    private static String normalizeCode(String code) {
        if (code == null) return "";
        return code.replace("-", "").replace(" ", "").replace("\n", "").trim();
    }
}
