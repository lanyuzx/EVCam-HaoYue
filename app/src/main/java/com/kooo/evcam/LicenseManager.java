package com.kooo.evcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.Base64;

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
 * 1. 9 位数字注册码（默认，便于车机输入）
 *    code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1000000000
 *    - 绑定安装码，换车/卸载重装后失效；
 *    - 永久有效；
 *    - 10 亿种组合，安全性高于旧 6 位码；
 *    - 带失败次数限制，降低暴力尝试。
 *    - 兼容已激活用户保存的旧 6 位码。
 *
 * 2. 长授权码（备用，支持有效期）
 *    Base64URL(payload) + "." + Base64URL(ECDSA 签名)
 *    payload = v1|安装码|到期秒（0=永久）
 *
 * 两种都只保存在 App 私有目录。卸载或清除数据后 installId 变化，旧授权失效。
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
    /** 有期限长码的墙上时钟高水位，防止回拨时间续期。 */
    private static final String KEY_LICENSE_LAST_SEEN = "license_last_seen";
    private static final long CLOCK_TOLERANCE_SEC = 10 * 60L;

    /** ECDSA P-256 公钥（X.509 DER，Base64）。私钥只在作者电脑上。 */
    private static final String PUBLIC_KEY_B64 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEizKtgiHf58/OXnepedBbyGY4rRq1lz1e5XdRYln9GldfJNfYkRh0mnOTEAErajJPTSfhh5EVlI+LJuLZ03riNA==";

    /** 9 位注册码的 HMAC 密钥。keygen.py 里必须保持一致。 */
    private static final String SHORT_SECRET_HEX =
            "6f652a6e6ee35a4f447607e9be093e56dda2c06349943a44af00a0b537aef4a9";

    /**
     * 作者测试通用码：只由 debug 构建注入，release 为空。
     * v145 release 曾用它激活过设备，因此 v146 起把它当“旧码”，
     * 只允许本地已经保存该授权的设备继续使用。
     */
    private static final String MASTER_SHORT_CODE = BuildConfig.AUTHOR_MASTER_CODE;
    private static final String LEGACY_MASTER_SHORT_CODE_9B = "132978465";
    /** 更早的通用码，只用于兼容已经激活的设备。 */
    private static final String LEGACY_MASTER_SHORT_CODE_9 = "687465687";
    private static final String LEGACY_MASTER_SHORT_CODE_6 = "687465";

    private static final String VERSION = "v1";
    private static final String SHORT_PREFIX = "evcam-short-v1|";
    private static final int SHORT_LENGTH = 9;
    private static final int SHORT_MOD = 1_000_000_000;
    private static final int LEGACY_SHORT_LENGTH = 6;
    private static final int LEGACY_SHORT_MOD = 1_000_000;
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
            return isLegacyShortCodeFormat(shortCode)
                    ? "永久授权（旧 6 位短码）" : "永久授权（9 位注册码）";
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

    /** 是否是 9 位数字注册码格式。 */
    public static boolean isShortCodeFormat(String value) {
        return isDigits(value, SHORT_LENGTH);
    }

    /** 是否兼容旧 6 位短码。 */
    public static boolean isLegacyShortCodeFormat(String value) {
        return isDigits(value, LEGACY_SHORT_LENGTH);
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
                .putLong(KEY_LICENSE_LAST_SEEN, System.currentTimeMillis() / 1000L)
                .commit();
        AppLog.i(TAG, "long license activated, code=" + getInstallCode(context));
        return new Result(true, "激活成功");
    }

    private static Result activateShort(Context context, String code) {
        SharedPreferences prefs = prefs(context);

        // 固定通用码：只存在于 debug 包，release 为空。
        if (!MASTER_SHORT_CODE.isEmpty() && MASTER_SHORT_CODE.equals(code)) {
            prefs.edit()
                    .putString(KEY_SHORT, code)
                    .remove(KEY_LICENSE)
                    .putInt(KEY_SHORT_FAILS, 0)
                    .putLong(KEY_SHORT_LOCK_UNTIL, 0)
                    .commit();
            AppLog.i(TAG, "master short code activated");
            return new Result(true, "激活成功");
        }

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
                .remove(KEY_LICENSE)
                .putInt(KEY_SHORT_FAILS, 0)
                .putLong(KEY_SHORT_LOCK_UNTIL, 0)
                .commit();
        AppLog.i(TAG, "short license activated, code=" + getInstallCode(context));
        return new Result(true, "激活成功");
    }

    /** 校验 9 位注册码；同时兼容已激活设备保存的旧 6 位码。 */
    public static boolean verifyShortCode(Context context, String code) {
        if (code == null) return false;
        String text = code.trim();
        if (isShortCodeFormat(text)) {
            if (!MASTER_SHORT_CODE.isEmpty() && MASTER_SHORT_CODE.equals(text)) return true;
            if (LEGACY_MASTER_SHORT_CODE_9.equals(text)
                    || LEGACY_MASTER_SHORT_CODE_9B.equals(text)) {
                // 旧通用码仅用于“已经激活过”的设备：必须与本地已保存授权一致，
                // 不能拿来激活新的安装。
                return text.equals(prefs(context).getString(KEY_SHORT, null));
            }
            try {
                byte[] input = text.getBytes(StandardCharsets.US_ASCII);
                String current = computeShortCode(normalizeCode(getInstallCode(context)));
                if (MessageDigest.isEqual(input, current.getBytes(StandardCharsets.US_ASCII))) {
                    return true;
                }
                // 兼容旧安装码，避免升级后已激活用户失效。
                String legacy = computeShortCode(normalizeCode(getLegacyInstallCode(context)));
                return MessageDigest.isEqual(input, legacy.getBytes(StandardCharsets.US_ASCII));
            } catch (Throwable t) {
                AppLog.w(TAG, "verify 9-digit code failed: " + t.getMessage());
                return false;
            }
        }
        if (isLegacyShortCodeFormat(text)) {
            if (LEGACY_MASTER_SHORT_CODE_6.equals(text)) {
                // 同上：只保留已激活设备的旧授权，不接受新安装用它激活。
                return text.equals(prefs(context).getString(KEY_SHORT, null));
            }
            try {
                byte[] input = text.getBytes(StandardCharsets.US_ASCII);
                String current = computeLegacyShortCode(normalizeCode(getInstallCode(context)));
                if (MessageDigest.isEqual(input, current.getBytes(StandardCharsets.US_ASCII))) {
                    return true;
                }
                String legacy = computeLegacyShortCode(normalizeCode(getLegacyInstallCode(context)));
                return MessageDigest.isEqual(input, legacy.getBytes(StandardCharsets.US_ASCII));
            } catch (Throwable t) {
                AppLog.w(TAG, "verify legacy short failed: " + t.getMessage());
                return false;
            }
        }
        return false;
    }

    private static String computeShortCode(String normalizedInstallCode) {
        return computeHmacDigits(normalizedInstallCode, SHORT_LENGTH, SHORT_MOD);
    }

    private static String computeLegacyShortCode(String normalizedInstallCode) {
        return computeHmacDigits(normalizedInstallCode, LEGACY_SHORT_LENGTH, LEGACY_SHORT_MOD);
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
            if (expiresAt > 0) {
                long nowSec = System.currentTimeMillis() / 1000L;
                long lastSeen = prefs(context).getLong(KEY_LICENSE_LAST_SEEN, 0);
                if (lastSeen > 0 && nowSec + CLOCK_TOLERANCE_SEC < lastSeen) {
                    AppLog.w(TAG, "license clock rollback: now=" + nowSec
                            + " last=" + lastSeen);
                    return false;
                }
                long effectiveNow = Math.max(nowSec, lastSeen);
                if (nowSec > lastSeen) {
                    prefs(context).edit()
                            .putLong(KEY_LICENSE_LAST_SEEN, nowSec).apply();
                }
                if (effectiveNow > expiresAt) {
                    AppLog.w(TAG, "license expired at " + expiresAt
                            + " effectiveNow=" + effectiveNow);
                    return false;
                }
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
