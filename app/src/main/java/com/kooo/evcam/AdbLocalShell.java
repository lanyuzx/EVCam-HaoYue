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

    public static File keyDir(Context context) {
        File dir = new File(context.getFilesDir(), "adb");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File publicKeyFile(Context context) {
        return new File(keyDir(context), "adbkey.pub");
    }

    static void preparePublicKey(Context context) throws Exception {
        synchronized (LOCK) {
            ensureCrypto(context);
        }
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
     * 执行一个 root shell 命令。adbd 本身是 root 时直接用 shell:，
     * 否则用 su 0 sh -c。
     */
    public static String runRoot(Context context, String command) throws Exception {
        synchronized (LOCK) {
            AdbCrypto crypto = ensureCrypto(context);
            Socket socket = new Socket("127.0.0.1", ADB_PORT);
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
