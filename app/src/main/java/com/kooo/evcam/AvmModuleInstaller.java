package com.kooo.evcam;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 从 APK 内置 zip 自动安装/更新 Magisk 模块。
 *
 * <p><b>为什么需要</b>：以前模块只能靠用户手动在 Magisk 里刷，
 * 装完 APK 不刷模块 → AVM 采集端永远起不来，界面只显示"模块未安装"。
 * 这里把内置的 {@code evcam_avm_hook_selfheal.zip} 直接解到
 * {@code /data/adb/modules/evcam_avm_hook}，实现"装 APK 即装模块"。
 *
 * <p><b>安全</b>：只写自己的模块目录，不碰其它模块、不碰 vendor 分区原则——
 * Magisk 下一次开机才会把 overlay 挂上去，不会破坏当前系统。
 * 安装后需要重启原厂 AVM 让 wrapper 生效，这一步由调用方负责。
 */
public final class AvmModuleInstaller {

    private static final String TAG = "AvmModuleInstaller";
    /** Magisk 模块目录。 */
    private static final String MODULE_ROOT = "/data/adb/modules/evcam_avm_hook";
    /** 写到这里表示"下次开机生效"，本次已装好但需重启。 */
    private static final String UPDATE_DIR = "/data/adb/modules_update/evcam_avm_hook";

    private AvmModuleInstaller() {}

    /** 安装结果。 */
    public static final class Result {
        public final boolean ok;
        public final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }

