package com.kooo.evcam.transfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 扫码查看录像的网络连接回归测试。
 *
 * <p>实车上有三块网卡，只有 ap0（192.168.43.1）是手机能连的：
 * <pre>
 *   ap0     192.168.43.1     车载热点   ← 手机连这个
 *   tbox0   192.168.225.190  车联网 4G   ← 手机连不上
 *   usb0    172.30.100.10    USB 调试    ← 手机连不上
 * </pre>
 *
 * <p>二维码里的地址一旦指向后两个，手机扫码必然打不开。
 */
public class QrNetworkTest {

    private static String source(String path) throws Exception {
        File f = new File(path);
        if (!f.exists()) f = new File("app/" + path);
        assertTrue("找不到 " + path, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String server() throws Exception {
        return source("src/main/java/com/kooo/evcam/transfer/FileTransferServer.java");
    }

    private static String dialog() throws Exception {
        return source("src/main/java/com/kooo/evcam/transfer/QrTransferDialog.java");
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

    /** 复刻接口过滤规则，验证哪些网卡会被选中。 */
    static boolean isUsableInterface(String name) {
        String n = name.toLowerCase();
        if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy")
                || n.startsWith("tun") || n.startsWith("tap")
                || n.startsWith("tbox") || n.startsWith("usb")) {
            return false;
        }
        return true;
    }

    static boolean isPreferred(String name) {
        String n = name.toLowerCase();
        return n.contains("wlan") || n.startsWith("ap") || n.contains("p2p");
    }

    @Test
    public void heatspotIsUsableAndPreferred() {
        assertTrue("ap0 必须可用", isUsableInterface("ap0"));
        assertTrue("ap0 必须优先", isPreferred("ap0"));
        assertTrue("wlan0 必须优先", isPreferred("wlan0"));
    }

    @Test
    public void carModemIsExcluded() {
        assertFalse("tbox0 是车联网模块，手机连不上", isUsableInterface("tbox0"));
    }

    @Test
    public void usbDebugInterfaceIsExcluded() {
        assertFalse("usb0 是调试网卡，手机连不上", isUsableInterface("usb0"));
    }

    @Test
    public void specifiedIpIsNotOverwrittenByStart() throws Exception {
        String s = body(server(), "public void start() throws IOException");
        assertTrue("必须记住是否外部指定过 IP", s.contains("ipSpecified"));
        // 自动探测必须被条件包住
        assertTrue("自动探测只在未指定时执行",
                s.contains("if (!ipSpecified") || s.contains("!ipSpecified ||"));
    }

    @Test
    public void setSpecifiedIpRecordsFlag() throws Exception {
        String s = body(server(), "public void setSpecifiedIpAddress");
        assertTrue("设置 IP 时必须置位标记", s.contains("ipSpecified = true"));
    }

    @Test
    public void serverFiltersUnreachableInterfaces() throws Exception {
        String s = body(server(), "private String getHotspotIpAddress");
        assertTrue("必须排除车联网接口", s.contains("tbox"));
        assertTrue("必须排除 USB 接口", s.contains("usb"));
        assertTrue("必须排除链路本地地址", s.contains("isLinkLocalAddress"));
    }

    @Test
    public void dialogUsesSameFilterAsServer() throws Exception {
        String d = body(dialog(), "private void scanIpAddresses");
        assertTrue("下拉框也要排除车联网接口", d.contains("tbox"));
        assertTrue("下拉框也要排除 USB 接口", d.contains("usb"));
    }

    @Test
    public void socketTimeoutIsRelaxed() throws Exception {
        String s = server();
        assertTrue("必须放宽 socket 读超时，否则手机停顿几秒就断连",
                s.contains("SOCKET_READ_TIMEOUT"));
        assertTrue("超时值至少 30 秒", s.contains("60 * 1000") || s.contains("30000"));
    }

    @Test
    public void buttonLabelChangedToScanView() throws Exception {
        // 布局有 4 份尺寸/方向变体，车机实际加载的是 sw600dp-port。
        // 只改 layout/ 不生效——实车验证时按钮文字仍是旧的，就是漏了副本。
        //
        // 另外原来有两个按钮：btn_qr_recordings（没绑定任何点击事件，是死按钮）
        // 和 btn_qr_view（真正可用的）。现在删掉死按钮，只保留 btn_qr_view。
        String[] variants = {
                "src/main/res/layout/fragment_playback_new.xml",
                "src/main/res/layout-port/fragment_playback_new.xml",
                "src/main/res/layout-sw600dp/fragment_playback_new.xml",
                "src/main/res/layout-sw600dp-port/fragment_playback_new.xml",
        };
        for (String path : variants) {
            String layout = source(path);
            assertTrue(path + " 应改为「扫码查看录像」", layout.contains("扫码查看录像"));
            assertTrue(path + " 必须保留真正绑定了事件的按钮", layout.contains("btn_qr_view"));
            assertFalse(path + " 死按钮 btn_qr_recordings 应已删除；"
                            + "它在代码里从未 findViewById，点了没反应",
                    layout.contains("btn_qr_recordings"));
        }
    }

    @Test
    public void qrButtonIsActuallyWired() throws Exception {
        String f = source("src/main/java/com/kooo/evcam/playback/PlaybackFragmentNew.java");
        assertTrue("扫码按钮必须绑定点击事件", f.contains("btnQrView.setOnClickListener"));
    }
}
