package com.kooo.evcam;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.Looper;

import com.google.gson.Gson;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashSet;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Checks a signed manifest on GitHub Releases and prepares a matching APK for Android's installer. */
public final class VersionUpdateManager {
    private static final String TRACK = "haoyue-l-2023";
    private static final String TRACK_METADATA = "com.kooo.evcam.UPDATE_TRACK";
    private static final String RELEASES = "https://github.com/lanyuzx/EVCam-HaoYue-Releases/releases/";
    private static final String RELEASE_TAG = "haoyue-l-2023-stable";
    private static final String PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDOAq4AN+BCB3B5bZIyBA1FZIIyxqEcqkIMD9o0qBP7Stct34zjkWl62KHdHqoMfGvnpZejiQr9gTb/yMQY3hYQ==";
    private static final int MAX_MANIFEST = 64 * 1024;
    private static final long MAX_APK = 256L * 1024 * 1024;
    private static final Gson JSON = new Gson();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .followSslRedirects(false)
            .build();

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Call download;

    public VersionUpdateManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public interface UpdateCheckCallback {
        void onUpdateAvailable(Update update);
        void onNoUpdate();
        void onError(String error);
    }

    public interface DownloadCallback {
        void onProgress(int progress);
        void onComplete(File file);
        void onError(String error);
    }

    public static final class Update {
        String track;
        String flavor;
        String packageName;
        String versionName;
        long versionCode;
        long size;
        String sha256;
        String tag;
        String notes;
    }

    private static final class SignedManifest {
        String payload;
        String signature;
    }

    public String getCurrentVersion() {
        try {
            return installed().versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "unknown";
        }
    }

    private PackageInfo installed() throws PackageManager.NameNotFoundException {
        return context.getPackageManager().getPackageInfo(context.getPackageName(),
                PackageManager.GET_SIGNING_CERTIFICATES);
    }

    public void checkUpdate(UpdateCheckCallback callback) {
        Call request = HTTP.newCall(new Request.Builder()
                .url(RELEASES + "download/" + RELEASE_TAG + "/update-" + TRACK + "-" + BuildConfig.FLAVOR + ".json")
                .build());
        request.timeout().timeout(30, TimeUnit.SECONDS);
        HTTP.dispatcher().executorService().execute(() -> {
            try (Response response = request.execute()) {
                ResponseBody body = requireBody(response);
                if (body.source().request(MAX_MANIFEST + 1L)) {
                    throw new IOException("更新清单过大");
                }
                byte[] bytes = body.source().readByteArray();
                Update update = verifyManifest(bytes, PUBLIC_KEY, BuildConfig.FLAVOR, context.getPackageName());
                if (update.versionCode > installed().getLongVersionCode()) {
                    main.post(() -> callback.onUpdateAvailable(update));
                } else {
                    main.post(callback::onNoUpdate);
                }
            } catch (Exception e) {
                AppLog.w("VersionUpdate", "检查失败: " + e.getClass().getSimpleName());
                main.post(() -> callback.onError(userError(e, "更新清单校验失败")));
            }
        });
    }

