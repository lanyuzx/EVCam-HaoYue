package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Magisk 模块脚本与内置 zip 的一致性测试。
 *
 * <p>本轮实车"采集端起不来"的根因之一：模块的 customize.sh 写死 226 固件并在
 * 其它批次直接 abort，service.sh 同样写死指纹。这里把规则钉死，防止回归。
 */
public class MagiskModuleScriptTest {

    /** 复刻 customize.sh / service.sh 的判断（大小写形态全覆盖，不用 tr）。 */
    static boolean shellMatchesPlatform(String allProps) {
        String p = allProps == null ? "" : allProps;
        // 与脚本里 *[Hh][Aa][Oo][Yy][Uu][Ee]* 等 case 等价
        return p.contains("IHU518") || p.contains("ihu518") || p.contains("Ihu518")
                || p.contains("VF11") || p.contains("vf11") || p.contains("Vf11")
                || p.toLowerCase(java.util.Locale.US).contains("haoyue");
    }

    @Test
    public void acceptsAllHaoyueFirmwareVersions() {
        String[] props = {
                "ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys",
                "ecarx/IHU518G/IHU518G:9/PQ/218:user/dev-keys",
                "ecarx/IHU518G/IHU518G:9/PQ/230:user/release-keys",
                "ecarx/IHU518A/IHU518A:9/PQ/300:user/dev-keys",
                "ecarx/VF11/VF11_A2:9/PQ/240:user/dev-keys",
                "Haoyue L",
        };
        for (String p : props) {
            assertTrue("should accept: " + p, shellMatchesPlatform(p));
        }
    }

    @Test
    public void rejectsOtherModels() {
        assertTrue(!shellMatchesPlatform("ecarx/VX11/VX11_A3:9/PQ/150:user/dev-keys"));
        assertTrue(!shellMatchesPlatform("ecarx/E5/E5:10/QKQ/100:user/release-keys"));
        assertTrue(!shellMatchesPlatform(""));
    }

    /** 从 user.dir 往上找到工程根（含 magisk 目录的那层）。 */
    private static File repoRoot() {
        File d = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        for (int i = 0; i < 4 && d != null; i++) {
            if (new File(d, "magisk/evcam_avm_hook").isDirectory()) return d;
            d = d.getParentFile();
        }
        return new File(System.getProperty("user.dir", "."));
    }

    @Test
    public void customizeShNoLongerHardcodesFirmware() throws Exception {
        File f = new File(repoRoot(), "magisk/evcam_avm_hook/customize.sh");
        assertTrue("找不到 customize.sh: " + f.getAbsolutePath(), f.exists());
        String s = readAll(f);
        assertTrue("customize.sh 不能整串相等比较固件指纹",
                !s.contains("= 'ecarx/IHU518G/IHU518G:9/PQ2A.190405.003/226:user/dev-keys'"));
        assertTrue("customize.sh 不能把 226 当唯一支持版本",
                !s.contains("190405.003/226"));
        assertTrue("customize.sh 应按平台代号判断（字符类大小写匹配）",
                s.contains("[Ii][Hh][Uu]518") && s.contains("[Vv][Ff]11"));
    }

    @Test
    public void serviceShNoLongerHardcodesFirmware() throws Exception {
        File f = new File(repoRoot(), "magisk/evcam_avm_hook/service.sh");
        assertTrue("找不到 service.sh: " + f.getAbsolutePath(), f.exists());
        String s = readAll(f);
        assertTrue("service.sh 不能把固件指纹当 TARGET 常量",
                !s.contains("TARGET=ecarx/IHU518G"));
        assertTrue("service.sh 不能把 226 当唯一支持版本",
                !s.contains("190405.003/226"));
        assertTrue("service.sh 应按平台代号判断", s.contains("is_haoyue"));
    }

    @Test
    public void moduleVersionMatchesBundledConstant() throws Exception {
        File f = new File(repoRoot(), "magisk/evcam_avm_hook/module.prop");
        assertTrue("找不到 module.prop: " + f.getAbsolutePath(), f.exists());
        String s = readAll(f);
        // 版本必须与代码里期望的一致，否则 isModuleOutdated 永远为 true、反复重装
        assertTrue("module.prop 的 version 必须等于 " + AvmColdStartRecovery.BUNDLED_MODULE_VERSION,
                s.contains("version=" + AvmColdStartRecovery.BUNDLED_MODULE_VERSION));
    }

    @Test
    public void bundledZipHasAllRequiredEntries() throws Exception {
        File zip = new File(repoRoot(),
                "app/build/generated/avmModuleAssets/avm/evcam_avm_hook_selfheal.zip");
        assertTrue("找不到模块 zip: " + zip.getAbsolutePath(), zip.exists());
        boolean moduleProp = false, service = false, wrapper = false, real = false, hook = false;
        try (ZipInputStream zin = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                switch (e.getName()) {
                    case "module.prop": moduleProp = true; break;
                    case "service.sh": service = true; break;
                    case "system/vendor/bin/ecarx_avm": wrapper = true; break;
                    case "system/vendor/bin/ecarx_avm.real": real = true; break;
                    case "system/vendor/lib64/evcam_avm_hook.so": hook = true; break;
                    default: break;
                }
            }
        }
        assertTrue("zip 缺 module.prop", moduleProp);
        assertTrue("zip 缺 service.sh", service);
        assertTrue("zip 缺 wrapper ecarx_avm", wrapper);
        assertTrue("zip 缺 ecarx_avm.real", real);
        assertTrue("zip 缺 evcam_avm_hook.so", hook);
    }

    @Test
    public void unzipToExtractsAllFiles() throws Exception {
        File zip = new File(repoRoot(),
                "app/build/generated/avmModuleAssets/avm/evcam_avm_hook_selfheal.zip");
        assertTrue("找不到模块 zip", zip.exists());
        File dest = new File(System.getProperty("java.io.tmpdir"),
                "evcam_unzip_test_" + System.nanoTime());
        try {
            int n;
            try (java.io.InputStream in = new FileInputStream(zip)) {
                n = AvmModuleInstaller.unzipTo(in, dest);
            }
            // 文件数量随候选 wrapper 增减；只要求覆盖全部 wrapper + 关键文件
            assertTrue("应解出多个文件，实际 " + n, n >= 6);
            assertTrue(new File(dest, "module.prop").exists());
            assertTrue(new File(dest, "service.sh").exists());
            assertTrue(new File(dest, "system/vendor/bin/ecarx_avm").exists());
            assertTrue(new File(dest, "system/vendor/bin/ecarx_avm.real").exists());
            assertTrue(new File(dest, "system/vendor/lib64/evcam_avm_hook.so").exists());
        } finally {
            deleteRec(dest);
        }
    }

    private static void deleteRec(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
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
}
