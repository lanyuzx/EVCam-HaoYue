package com.kooo.evcam;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 23 款 VF11-A2：从车机 AVM 服务日志里读取真实转向灯。
 *
 * <p>打转向灯时，车机 AVM 适配层会打印（仅在变化时出现）：
 * <pre>
 *   D/avm_service_adatper: vehicle_boot_ga10.cpp(727):paramVehicleTurnLight ...
 *       ecpData.src[0]=2,turnLight=2,mTurnningEnter = 0;
 * </pre>
 * turnLight：1 左，2 右，3 双闪，0 关闭。AVM 自己的 {@code Vehicle_TurnLight}
 * 在本车不更新，因此这里直接解析适配层日志。
 */
final class AvmTurnLightLogObserver {

    private static final String TAG = "AvmTurnLightLog";
    private static final Pattern VALUE = Pattern.compile("turnLight=(\\d+)");
    private static final String FILTER = "avm_service_adatper";

    interface Listener {
        /** @param indicators 0 关闭，1 左，2 右，3 双闪 */
        void onTurnLight(int indicators);
    }

    private final Listener listener;
    private volatile boolean running;
    private Thread thread;
    private Process process;

    AvmTurnLightLogObserver(Listener listener) {
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "AvmTurnLightLog");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        Process p = process;
        process = null;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    private void loop() {
        while (running) {
            Process p = null;
            try {
                List<String> cmd = new ArrayList<>();
                cmd.add("logcat");
                cmd.add("-v");
                cmd.add("brief");
                // 原生过滤：只输出 AVM 适配层含 turnLight 的行，避免行驶中日志量过大。
                cmd.add("-e");
                cmd.add("turnLight=");
                cmd.add(FILTER + ":V");
                cmd.add("*:S");
                p = Runtime.getRuntime().exec(cmd.toArray(new String[0]));
                process = p;
                AppLog.i(TAG, "turn-light log observer started (" + FILTER + ")");
                try (BufferedReader reader =
                             new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while (running && (line = reader.readLine()) != null) {
                        Matcher m = VALUE.matcher(line);
                        if (!m.find()) continue;
                        int value = parseValue(m.group(1));
                        if (value < 0) continue;
                        AppLog.i(TAG, "turnLight=" + value + " line=" + line.trim());
                        Listener l = listener;
                        if (l != null) l.onTurnLight(value);
                    }
                }
            } catch (Throwable t) {
                if (running) AppLog.w(TAG, "turn-light log read failed: " + t);
            } finally {
                if (p != null) p.destroy();
                process = null;
            }
            if (!running) break;
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    /** 只接受 0..3，其它值视为无效。 */
    static int parseValue(String digits) {
        try {
            int v = Integer.parseInt(digits);
            return (v >= 0 && v <= 3) ? v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }
}