        @Override
        public String toString() {
            return (ok ? "OK: " : "FAIL: ") + message;
        }
    }

    /**
     * 把 APK 内置模块解包并写入 Magisk 模块目录。
     *
     * <p>流程：解压到临时目录 → 校验关键文件 → 覆盖到模块目录 → 设置权限 → 置 turn 标记。
     *
     * @param replace true 表示覆盖已存在的模块（更新场景）
     */
    public static Result install(Context context, boolean replace) {
        File stageDir = null;
        try {
            // 1. 用 Java 解压到 App 私有目录。
            //    Android 不保证有 unzip/busybox（实测很多车机没有），
            //    依赖外部命令会导致"自动安装永远失败"。Java 解压零依赖。
            File cacheDir = new File(context.getFilesDir(), "avm_module");
            if (!cacheDir.exists() && !cacheDir.mkdirs()) {
                return new Result(false, "无法创建缓存目录");
            }
            stageDir = new File(cacheDir, "stage");
            deleteRec(stageDir);
            int count;
            try (InputStream in = context.getAssets().open(AvmColdStartRecovery.MODULE_ASSET)) {
                count = unzipTo(in, stageDir);
            }
            if (count <= 0) {
                return new Result(false, "内置模块解压失败（文件数 0）");
            }
            // 本地先校验，缺文件就别去动系统目录
            if (!new File(stageDir, "module.prop").isFile()
                    || !new File(stageDir, "system/vendor/lib64/evcam_avm_hook.so").isFile()) {
                return new Result(false, "内置模块内容不完整（缺 module.prop 或 hook so）");
            }

            // 2. 把已解好的文件搬进 Magisk 模块目录。
            //    多级降级：任何一级成功都算装好，避免卡在单一失败点。
            //      A. staging + 校验 + 原子替换（最安全，可回滚）
            //      B. 原子替换失败 → 清空目标后直接复制
            //      C. /data/adb/modules 不可写 → 改写 /data/adb/modules_update
            String dir = replace ? MODULE_ROOT : UPDATE_DIR;
            String src = stageDir.getAbsolutePath();
            String script =
                    "SRC='" + src + "'; "
                            + "[ -f \"$SRC/module.prop\" ] || { echo INSTALL_NO_SRC; exit 10; }; "
                            + "try_install() { "
                            + "D=\"$1\"; S=\"$1.staging\"; "
                            + "rm -rf \"$S\" 2>/dev/null; mkdir -p \"$S\" 2>/dev/null || return 11; "
                            + "cp -R \"$SRC/.\" \"$S/\" 2>/dev/null "
                            + "|| busybox cp -R \"$SRC/.\" \"$S/\" 2>/dev/null "
                            + "|| cp -r \"$SRC/.\" \"$S/\" 2>/dev/null "
                            + "|| { rm -rf \"$S\" 2>/dev/null; return 12; }; "
                            + "{ [ -f \"$S/module.prop\" ] && [ -f \"$S/system/vendor/lib64/evcam_avm_hook.so\" ]; } "
                            + "|| { rm -rf \"$S\" 2>/dev/null; return 13; }; "
                            + "rm -rf \"$D.bak\" 2>/dev/null; "
                            + "[ -d \"$D\" ] && mv \"$D\" \"$D.bak\" 2>/dev/null; "
                            + "if mv \"$S\" \"$D\" 2>/dev/null; then rm -rf \"$D.bak\" 2>/dev/null; return 0; fi; "
                            + "[ -d \"$D.bak\" ] && mv \"$D.bak\" \"$D\" 2>/dev/null; "
                            + "rm -rf \"$S\" 2>/dev/null; "
                            + "mkdir -p \"$D\" 2>/dev/null || return 14; "
                            + "cp -R \"$SRC/.\" \"$D/\" 2>/dev/null "
                            + "|| busybox cp -R \"$SRC/.\" \"$D/\" 2>/dev/null; "
                            + "{ [ -f \"$D/module.prop\" ] && [ -f \"$D/system/vendor/lib64/evcam_avm_hook.so\" ]; } "
                            + "|| return 14; "
                            + "return 0; }; "
                            + "if try_install '" + MODULE_ROOT + "'; then DST='" + MODULE_ROOT + "'; "
                            + "elif try_install '" + UPDATE_DIR + "'; then DST='" + UPDATE_DIR + "'; "
                            + "echo INSTALL_USED_UPDATE; "
                            + "else echo INSTALL_MKDIR_FAIL; exit 11; fi; "
                            + "chmod 755 \"$DST/service.sh\" \"$DST/customize.sh\" 2>/dev/null; "
                            + "chmod 755 \"$DST/system/vendor/bin/ecarx_avm\" "
                            + "\"$DST/system/vendor/bin/ecarx_avm.real\" 2>/dev/null; "
                            + "chmod 644 \"$DST/system/vendor/lib64/evcam_avm_hook.so\" 2>/dev/null; "
                            + "touch \"$DST/update\"; "
                            + "echo INSTALL_OK";
            String out = EvsCaptureStarter.runRootWithTimeout(context, script, 25000);
            if (out == null || !out.contains("INSTALL_OK")) {
                AppLog.w(TAG, "module install script failed: " + out);
                String why = "复制到模块目录失败";
                if (out != null) {
                    if (out.contains("INSTALL_COPY_FAIL")) why = "复制文件失败";
                    else if (out.contains("INSTALL_VERIFY_FAIL")) why = "复制后缺少关键文件";
                    else if (out.contains("INSTALL_MOVE_FAIL")) why = "替换模块目录失败";
                    else if (out.contains("INSTALL_NO_SRC")) why = "本地解压目录为空";
                    else if (out.contains("INSTALL_MKDIR_FAIL")) why = "无法创建模块目录";
                }
                return new Result(false, why + "：" + (out == null ? "null" : out.trim()));
            }

            // 2.5 自动适配：探测真实 AVM 进程名，为它准备原厂二进制备份。
            //     模块包里只有 ecarx_avm.real；其它批次必须从系统分区现取。
            String adapt = prepareRealBinary(context, dir);
            AppLog.i(TAG, "prepareRealBinary: " + adapt);
            if (adapt != null && adapt.startsWith("FAIL")) {
                return new Result(false, adapt);
            }

            // 3. 校验落地。
            //    注意：脚本可能降级写到 modules_update，所以两个位置都要查，
            //    否则会在“其实装成功了”的情况下误报校验失败。
            String verify = EvsCaptureStarter.runRootCommand(context,
                    "for d in " + MODULE_ROOT + " " + UPDATE_DIR + "; do "
                            + "if [ -f \"$d/module.prop\" ] && "
                            + "[ -f \"$d/system/vendor/lib64/evcam_avm_hook.so\" ]; then "
                            + "echo VERIFY_OK:$d; fi; done");
            String verifiedDir = null;
            if (verify != null) {
                for (String line : verify.split("\n")) {
                    String t2 = line.trim();
                    if (t2.startsWith("VERIFY_OK:")) {
                        verifiedDir = t2.substring("VERIFY_OK:".length()).trim();
                    }
                }
            }
            boolean ok = verifiedDir != null;
            AppLog.i(TAG, "install -> " + dir + " verified=" + verifiedDir
                    + " out=" + (out == null ? "null" : out.trim()));
            if (!ok) {
                return new Result(false, "文件未落地，校验失败（"
                        + MODULE_ROOT + " 与 " + UPDATE_DIR + " 都没有关键文件）");
            }
            return new Result(true, "模块已写入 " + verifiedDir
                    + (adapt == null ? "" : "（" + adapt + "）"));
        } catch (Throwable t) {
            AppLog.e(TAG, "install failed", t);
            return new Result(false, String.valueOf(t));
        } finally {
            // 无论成败都清掉本地解压目录，避免占空间
            if (stageDir != null) deleteRec(stageDir);
        }
    }

    /**
     * 为实际在用的 AVM 进程名准备原厂二进制备份。
     *
     * <p>模块包里只带 {@code ecarx_avm.real} 一份。如果这台车的 AVM 叫别的名字
     * （{@code ecarx_surround} / {@code ecarx_panorama} …），就必须从
     * {@code /vendor/bin/<name>} 现拷一份成 {@code <name>.real}，
     * 否则 wrapper 起来后找不到原厂二进制，原车 360 会打不开。
     *
     * <p>只在该名字还没有 {@code .real} 时才复制，避免把 wrapper 自己当作原厂。
     *
     * @return null 表示用自带备份；否则返回说明文字（FAIL 开头表示失败）
     */
    private static String prepareRealBinary(Context context, String dir) {
        // 候选表与 service.sh / customize.sh / App 适配器保持一致
        StringBuilder cand = new StringBuilder();
        for (String c : CarFirmwareAdapter.avmProcessCandidates()) {
            if (cand.length() > 0) cand.append(' ');
            cand.append(c);
        }
        String candidates = cand.toString();
        String script =
                "DST='" + dir + "'; "
                        + "FOUND=''; "
                        // 1) 依次看 /vendor/bin 里哪个候选存在且不是 wrapper
                        + "for n in " + candidates + "; do "
                        + "  f=\"/vendor/bin/$n\"; "
                        + "  [ -x \"$f\" ] || [ -f \"$f\" ] || continue; "
                        + "  [ -f \"${f}.real\" ] && { FOUND=\"$n:hasbak\"; break; }; "
                        + "  head -c 2 \"$f\" 2>/dev/null | grep -q '#!' && continue; "
                        + "  FOUND=\"$n:need\"; break; "
                        + "done; "
                        // 2) 候选表没命中：扫 /vendor/bin
                        + "if [ -z \"$FOUND\" ]; then "
                        + "  for f in /vendor/bin/*; do "
                        + "    b=${f##*/}; "
                        + "    case \"$b\" in *avm*|*surround*|*panorama*|*AVM*) ;; *) continue ;; esac; "
                        + "    case \"$b\" in *.real|*kooo*|*evcam*) continue ;; esac; "
                        + "    head -c 2 \"$f\" 2>/dev/null | grep -q '#!' && continue; "
                        + "    FOUND=\"$b:need\"; break; "
                        + "  done; "
                        + "fi; "
                        + "[ -z \"$FOUND\" ] && { echo ADAPT_NONE; exit 0; }; "
                        + "NAME=${FOUND%%:*}; MODE=${FOUND##*:}; "
                        // 3) 需要时备份
                        + "if [ \"$MODE\" = need ]; then "
                        + "  cp -f \"/vendor/bin/$NAME\" \"$DST/system/vendor/bin/${NAME}.real\" "
                        + "  || { echo ADAPT_COPY_FAIL; exit 0; }; "
                        + "  chmod 755 \"$DST/system/vendor/bin/${NAME}.real\" 2>/dev/null; "
                        + "  echo \"ADAPT_OK:$NAME\"; exit 0; "
                        + "fi; "
                        + "echo \"ADAPT_EXISTS:$NAME\"";
        String out = EvsCaptureStarter.runRootWithTimeout(context, script, 20000);
        if (out == null) return "FAIL 探测原厂二进制失败：无输出";
        String t = out.trim();
        if (t.contains("ADAPT_OK:")) {
            String name = t.substring(t.indexOf("ADAPT_OK:") + 9).trim();
            int nl = name.indexOf('\n');
            if (nl > 0) name = name.substring(0, nl);
            return "已备份 " + name + " 的原厂二进制";
        }
        if (t.contains("ADAPT_EXISTS:")) {
            return null;   // 已有备份，使用模块自带
        }
        if (t.contains("ADAPT_COPY_FAIL")) {
            return "FAIL 无法备份原厂二进制（权限不足？）";
        }
        if (t.contains("ADAPT_NONE")) {
            // 两种情况都返回 ADAPT_NONE：真的没有 AVM 二进制，或模块已生效
            // （/vendor/bin 里全是 wrapper）。后者是正常的更新场景，不能当失败。
            if (AvmColdStartRecovery.isOverlayActive(context)) {
                return null;
            }
            return "FAIL 没找到原厂 AVM 二进制，模块无法接管";
        }
        return "FAIL 探测结果无法识别：" + t;
    }

    /** 递归删除目录。 */
    private static void deleteRec(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /**
     * Java 侧解压 zip 到指定目录（不依赖 shell 的 unzip）。
     *
     * @return 解压的文件数；0 表示失败
     */
    static int unzipTo(InputStream zipIn, File destDir) throws Exception {
        if (destDir == null) return 0;
        if (!destDir.exists() && !destDir.mkdirs()) return 0;
        int count = 0;
        try (ZipInputStream zin = new ZipInputStream(zipIn)) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zin.getNextEntry()) != null) {
                File target = new File(destDir, e.getName());
                // 防目录穿越
                String canonical = target.getCanonicalPath();
                if (!canonical.startsWith(destDir.getCanonicalPath())) continue;
                if (e.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                } else {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (OutputStream out = new FileOutputStream(target)) {
                        int n;
                        while ((n = zin.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    count++;
                }
                zin.closeEntry();
            }
        }
        return count;
    }
}
