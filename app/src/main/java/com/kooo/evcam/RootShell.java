package com.kooo.evcam;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * 很薄的 root 执行封装：23 款安装模块、写试用记录、重启都走这里。
 * 只在确实需要 root 的功能里调用，避免启动时无谓地弹 Magisk 授权。
 */
public final class RootShell {

    private static final String TAG = "RootShell";

    private static volatile String sSuPath;
    private static volatile int sChecked = -1;

    private RootShell() {
    }

    public static boolean hasRoot() {
        return findSu() != null;
    }

    /** 等价于 su 0 sh -c "command"。失败返回带 NO_ROOT / ROOT_ERROR 的字符串。 */
    public static String run(String command, long timeoutMs) {
        String su = findSu();
        if (su == null) return "NO_ROOT";
        try {
            String quoted = command.replace("'", "'\\''");
            Process p = new ProcessBuilder("sh", "-c",
                    su + " 0 sh -c '" + quoted + "'")
                    .redirectErrorStream(true).start();
            return read(p, timeoutMs);
        } catch (Throwable t) {
            AppLog.e(TAG, "run failed: " + command, t);
            return "ROOT_ERROR:" + t;
        }
    }

    private static synchronized String findSu() {
        if (sChecked != -1) return sChecked == 1 ? sSuPath : null;
        String[] candidates = {
                "su", "/system/xbin/su", "/system/bin/su", "/sbin/su",
                "/su/bin/su", "/debug_ramdisk/su"
        };
        for (String su : candidates) {
            try {
                Process p = new ProcessBuilder(su, "0", "id")
                        .redirectErrorStream(true).start();
                // 首次授权时 Magisk 会弹窗，给用户留足时间；其他候选路径快速失败。
                long timeout = "su".equals(su) ? 30000 : 5000;
                String out = read(p, timeout);
                if (out.contains("uid=0")) {
                    sSuPath = su;
                    sChecked = 1;
                    AppLog.i(TAG, "root available via " + su);
                    return su;
                }
            } catch (Throwable ignored) {
            }
        }
        // 不缓存失败：用户可能刚在 Magisk 弹窗里允许，重试应重新请求。
        sChecked = -1;
        AppLog.w(TAG, "root unavailable");
        return null;
    }

    private static String read(Process p, long timeoutMs) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            } catch (Throwable ignored) {
            }
        });
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroy();
            }
            reader.join(800);
        } catch (Throwable ignored) {
            p.destroy();
        }
        try {
            return buf.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}