    static Update verifyManifest(byte[] bytes, String publicKey, String flavor, String packageName)
            throws GeneralSecurityException, IOException {
        SignedManifest envelope = JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), SignedManifest.class);
        if (envelope == null || envelope.payload == null || envelope.signature == null) {
            throw new IOException("缺少更新清单签名");
        }
        byte[] payload = Base64.getDecoder().decode(envelope.payload);
        PublicKey key = KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)));
        java.security.Signature verifier = java.security.Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key);
        verifier.update(payload);
        if (!verifier.verify(Base64.getDecoder().decode(envelope.signature))) {
            throw new IOException("更新清单签名不匹配");
        }
        Update update = JSON.fromJson(new String(payload, StandardCharsets.UTF_8), Update.class);
        if (update == null || !TRACK.equals(update.track)
                || !flavor.equals(update.flavor) || !packageName.equals(update.packageName)
                || update.versionCode <= 0 || update.size <= 0 || update.size > MAX_APK
                || update.sha256 == null || !update.sha256.matches("[0-9a-f]{64}")
                || update.tag == null || !update.tag.matches("v[0-9][0-9A-Za-z._-]{0,63}")
                || update.versionName == null || !update.versionName.matches("[0-9][0-9A-Za-z._-]{0,63}")
                || (update.notes != null && update.notes.length() > 4000)) {
            throw new IOException("更新清单与当前版本不匹配或内容无效");
        }
        return update;
    }

    public synchronized void downloadApk(Update update, DownloadCallback callback) {
        if (download != null) {
            main.post(() -> callback.onError("已有更新正在下载"));
            return;
        }
        Call call = HTTP.newCall(new Request.Builder().url(RELEASES + "download/" + update.tag
                + "/EVCam-" + TRACK + "-" + update.flavor + ".apk").build());
        download = call;
        HTTP.dispatcher().executorService().execute(() -> downloadApk(call, update, callback));
    }

    private void downloadApk(Call call, Update update, DownloadCallback callback) {
        File partial = null;
        File ready = null;
        String error = null;
        try {
            File directory = new File(context.getCacheDir(), "updates");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建更新目录");
            if (directory.getUsableSpace() < update.size + 64L * 1024 * 1024) {
                throw new IOException("车机空间不足，无法下载更新");
            }
            partial = File.createTempFile("update-", ".part", directory);
            try (Response response = call.execute()) {
                saveApk(requireBody(response), partial, update, callback);
            }
            verifyApk(partial, update);
            if (call.isCanceled()) throw new IOException("下载已取消");
            File candidate = new File(directory, "EVCam-" + update.flavor + "-" + update.versionCode + ".apk");
            if (!partial.renameTo(candidate)) throw new IOException("无法保存更新包");
            ready = candidate;
        } catch (Exception e) {
            error = call.isCanceled() ? "下载已取消" : userError(e, "APK 校验或下载失败");
        } finally {
            if (partial != null && partial.exists()) partial.delete();
            download = null;
        }
        File result = ready;
        String message = error;
        if (result != null) main.post(() -> callback.onComplete(result));
        else main.post(() -> callback.onError(message));
    }

    private void saveApk(ResponseBody body, File partial, Update update, DownloadCallback callback)
            throws IOException, GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long bytes = 0;
        int last = -1;
        try (InputStream in = body.byteStream(); FileOutputStream out = new FileOutputStream(partial)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) != -1) {
                bytes += count;
                if (bytes > update.size) throw new IOException("APK 大小与清单不符");
                digest.update(buffer, 0, count);
                out.write(buffer, 0, count);
                int progress = (int) (bytes * 100 / update.size);
                if (progress != last) main.post(() -> callback.onProgress(progress));
                last = progress;
            }
        }
        if (bytes != update.size || !MessageDigest.isEqual(digest.digest(), decodeHex(update.sha256))) {
            throw new IOException("APK 大小或 SHA-256 校验失败");
        }
    }

    private void verifyApk(File file, Update update) throws Exception {
        PackageInfo current = installed();
        PackageInfo apk = context.getPackageManager().getPackageArchiveInfo(file.getPath(),
                PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_META_DATA);
        if (apk == null || !context.getPackageName().equals(apk.packageName)
                || apk.applicationInfo == null || apk.applicationInfo.metaData == null
                || !TRACK.equals(apk.applicationInfo.metaData.getString(TRACK_METADATA))
                || update.versionCode != apk.getLongVersionCode() || !update.versionName.equals(apk.versionName)
                || update.versionCode <= current.getLongVersionCode()
                || !java.util.Objects.equals(apk.sharedUserId, current.sharedUserId)
                || apk.signingInfo == null || current.signingInfo == null
                || !signers(apk).equals(signers(current)) || signers(apk).isEmpty()) {
            throw new IOException("APK 包名、版本、签名或安装类型不匹配");
        }
    }

    private static HashSet<Signature> signers(PackageInfo info) {
        return new HashSet<>(Arrays.asList(info.signingInfo.getApkContentsSigners()));
    }

    private static byte[] decodeHex(String hex) {
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    private static ResponseBody requireBody(Response response) throws IOException {
        HttpUrl url = response.request().url();
        if (!url.isHttps() || !(url.host().equals("github.com") || url.host().equals("release-assets.githubusercontent.com"))) {
            throw new IOException("更新下载地址无效");
        }
        if (response.code() == 404) throw new IOException("GitHub 尚无适用的正式更新，或发布仓库不可访问");
        if (!response.isSuccessful() || response.body() == null) throw new IOException("GitHub HTTP " + response.code());
        return response.body();
    }

    private static String userError(Exception e, String fallback) {
        if (e.getClass() == IOException.class && e.getMessage() != null) return e.getMessage();
        if (e instanceof IOException) return "无法连接 GitHub 或下载被中断";
        return fallback;
    }

    public void cancelDownload() {
        Call call = download;
        if (call != null) call.cancel();
    }
}
