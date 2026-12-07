package com.kooo.evcam;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 23 款 VF11-A2：从车机 AVM 服务日志里读取真实转向灯和车速。
 *
 * <p>打转向灯时，车机 AVM 适配层会打印（仅在变化时出现）：
 * <pre>
 *   D/avm_service_adatper: vehicle_boot_ga10.cpp(727):paramVehicleTurnLight ...
 *       ecpData.src[0]=2,turnLight=2,mTurnningEnter = 0;
 * </pre>
 * turnLight：1 左，2 右，3 双闪，0 关闭。AVM 自己的 {@code Vehicle_TurnLight}
 * 在本车不更新，因此这里直接解析适配层日志。
 *
 * <p>车速来自 AVM 状态进程，每秒一条：
 * <pre>
 *   D/ecarx_avm_state: NormalAvmState::setEventIpkSpeed(31) speed=42
 * </pre>
 * {@code speed=} 后是整数值（km/h）。该车的 VHAL 拿不到车速，这是唯一可靠来源。
 */
final class AvmTurnLightLogObserver {

    private static final String TAG = "AvmTurnLightLog";
    private static final Pattern VALUE = Pattern.compile("turnLight=(\\d+)");
    private static final Pattern SPEED = Pattern.compile("setEventIpkSpeed\\(\\d+\\)\\s+speed=(-?\\d+)");
    private static final String FILTER = "avm_service_adatper";
    private static final String SPEED_FILTER = "ecarx_avm_state";

    interface Listener {
        /** @param indicators 0 关闭，1 左，2 右，3 双闪 */
        void onTurnLight(int indicators);

        /** @param kmh 车速（km/h），取不到时不会被调用。 */
        default void onSpeed(int kmh) {
        }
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
                // 按 tag 过滤，两类内容合在一起读：
                //   avm_service_adatper —— 转向灯（只在变化时打印）
                //   ecarx_avm_state     —— 车速（每秒一条）
                // 不用 -e 内容过滤：多个 -e 是「或」关系且车速行每秒一条，
                // 会把稀疏的 turnLight 行淹没。
                cmd.add(FILTER + ":V");
                cmd.add(SPEED_FILTER + ":V");
                cmd.add("*:S");
                p = Runtime.getRuntime().exec(cmd.toArray(new String[0]));
                process = p;
                AppLog.i(TAG, "turn-light/speed log observer started ("
                        + FILTER + ", " + SPEED_FILTER + ")");
                try (BufferedReader reader =
                             new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while (running && (line = reader.readLine()) != null) {
                        Listener l = listener;
                        if (l == null) continue;
                        // 这两个 tag 合计每秒上百行，先用最便宜的 contains 粗筛，
                        // 命中再做正则匹配，避免行驶中白白占用 CPU。
                        if (line.contains("turnLight=")) {
                            Matcher m = VALUE.matcher(line);
                            if (m.find()) {
                                int value = parseValue(m.group(1));
                                if (value >= 0) {
                                    AppLog.i(TAG, "turnLight=" + value + " line=" + line.trim());
                                    l.onTurnLight(value);
                                }
                            }
                        } else if (line.contains("setEventIpkSpeed")) {
                            Matcher sp = SPEED.matcher(line);
                            if (sp.find()) {
                                int kmh = parseSpeed(sp.group(1));
                                if (kmh >= 0) l.onSpeed(kmh);
                            }
                        }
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

    /** 车速只接受 0..300 km/h，异常值视为无效（-1）。 */
    static int parseSpeed(String digits) {
        try {
            int v = Integer.parseInt(digits);
            return (v >= 0 && v <= 300) ? v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }
}
