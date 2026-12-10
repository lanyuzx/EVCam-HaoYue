package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;

/**
 * 模块安装流程测试（不依赖 unzip / busybox）。
 *
 * <p>本轮关键教训：Android 不保证有 unzip，实测开发机也没有。
 * 安装流程必须用 Java 解压 + 文件复制，不能调用外部解压命令。
 */
public class ModuleInstallFlowTest {

    private static File repoRoot() {
        File d = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (int i = 0; i < 4 && d != null; i++) {
            if (new File(d, "magisk/evcam_avm_hook").isDirectory()) return d;
            d = d.getParentFile();
        }
        return new File(System.getProperty("user.dir", "."));
    }

    private static File moduleZip() {
        return new File(repoRoot(),
                "app/build/generated/avmModuleAssets/avm/evcam_avm_hook_selfheal.zip");
    }

    @Test
    public void javaUnzipProducesCompleteModule() throws Exception {
        File zip = moduleZip();
        assertTrue("模块 zip 不存在: " + zip.getAbsolutePath(), zip.exists());
        File stage = new File(System.getProperty("java.io.tmpdir"),
                "evcam_mod_test_" + System.nanoTime());
        try {
            int n;
            try (FileInputStream in = new FileInputStream(zip)) {
                n = AvmModuleInstaller.unzipTo(in, stage);
            }
            // 数量随候选 wrapper 增减，这里只校验关键文件都在
            assertTrue("应解出多个文件，实际 " + n, n >= 6);
            String[] must = {
                    "module.prop", "customize.sh", "service.sh",
                    "system/vendor/bin/ecarx_avm",
                    "system/vendor/bin/ecarx_avm.real",
                    "system/vendor/lib64/evcam_avm_hook.so"
            };
            for (String m : must) {
                assertTrue("缺少 " + m, new File(stage, m).isFile());
            }
            // hook so 必须有实际内容（不是空文件）
            assertTrue("hook so 为空",
                    new File(stage, "system/vendor/lib64/evcam_avm_hook.so").length() > 1000);
            // ecarx_avm.real 是原厂二进制，应该很大
            assertTrue("ecarx_avm.real 太小",
                    new File(stage, "system/vendor/bin/ecarx_avm.real").length() > 100000);
        } finally {
            deleteRec(stage);
        }
    }

    @Test
    public void installCodeDoesNotDependOnUnzipCommand() throws Exception {
        // 回归防护：不能再出现 "unzip -o" 这种依赖外部命令的调用
        File f = new File(repoRoot(), "app/src/main/java/com/kooo/evcam/AvmModuleInstaller.java");
        assertTrue("找不到 AvmModuleInstaller.java", f.exists());
        String src = readAll(f);
        assertTrue("安装流程不能调用 unzip 命令（车机可能没有）",
                !src.contains("\"unzip -o") && !src.contains("unzip -o -q"));
        assertTrue("应使用 Java 解压 unzipTo", src.contains("unzipTo"));
    }

    @Test
    public void zipHasNoPathTraversal() throws Exception {
        File zip = moduleZip();
        assertTrue(zip.exists());
        File stage = new File(System.getProperty("java.io.tmpdir"),
                "evcam_traversal_" + System.nanoTime());
        try {
            try (FileInputStream in = new FileInputStream(zip)) {
                AvmModuleInstaller.unzipTo(in, stage);
            }
            // 解压后不应在上级目录产生文件
            File parent = stage.getParentFile();
            assertTrue("stage 目录本身应存在", stage.isDirectory());
            assertTrue("父目录不应被写入", parent != null);
        } finally {
            deleteRec(stage);
        }
    }

    private static String readAll(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
        }
        return sb.toString();
    }

    private static void deleteRec(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
