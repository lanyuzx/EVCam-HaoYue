package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 诊断条「进程=not running」误报。
 *
 * <p>实车（VF11-A2 / 226）现象：四路画面正常出图，诊断条却显示
 * {@code 进程=not running socket=avm✓ 帧=...}。
 *
 * <p>原因：App（u0_a82 / platform_app 域）读 {@code /proc/<avm-pid>/comm}
 * 会被 SELinux 挡成 <b>"No such file or directory"</b>——和「进程真的不存在」
 * 完全同形。旧逻辑据此断言 not running，误导用户以为采集没起来。
 */
public class ProcessProbeFalseAlarmTest {

    private static String source(String path) throws Exception {
        File f = new File(path);
        if (!f.exists()) f = new File("app/" + path);
        assertTrue("找不到 " + path, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String body(String src, String signature) {
        int i = src.indexOf(signature);
        assertTrue("找不到 " + signature, i > 0);
        int depth = 0;
        boolean started = false;
        for (int p = i; p < src.length(); p++) {
            char c = src.charAt(p);
            if (c == '{') {
                depth++;
                started = true;
            } else if (c == '}') {
                depth--;
                if (started && depth == 0) return src.substring(i, p + 1);
            }
        }
        return src.substring(i);
    }

    @Test
    public void selinuxHiddenProcMustNotMeanNotRunning() throws Exception {
        String m = body(source("src/main/java/com/kooo/evcam/CaptureProbe.java"),
                "private static String findProcess(String needle)");
        assertTrue("/proc 被 SELinux 隐藏时不能断言没在运行",
                m.contains("isHiddenBySelinux"));
        // 返回 "?" 才会走 root 通道再确认；直接返回 not running 就是误报
        assertTrue("隐藏时应返回 ? 交给 root 通道", m.contains("return \"?\""));
    }

    @Test
    public void hiddenDetectionUsesSelfProc() throws Exception {
        String m = body(source("src/main/java/com/kooo/evcam/CaptureProbe.java"),
                "private static boolean isHiddenBySelinux()");
        assertTrue("用 /proc/self 判断整个 /proc 是否对本域隐藏",
                m.contains("/proc/self/cmdline"));
    }

    @Test
    public void unknownStateIsNotNotRunning() throws Exception {
        String m = body(source("src/main/java/com/kooo/evcam/CaptureProbe.java"),
                "private static String processMarker(boolean withRoot)");
        // root 通道也查不到时，应给「未确认」而不是断言 not running
        assertTrue("查不到时应显示未确认", m.contains("未确认"));
    }

    @Test
    public void pidofQueriesRealProcessName() throws Exception {
        String m = body(source("src/main/java/com/kooo/evcam/CaptureProbe.java"),
                "private static String processMarker(boolean withRoot)");
        assertTrue("必须同时查 ecarx_avm.real（wrapper exec 后的真实进程名）",
                m.contains("ecarx_avm.real"));
    }

    @Test
    public void commIsCheckedWhenCmdlineChanges() throws Exception {
        String m = body(source("src/main/java/com/kooo/evcam/CaptureProbe.java"),
                "private static String findProcess(String needle)");
        assertTrue("cmdline 会随 exec 变化，必须同时看 comm",
                m.contains("new File(p, \"comm\")"));
    }
}
