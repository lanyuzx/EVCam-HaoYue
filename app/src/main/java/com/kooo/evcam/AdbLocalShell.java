package com.kooo.evcam;

import android.content.Context;
import android.util.Base64;

import com.tananaev.adblib.AdbBase64;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbCrypto;
import com.tananaev.adblib.AdbStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.concurrent.TimeUnit;

/**
 * 本地 ADB 客户端：通过 127.0.0.1:5555 连接车机自己的 adbd。
 *
 * 用途：App 没有 root，不能直接执行 /system/xbin/su；
 * 但 adbd 的 shell 用户属于 shell 组，可以执行 su 0。
 * 因此 App 用本地 ADB 打开一个 shell，再执行 root 脚本。
 *
 * 首次使用需要在车机上把 App 生成的 adbkey.pub 加入
 * /data/misc/adb/adb_keys，之后重启也不再需要。
 */
public class AdbLocalShell {

    private static final String TAG = "AdbLocalShell";
    private static final int ADB_PORT = 5555;
    private static final Object LOCK = new Object();
    private static volatile long sLastAdbdKickAt;

    public static File keyDir(Context context) {
        File dir = new File(context.getFilesDir(), "adb");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File publicKeyFile(Context context) {
        return new File(keyDir(context), "adbkey.pub");
    }

    private static AdbCrypto ensureCrypto(Context context) throws Exception {
        File dir = keyDir(context);
        File priv = new File(dir, "adbkey.pk8");
        File pub = new File(dir, "adbkey.pub.der");
        File pubAdb = new File(dir, "adbkey.pub");

        AdbBase64 base64 = data -> Base64.encodeToString(data, Base64.NO_WRAP);
        if (priv.exists() && pub.exists() && pubAdb.exists()) {
            return AdbCrypto.loadAdbKeyPair(base64, priv, pub);
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        writeFile(priv, keyPair.getPrivate().getEncoded());
        writeFile(pub, keyPair.getPublic().getEncoded());

        AdbCrypto crypto = AdbCrypto.loadAdbKeyPair(base64, keyPair);
        byte[] payload = crypto.getAdbPublicKeyPayload();
        String key = new String(payload, "UTF-8").replace("\0", "");
        writeFile(pubAdb, key.getBytes("UTF-8"));
        AppLog.i(TAG, "generated adb key: " + pubAdb.getAbsolutePath());
        return crypto;
    }

    private static void writeFile(File file, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }

    /**
     * 尝试自己打开车机本地 ADB 端口。平台版 sharedUserId=shell 才能改这些属性；
     * 普通版失败时保持原样，不影响已有的 5555 连接。
     */
    private static void kickAdbd() {
        int uid = android.os.Process.myUid();
        if (uid != 2000 && uid != 1000) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (sLastAdbdKickAt > 0 && now - sLastAdbdKickAt < 60_000) return;
        sLastAdbdKickAt = now;
        try {
            Process p = new ProcessBuilder("sh", "-c",
                    "setprop service.adb.tcp.port 5555 && "
                            + "setprop ctl.restart adbd")
                    .redirectErrorStream(true).start();
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroy();
                AppLog.w(TAG, "kick adbd timed out; root bridge not confirmed");
            } else {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[512];
                int count;
                while ((count = p.getInputStream().read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                AppLog.i(TAG, "kick adbd exit=" + p.exitValue()
                        + " output=" + output.toString("UTF-8").trim());
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "kick adbd failed: " + t.getMessage());
        }
    }

    private static Socket connectLocal() throws Exception {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", ADB_PORT), 750);
            return socket;
        } catch (Exception e) {
            socket.close();
            throw e;
        }
    }

    /**
     * 执行一个 root shell 命令。adbd 本身是 root 时直接用 shell:，
     * 否则用 su 0 sh -c。
     */
    public static String runRoot(Context context, String command) throws Exception {
        synchronized (LOCK) {
            AdbCrypto crypto = ensureCrypto(context);
            Socket socket;
            try {
                socket = connectLocal();
            } catch (Exception first) {
                // 车机重启后 5555 可能被关掉。平台版 uid=2000 可以自己
                // 打开端口并重启 adbd，不需要用户再去找银河小助手。
                kickAdbd();
                socket = null;
                Exception last = first;
                // adbd 重启速度并不固定，端口可连接才算本阶段完成。
                for (int i = 0; i < 10; i++) {
                    Thread.sleep(400);
                    try {
                        socket = connectLocal();
                        break;
                    } catch (Exception e) {
                        last = e;
                    }
                }
                if (socket == null) {
                    throw new java.io.IOException("local adb port unavailable after retry", last);
                }
            }
            socket.setSoTimeout(20000);
            AdbConnection connection = null;
            AdbStream stream = null;
            try {
                connection = AdbConnection.create(socket, crypto);
                if (!connection.connect(8, TimeUnit.SECONDS, true)) {
                    throw new RuntimeException("adb connect timeout");
                }

                String destination = "shell:" + command;
                stream = connection.open(destination);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                try {
                    while (true) {
                        byte[] data = stream.read();
                        if (data == null) break;
                        output.write(data);
                    }
                } catch (Exception ignored) {
                    // stream closed
                }
                String text = output.toString("UTF-8");
                AppLog.i(TAG, "adb command done: " + text.trim());
                return text;
            } finally {
                try { if (stream != null) stream.close(); } catch (Exception ignored) {}
                try { if (connection != null) connection.close(); } catch (Exception ignored) {}
                try { socket.close(); } catch (Exception ignored) {}
            }
        }
    }
}
