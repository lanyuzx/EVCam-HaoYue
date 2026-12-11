package com.kooo.evcam;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

/** 主机真实 shell 模拟执行，覆盖两层 sh -c 的引号、失败和截断。 */
public class EvsCommandShellScenarioTest {
    private EvsCommandResult execute(String command) throws Exception {
        String token = "EVCAM_SCENARIO_" + System.nanoTime();
        String wrapped = EvsCommandResult.wrap(command, token);
        // 与 ADB 包装一致：外层 shell 再解析一次单引号参数。
        String outer = "sh -c " + EvsCommandResult.shellQuote(wrapped);
        String bash = System.getProperty("os.name").startsWith("Windows")
                ? "C:/Program Files/Git/bin/bash.exe" : "/bin/sh";
        assertTrue("真实 shell 场景需要 shell", new File(bash).isFile());
        // Windows CreateProcess 会重新解析 -c 参数里的引号，stdin 避免主机层干扰。
        Process process = new ProcessBuilder(bash)
                .redirectErrorStream(true).start();
        process.getOutputStream().write((outer + "\n").getBytes("UTF-8"));
        process.getOutputStream().close();
        assertTrue("shell 执行超时", process.waitFor(10, TimeUnit.SECONDS));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        InputStream stream = process.getInputStream();
        byte[] buffer = new byte[1024];
        int n;
        while ((n = stream.read(buffer)) != -1) bytes.write(buffer, 0, n);
        return EvsCommandResult.parse("host-shell", bytes.toString("UTF-8"), token);
    }

    @Test public void nestedQuotedPipelineExecutesAsOneCommand() throws Exception {
        EvsCommandResult result = execute("printf 'evs\\navm\\nother\\n' | grep -E 'evs|avm'");
        assertTrue(result.output, result.ok);
        assertEquals("evs\navm", result.output.trim().replace("\r", ""));
    }

    @Test public void restoreMarkerCannotHideNonzeroExit() throws Exception {
        EvsCommandResult result = execute("echo HOOK_STOPPED; exit 7");
        assertEquals(7, result.exitCode);
        assertFalse(result.confirms("HOOK_STOPPED"));
    }

    @Test public void failedPostconditionDoesNotConfirmRestore() throws Exception {
        EvsCommandResult result = execute("test stopped = running || exit 1\necho HOOK_STOPPED");
        assertFalse(result.ok);
        assertFalse(result.confirms("HOOK_STOPPED"));
    }

    @Test public void successfulPostconditionsConfirmRestore() throws Exception {
        assertTrue(execute("test running = running || exit 1\necho HOOK_STOPPED")
                .confirms("HOOK_STOPPED"));
    }

    @Test public void connectionFailureTextCannotConfirmRestore() throws Exception {
        assertFalse(execute("echo '(failed: ECONNREFUSED)'; exit 1")
                .confirms("HOOK_STOPPED"));
    }
}
