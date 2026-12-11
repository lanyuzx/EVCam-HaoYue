package com.kooo.evcam;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * 23 款 VF11-A2 / IHU518G：把内置的 evcam_avm_hook Magisk 模块安装到车机。
 *
 * <p>APK 只负责取流，真正的采集端是注入到原厂 ecarx_avm 的 LD_PRELOAD hook。
 * 模块文件随 APK 一起分发（assets/avm_hook/evcam_avm_hook.zip），首次启动时
 * 由 App 通过 root 调用 {@code magisk --install-module} 安装，重启一次后生效。</p>
 */
public final class AvmHookInstaller {

    private static final String TAG = "AvmHookInstaller";

    /** Magisk 模块 ID，与 magisk/evcam_avm_hook/module.prop 保持一致。 */
    public static final String MODULE_ID = "evcam_avm_hook";

    /**
     * 内置模块资源。
     *
     * <p>这份 zip 由 Gradle 的 {@code packageAvmModule} 任务从 {@code magisk/evcam_avm_hook}
     * 现场打包，包含全部候选 wrapper 和当次编译的 hook .so。
     * 以前这里指向 {@code avm_hook/evcam_avm_hook.zip}——那是手工放进去的快照，
     * 只有 1 个 wrapper 和旧 .so，界面装模块就装回了旧版本。两处资源合并成一份。
     */
    private static final String ASSET_ZIP = "avm/evcam_avm_hook_selfheal.zip";
    private static final String MODULE_DIR = "/data/adb/modules/" + MODULE_ID;
    private static final String TMP_ZIP = "/data/local/tmp/evcam_avm_hook.zip";

    private static final String PREFS = "evcam_avm_hook";
    private static final String KEY_INSTALLED = "installed";

    private AvmHookInstaller() {
    }

    public static final class Result {
        public final boolean ok;
        public final String message;

