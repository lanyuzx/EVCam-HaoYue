package com.kooo.evcam;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Environment;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 车机端一次性授权辅助。
 *
 * 把冗长的 adb key 授权命令写成一个脚本，车主只需要在
 * 应用管家 / 甲壳虫的终端里执行一条很短的命令：
 *
 *   su 0 sh /sdcard/evcam_setup.sh
 *
 * 脚本会：检查安装 -> 补存储权限 -> 打开一次 App 生成 key ->
 * 把 key 追加到 /data/misc/adb/adb_keys -> 打开 5555 端口。
 */
public final class EvsSetupHelper {

    public static final String SCRIPT_NAME = "evcam_setup.sh";

    private EvsSetupHelper() {
    }

    /** 生成授权脚本，优先放 /sdcard，失败则放 App 外部目录。 */
    public static File writeSetupScript(Context context) {
        String text = buildScript();
        File root = Environment.getExternalStorageDirectory();
        File target = new File(root, SCRIPT_NAME);
        if (tryWrite(target, text)) return target;

        File dir = context.getExternalFilesDir(null);
        if (dir == null) return null;
        target = new File(dir, SCRIPT_NAME);
        return tryWrite(target, text) ? target : null;
    }

    /** 给车主复制的短命令。 */
    public static String commandFor(File script) {
        return "su 0 sh " + script.getAbsolutePath();
    }

    public static void copyCommand(Context context, String command) {
        ClipboardManager cm =
                (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("EVCam setup", command));
        }
        Toast.makeText(context, "命令已复制，去终端粘贴执行", Toast.LENGTH_LONG).show();
    }

    private static boolean tryWrite(File target, String text) {
        try (FileOutputStream out = new FileOutputStream(target)) {
            out.write(text.getBytes("UTF-8"));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String buildScript() {
        return "#!/system/bin/sh\n"
                + "# EVCam one-time setup. Run as root: su 0 sh " + SCRIPT_NAME + "\n"
                + "PKG=com.kooo.evcam\n"
                + "KEY=/data/data/$PKG/files/adb/adbkey.pub\n"
                + "KEYS=/data/misc/adb/adb_keys\n"
                + "\n"
                + "pm path $PKG >/dev/null 2>&1 || { echo APP_NOT_INSTALLED; exit 1; }\n"
                + "\n"
                + "pm grant $PKG android.permission.READ_EXTERNAL_STORAGE 2>/dev/null\n"
                + "pm grant $PKG android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null\n"
                + "\n"
                + "# 打开一次 App，让它生成自己的 adb key\n"
                + "am start -n $PKG/.MainActivity >/dev/null 2>&1\n"
                + "sleep 12\n"
                + "\n"
                + "[ -s $KEY ] || { echo NO_KEY; exit 1; }\n"
                + "\n"
                + "touch $KEYS 2>/dev/null\n"
                + "K=$(cat $KEY)\n"
                + "if grep -qF \"$K\" $KEYS 2>/dev/null; then\n"
                + "  echo KEY_ALREADY_AUTHORIZED\n"
                + "else\n"
                + "  echo >> $KEYS\n"
                + "  echo \"$K\" >> $KEYS\n"
                + "fi\n"
                + "\n"
                + "setprop persist.adb.tcp.port 5555\n"
                + "setprop service.adb.tcp.port 5555\n"
                + "\n"
                + "echo INSTALL_OK\n"
                + "echo REBOOT_NOW\n";
    }
}
