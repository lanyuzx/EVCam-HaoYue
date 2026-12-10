package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日志规范（源级不变量）。
 *
 * <p>为什么要有这个测试：共存问题的定位完全依赖 logcat 里的固定字符串
 * （台架 G 组、替身 H-B 组、上车清单的 grep 都按这些字符串统计）。一旦有人
 * 把 {@code AppLog} 换回 {@code android.util.Log}，或者改掉关键日志措辞，
 * 现场取证会静默地"一条都抓不到"，人却以为功能没问题。
 *
 * <p>这里锁死三条：
 * <ol>
 *   <li>除 {@code AppLog} 自身外，主源码不得出现裸 {@code android.util.Log}；</li>
 *   <li>{@code AppLog} 的 tag 必须是 {@code TAG} 常量或字符串字面量（否则无法按类过滤）；</li>
 *   <li>共存取证依赖的关键日志措辞不得改动。</li>
 * </ol>
 */
public class LoggingConventionTest {

    /** 匹配 `Log.d(` / `Log.i(` / `Log.w(` / `Log.e(` / `Log.v(`，但放过 `AppLog.x(`。 */
    private static final Pattern BARE_ANDROID_LOG =
            Pattern.compile("(?<!App)\\bLog\\.[dviwe]\\(");

    /** 取 `AppLog.x(<第一个参数>,` 的第一个参数。 */
    private static final Pattern APP_LOG_FIRST_ARG =
            Pattern.compile("AppLog\\.[dviwe]\\(\\s*([^,\\n]+?)\\s*,");

    /** 上车取证 / 台架统计依赖的日志措辞。改它们等于改验收标准。 */
    private static final String[] EVIDENCE_LOGS = {
            "force path disabled by design",
            "defer stock restore: ",
            "defer stock restore from destroy (AVM active)",
            "deferred stock restore executing: state=",
            "deferred stock restore timeout after ",
            "stock restore failed, will retry: ",
            "stock restore: ",
            "skip duplicate EVS daemon restart",
            "AVM active on destroy, keep hooked engine for 360",
    };

    @Test
    public void noBareAndroidLogOutsideAppLog() throws IOException {
        List<String> violations = new ArrayList<>();
        for (File f : mainSources()) {
            if ("AppLog.java".equals(f.getName())) continue;
            String src = read(f);
            Matcher m = BARE_ANDROID_LOG.matcher(src);
            while (m.find()) {
                violations.add(f.getName() + " @" + lineOf(src, m.start()));
            }
        }
        if (!violations.isEmpty()) {
            fail("必须用 AppLog 而不是裸 android.util.Log: " + violations);
        }
    }

    @Test
    public void everyLogCallHasAStableTag() throws IOException {
        List<String> violations = new ArrayList<>();
        for (File f : mainSources()) {
            if ("AppLog.java".equals(f.getName())) continue;
            String src = read(f);
            Matcher m = APP_LOG_FIRST_ARG.matcher(src);
            while (m.find()) {
                String arg = m.group(1).trim();
                // 允许 `TAG` 常量或字符串字面量；禁止把变量/表达式当 tag（无法按类过滤）。
                boolean ok = "TAG".equals(arg) || arg.startsWith("\"");
                if (!ok) {
                    violations.add(f.getName() + " @" + lineOf(src, m.start())
                            + " tag=" + arg);
                }
            }
        }
        assertTrue("AppLog 的 tag 必须是 TAG 常量或字符串字面量: " + violations,
                violations.isEmpty());
    }

    @Test
    public void evidenceLogLinesAreStable() throws IOException {
        StringBuilder all = new StringBuilder();
        for (File f : mainSources()) {
            all.append(read(f)).append('\n');
        }
        String src = all.toString();
        for (String token : EVIDENCE_LOGS) {
            assertTrue("取证日志措辞被改动（会破坏台架/上车 grep）: " + token,
                    src.contains(token));
        }
    }

    // ---------- 源码定位 ----------

    private static List<File> mainSources() throws IOException {
        File dir = locatePackageDir();
        assertTrue("找不到主源码目录 (cwd=" + new File(".").getAbsolutePath() + ")",
                dir != null && dir.isDirectory());
        File[] files = dir.listFiles((d, name) -> name.endsWith(".java"));
        assertTrue("主源码目录没有 java 文件", files != null && files.length > 0);
        List<File> out = new ArrayList<>();
        for (File f : files) out.add(f);
        return out;
    }

    private static File locatePackageDir() {
        // 单测 cwd 通常是 app/，不同 Gradle/IDE 可能不同，向上找 6 层。
        File dir = new File(".").getAbsoluteFile();
        for (int i = 0; i < 6 && dir != null; i++) {
            File a = new File(dir, "app/src/main/java/com/kooo/evcam");
            if (a.isDirectory()) return a;
            File b = new File(dir, "src/main/java/com/kooo/evcam");
            if (b.isDirectory()) return b;
            dir = dir.getParentFile();
        }
        return null;
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static int lineOf(String src, int index) {
        int line = 1;
        for (int i = 0; i < index && i < src.length(); i++) {
            if (src.charAt(i) == '\n') line++;
        }
        return line;
    }
}