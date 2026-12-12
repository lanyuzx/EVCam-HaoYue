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
    /** magisk su 探测结果缓存：false 表示已确认本机不可用，后续直接跳过探测。 */
    private static volatile boolean sMagiskSuChecked = false;
    private static volatile String sMagiskSuPath = null;

    private RootShell() {
    }

    public static boolean hasRoot() {
        if (findSu() != null) return true;
        // 平台版 shell 身份本身就是特权身份
        if (android.os.Process.myUid() == 2000) return true;
        // magisk 自带 su 可用也算
        String out = runViaMagisk("id", 8000);
        return out != null && out.contains("uid=0");
    }

    /** 等价于 su 0 sh -c "command"。失败返回带 NO_ROOT / ROOT_ERROR 的字符串。 */
    public static String run(String command, long timeoutMs) {
        String su = findSu();
        if (su == null) {
            // 兜底 1：magisk 自带的 su（车机上 Magisk 有时不在常规路径暴露 su）
            String viaMagisk = runViaMagisk(command, timeoutMs);
            if (viaMagisk != null) {
                AppLog.i(TAG, "root via magisk su");
                return viaMagisk;
            }
            // 兜底 2：平台版 shell 身份直接执行
            if (android.os.Process.myUid() == 2000) {
                AppLog.i(TAG, "root via shell identity (platform build)");
                return shellExec(command, timeoutMs);
            }
            return "NO_ROOT";
        }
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
                "/su/bin/su", "/debug_ramdisk/su", "/product/bin/su"
        };
        for (String su : candidates) {
            // 必须先试 "-c" 形式。这台车的 Magisk su 只认 `su -c <cmd>`，
            // 用 BSD 风格的 `su 0 <cmd>` 会静默返回空（不报错、无输出），
            // 导致明明有 root 却被判成没有。
            for (String form : new String[]{su + " -c id", su + " 0 id"}) {
                try {
                    Process p = new ProcessBuilder("sh", "-c", form)
                            .redirectErrorStream(true).start();
                    // 首次授权时 Magisk 会弹窗，给用户留足时间；其他候选路径快速失败。
                    long timeout = "su".equals(su) ? 30000 : 5000;
                    String out = read(p, timeout);
                    if (out != null && out.contains("uid=0")) {
                        sSuPath = su;
                        sChecked = 1;
                        AppLog.i(TAG, "root available via " + su + " (" + form + ")");
                        return su;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        // 不缓存失败：用户可能刚在 Magisk 弹窗里允许，重试应重新请求。
        sChecked = -1;
        AppLog.w(TAG, "root unavailable");
        return null;
    }

    /** 以本进程身份直接执行（平台版 = shell uid）。 */
    private static String shellExec(String command, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("sh", "-c", command)
                    .redirectErrorStream(true).start();
            String out = read(p, timeoutMs);
            return out == null ? "" : out;
        } catch (Throwable t) {
            return "SHELL_ERROR:" + t;
        }
    }

    /**
     * 无法通过普通 su 拿到 root 时的兜底：直接调用 magisk 自带的 su。
     *
     * <p>有些 Magisk 安装在车机上不会在常规路径暴露 su，但 {@code magisk su}
     * 一定可用（只要 magisk 二进制在）。用 shell 身份也能调起来。
     *
     * @return 输出；拿不到 root 返回 null
     */
    public static String runViaMagisk(String command, long timeoutMs) {
        // 失败要缓存：这台车 5 个 magisk 路径全不可用时，每次探测要 5×5s=25s，
        // 而 findSu() 是 synchronized 的，会把整个 App 的 root 检测卡死
        // （实车日志：Long monitor contention ... in RootShell.findSu() for 24.592s）。
        if (sMagiskSuChecked) {
            if (sMagiskSuPath == null) return null;
            return execViaMagiskPath(sMagiskSuPath, command, timeoutMs);
        }
        String[] magiskPaths = {
                "magisk", "/sbin/magisk", "/debug_ramdisk/magisk",
                "/system/bin/magisk", "/sbin/.magisk/magisk"
        };
        for (String m : magiskPaths) {
            try {
                // 先探测这个 magisk 能不能拿到 root，再执行真正的命令。
                // 直接看命令输出不可靠：失败时可能输出空或
                // “Run this command with root”，会被误判成成功。
                // 探测超时压到 2 秒：失败路径要快，成功路径本来就在毫秒级。
                Process probe = new ProcessBuilder("sh", "-c", m + " su 0 id")
                        .redirectErrorStream(true).start();
                String probeOut = read(probe, 2000);
                if (probeOut == null || !probeOut.contains("uid=0")) {
                    if (probeOut != null && !probeOut.trim().isEmpty()) {
                        AppLog.w(TAG, m + " su unavailable: " + probeOut.trim());
                    }
                    continue;
                }
                sMagiskSuPath = m;
                sMagiskSuChecked = true;
                return execViaMagiskPath(m, command, timeoutMs);
            } catch (Throwable ignored) {
            }
        }
        // 全部失败：记住“这台车 magisk su 不可用”，以后直接跳过
        sMagiskSuPath = null;
        sMagiskSuChecked = true;
        AppLog.w(TAG, "magisk su unavailable on this unit, cached");
        return null;
    }

    private static String execViaMagiskPath(String m, String command, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("sh", "-c",
                    m + " su 0 sh -c '" + command.replace("'", "'\\''") + "'")
                    .redirectErrorStream(true).start();
            String out = read(p, timeoutMs);
            if (out != null && !out.contains("not found")
                    && !out.contains("No such file")
                    && !out.contains("Run this command with root")) {
                return out;
            }
        } catch (Throwable ignored) {
        }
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
