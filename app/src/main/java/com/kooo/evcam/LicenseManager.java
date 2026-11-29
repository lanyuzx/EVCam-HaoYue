package com.kooo.evcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 离线授权（Install ID）。
 *
 * 安装码：9 位数字，便于车主复制/口述。
 *
 * 授权码（2026-11-28 起统一为 9 位注册码，固定万能码、旧 6 位码、
 * 旧安装码兼容逻辑均已移除）：
 *
 *   code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1000000000
 *   - 绑定安装码，换车/卸载重装后失效；
 *   - 永久有效；
 *   - 10 亿种组合；
 *   - 带失败次数限制，降低暴力尝试。
 *   - 授权码一律由 tools/license/keygen.py 按安装码生成，没有任何万能码。
 *
 * 只保存在 App 私有目录。卸载或清除数据后 installId 变化，旧授权失效。
 */
public final class LicenseManager {

    private static final String TAG = "LicenseManager";
    private static final String PREFS = "license";
    private static final String KEY_INSTALL_ID = "install_id";
    private static final String KEY_INSTALL_CODE_V2 = "install_code_v2";
    private static final String KEY_SHORT = "short_license";
    private static final String KEY_SHORT_FAILS = "short_fail_count";
    private static final String KEY_SHORT_LOCK_UNTIL = "short_lock_until";

    /** 9 位注册码的 HMAC 密钥。keygen.py 里必须保持一致。 */
    private static final String SHORT_SECRET_HEX =
            "6f652a6e6ee35a4f447607e9be093e56dda2c06349943a44af00a0b537aef4a9";

    private static final String SHORT_PREFIX = "evcam-short-v1|";
    private static final int SHORT_LENGTH = 9;
    private static final int SHORT_MOD = 1_000_000_000;
    private static final int INSTALL_CODE_LENGTH = 9;
    private static final long INSTALL_CODE_MOD = 1_000_000_000L;
    private static final int B64_FLAGS =
            Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;    // 失败限制：连续 5 次锁 30 秒，连续 10 次锁 5 分钟。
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

    /** 是否已激活（每次启动都重新校验，防止改 prefs 绕过）。 */
    public static boolean isActivated(Context context) {
        SharedPreferences prefs = prefs(context);
        String shortCode = prefs.getString(KEY_SHORT, null);
        return shortCode != null && verifyShortCode(context, shortCode);
    }

    /** 已激活或仍在 1 天试用期内，才允许进入主界面和录制。 */
    public static boolean isUsable(Context context) {
        return isActivated(context) || TrialManager.isActive(context);
    }

    /** 兼容 26 款现有调用：首次启动开始 1 天试用。 */
    public static void ensureTrialStarted(Context context) {
        TrialManager.ensureStarted(context);
    }

    /** 兼容 26 款现有调用：试用是否仍在进行。 */
    public static boolean isTrialActive(Context context) {
        return TrialManager.isActive(context);
    }

    /** 兼容 26 款现有调用：剩余试用毫秒数。 */
    public static long getTrialRemainingMs(Context context) {
        return TrialManager.remainingMs(context);
    }

    /** 兼容 26 款现有调用：试用状态文案。 */
    public static String describeTrial(Context context) {
        return TrialManager.describeRemaining(context);
    }

    /** 当前授权码（用于“授权”页展示）。 */
    public static String getStoredLicense(Context context) {
        SharedPreferences prefs = prefs(context);
        String shortCode = prefs.getString(KEY_SHORT, null);
        return shortCode == null ? "" : shortCode;
    }

    /** 授权状态说明。 */
    public static String describeLicense(Context context) {
        SharedPreferences prefs = prefs(context);

        String shortCode = prefs.getString(KEY_SHORT, null);
        if (shortCode != null && verifyShortCode(context, shortCode)) {
            return "永久授权（9 位注册码）";
        }
        return "未激活";
    }

    /** 是否是 9 位数字注册码格式。 */
    public static boolean isShortCodeFormat(String value) {
        return isDigits(value, SHORT_LENGTH);
    }

    private static boolean isDigits(String value, int length) {
        if (value == null) return false;
        String text = value.trim();
        if (text.length() != length) return false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') return false;
        }
        return true;
    }

    /** 激活；返回失败原因。只接受按安装码生成的 9 位注册码。 */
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

        return new Result(false, "请输入 9 位数字注册码");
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
            return new Result(false, "9 位注册码错误，请核对安装码后重新生成");
        }

        prefs.edit()
                .putString(KEY_SHORT, code)
                .putInt(KEY_SHORT_FAILS, 0)
                .putLong(KEY_SHORT_LOCK_UNTIL, 0)
                .commit();
        AppLog.i(TAG, "short license activated, code=" + getInstallCode(context));
        return new Result(true, "激活成功");
    }

    /** 校验 9 位注册码（按安装码生成；固定码/旧 6 位码已移除，一律拒绝）。 */
    public static boolean verifyShortCode(Context context, String code) {
        if (code == null) return false;
        String text = code.trim();
        if (!isShortCodeFormat(text)) return false;
        try {
            byte[] input = text.getBytes(StandardCharsets.US_ASCII);
            String current = computeShortCode(normalizeCode(getInstallCode(context)));
            return MessageDigest.isEqual(input, current.getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable t) {
            AppLog.w(TAG, "verify 9-digit code failed: " + t.getMessage());
            return false;
        }
    }

    static String computeShortCode(String normalizedInstallCode) {
        return computeHmacDigits(normalizedInstallCode, SHORT_LENGTH, SHORT_MOD);
    }

    private static String computeHmacDigits(String normalizedInstallCode, int length, int mod) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hexToBytes(SHORT_SECRET_HEX), "HmacSHA256"));
            byte[] out = mac.doFinal(
                    (SHORT_PREFIX + normalizedInstallCode).getBytes(StandardCharsets.UTF_8));
            long v = ((long) (out[0] & 0xff) << 24)
                    | ((long) (out[1] & 0xff) << 16)
                    | ((long) (out[2] & 0xff) << 8)
                    | (long) (out[3] & 0xff);
            return String.format(Locale.US, "%0" + length + "d", v % mod);
        } catch (Throwable t) {
            throw new IllegalStateException("short code failed", t);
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

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    | Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    private static String normalizeCode(String code) {
        if (code == null) return "";
        return code.replace("-", "").replace(" ", "").replace("\n", "").trim();
    }
}