        public Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message == null ? "" : message;
        }
    }

    /** 是否是 23 款（无 EVS、走 AVM hook）车机。 */
    public static boolean isSupported(Context context) {
        return AppConfig.isAvmHookDevice()
                || (context != null && CaptureProbe.hasAvmHookSignal(context));
    }

    /**
     * 是否已经通过本 App 成功安装过模块。
     * 用本地标记避免每次启动都去请求 root；实际是否生效仍以 @evcam_avm 出流为准。
     */
    public static boolean isMarkedInstalled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_INSTALLED, false);
    }

    public static void markInstalled(Context context, boolean installed) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_INSTALLED, installed).commit();
    }

    /** 读取 /data/adb/modules 下是否已经有该模块。 */
    public static boolean isModuleInstalled() {
        String cmd = "if [ -d " + MODULE_DIR + " ]; then echo INSTALLED; "
                + "else echo MISSING; fi";
        // 平台版没有 su，必须用自己的 shell 身份执行，否则永远是 MISSING。
        String out = android.os.Process.myUid() == 2000
                ? runAsShell(cmd, 10000)
                : RootShell.run(cmd, 10000);
        return out.contains("INSTALLED");
    }

    /**
     * 安装/更新内置模块。会阻塞当前线程，必须在后台线程调用。
     * 成功后需要重启车机，模块才会在开机时挂载。
     */
    public static Result install(Context context) {
        if (!isSupported(context)) {
            return new Result(false, "当前车型不是 23 款 VF11-A2 / IHU518G");
        }

        File zip = new File(context.getCacheDir(), MODULE_ID + ".zip");
        try {
            copyAsset(context, ASSET_ZIP, zip);
        } catch (Throwable t) {
            AppLog.e(TAG, "extract module zip failed", t);
            return new Result(false, "释放内置模块失败: " + t);
        }

        // 平台版（uid=2000）本身就有 shell 身份，不需要 su 就能执行特权命令。
        // 以前这里只认 RootShell.hasRoot()（找得到 su 二进制），平台版车机没有 su
        // 就会被直接判成“没有 root”，模块永远装不上——实车日志里
        // “direct su available=false … five paths missing” + “RootShell: root unavailable”
        // 就是这个原因。
        boolean shellIdentity = android.os.Process.myUid() == 2000;
        if (!shellIdentity && !RootShell.hasRoot()) {
            return new Result(false, "没有拿到 root 权限。请在 Magisk 弹窗中允许 EVCam，"
                    + "并确认车机已刷 Magisk。");
        }

        // 使用脚本文件，避免多层 shell 引号转义问题。
        File script = new File(context.getCacheDir(), "install_avm_hook.sh");
        String body = "#!/system/bin/sh\n"
                + "ZIP=\"" + zip.getAbsolutePath() + "\"\n"
                + "MAGISK=\"\"\n"
                + "for m in /sbin/magisk /debug_ramdisk/magisk /system/bin/magisk "
                + "/sbin/.magisk/magisk; do\n"
                + "  [ -x \"$m\" ] && MAGISK=\"$m\" && break\n"
                + "done\n"
                + "if [ -z \"$MAGISK\" ]; then\n"
                + "  MAGISK=\"$(command -v magisk 2>/dev/null)\"\n"
                + "fi\n"
                + "if [ -z \"$MAGISK\" ]; then\n"
                + "  echo NO_MAGISK\n"
                + "  exit 10\n"
                + "fi\n"
                + "echo MAGISK=$MAGISK\n"
                + "cp \"$ZIP\" " + TMP_ZIP + " || exit 11\n"
                + "chmod 644 " + TMP_ZIP + "\n"
                + "\"$MAGISK\" --install-module " + TMP_ZIP + "\n"
                + "rc=$?\n"
                + "echo MAGISK_EXIT:$rc\n"
                + "rm -f " + TMP_ZIP + "\n"
                + "exit $rc\n";
        try {
            writeText(script, body);
        } catch (Throwable t) {
            AppLog.e(TAG, "write install script failed", t);
            return new Result(false, "写入安装脚本失败: " + t);
        }

        AppLog.i(TAG, "installing bundled module: " + zip.getAbsolutePath()
                + " shellIdentity=" + shellIdentity);
        // 平台版直接以自身 shell uid 执行；其余走 su。
        String out = shellIdentity
                ? runAsShell("sh " + script.getAbsolutePath(), 180000)
                : RootShell.run("sh " + script.getAbsolutePath(), 180000);
        AppLog.i(TAG, "magisk install output: " + out.trim());

        if (out.contains("NO_MAGISK")) {
            return new Result(false, "没有找到 magisk 命令，请确认车机已正确刷入 Magisk。");
        }
        if (!out.contains("MAGISK_EXIT:0")) {
            String tail = out.length() > 600 ? out.substring(out.length() - 600) : out;
            return new Result(false, "Magisk 安装模块失败：\n" + tail.trim());
        }
        if (!isModuleInstalled()) {
            return new Result(false, "Magisk 返回成功，但没有找到 " + MODULE_DIR
                    + "。请检查 Magisk 版本或手动刷入模块。");
        }
        markInstalled(context, true);
        // 模块装好说明 root 已授权，把试用记录补一份到 /data/local/tmp。
        TrialManager.persistRootRecordNow(context);
        return new Result(true, "采集模块安装成功，重启车机后生效。");
    }

    /** 立即重启车机（需要 root）。root 授权可能弹窗，放到后台线程，避免卡 UI。 */
    public static void reboot() {
        new Thread(() -> {
            if (android.os.Process.myUid() == 2000) {
                runAsShell("reboot", 5000);
            } else {
                RootShell.run("reboot", 5000);
            }
        }, "AvmHookReboot").start();
    }

    /**
     * 以本进程身份（平台版 = shell uid 2000）直接执行命令，不经过 su。
     *
     * <p>平台版声明了 {@code sharedUserId="android.uid.shell"}，本身就带 shell 权限，
     * 车机上通常也没有 su 二进制。只认 su 会让平台版被判成“没有 root”。
     */
    static String runAsShell(String command, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("sh", "-c", command)
                    .redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            return sb.toString();
        } catch (Throwable t) {
            return "SHELL_ERROR: " + t;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void copyAsset(Context context, String asset, File out)
            throws Exception {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = context.getAssets().open(asset);
             FileOutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    private static void writeText(File file, String text) throws Exception {
        try (FileOutputStream os = new FileOutputStream(file)) {
            os.write(text.getBytes("UTF-8"));
        }
    }

}
