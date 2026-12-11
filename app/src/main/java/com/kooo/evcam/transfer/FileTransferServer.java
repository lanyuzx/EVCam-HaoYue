package com.kooo.evcam.transfer;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Environment;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.CaptureProbe;
import com.kooo.evcam.EvsUsbRelay;
import com.kooo.evcam.LicenseRecoveryStore;
import com.kooo.evcam.StorageHelper;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * 文件传输 HTTP 服务器 - 使用 NanoHTTPD
 * 提供类似微信文件传输助手的扫码互传功能
 */
public class FileTransferServer extends NanoHTTPD {

    /**
     * socket 读超时。
     *
     * <p>NanoHTTPD 默认只有 5 秒，手机端一旦因为锁屏、切后台或信号抖动停顿超过 5 秒，
     * 连接就被服务端掐断，表现为「下载到一半卡住」「视频看到一半断了」。
     * 这里放宽到 60 秒——足够容忍手机侧的短暂停顿，又不至于让死连接永久占用线程。
     */
    public static final int SOCKET_READ_TIMEOUT = 60 * 1000;

    private static final String TAG = "FileTransferServer";
    
    private Context context;
    private WifiManager wifiManager;
    private Map<String, File> pendingFiles = new HashMap<>();
    private TransferCallback callback;
    private int currentPort;
    private String currentIp;
    /** 是否由调用方显式指定了 IP（指定后 start() 不再自动探测覆盖） */
    private boolean ipSpecified = false;
    // 二维码指向的起始路径（如 "/videos"、"/logs"），影响二维码 URL 与主页显示
    private String startPath = "";

    public interface TransferCallback {
        void onServerStarted(String ipAddress, int port, String qrUrl);
        void onServerStopped();
        void onFileRequested(String fileName);
        void onFileTransferred(String fileName, boolean success);
        void onError(String error);
    }

    public FileTransferServer(Context context) {
        super(0); // 端口 0 表示自动分配
        this.context = context.getApplicationContext();
        this.wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    public void setCallback(TransferCallback callback) {
        this.callback = callback;
    }

    public void setSpecifiedIpAddress(String ipAddress) {
        this.currentIp = ipAddress;
        this.ipSpecified = true;
    }

    /** 设置二维码指向的起始路径（如 "/videos"、"/logs"），需在 start() 前调用。 */
    public void setStartPath(String path) {
        this.startPath = (path == null) ? "" : path;
    }

    @Override
    public void start() throws IOException {
        super.start();
        currentPort = getListeningPort();

        // 外部通过 setSpecifiedIpAddress 指定的 IP 优先，不能被自动探测覆盖。
        // 原来的实现无条件 currentIp = getHotspotIpAddress()，导致二维码上的地址
        // 和用户选的网卡不一致，手机扫码后连不上。
        if (!ipSpecified || currentIp == null || currentIp.isEmpty()) {
            currentIp = getHotspotIpAddress();
        }

        AppLog.i(TAG, "文件传输服务器启动成功: " + currentIp + ":" + currentPort + startPath
                + (ipSpecified ? "（指定 IP）" : "（自动探测）"));

        if (callback != null) {
            String qrUrl = "http://" + currentIp + ":" + currentPort + startPath;
            callback.onServerStarted(currentIp, currentPort, qrUrl);
        }
    }

    @Override
    public void stop() {
        super.stop();
        AppLog.i(TAG, "文件传输服务器已停止");
        if (callback != null) {
            callback.onServerStopped();
        }
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();
        
        AppLog.i(TAG, "收到请求: " + method + " " + uri + " 来自 " + session.getRemoteIpAddress());

        try {
            // 处理 OPTIONS 请求 (CORS 预检)
            if (Method.OPTIONS.equals(method)) {
                Response response = newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "");
                addCorsHeaders(response);
                return response;
            }

            // 主页 - 文件列表
            if ("/".equals(uri) || "/index.html".equals(uri)) {
                return serveFileListPage();
            }

            // 扫码看回放：手机端媒体库页面（视频 + 照片）
            if ("/videos".equals(uri) || "/videos/".equals(uri)) {
                return serveVideosPage();
            }
            if ("/api/videos".equals(uri)) {
                return serveVideosJson();
            }

            // 扫码看日志：手机端日志页面
            if ("/logs".equals(uri) || "/logs/".equals(uri)) {
                return serveLogsPage();
            }
            if ("/api/logs".equals(uri)) {
                return serveLogsJson();
            }
            // 一键下载诊断包（日志 + 探测报告 + 设备信息），发给作者
            if ("/logs.zip".equals(uri) || "/api/logs.zip".equals(uri)) {
                return serveLogsZip();
            }

            // API: 获取文件列表 JSON
            if ("/api/files".equals(uri)) {
                return serveFileListJson();
            }

            // API: 浏览目录
            if (uri.startsWith("/api/browse")) {
                Map<String, String> params = session.getParms();
                String path = params.get("path");
                if (path == null || path.isEmpty()) {
                    path = "/";
                }
                return serveBrowseRequest(path);
            }

            // 下载文件
            if (uri.startsWith("/download/")) {
                String fileId = uri.substring("/download/".length());
                try {
                    fileId = java.net.URLDecoder.decode(fileId, "UTF-8");
                } catch (Exception e) {                    AppLog.e(TAG, "URL解码失败: " + fileId, e);
                    Response response = newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, 
                            "Invalid file ID encoding");
                    addCorsHeaders(response);
                    return response;
                }
                return serveFile(session, fileId);
            }

            // 404
            Response response = newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_HTML, 
                    "<html><body><h1>404 Not Found</h1></body></html>");
            addCorsHeaders(response);
            return response;
            
        } catch (Exception e) {
            AppLog.e(TAG, "处理请求时出错: " + uri, e);
            Response response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, 
                    "Error: " + e.getMessage());
            addCorsHeaders(response);
            return response;
        }
    }

    private void addCorsHeaders(Response response) {
        response.addHeader("Access-Control-Allow-Origin", "*");
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        response.addHeader("Access-Control-Allow-Headers", "Content-Type");
    }

    private Response serveFileListPage() {
        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html>\n");
        html.append("<html lang=\"zh-CN\">\n");
        html.append("<head>\n");
        html.append("<meta charset='UTF-8'>\n");
        html.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n");
        html.append("<meta http-equiv=\"Cache-Control\" content=\"no-cache, no-store, must-revalidate\">\n");
        html.append("<meta http-equiv=\"Pragma\" content=\"no-cache\">\n");
        html.append("<meta http-equiv=\"Expires\" content=\"0\">\n");
        html.append("<title>豪越L四眼卫士</title>\n");
        html.append(getMacOSStyles());
        html.append(getFileBrowserStyles());
        html.append(getCombinedScript());
        html.append("</head>\n");
        html.append("<body>\n");

        // 微信提示框
        html.append("<div id=\"wechat-tip\" class=\"wechat-tip\" style=\"display:none;\" onclick=\"this.style.display='none'\">\n");
        html.append("<div class=\"wechat-tip-content\">\n");
        html.append("<div class=\"wechat-tip-icon\">&#8599;</div>\n");
        html.append("<div class=\"wechat-tip-text\">请点击右上角菜单<br>选择\"在浏览器打开\"以下载文件</div>\n");
        html.append("</div>\n");
        html.append("</div>\n");

        // macOS 风格窗口
        html.append("<div class=\"window\">\n");

        // 标题栏
        html.append("<div class=\"titlebar\">\n");
        html.append("<div class=\"traffic-lights\">\n");
        html.append("<span class=\"light close\"></span>\n");
        html.append("<span class=\"light minimize\"></span>\n");
        html.append("<span class=\"light maximize\"></span>\n");
        html.append("</div>\n");
        html.append("<div class=\"title\">文件传输</div>\n");
        html.append("</div>\n");

        // 标签页切换
        html.append("<div class=\"tabs\">\n");
        html.append("<div class=\"tab active\" onclick=\"switchTab('preset')\" id=\"tab-preset\">预设文件</div>\n");
        html.append("<div class=\"tab\" onclick=\"switchTab('browser')\" id=\"tab-browser\">文件浏览</div>\n");
        html.append("</div>\n");

        // 预设文件列表
        html.append("<div class=\"tab-content\" id=\"content-preset\">\n");
        html.append("<div class=\"toolbar\">\n");
        html.append("<span class=\"toolbar-item\">").append(pendingFiles.size()).append(" 个项目</span>\n");
        html.append("</div>\n");
        html.append("<div class=\"file-list\" id=\"preset-file-list\">\n");

        if (pendingFiles != null && !pendingFiles.isEmpty()) {
            for (Map.Entry<String, File> entry : pendingFiles.entrySet()) {
                File file = entry.getValue();
                if (file != null && file.exists()) {
                    String fileUrl;
                    String fileId;
                    try {
                        fileId = URLEncoder.encode(entry.getKey(), "UTF-8");
                        fileUrl = "/download/" + fileId;
                    } catch (Exception e) {
                        AppLog.e(TAG, "URL编码失败: " + entry.getKey(), e);
                        continue;
                    }
                    String fileSize = formatFileSize(file.length());
                    String fileIcon = getFileIcon(file.getName());
                    String fileName = escapeHtml(file.getName());
                    String ext = file.getName().substring(file.getName().lastIndexOf('.') + 1).toLowerCase();
                    boolean isImage = ext.matches("jpg|jpeg|png|gif|bmp|webp");
                    boolean isVideo = ext.matches("mp4|avi|mov|mkv|flv|wmv");
                    boolean isAudio = ext.matches("mp3|wav|aac|ogg|flac|m4a");
                    boolean isPdf = ext.equals("pdf");
                    boolean isText = ext.equals("txt") || ext.equals("log");
                    boolean canPreview = isImage || isVideo || isAudio || isPdf || isText;

                    // 文件项容器
                    html.append("<div class=\"file-item\" style=\"display:flex;align-items:center;padding:12px 16px;border-bottom:1px solid #eee;\">\n");

                    // 左侧文件信息（点击查看）
                    html.append("<div onclick=\"");
                    if (canPreview) {
                        html.append("previewPresetFile('").append(fileId).append("','").append(fileName.replace("'", "\\'")).append("')");
                    } else {
                        html.append("downloadPresetFile('").append(fileId).append("','").append(fileName.replace("'", "\\'")).append("')");
                    }
                    html.append("\" style=\"display:flex;align-items:center;flex:1;cursor:pointer;\">\n");
                    html.append("<div class=\"file-icon\">").append(fileIcon).append("</div>\n");
                    html.append("<div class=\"file-info\">\n");
                    html.append("<div class=\"file-name\">").append(fileName).append("</div>\n");
                    html.append("<div class=\"file-size\">").append(fileSize).append("</div>\n");
                    html.append("</div>\n");
                    html.append("</div>\n");

                    // 右侧按钮区域
                    html.append("<div style=\"display:flex;gap:8px;\">\n");

                    // 查看按钮（仅可预览的文件显示）
                    if (canPreview) {
                        html.append("<button onclick=\"event.stopPropagation();previewPresetFile('").append(fileId).append("','").append(fileName.replace("'", "\\'")).append("')\" style=\"padding:6px 12px;background:#4CAF50;color:white;border:none;border-radius:4px;font-size:12px;cursor:pointer;\">查看</button>\n");
                    }

                    // 下载按钮
                    html.append("<button onclick=\"event.stopPropagation();downloadPresetFile('").append(fileId).append("','").append(fileName.replace("'", "\\'")).append("')\" style=\"padding:6px 12px;background:#007aff;color:white;border:none;border-radius:4px;font-size:12px;cursor:pointer;\">下载</button>\n");

                    html.append("</div>\n"); // 按钮区域结束
                    html.append("</div>\n"); // 文件项结束
                }
            }
        } else {
            html.append("<div class=\"empty-state\">\n");
            html.append("<div class=\"empty-icon\">&#128193;</div>\n");
            html.append("<div class=\"empty-text\">暂无预设文件</div>\n");
            html.append("</div>\n");
        }

        html.append("</div>\n"); // file-list
        html.append("</div>\n"); // tab-content preset

        // 文件浏览器
        html.append("<div class=\"tab-content\" id=\"content-browser\" style=\"display:none;\">\n");
        html.append("<div class=\"browser-toolbar\">\n");
        html.append("<button class=\"btn-back\" onclick=\"goBack()\" id=\"btn-back\">&#8592; 返回</button>\n");
        html.append("<span class=\"current-path\" id=\"current-path\">/</span>\n");
        html.append("</div>\n");
        html.append("<div class=\"file-list\" id=\"browser-file-list\">\n");
        html.append("<div class=\"loading\">加载中...</div>\n");
        html.append("</div>\n"); // file-list
        html.append("</div>\n"); // tab-content browser

        html.append("</div>\n"); // window
        html.append("</body>\n");
        html.append("</html>");

        Response response = newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8", html.toString());
        addCorsHeaders(response);
        return response;
    }

    private String getMacOSStyles() {
        return "<style>\n" +
            "* { margin: 0; padding: 0; box-sizing: border-box; }\n" +
            "body {\n" +
            "  font-family: -apple-system, BlinkMacSystemFont, sans-serif;\n" +
            "  background: #f5f5f7;\n" +
            "  min-height: 100vh;\n" +
            "  padding: 0;\n" +
            "}\n" +
            ".window {\n" +
            "  background: #fff;\n" +
            "  width: 100%;\n" +
            "  height: 100vh;\n" +
            "  overflow: hidden;\n" +
            "  display: flex;\n" +
            "  flex-direction: column;\n" +
            "}\n" +
            ".titlebar {\n" +
            "  background: #f6f6f6;\n" +
            "  padding: 12px 16px;\n" +
            "  display: flex;\n" +
            "  align-items: center;\n" +
            "  border-bottom: 1px solid #ddd;\n" +
            "}\n" +
            ".traffic-lights {\n" +
            "  display: flex;\n" +
            "  gap: 8px;\n" +
            "  margin-right: 16px;\n" +
            "}\n" +
            ".light {\n" +
            "  width: 12px;\n" +
            "  height: 12px;\n" +
            "  border-radius: 50%;\n" +
            "}\n" +
            ".light.close { background: #ff5f57; }\n" +
            ".light.minimize { background: #febc2e; }\n" +
            ".light.maximize { background: #28c840; }\n" +
            ".title {\n" +
            "  flex: 1;\n" +
            "  text-align: center;\n" +
            "  font-size: 13px;\n" +
            "  font-weight: 600;\n" +
            "  color: #333;\n" +
            "  margin-right: 52px;\n" +
            "}\n" +
            ".toolbar {\n" +
            "  background: #f5f5f5;\n" +
            "  padding: 10px 16px;\n" +
            "  font-size: 12px;\n" +
            "  color: #666;\n" +
            "  border-bottom: 1px solid #ddd;\n" +
            "}\n" +
            ".file-list {\n" +
            "  flex: 1;\n" +
            "  overflow-y: auto;\n" +
            "}\n" +
            ".file-item {\n" +
            "  display: flex;\n" +
            "  align-items: center;\n" +
            "  padding: 12px 16px;\n" +
            "  text-decoration: none;\n" +
            "  color: inherit;\n" +
            "  border-bottom: 1px solid #eee;\n" +
            "}\n" +
            ".file-item:hover {\n" +
            "  background: #e8f4ff;\n" +
            "}\n" +
            ".file-icon {\n" +
            "  width: 40px;\n" +
            "  height: 40px;\n" +
            "  background: #007aff;\n" +
            "  border-radius: 8px;\n" +
            "  display: flex;\n" +
            "  align-items: center;\n" +
            "  justify-content: center;\n" +
            "  font-size: 20px;\n" +
            "  margin-right: 12px;\n" +
            "  flex-shrink: 0;\n" +
            "}\n" +
            ".file-info {\n" +
            "  flex: 1;\n" +
            "  min-width: 0;\n" +
            "}\n" +
            ".file-name {\n" +
            "  font-size: 14px;\n" +
            "  font-weight: 500;\n" +
            "  color: #1a1a1a;\n" +
            "  white-space: nowrap;\n" +
            "  overflow: hidden;\n" +
            "  text-overflow: ellipsis;\n" +
            "}\n" +
            ".file-size {\n" +
            "  font-size: 12px;\n" +
            "  color: #888;\n" +
            "  margin-top: 2px;\n" +
            "}\n" +
            ".download-icon {\n" +
            "  width: 32px;\n" +
            "  height: 32px;\n" +
            "  background: #007aff;\n" +
            "  color: white;\n" +
            "  border-radius: 6px;\n" +
            "  display: flex;\n" +
            "  align-items: center;\n" +
            "  justify-content: center;\n" +
            "  font-size: 16px;\n" +
            "  flex-shrink: 0;\n" +
            "}\n" +
            ".empty-state {\n" +
            "  padding: 60px 20px;\n" +
            "  text-align: center;\n" +
            "}\n" +
            ".empty-icon {\n" +
            "  font-size: 48px;\n" +
            "  margin-bottom: 12px;\n" +
            "}\n" +
            ".empty-text {\n" +
            "  font-size: 14px;\n" +
            "  color: #999;\n" +
            "}\n" +
            "/* 微信提示样式 */\n" +
            ".wechat-tip {\n" +
            "  position: fixed;\n" +
            "  top: 0;\n" +
            "  left: 0;\n" +
            "  right: 0;\n" +
            "  bottom: 0;\n" +
            "  background: rgba(0,0,0,0.85);\n" +
            "  z-index: 9999;\n" +
            "  display: flex;\n" +
            "  align-items: flex-start;\n" +
            "  justify-content: flex-end;\n" +
            "  padding: 20px;\n" +
            "}\n" +
            ".wechat-tip-content {\n" +
            "  background: #fff;\n" +
            "  border-radius: 12px;\n" +
            "  padding: 20px 30px;\n" +
            "  text-align: center;\n" +
            "  margin-top: 60px;\n" +
            "  margin-right: 10px;\n" +
            "  box-shadow: 0 4px 20px rgba(0,0,0,0.3);\n" +
            "  animation: slideDown 0.3s ease;\n" +
            "}\n" +
            ".wechat-tip-icon {\n" +
            "  font-size: 36px;\n" +
            "  margin-bottom: 10px;\n" +
            "  color: #07C160;\n" +
            "}\n" +
            ".wechat-tip-text {\n" +
            "  font-size: 16px;\n" +
            "  color: #333;\n" +
            "  line-height: 1.6;\n" +
            "}\n" +
            "@keyframes slideDown {\n" +
            "  from { opacity: 0; transform: translateY(-20px); }\n" +
            "  to { opacity: 1; transform: translateY(0); }\n" +
            "}\n" +
            "/* Toast 提示样式 */\n" +
            ".toast {\n" +
            "  position: fixed;\n" +
            "  bottom: 80px;\n" +
            "  left: 50%;\n" +
            "  transform: translateX(-50%) translateY(20px);\n" +
            "  background: rgba(0,0,0,0.8);\n" +
            "  color: #fff;\n" +
            "  padding: 12px 24px;\n" +
            "  border-radius: 24px;\n" +
            "  font-size: 14px;\n" +
            "  z-index: 10000;\n" +
            "  opacity: 0;\n" +
            "  transition: all 0.3s ease;\n" +
            "  pointer-events: none;\n" +
            "  white-space: nowrap;\n" +
            "}\n" +
            ".toast.show {\n" +
            "  opacity: 1;\n" +
            "  transform: translateX(-50%) translateY(0);\n" +
            "}\n" +
            "</style>\n";
    }

    private String getFileBrowserStyles() {
        return "<style>\n" +
            ".tabs {\n" +
            "  display: flex;\n" +
            "  background: #f5f5f5;\n" +
            "  border-bottom: 1px solid #ddd;\n" +
            "}\n" +
            ".tab {\n" +
            "  flex: 1;\n" +
            "  padding: 12px;\n" +
            "  text-align: center;\n" +
            "  cursor: pointer;\n" +
            "  font-size: 14px;\n" +
            "  color: #666;\n" +
            "  transition: all 0.2s;\n" +
            "}\n" +
            ".tab.active {\n" +
            "  color: #007aff;\n" +
            "  border-bottom: 2px solid #007aff;\n" +
            "  background: #fff;\n" +
            "}\n" +
            ".tab-content {\n" +
            "  flex: 1;\n" +
            "  overflow: hidden;\n" +
            "  display: flex;\n" +
            "  flex-direction: column;\n" +
            "}\n" +
            ".browser-toolbar {\n" +
            "  display: flex;\n" +
            "  align-items: center;\n" +
            "  padding: 10px 16px;\n" +
            "  background: #f5f5f5;\n" +
            "  border-bottom: 1px solid #ddd;\n" +
            "  gap: 12px;\n" +
            "}\n" +
            ".btn-back {\n" +
            "  padding: 6px 12px;\n" +
            "  border: 1px solid #ddd;\n" +
            "  background: #fff;\n" +
            "  border-radius: 6px;\n" +
            "  font-size: 13px;\n" +
            "  cursor: pointer;\n" +
            "  color: #333;\n" +
            "}\n" +
            ".btn-back:disabled {\n" +
            "  opacity: 0.5;\n" +
            "  cursor: not-allowed;\n" +
            "}\n" +
            ".current-path {\n" +
            "  flex: 1;\n" +
            "  font-size: 13px;\n" +
            "  color: #666;\n" +
            "  overflow: hidden;\n" +
            "  text-overflow: ellipsis;\n" +
            "  white-space: nowrap;\n" +
            "}\n" +
            ".loading {\n" +
            "  padding: 40px;\n" +
            "  text-align: center;\n" +
            "  color: #999;\n" +
            "}\n" +
            ".folder-icon {\n" +
            "  background: #FFB800 !important;\n" +
            "}\n" +
            ".file-item-folder {\n" +
            "  cursor: pointer;\n" +
            "}\n" +
            "</style>\n";
    }

    private String getFileBrowserScript() {
        return "<script>\n" +
            "var currentPath = '/';\n" +
            "var pathHistory = [];\n" +
            "\n" +
            "function switchTab(tabName) {\n" +
            "  var i;\n" +
            "  var tabs = document.getElementsByClassName('tab');\n" +
            "  for (i = 0; i < tabs.length; i++) {\n" +
            "    tabs[i].className = tabs[i].className.replace(' active', '');\n" +
            "  }\n" +
            "  var contents = document.getElementsByClassName('tab-content');\n" +
            "  for (i = 0; i < contents.length; i++) {\n" +
            "    contents[i].style.display = 'none';\n" +
            "  }\n" +
            "  document.getElementById('tab-' + tabName).className += ' active';\n" +
            "  document.getElementById('content-' + tabName).style.display = 'block';\n" +
            "  if (tabName === 'browser') {\n" +
            "    loadDirectory('/');\n" +
            "  }\n" +
            "}\n" +
            "\n" +
            "function loadDirectory(path) {\n" +
            "  var listEl = document.getElementById('browser-file-list');\n" +
            "  listEl.innerHTML = '<div style=\"padding:40px;text-align:center;color:#999;\">加载中...</div>';\n" +
            "  var xhr = new XMLHttpRequest();\n" +
            "  xhr.onreadystatechange = function() {\n" +
            "    if (xhr.readyState == 4) {\n" +
            "      if (xhr.status == 200) {\n" +
            "        var data = JSON.parse(xhr.responseText);\n" +
            "        if (data.success) {\n" +
            "          currentPath = data.path;\n" +
            "          document.getElementById('current-path').innerHTML = data.path;\n" +
            "          renderItems(data.items);\n" +
            "        } else {\n" +
            "          listEl.innerHTML = '<div style=\"padding:40px;text-align:center;\">加载失败</div>';\n" +
            "        }\n" +
            "      } else {\n" +
            "        listEl.innerHTML = '<div style=\"padding:40px;text-align:center;\">错误: ' + xhr.status + '</div>';\n" +
            "      }\n" +
            "    }\n" +
            "  };\n" +
            "  xhr.open('GET', '/api/browse?path=' + encodeURIComponent(path), true);\n" +
            "  xhr.send();\n" +
            "}\n" +
            "\n" +
            "function renderItems(items) {\n" +
            "  var listEl = document.getElementById('browser-file-list');\n" +
            "  if (!items || items.length == 0) {\n" +
            "    listEl.innerHTML = '<div style=\"padding:40px;text-align:center;\"><div style=\"font-size:48px;margin-bottom:12px;\">&#128193;</div><div style=\"color:#999;\">空文件夹</div></div>';\n" +
            "    return;\n" +
            "  }\n" +
            "  var html = '';\n" +
            "  for (var i = 0; i < items.length; i++) {\n" +
            "    var item = items[i];\n" +
            "    if (item.isDirectory) {\n" +
            "      html += '<div onclick=\"enterFolder(this.getAttribute(\\'data-path\\'))\" data-path=\"' + encodeURIComponent(item.path) + '\" style=\"display:flex;align-items:center;padding:12px 16px;border-bottom:1px solid #eee;cursor:pointer;\">';\n" +
            "      html += '<div style=\"width:40px;height:40px;background:#FFB800;border-radius:8px;display:flex;align-items:center;justify-content:center;font-size:20px;margin-right:12px;\">&#128194;</div>';\n" +
            "      html += '<div style=\"flex:1;\"><div style=\"font-size:14px;color:#333;\">' + item.name + '</div><div style=\"font-size:12px;color:#888;margin-top:2px;\">文件夹</div></div>';\n" +
            "      html += '<div style=\"font-size:20px;color:#999;\">&#8250;</div>';\n" +
            "      html += '</div>';\n" +
            "    } else {\n" +
            "      var filePath = encodeURIComponent(item.path);\n" +
            "      var fileName = item.name;\n" +
            "      var fileSize = item.sizeFormatted;\n" +
            "      var fileIcon = getIcon(fileName);\n" +
            "      var ext = fileName.split('.').pop().toLowerCase();\n" +
            "      var isImage = ['jpg','jpeg','png','gif','bmp','webp'].indexOf(ext) >= 0;\n" +
            "      var isVideo = ['mp4','avi','mov','mkv','flv','wmv'].indexOf(ext) >= 0;\n" +
            "      var isAudio = ['mp3','wav','aac','ogg','flac','m4a'].indexOf(ext) >= 0;\n" +
            "      var isPdf = ext === 'pdf';\n" +
            "      var isText = ext === 'txt' || ext === 'log';\n" +
            "      var canPreview = isImage || isVideo || isAudio || isPdf || isText;\n" +
            "      \n" +
            "      html += '<div style=\"display:flex;align-items:center;padding:12px 16px;border-bottom:1px solid #eee;\">';\n" +
            "      html += '<div onclick=\"' + (canPreview ? 'previewFile' : 'downloadDirect') + '(\\'' + filePath + '\\',\\'' + fileName.replace(/\\'/g, \"\\\\'\") + '\\')\" style=\"display:flex;align-items:center;flex:1;cursor:pointer;\">';\n" +
            "      html += '<div style=\"width:40px;height:40px;background:#007aff;border-radius:8px;display:flex;align-items:center;justify-content:center;font-size:20px;margin-right:12px;color:white;\">' + fileIcon + '</div>';\n" +
            "      html += '<div style=\"flex:1;\"><div style=\"font-size:14px;color:#333;\">' + fileName + '</div><div style=\"font-size:12px;color:#888;margin-top:2px;\">' + fileSize + '</div></div>';\n" +
            "      html += '</div>';\n" +
            "      html += '<div style=\"display:flex;gap:8px;\">';\n" +
            "      if (canPreview) {\n" +
            "        html += '<button onclick=\"event.stopPropagation();previewFile(\\'' + filePath + '\\',\\'' + fileName.replace(/\\'/g, \"\\\\'\") + '\\')\" style=\"padding:6px 12px;background:#4CAF50;color:white;border:none;border-radius:4px;font-size:12px;cursor:pointer;\">查看</button>';\n" +
            "      }\n" +
            "      html += '<button onclick=\"event.stopPropagation();downloadDirect(\\'' + filePath + '\\',\\'' + fileName.replace(/\\'/g, \"\\\\'\") + '\\')\" style=\"padding:6px 12px;background:#007aff;color:white;border:none;border-radius:4px;font-size:12px;cursor:pointer;\">下载</button>';\n" +
            "      html += '</div>';\n" +
            "      html += '</div>';\n" +
            "    }\n" +
            "  }\n" +
            "  listEl.innerHTML = html;\n" +
            "}\n" +
            "\n" +
            "// 预设文件预览\n" +
            "function previewPresetFile(fileId, name) {\n" +
            "  var ext = name.split('.').pop().toLowerCase();\n" +
            "  var isImage = ['jpg','jpeg','png','gif','bmp','webp'].indexOf(ext) >= 0;\n" +
            "  var isVideo = ['mp4','avi','mov','mkv','flv','wmv'].indexOf(ext) >= 0;\n" +
            "  var isAudio = ['mp3','wav','aac','ogg','flac','m4a'].indexOf(ext) >= 0;\n" +
            "  var isPdf = ext === 'pdf';\n" +
            "  var isText = ext === 'txt' || ext === 'log';\n" +
            "  var url = '/download/' + encodeURIComponent(fileId);\n" +
            "  \n" +
            "  var previewHtml = '';\n" +
            "  if (isImage) {\n" +
            "    previewHtml = '<img src=\"' + url + '\" style=\"max-width:100%;max-height:70vh;display:block;margin:0 auto;\">';\n" +
            "  } else if (isVideo) {\n" +
            "    previewHtml = '<video controls style=\"max-width:100%;max-height:70vh;display:block;margin:0 auto;\" src=\"' + url + '\"></video>';\n" +
            "  } else if (isAudio) {\n" +
            "    previewHtml = '<audio controls style=\"width:100%;\" src=\"' + url + '\"></audio>';\n" +
            "  } else if (isPdf) {\n" +
            "    previewHtml = '<iframe src=\"' + url + '\" style=\"width:100%;height:70vh;border:none;\"></iframe>';\n" +
            "  } else if (isText) {\n" +
            "    previewHtml = '<pre id=\"preview-pre\" style=\"color:#eee;font-size:12px;white-space:pre-wrap;word-break:break-all;text-align:left;background:#111;padding:12px;border-radius:8px;max-height:70vh;overflow:auto;\">加载中...</pre>';\n" +
            "  }\n" +
            "  \n" +
            "  var overlay = document.createElement('div');\n" +
            "  overlay.id = 'preview-overlay';\n" +
            "  overlay.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,0.9);z-index:10000;padding:20px;overflow:auto;';\n" +
            "  overlay.innerHTML = '<div style=\"text-align:right;margin-bottom:10px;\"><span onclick=\"closePreview()\" style=\"color:white;font-size:24px;cursor:pointer;padding:10px;\">&#10005;</span></div><div style=\"text-align:center;color:white;margin-bottom:10px;\">' + name + '</div>' + previewHtml;\n" +
            "  document.body.appendChild(overlay);\n" +
            "  if (isText) loadTextPreview(url);\n" +
            "}\n" +
            "\n" +
            "// 文本/日志预览：超长内容只展示末尾部分，避免手机卡顿\n" +
            "function loadTextPreview(url) {\n" +
            "  var xhr = new XMLHttpRequest();\n" +
            "  xhr.open('GET', url, true);\n" +
            "  xhr.onload = function() {\n" +
            "    if (xhr.status !== 200) return;\n" +
            "    var el = document.getElementById('preview-pre');\n" +
            "    if (!el) return;\n" +
            "    var text = xhr.responseText;\n" +
            "    var LIMIT = 500000;\n" +
            "    if (text.length > LIMIT) {\n" +
            "      el.textContent = '（内容过长，仅显示末尾 ' + Math.round(LIMIT/1000) + 'K 字符，可下载查看全部）\\n\\n' + text.slice(-LIMIT);\n" +
            "    } else {\n" +
            "      el.textContent = text;\n" +
            "    }\n" +
            "  };\n" +
            "  xhr.send();\n" +
            "}\n" +
            "\n" +
            "// 预设文件下载\n" +
            "function downloadPresetFile(fileId, name) {\n" +
            "  var url = '/download/' + encodeURIComponent(fileId);\n" +
            "  if (!isWeixin()) {\n" +
            "    var a = document.createElement('a');\n" +
            "    a.href = url;\n" +
            "    a.download = name;\n" +
            "    a.click();\n" +
            "    return;\n" +
            "  }\n" +
            "  var xhr = new XMLHttpRequest();\n" +
            "  xhr.open('GET', url, true);\n" +
            "  xhr.responseType = 'blob';\n" +
            "  xhr.onload = function() {\n" +
            "    if (xhr.status == 200) {\n" +
            "      var blobUrl = URL.createObjectURL(xhr.response);\n" +
            "      var a = document.createElement('a');\n" +
            "      a.href = blobUrl;\n" +
            "      a.download = name;\n" +
            "      a.click();\n" +
            "      setTimeout(function() { URL.revokeObjectURL(blobUrl); }, 5000);\n" +
            "    }\n" +
            "  };\n" +
            "  xhr.send();\n" +
            "}\n" +
            "\n" +
            "// 文件浏览器预览\n" +
            "function previewFile(path, name) {\n" +
            "  var ext = name.split('.').pop().toLowerCase();\n" +
            "  var isImage = ['jpg','jpeg','png','gif','bmp','webp'].indexOf(ext) >= 0;\n" +
            "  var isVideo = ['mp4','avi','mov','mkv','flv','wmv'].indexOf(ext) >= 0;\n" +
            "  var isAudio = ['mp3','wav','aac','ogg','flac','m4a'].indexOf(ext) >= 0;\n" +
            "  var isPdf = ext === 'pdf';\n" +
            "  var isText = ext === 'txt' || ext === 'log';\n" +
            "  var url = '/download/' + path;\n" +
            "  \n" +
            "  var previewHtml = '';\n" +
            "  if (isImage) {\n" +
            "    previewHtml = '<img src=\"' + url + '\" style=\"max-width:100%;max-height:70vh;display:block;margin:0 auto;\">';\n" +
            "  } else if (isVideo) {\n" +
            "    previewHtml = '<video controls style=\"max-width:100%;max-height:70vh;display:block;margin:0 auto;\" src=\"' + url + '\"></video>';\n" +
            "  } else if (isAudio) {\n" +
            "    previewHtml = '<audio controls style=\"width:100%;\" src=\"' + url + '\"></audio>';\n" +
            "  } else if (isPdf) {\n" +
            "    previewHtml = '<iframe src=\"' + url + '\" style=\"width:100%;height:70vh;border:none;\"></iframe>';\n" +
            "  } else if (isText) {\n" +
            "    previewHtml = '<pre id=\"preview-pre\" style=\"color:#eee;font-size:12px;white-space:pre-wrap;word-break:break-all;text-align:left;background:#111;padding:12px;border-radius:8px;max-height:70vh;overflow:auto;\">加载中...</pre>';\n" +
            "  }\n" +
            "  \n" +
            "  var overlay = document.createElement('div');\n" +
            "  overlay.id = 'preview-overlay';\n" +
            "  overlay.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,0.9);z-index:10000;padding:20px;overflow:auto;';\n" +
            "  overlay.innerHTML = '<div style=\"text-align:right;margin-bottom:10px;\"><span onclick=\"closePreview()\" style=\"color:white;font-size:24px;cursor:pointer;padding:10px;\">&#10005;</span></div><div style=\"text-align:center;color:white;margin-bottom:10px;\">' + name + '</div>' + previewHtml;\n" +
            "  document.body.appendChild(overlay);\n" +
            "  if (isText) loadTextPreview(url);\n" +
            "}\n" +
            "\n" +
            "function closePreview() {\n" +
            "  var overlay = document.getElementById('preview-overlay');\n" +
            "  if (overlay) overlay.parentNode.removeChild(overlay);\n" +
            "}\n" +
            "\n" +
            "function downloadDirect(path, name) {\n" +
            "  var url = '/download/' + path;\n" +
            "  if (!isWeixin()) {\n" +
            "    var a = document.createElement('a');\n" +
            "    a.href = url;\n" +
            "    a.download = name;\n" +
            "    a.click();\n" +
            "    return;\n" +
            "  }\n" +
            "  var xhr = new XMLHttpRequest();\n" +
            "  xhr.open('GET', url, true);\n" +
            "  xhr.responseType = 'blob';\n" +
            "  xhr.onload = function() {\n" +
            "    if (xhr.status == 200) {\n" +
            "      var blobUrl = URL.createObjectURL(xhr.response);\n" +
            "      var a = document.createElement('a');\n" +
            "      a.href = blobUrl;\n" +
            "      a.download = name;\n" +
            "      a.click();\n" +
            "      setTimeout(function() { URL.revokeObjectURL(blobUrl); }, 5000);\n" +
            "    }\n" +
            "  };\n" +
            "  xhr.send();\n" +
            "}\n" +
            "\n" +
            "function enterFolder(encodedPath) {\n" +
            "  pathHistory.push(currentPath);\n" +
            "  loadDirectory(decodeURIComponent(encodedPath));\n" +
            "}\n" +
            "\n" +
            "function goBack() {\n" +
            "  if (pathHistory.length > 0) {\n" +
            "    loadDirectory(pathHistory.pop());\n" +
            "  }\n" +
            "}\n" +
            "\n" +
            "function getIcon(name) {\n" +
            "  var ext = name.split('.').pop().toLowerCase();\n" +
            "  if (['mp4','avi','mov','mkv'].indexOf(ext) >= 0) return '&#127909;';\n" +
            "  if (['jpg','jpeg','png','gif'].indexOf(ext) >= 0) return '&#128247;';\n" +
            "  if (['mp3','wav','aac'].indexOf(ext) >= 0) return '&#127925;';\n" +
            "  if (ext === 'pdf') return '&#128196;';\n" +
            "  if (['zip','rar','7z'].indexOf(ext) >= 0) return '&#128230;';\n" +
            "  return '&#128196;';\n" +
            "}\n" +
            "\n" +
            "function isWeixin() {\n" +
            "  return navigator.userAgent.toLowerCase().indexOf('micromessenger') >= 0;\n" +
            "}\n" +
            "</script>\n";
    }

    private String getCombinedScript() {
        return getFileBrowserScript();
    }

    private String getFileIcon(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".mp4") || lower.endsWith(".avi") || lower.endsWith(".mov") || lower.endsWith(".mkv")) {
            return "&#127909;"; // 🎬
        } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".gif")) {
            return "&#128247;"; // 📷
        } else if (lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".aac")) {
            return "&#127925;"; // 🎵
        } else if (lower.endsWith(".pdf")) {
            return "&#128196;"; // 📄
        } else if (lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z")) {
            return "&#128230;"; // 📦
        } else {
            return "&#128196;"; // 📄
        }
    }

    private String escapeHtml(String str) {
        return str.replace("&", "&amp;")
                  .replace("<", "&lt;")
                  .replace(">", "&gt;")
                  .replace("\"", "&quot;")
                  .replace("'", "&#x27;");
    }

    // ==================== 扫码看回放（视频 + 照片库页面） ====================

    /** 采集视频与照片库目录（内部存储 + U 盘，不依赖当前存储配置）。 */
    private LinkedHashSet<File> collectMediaDirs() {
        LinkedHashSet<File> dirs = new LinkedHashSet<>();
        dirs.add(EvsUsbRelay.getPendingDirectory(context));
        // 内部存储标准路径
        dirs.add(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), StorageHelper.VIDEO_DIR_NAME));
        dirs.add(new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), StorageHelper.PHOTO_DIR_NAME));
        // 当前配置的目录（可能是 U 盘）
        try {
            File videoDir = StorageHelper.getVideoDir(context);
            File photoDir = StorageHelper.getPhotoDir(context);
            if (videoDir != null) dirs.add(videoDir);
            if (photoDir != null) dirs.add(photoDir);
        } catch (Exception e) {
            AppLog.e(TAG, "获取配置存储目录失败: " + e.getMessage());
        }
        // 遍历 /storage 下所有挂载点的 DCIM/EVCam_* 目录（覆盖未启用但存在的 U 盘）
        try {
            File storageRoot = new File("/storage");
            File[] mounts = storageRoot.listFiles();
            if (mounts != null) {
                for (File mount : mounts) {
                    if (!mount.isDirectory()) continue;
                    dirs.add(new File(mount, "DCIM/" + StorageHelper.VIDEO_DIR_NAME));
                    dirs.add(new File(mount, "DCIM/" + StorageHelper.PHOTO_DIR_NAME));
                }
            }
        } catch (Exception e) {
            AppLog.e(TAG, "扫描 /storage 失败: " + e.getMessage());
        }
        return dirs;
    }

    private boolean isVideoFile(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".mkv") || lower.endsWith(".avi") || lower.endsWith(".webm");
    }

    private boolean isPhotoFile(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp");
    }

    /** 从文件名 yyyyMMdd_HHmmss_[pos] 解析日期与时刻，失败时退回文件修改时间。 */
    private String[] parseMediaTime(File file) {
        String name = file.getName();
        String date = null;
        String time = null;
        if (name.length() >= 15 && name.matches("\\d{8}_\\d{6}.*")) {
            date = name.substring(0, 4) + "-" + name.substring(4, 6) + "-" + name.substring(6, 8);
            time = name.substring(9, 11) + ":" + name.substring(11, 13);
        }
        if (date == null) {
            Date mtime = new Date(file.lastModified());
            date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(mtime);
            time = new SimpleDateFormat("HH:mm", Locale.US).format(mtime);
        }
        return new String[]{date, time};
    }

    /** 从文件名解析机位（front/back/left/right 或 cam0~cam3 → 前/后/左/右）。 */
    private String parsePosition(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.contains("front")) return "前";
        if (lower.contains("back")) return "后";
        if (lower.contains("left")) return "左";
        if (lower.contains("right")) return "右";
        // 兼容 cam 命名：机位映射 cam0=back, cam1=right, cam2=left, cam3=front
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("_cam([0-3])").matcher(lower);
        if (m.find()) {
            switch (m.group(1)) {
                case "0": return "后";
                case "1": return "右";
                case "2": return "左";
                case "3": return "前";
            }
        }
        return "";
    }

    private Response serveVideosJson() {
        StringBuilder videos = new StringBuilder();
        StringBuilder photos = new StringBuilder();
        int videoCount = 0;
        int photoCount = 0;

        // 按修改时间从新到旧
        ArrayList<File> allFiles = new ArrayList<>();
        for (File dir : collectMediaDirs()) {
            File[] list = (dir.exists() && dir.isDirectory()) ? dir.listFiles() : null;
            if (list == null) continue;
            for (File f : list) {
                if (f.isFile() && (isVideoFile(f.getName()) || isPhotoFile(f.getName()))) {
                    allFiles.add(f);
                }
            }
        }
        Collections.sort(allFiles, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        for (File f : allFiles) {
            boolean isVideo = isVideoFile(f.getName());
            StringBuilder target = isVideo ? videos : photos;
            int count = isVideo ? videoCount : photoCount;
            if (count >= 2000) continue; // 单类上限 2000 条，防止极端情况下 JSON 过大

            String[] dt = parseMediaTime(f);
            String pos = parsePosition(f.getName());

            if (count > 0) target.append(",");
            target.append("{");
            target.append("\"name\":\"").append(escapeJson(f.getName())).append("\",");
            target.append("\"path\":\"").append(escapeJson(f.getAbsolutePath())).append("\",");
            target.append("\"date\":\"").append(escapeJson(dt[0])).append("\",");
            target.append("\"time\":\"").append(escapeJson(dt[1])).append("\",");
            target.append("\"pos\":\"").append(escapeJson(pos)).append("\",");
            target.append("\"size\":\"").append(formatFileSize(f.length())).append("\"");
            target.append("}");

            if (isVideo) videoCount++;
            else photoCount++;
        }

        String json = "{\"success\":true,\"videoCount\":" + videoCount + ",\"photoCount\":" + photoCount
                + ",\"videos\":[" + videos + "],\"photos\":[" + photos + "]}";
        Response response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=UTF-8", json);
        addCorsHeaders(response);
        return response;
    }

    private Response serveVideosPage() {
        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        html.append("<meta charset='UTF-8'>\n");
        html.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n");
        html.append("<title>豪越L四眼卫士</title>\n");
        html.append("<style>\n");
        html.append("*{margin:0;padding:0;box-sizing:border-box;}\n");
        html.append("body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f2f2f7;color:#333;}\n");
        html.append(".header{position:sticky;top:0;background:#fff;padding:14px 16px 10px;box-shadow:0 1px 4px rgba(0,0,0,.06);z-index:10;}\n");
        html.append("h1{font-size:18px;text-align:center;}\n");
        html.append(".tabs{display:flex;gap:8px;margin-top:10px;}\n");
        html.append(".tab{flex:1;text-align:center;padding:8px 0;border-radius:8px;background:#f2f2f7;font-size:15px;color:#666;cursor:pointer;}\n");
        html.append(".tab.active{background:#007aff;color:#fff;font-weight:600;}\n");
        html.append(".content{padding:12px;}\n");
        html.append(".date-head{font-size:15px;font-weight:600;color:#333;margin:14px 4px 8px;}\n");
        html.append(".item{display:flex;align-items:center;background:#fff;border-radius:10px;padding:10px 12px;margin-bottom:8px;box-shadow:0 1px 2px rgba(0,0,0,.04);}\n");
        html.append(".item .icon{width:40px;height:40px;border-radius:8px;background:#e8f1ff;color:#007aff;display:flex;align-items:center;justify-content:center;font-size:20px;margin-right:10px;flex-shrink:0;}\n");
        html.append(".item .icon.photo{background:#fff3e0;color:#ef6c00;}\n");
        html.append(".item .info{flex:1;min-width:0;}\n");
        html.append(".item .line1{font-size:15px;font-weight:500;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}\n");
        html.append(".item .line2{font-size:12px;color:#999;margin-top:2px;}\n");
        html.append(".btn{border:none;border-radius:6px;padding:7px 12px;font-size:13px;color:#fff;cursor:pointer;margin-left:6px;flex-shrink:0;}\n");
        html.append(".btn-play{background:#4CAF50;}\n");
        html.append(".btn-dl{background:#007aff;}\n");
        html.append(".empty{padding:60px 20px;text-align:center;color:#999;font-size:14px;}\n");
        html.append(".summary{background:#fff;border-radius:10px;padding:12px;margin-bottom:8px;box-shadow:0 1px 2px rgba(0,0,0,.04);}\n");
        html.append(".summary .t{font-size:14px;font-weight:600;margin-bottom:6px;}\n");
        html.append(".summary .s{font-size:12px;color:#555;line-height:1.6;word-break:break-all;}\n");
        html.append(".summary .hint{font-size:12px;color:#999;margin-top:8px;}\n");
        html.append(".bigbtn{display:block;width:100%;border:none;border-radius:10px;background:#007aff;color:#fff;font-size:15px;padding:12px;margin-top:10px;cursor:pointer;}\n");
        html.append(".overlay{position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,.92);z-index:100;overflow:auto;}\n");
        html.append(".overlay .close{position:fixed;top:14px;right:14px;color:#fff;font-size:26px;padding:8px 12px;cursor:pointer;z-index:101;}\n");
        html.append(".overlay .media-wrap{padding:52px 6px 20px;}\n");
        html.append(".overlay video,.overlay img{max-width:100%;max-height:78vh;display:block;margin:0 auto;background:#000;}\n");
        html.append(".overlay .cap{text-align:center;color:#ddd;font-size:14px;margin-top:10px;}\n");
        html.append(".grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(108px,1fr));gap:8px;}\n");
        html.append(".grid .ph{position:relative;border-radius:8px;overflow:hidden;background:#ddd;aspect-ratio:4/3;}\n");
        html.append(".grid .ph img{width:100%;height:100%;object-fit:cover;display:block;}\n");
        html.append(".grid .ph span{position:absolute;bottom:0;left:0;right:0;background:rgba(0,0,0,.45);color:#fff;font-size:10px;padding:2px 5px;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<div class='header'><h1>豪越L四眼卫士</h1>\n");
        html.append("<div class='tabs'><div class='tab active' id='tab-video' onclick=\"switchTab('video')\">视频</div>\n");
        html.append("<div class='tab' id='tab-photo' onclick=\"switchTab('photo')\">照片</div></div></div>\n");
        html.append("<div class='content' id='content'><div class='empty'>加载中...</div></div>\n");
        html.append("<div id='overlay-root'></div>\n");
        html.append("<script>\n");
        html.append("var DATA=null;\n");
        html.append("var WEIXIN=navigator.userAgent.toLowerCase().indexOf('micromessenger')>=0;\n");
        html.append("function switchTab(t){\n");
        html.append("  document.getElementById('tab-video').classList.toggle('active',t==='video');\n");
        html.append("  document.getElementById('tab-photo').classList.toggle('active',t==='photo');\n");
        html.append("  render(t);\n");
        html.append("}\n");
        html.append("function dl(url,name){\n");
        html.append("  if(!WEIXIN){var a=document.createElement('a');a.href=url;a.download=name;a.click();return;}\n");
        html.append("  var x=new XMLHttpRequest();x.open('GET',url,true);x.responseType='blob';x.onload=function(){\n");
        html.append("    if(x.status==200){var b=URL.createObjectURL(x.response);var a=document.createElement('a');a.href=b;a.download=name;a.click();setTimeout(function(){URL.revokeObjectURL(b);},5000);}};\n");
        html.append("  x.send();\n");
        html.append("}\n");
        html.append("function showOverlay(html){\n");
        html.append("  var o=document.createElement('div');o.className='overlay';o.id='m-overlay';\n");
        html.append("  o.innerHTML=\"<span class='close' onclick=\\\"document.getElementById('m-overlay').remove()\\\">&#10005;</span>\"+html;\n");
        html.append("  document.getElementById('overlay-root').appendChild(o);\n");
        html.append("}\n");
        html.append("function playVideo(p,name){\n");
        html.append("  var url='/download/'+encodeURIComponent(p);\n");
        html.append("  showOverlay(\"<div class='media-wrap'><video controls autoplay playsinline src='\"+url+\"'></video><div class='cap'>\"+name+\"</div></div>\");\n");
        html.append("}\n");
        html.append("function showPhoto(p,name){\n");
        html.append("  var url='/download/'+encodeURIComponent(p);\n");
        html.append("  showOverlay(\"<div class='media-wrap'><img src='\"+url+\"'><div class='cap'>\"+name+\"</div></div>\");\n");
        html.append("}\n");
        html.append("function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}\n");
        html.append("function renderList(items,kind){\n");
        html.append("  if(!items.length)return \"<div class='empty'>没有找到\"+(kind==='video'?'视频':'照片')+'文件</div>';\n");
        html.append("  var html='';var curDate='';\n");
        html.append("  for(var i=0;i<items.length;i++){\n");
        html.append("    var it=items[i];\n");
        html.append("    if(it.date!==curDate){curDate=it.date;html+=\"<div class='date-head'>\"+curDate+'</div>';}\n");
        html.append("    var url='/download/'+encodeURIComponent(it.path);\n");
        html.append("    if(kind==='video'){\n");
        html.append("      html+=\"<div class='item'><div class='icon'>&#127909;</div><div class='info'><div class='line1'>\"+it.time+(it.pos?\" · \"+it.pos:\"\")+\"</div><div class='line2'>\"+esc(it.name)+\" · \"+it.size+\"</div></div>\";\n");
        html.append("      html+=\"<button class='btn btn-play' onclick=\\\"playVideo('\"+encodeURIComponent(it.path)+\"','\"+esc(it.name)+\"')\\\">播放</button>\";\n");
        html.append("      html+=\"<button class='btn btn-dl' onclick=\\\"dl('\"+url+\"','\"+esc(it.name)+\"')\\\">下载</button></div>\";\n");
        html.append("    }else{\n");
        html.append("      html+=\"<div class='item'><div class='icon photo'>&#128247;</div><div class='info'><div class='line1'>\"+it.time+\"</div><div class='line2'>\"+esc(it.name)+\" · \"+it.size+\"</div></div>\";\n");
        html.append("      html+=\"<button class='btn btn-play' onclick=\\\"showPhoto('\"+encodeURIComponent(it.path)+\"','\"+esc(it.name)+\"')\\\">查看</button>\";\n");
        html.append("      html+=\"<button class='btn btn-dl' onclick=\\\"dl('\"+url+\"','\"+esc(it.name)+\"')\\\">下载</button></div>\";\n");
        html.append("    }\n");
        html.append("  }\n");
        html.append("  return html;\n");
        html.append("}\n");
        html.append("function render(kind){\n");
        html.append("  var c=document.getElementById('content');\n");
        html.append("  var items=kind==='video'?DATA.videos:DATA.photos;\n");
        html.append("  c.innerHTML=renderList(items,kind);\n");
        html.append("}\n");
        html.append("var x=new XMLHttpRequest();x.open('GET','/api/videos',true);\n");
        html.append("x.onload=function(){\n");
        html.append("  if(x.status!==200){document.getElementById('content').innerHTML=\"<div class='empty'>加载失败</div>\";return;}\n");
        html.append("  DATA=JSON.parse(x.responseText);\n");
        html.append("  render('video');\n");
        html.append("};\n");
        html.append("x.onerror=function(){document.getElementById('content').innerHTML=\"<div class='empty'>网络错误</div>\";};\n");
        html.append("x.send();\n");
        html.append("</script>\n</body>\n</html>\n");
        Response response = newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8", html.toString());
        addCorsHeaders(response);
        return response;
    }

    // ==================== 扫码看日志页面 ====================

    private Response serveLogsJson() {
        // 先把内存缓冲落盘，保证读到最新日志
        try {
            AppLog.saveToPersistentLog(context);
        } catch (Exception e) {
            AppLog.e(TAG, "落盘当前日志失败: " + e.getMessage());
        }

        ArrayList<File> logFiles = new ArrayList<>();
        // 会话日志 + 探测报告（应用私有目录，由本服务器代为提供）
        File sessionDir = AppLog.getLogSessionDir(context);
        File[] sessionFiles = sessionDir.listFiles();
        if (sessionFiles != null) {
            for (File f : sessionFiles) {
                if (f.isFile() && f.length() > 0) logFiles.add(f);
            }
        }
        // 历史导出的日志（Download/EVCam_Log）
        File exportDir = StorageHelper.getLogDir(context, false);
        File[] exports = (exportDir.exists() && exportDir.isDirectory()) ? exportDir.listFiles() : null;
        if (exports != null) {
            for (File f : exports) {
                if (f.isFile() && (f.getName().toLowerCase(Locale.US).endsWith(".txt") || f.getName().toLowerCase(Locale.US).endsWith(".log"))) {
                    logFiles.add(f);
                }
            }
        }
        // 会话日志在前，导出日志按时间从新到旧
        Collections.sort(logFiles, (a, b) -> {
            boolean aSession = a.getParentFile().equals(sessionDir);
            boolean bSession = b.getParentFile().equals(sessionDir);
            if (aSession != bSession) return aSession ? -1 : 1;
            return Long.compare(b.lastModified(), a.lastModified());
        });

        StringBuilder items = new StringBuilder();
        int count = 0;
        for (File f : logFiles) {
            if (count >= 30) break;
            String label;
            if (f.getName().equals("current_session.log")) {
                label = "本次运行日志";
            } else if (f.getName().equals("previous_session.log")) {
                label = "上次运行日志";
            } else if (f.getName().startsWith("capture_probe_")) {
                label = "探测报告 " + f.getName().substring("capture_probe_".length());
            } else {
                label = f.getName();
            }
            if (count > 0) items.append(",");
            items.append("{");
            items.append("\"name\":\"").append(escapeJson(label)).append("\",");
            items.append("\"path\":\"").append(escapeJson(f.getAbsolutePath())).append("\",");
            items.append("\"size\":\"").append(formatFileSize(f.length())).append("\"");
            items.append("}");
            count++;
        }
        String summary;
        try {
            summary = CaptureProbe.buildQuickLine(context);
        } catch (Throwable t) {
            summary = "探测摘要失败: " + t;
        }
        String result = "{\"success\":true,\"summary\":\"" + escapeJson(summary)
                + "\",\"logs\":[" + items + "]}";
        Response response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=UTF-8", result);
        addCorsHeaders(response);
        return response;
    }

    /**
     * 一键打包诊断包：本次/上次日志 + 所有探测报告 + 最新一份完整探测 + 设备信息。
     * 手机扫码后点“下载诊断包”，把 zip 发给作者即可完成反馈。
     */
    private Response serveLogsZip() {
        File zipFile = new File(context.getCacheDir(), "evcam_diagnostics.zip");
        try {
            AppLog.saveToPersistentLog(context);
        } catch (Throwable ignored) {
        }
        try (ZipOutputStream zos = new ZipOutputStream(
                new java.io.FileOutputStream(zipFile))) {
            File sessionDir = AppLog.getLogSessionDir(context);

            // 1) 现场完整探测报告（含 root/magisk/模块/socket/帧）
            String report;
            try {
                report = CaptureProbe.buildReport(context, "manual-export", null, true);
            } catch (Throwable t) {
                report = "生成探测报告失败: " + t;
            }
            putZipEntry(zos, "probe_report.txt", report);
            putZipEntry(zos, "device_info.txt", CaptureProbe.buildQuickLine(context));

            // 2) 会话日志 + 历史探测报告
            File[] files = sessionDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile() || f.length() <= 0) continue;
                    String name = f.getName();
                    if (name.equals("current_session.log") || name.equals("previous_session.log")
                            || name.startsWith("capture_probe_")) {
                        putZipEntry(zos, name, readText(f, 3 * 1024 * 1024));
                    }
                }
            }

            // 3) 摄像头诊断报告（CameraDiagnostics 落盘在 files/diagnostics 或外部目录）
            File diagDir = new File(context.getFilesDir(), "diagnostics");
            File externalDiag = context.getExternalFilesDir("diagnostics");
            appendLatestDiagnostics(zos, diagDir);
            appendLatestDiagnostics(zos, externalDiag);

            // 4) 反馈说明
            putZipEntry(zos, "readme.txt",
                    "EVCam 诊断包\n"
                            + "1. 请把本 zip 直接发给作者（机哥微信）。\n"
                            + "2. 说明车型年份、安装的是普通版还是平台版、是否已安装 AVM 采集模块。\n"
                            + "3. 说明现象：黑屏 / 只有部分机位 / 过一会断开 / 提示 EVS 启动失败等。\n");
        } catch (Throwable t) {
            AppLog.e(TAG, "打包诊断包失败", t);
            Response response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                    MIME_PLAINTEXT, "打包失败: " + t.getMessage());
            addCorsHeaders(response);
            return response;
        }
        try {
            Response response = newFixedLengthResponse(Response.Status.OK,
                    "application/zip", new FileInputStream(zipFile), zipFile.length());
            response.addHeader("Content-Disposition",
                    "attachment; filename=\"evcam_diagnostics.zip\"");
            addCorsHeaders(response);
            return response;
        } catch (Throwable t) {
            AppLog.e(TAG, "返回诊断包失败", t);
            Response response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                    MIME_PLAINTEXT, "读取诊断包失败: " + t.getMessage());
            addCorsHeaders(response);
            return response;
        }
    }

    private void appendLatestDiagnostics(ZipOutputStream zos, File dir) {
        try {
            if (dir == null || !dir.isDirectory()) return;
            File[] list = dir.listFiles();
            if (list == null) return;
            File latest = null;
            for (File f : list) {
                if (f.isFile() && f.getName().startsWith("camera_diag_")
                        && (latest == null || f.lastModified() > latest.lastModified())) {
                    latest = f;
                }
            }
            if (latest != null) {
                putZipEntry(zos, latest.getName(),
                        readText(latest, 2 * 1024 * 1024));
            }
        } catch (Throwable ignored) {
        }
    }

    private void putZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        if (content == null) content = "";
        ZipEntry entry = new ZipEntry(name);
        zos.putNextEntry(entry);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        zos.write(bom, 0, bom.length);
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        zos.write(bytes, 0, bytes.length);
        zos.closeEntry();
    }

    /** 读取文本；超过 maxBytes 时保留末尾（日志更有价值的是最后部分）。 */
    private String readText(File file, int maxBytes) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            long len = raf.length();
            long start = len > maxBytes ? len - maxBytes : 0;
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            int off = 0;
            while (off < buf.length) {
                int n = raf.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            String text = new String(buf, 0, off, java.nio.charset.StandardCharsets.UTF_8);
            return start > 0 ? "（仅保留末尾 " + (maxBytes / 1024) + "KB）\n" + text : text;
        } catch (Throwable t) {
            return "(读取失败: " + t + ")";
        }
    }

    private Response serveLogsPage() {
        StringBuilder html = new StringBuilder();
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        html.append("<meta charset='UTF-8'>\n");
        html.append("<meta name='viewport' content='width=device-width, initial-scale=1.0'>\n");
        html.append("<title>豪越L四眼卫士</title>\n");
        html.append("<style>\n");
        html.append("*{margin:0;padding:0;box-sizing:border-box;}\n");
        html.append("body{font-family:-apple-system,'PingFang SC',sans-serif;background:#f2f2f7;color:#333;}\n");
        html.append(".header{position:sticky;top:0;background:#fff;padding:14px 16px 10px;box-shadow:0 1px 4px rgba(0,0,0,.06);z-index:10;}\n");
        html.append("h1{font-size:18px;text-align:center;}\n");
        html.append(".content{padding:12px;}\n");
        html.append(".item{display:flex;align-items:center;background:#fff;border-radius:10px;padding:12px;margin-bottom:8px;box-shadow:0 1px 2px rgba(0,0,0,.04);}\n");
        html.append(".item .icon{width:40px;height:40px;border-radius:8px;background:#e8f1ff;display:flex;align-items:center;justify-content:center;font-size:20px;margin-right:10px;flex-shrink:0;}\n");
        html.append(".item .info{flex:1;min-width:0;}\n");
        html.append(".item .line1{font-size:15px;font-weight:500;}\n");
        html.append(".item .line2{font-size:12px;color:#999;margin-top:2px;}\n");
        html.append(".btn{border:none;border-radius:6px;padding:7px 12px;font-size:13px;color:#fff;cursor:pointer;margin-left:6px;flex-shrink:0;}\n");
        html.append(".btn-view{background:#4CAF50;}\n");
        html.append(".btn-dl{background:#007aff;}\n");
        html.append(".empty{padding:60px 20px;text-align:center;color:#999;font-size:14px;}\n");
        html.append(".summary{background:#fff;border-radius:10px;padding:12px;margin-bottom:8px;box-shadow:0 1px 2px rgba(0,0,0,.04);}\n");
        html.append(".summary .t{font-size:14px;font-weight:600;margin-bottom:6px;}\n");
        html.append(".summary .s{font-size:12px;color:#555;line-height:1.6;word-break:break-all;}\n");
        html.append(".summary .hint{font-size:12px;color:#999;margin-top:8px;}\n");
        html.append(".bigbtn{display:block;width:100%;border:none;border-radius:10px;background:#007aff;color:#fff;font-size:15px;padding:12px;margin-top:10px;cursor:pointer;}\n");
        html.append(".overlay{position:fixed;top:0;left:0;right:0;bottom:0;background:#111;z-index:100;overflow:auto;}\n");
        html.append(".overlay .top{position:sticky;top:0;background:#1a1a1a;padding:10px 12px;display:flex;gap:8px;align-items:center;z-index:2;}\n");
        html.append(".overlay .top input{flex:1;padding:8px 10px;border-radius:6px;border:none;font-size:14px;background:#333;color:#eee;}\n");
        html.append(".overlay .top span{color:#fff;font-size:22px;cursor:pointer;padding:4px 8px;}\n");
        html.append(".overlay pre{color:#9cdcfe;font-size:12px;line-height:1.5;white-space:pre-wrap;word-break:break-all;padding:12px;font-family:Menlo,Consolas,monospace;}\n");
        html.append(".overlay .hl{background:#613d00;color:#ffd666;border-radius:2px;}\n");
        html.append("</style>\n</head>\n<body>\n");
        html.append("<div class='header'><h1>豪越L四眼卫士 · 日志</h1></div>\n");
        html.append("<div class='content'>");
        html.append("<div class='summary' id='summary'><div class='t'>诊断摘要</div>");
        html.append("<div class='s' id='summary-text'>加载中...</div>");
        html.append("<div class='hint'>没有画面 / 提示启动失败时，先下载诊断包再发给作者。</div>");
        html.append("<button class='bigbtn' onclick=\"location.href='/logs.zip'\">下载诊断包（日志 + 探测报告）</button>");
        html.append("</div>");
        html.append("<div id='content'><div class='empty'>加载中...</div></div>");
        html.append("</div>\n");
        html.append("<div id='overlay-root'></div>\n");
        html.append("<script>\n");
        html.append("function esc(s){return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}\n");
        html.append("var x=new XMLHttpRequest();x.open('GET','/api/logs',true);\n");
        html.append("x.onload=function(){\n");
        html.append("  if(x.status!==200){document.getElementById('content').innerHTML=\"<div class='empty'>加载失败</div>\";return;}\n");
        html.append("  var data=JSON.parse(x.responseText);\n");
        html.append("  if(data.summary){document.getElementById('summary-text').textContent=data.summary;}\n");
        html.append("  var c=document.getElementById('content');\n");
        html.append("  if(!data.logs.length){c.innerHTML=\"<div class='empty'>暂无日志文件</div>\";return;}\n");
        html.append("  var html='';\n");
        html.append("  for(var i=0;i<data.logs.length;i++){\n");
        html.append("    var it=data.logs[i];\n");
        html.append("    var url='/download/'+encodeURIComponent(it.path);\n");
        html.append("    html+=\"<div class='item'><div class='icon'>&#128196;</div><div class='info'><div class='line1'>\"+esc(it.name)+'</div><div class=\\'line2\\'>'+it.size+'</div></div>';\n");
        html.append("    html+=\"<button class='btn btn-view' onclick=\\\"viewLog('\"+encodeURIComponent(it.path)+\"','\"+esc(it.name)+\"')\\\">查看</button>\";\n");
        html.append("    html+=\"<button class='btn btn-dl' onclick=\\\"dl('\"+url+\"')\\\">下载</button></div>\";\n");
        html.append("  }\n");
        html.append("  c.innerHTML=html;\n");
        html.append("};\n");
        html.append("x.send();\n");
        html.append("function dl(url){\n");
        html.append("  var weixin=navigator.userAgent.toLowerCase().indexOf('micromessenger')>=0;\n");
        html.append("  if(!weixin){var a=document.createElement('a');a.href=url;a.download='log.txt';a.click();return;}\n");
        html.append("  var x2=new XMLHttpRequest();x2.open('GET',url,true);x2.responseType='blob';x2.onload=function(){\n");
        html.append("    if(x2.status==200){var b=URL.createObjectURL(x2.response);var a=document.createElement('a');a.href=b;a.download='log.txt';a.click();setTimeout(function(){URL.revokeObjectURL(b);},5000);}};\n");
        html.append("  x2.send();\n");
        html.append("}\n");
        html.append("function viewLog(path,name){\n");
        html.append("  var url='/download/'+path;\n");
        html.append("  var o=document.createElement('div');o.className='overlay';o.id='log-overlay';\n");
        html.append("  o.innerHTML=\"<div class='top'><span onclick=\\\"document.getElementById('log-overlay').remove()\\\">&#10005;</span><input id='log-filter' placeholder='输入关键字过滤...' /></div><pre id='log-pre'>加载中...</pre>\";\n");
        html.append("  document.getElementById('overlay-root').appendChild(o);\n");
        html.append("  var x3=new XMLHttpRequest();x3.open('GET',url,true);\n");
        html.append("  x3.onload=function(){\n");
        html.append("    if(x3.status!==200)return;\n");
        html.append("    var el=document.getElementById('log-pre');\n");
        html.append("    var text=x3.responseText;\n");
        html.append("    var LIMIT=500000;\n");
        html.append("    var truncated=false;\n");
        html.append("    if(text.length>LIMIT){text=text.slice(-LIMIT);truncated=true;}\n");
        html.append("    el.setAttribute('data-full',text);\n");
        html.append("    el.textContent=truncated?'（内容过长，仅显示末尾部分）\\n\\n'+text:text;\n");
        html.append("    var filter=document.getElementById('log-filter');\n");
        html.append("    filter.oninput=function(){\n");
        html.append("      var kw=filter.value.trim();\n");
        html.append("      var full=el.getAttribute('data-full');\n");
        html.append("      if(!kw){el.textContent=full;return;}\n");
        html.append("      var lines=full.split('\\n');var out=[];\n");
        html.append("      for(var i=0;i<lines.length;i++){if(lines[i].indexOf(kw)>=0)out.push(lines[i]);}\n");
        html.append("      var htmlOut=out.map(function(l){\n");
        html.append("        var idx=l.indexOf(kw);\n");
        html.append("        return esc(l.slice(0,idx))+\"<span class='hl'>\"+esc(kw)+'</span>'+esc(l.slice(idx+kw.length));\n");
        html.append("      }).join('\\n');\n");
        html.append("      el.innerHTML=htmlOut;\n");
        html.append("    };\n");
        html.append("  };\n");
        html.append("  x3.send();\n");
        html.append("}\n");
        html.append("</script>\n</body>\n</html>\n");
        Response response = newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8", html.toString());
        addCorsHeaders(response);
        return response;
    }

    private Response serveFileListJson() {
        StringBuilder json = new StringBuilder();
        json.append("{\"success\":true,\"files\":[");
        
        boolean first = true;
        if (pendingFiles != null) {
            for (Map.Entry<String, File> entry : pendingFiles.entrySet()) {
                File file = entry.getValue();
                if (file == null || !file.exists()) continue;

                String fileUrl;
                try {
                    fileUrl = "/download/" + URLEncoder.encode(entry.getKey(), "UTF-8");
                } catch (Exception e) {
                    AppLog.e(TAG, "URL编码失败: " + entry.getKey(), e);
                    continue;
                }

                if (!first) json.append(",");
                first = false;

                json.append("{");
                json.append("\"id\":\"").append(escapeJson(entry.getKey())).append("\",");
                json.append("\"name\":\"").append(escapeJson(file.getName())).append("\",");
                json.append("\"size\":").append(file.length()).append(",");
                json.append("\"sizeFormatted\":\"").append(formatFileSize(file.length())).append("\",");
                json.append("\"downloadUrl\":\"").append(fileUrl).append("\"");
                json.append("}");
            }
        }
        
        json.append("]}");
        
        Response response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=UTF-8", json.toString());
        addCorsHeaders(response);
        return response;
    }

    private Response serveBrowseRequest(String path) {
        StringBuilder json = new StringBuilder();
        json.append("{");
        json.append("\"success\":true,");
        json.append("\"path\":\"").append(escapeJson(path)).append("\",");
        json.append("\"items\":[");

        File dir;
        if ("/".equals(path) || path.isEmpty()) {
            // 根目录 - 只显示系统存储设备
            boolean first = true;
            
            // 尝试添加外部存储根目录（Android 10+ 可能无法访问）
            try {
                File externalStorage = android.os.Environment.getExternalStorageDirectory();
                if (externalStorage != null && externalStorage.exists() && externalStorage.canRead()) {
                    File[] rootFiles = externalStorage.listFiles();
                    if (rootFiles != null && rootFiles.length > 0) {
                        if (!first) json.append(",");
                        first = false;
                        json.append("{");
                        json.append("\"name\":\"手机存储\",");
                        json.append("\"path\":\"").append(escapeJson(externalStorage.getAbsolutePath())).append("\",");
                        json.append("\"isDirectory\":true,");
                        json.append("\"size\":0,");
                        json.append("\"sizeFormatted\":\"-\"");
                        json.append("}");
                    }
                }
            } catch (Exception e) {
                AppLog.e(TAG, "无法访问外部存储: " + e.getMessage());
            }
            
            // 添加 /storage/emulated 路径（车机常用路径）
            try {
                File emulatedStorage = new File("/storage/emulated");
                if (emulatedStorage.exists() && emulatedStorage.isDirectory() && emulatedStorage.canRead()) {
                    // 检查是否有子目录（如 0、10 等用户目录）
                    File[] emulatedDirs = emulatedStorage.listFiles();
                    if (emulatedDirs != null && emulatedDirs.length > 0) {
                        for (File userDir : emulatedDirs) {
                            if (userDir.isDirectory() && !userDir.isHidden() && userDir.canRead()) {
                                if (!first) json.append(",");
                                first = false;
                                json.append("{");
                                json.append("\"name\":\"存储空间 " + escapeJson(userDir.getName()) + "\",");
                                json.append("\"path\":\"").append(escapeJson(userDir.getAbsolutePath())).append("\",");
                                json.append("\"isDirectory\":true,");
                                json.append("\"size\":0,");
                                json.append("\"sizeFormatted\":\"-\"");
                                json.append("}");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                AppLog.e(TAG, "无法访问 /storage/emulated: " + e.getMessage());
            }
            
            // 添加 /storage 目录下的其他存储设备
            try {
                File storageDir = new File("/storage");
                if (storageDir.exists() && storageDir.isDirectory() && storageDir.canRead()) {
                    File[] storageList = storageDir.listFiles();
                    if (storageList != null) {
                        for (File s : storageList) {
                            // 跳过已处理的 emulated 目录和 self 目录
                            String name = s.getName();
                            if (name.equals("emulated") || name.equals("self")) continue;
                            if (s.isDirectory() && !s.isHidden() && s.canRead()) {
                                if (!first) json.append(",");
                                first = false;
                                json.append("{");
                                json.append("\"name\":\"").append(escapeJson(name)).append("\",");
                                json.append("\"path\":\"").append(escapeJson(s.getAbsolutePath())).append("\",");
                                json.append("\"isDirectory\":true,");
                                json.append("\"size\":0,");
                                json.append("\"sizeFormatted\":\"-\"");
                                json.append("}");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                AppLog.e(TAG, "无法访问 /storage: " + e.getMessage());
            }
            
            // 自动检测所有存储设备（包括USB、SD卡等）
            first = appendStorageDevices(json, first);
            
        } else {
            dir = new File(path);
            if (dir.exists() && dir.isDirectory() && dir.canRead()) {
                File[] files = null;
                try {
                    files = dir.listFiles();
                } catch (Exception e) {
                    AppLog.e(TAG, "无法列出目录内容: " + path);
                }
                
                if (files != null) {
                    // 先排序：文件夹在前，文件在后
                    java.util.List<File> fileList = new java.util.ArrayList<>();
                    for (File f : files) {
                        if (!f.isHidden() && !LicenseRecoveryStore.isRecoveryFile(f)) {
                            fileList.add(f);
                        }
                    }
                    
                    // 排序
                    fileList.sort((a, b) -> {
                        if (a.isDirectory() && !b.isDirectory()) return -1;
                        if (!a.isDirectory() && b.isDirectory()) return 1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    });
                    
                    boolean first = true;
                    for (File file : fileList) {
                        if (!first) json.append(",");
                        first = false;
                        
                        String filePath = file.getAbsolutePath();
                        String fileName = file.getName();
                        boolean isDir = file.isDirectory();
                        long size = isDir ? 0 : file.length();
                        
                        json.append("{");
                        json.append("\"name\":\"").append(escapeJson(fileName)).append("\",");
                        json.append("\"path\":\"").append(escapeJson(filePath)).append("\",");
                        json.append("\"isDirectory\":").append(isDir).append(",");
                        json.append("\"size\":").append(size).append(",");
                        json.append("\"sizeFormatted\":\"").append(isDir ? "-" : formatFileSize(size)).append("\"");
                        json.append("}");
                    }
                }
            }
        }
        
        json.append("]}");
        
        Response response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=UTF-8", json.toString());
        addCorsHeaders(response);
        return response;
    }
    
    /**
     * 自动检测所有可用的存储设备
     */
    private boolean appendStorageDevices(StringBuilder json, boolean first) {
        // 使用 StorageManager 获取所有存储卷（Android 6.0+）
        try {
            android.os.storage.StorageManager storageManager = (android.os.storage.StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
            if (storageManager != null) {
                // 获取所有存储卷
                java.util.List<?> storageVolumes = storageManager.getStorageVolumes();
                if (storageVolumes != null) {
                    for (Object volume : storageVolumes) {
                        try {
                            // 使用反射获取存储卷信息
                            java.lang.reflect.Method getPathMethod = volume.getClass().getMethod("getPath");
                            java.lang.reflect.Method getDescriptionMethod = volume.getClass().getMethod("getDescription", Context.class);
                            java.lang.reflect.Method isRemovableMethod = volume.getClass().getMethod("isRemovable");
                            java.lang.reflect.Method getStateMethod = volume.getClass().getMethod("getState");
                            
                            String path = (String) getPathMethod.invoke(volume);
                            String description = (String) getDescriptionMethod.invoke(volume, context);
                            boolean isRemovable = (Boolean) isRemovableMethod.invoke(volume);
                            String state = (String) getStateMethod.invoke(volume);
                            
                            // 只添加已挂载的存储设备
                            if (path != null && !path.isEmpty() && "mounted".equals(state)) {
                                File storageFile = new File(path);
                                if (storageFile.exists() && storageFile.canRead()) {
                                    // 检查是否已经添加过（避免重复）
                                    if (!isPathAlreadyAdded(json, path)) {
                                        if (!first) json.append(",");
                                        first = false;
                                        
                                        String displayName = isRemovable ? "USB/SD卡: " + description : description;
                                        json.append("{");
                                        json.append("\"name\":\"").append(escapeJson(displayName)).append("\",");
                                        json.append("\"path\":\"").append(escapeJson(path)).append("\",");
                                        json.append("\"isDirectory\":true,");
                                        json.append("\"size\":0,");
                                        json.append("\"sizeFormatted\":\"-\"");
                                        json.append("}");
                                    }
                                }
                            }
                        } catch (Exception e) {
                            AppLog.e(TAG, "获取存储卷信息失败: " + e.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            AppLog.e(TAG, "无法使用 StorageManager: " + e.getMessage());
        }
        
        // 备用方案：扫描常见的挂载点
        String[] commonMountPoints = {
            "/mnt",
            "/mnt/usb_storage",
            "/mnt/usb_storage1",
            "/mnt/usb_storage2",
            "/mnt/sdcard",
            "/mnt/external_sd",
            "/mnt/sdcard2",
            "/mnt/sdcard1",
            "/storage/usbdisk",
            "/storage/usbdisk1",
            "/storage/usbdisk2",
            "/storage/sdcard1",
            "/storage/sdcard0",
            "/storage/extSdCard",
        };
        
        for (String mountPoint : commonMountPoints) {
            try {
                File dir = new File(mountPoint);
                if (dir.exists() && dir.isDirectory() && dir.canRead() && dir.listFiles() != null) {
                    // 检查是否已经添加过
                    if (!isPathAlreadyAdded(json, mountPoint)) {
                        // 获取目录名称作为显示名称
                        String name = dir.getName();
                        if (name.equals("mnt")) {
                            // 如果是 /mnt，列出其中的子目录
                            File[] subDirs = dir.listFiles(File::isDirectory);
                            if (subDirs != null) {
                                for (File subDir : subDirs) {
                                    if (subDir.canRead() && !isPathAlreadyAdded(json, subDir.getAbsolutePath())) {
                                        if (!first) json.append(",");
                                        first = false;
                                        json.append("{");
                                        json.append("\"name\":\"").append(escapeJson(subDir.getName())).append("\",");
                                        json.append("\"path\":\"").append(escapeJson(subDir.getAbsolutePath())).append("\",");
                                        json.append("\"isDirectory\":true,");
                                        json.append("\"size\":0,");
                                        json.append("\"sizeFormatted\":\"-\"");
                                        json.append("}");
                                    }
                                }
                            }
                        } else {
                            if (!first) json.append(",");
                            first = false;
                            json.append("{");
                            json.append("\"name\":\"").append(escapeJson(name)).append("\",");
                            json.append("\"path\":\"").append(escapeJson(mountPoint)).append("\",");
                            json.append("\"isDirectory\":true,");
                            json.append("\"size\":0,");
                            json.append("\"sizeFormatted\":\"-\"");
                            json.append("}");
                        }
                    }
                }
            } catch (Exception e) {
                // 忽略无法访问的挂载点
            }
        }
        
        // 尝试读取 /proc/mounts 获取所有挂载的设备
        try {
            File mountsFile = new File("/proc/mounts");
            if (mountsFile.exists() && mountsFile.canRead()) {
                java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(mountsFile));
                String line;
                java.util.Set<String> addedPaths = new java.util.HashSet<>();
                
                while ((line = reader.readLine()) != null) {
                    // 解析挂载点
                    String[] parts = line.split("\\s+");
                    if (parts.length >= 2) {
                        String mountPath = parts[1];
                        String fsType = parts[2];
                        
                        // 只关注常见的文件系统类型和挂载点
                        if ((fsType.equals("vfat") || fsType.equals("ntfs") || fsType.equals("exfat") || 
                             fsType.equals("ext4") || fsType.equals("fuse")) &&
                            (mountPath.startsWith("/mnt") || mountPath.startsWith("/storage") || 
                             mountPath.startsWith("/media")) &&
                            !mountPath.contains("emulated") && !mountPath.contains("self")) {
                            
                            if (!addedPaths.contains(mountPath) && !isPathAlreadyAdded(json, mountPath)) {
                                File mountDir = new File(mountPath);
                                if (mountDir.exists() && mountDir.canRead()) {
                                    addedPaths.add(mountPath);
                                    if (!first) json.append(",");
                                    first = false;
                                    
                                    String name = mountDir.getName();
                                    if (name.isEmpty()) name = mountPath;
                                    
                                    json.append("{");
                                    json.append("\"name\":\"").append(escapeJson(name)).append("\",");
                                    json.append("\"path\":\"").append(escapeJson(mountPath)).append("\",");
                                    json.append("\"isDirectory\":true,");
                                    json.append("\"size\":0,");
                                    json.append("\"sizeFormatted\":\"-\"");
                                    json.append("}");
                                }
                            }
                        }
                    }
                }
                reader.close();
            }
        } catch (Exception e) {
            AppLog.e(TAG, "读取 /proc/mounts 失败: " + e.getMessage());
        }
        
        return first;
    }
    
    /**
     * 检查路径是否已经在 JSON 中添加过
     */
    private boolean isPathAlreadyAdded(StringBuilder json, String path) {
        String pathWithQuotes = "\"path\":\"" + escapeJson(path) + "\"";
        return json.indexOf(pathWithQuotes) >= 0;
    }

    private Response serveFile(IHTTPSession session, String fileId) {
        File file = pendingFiles.get(fileId);

        // 如果不在预设文件中，尝试作为路径解析
        if (file == null) {
            file = new File(fileId);
            // 安全检查：确保文件存在且不是目录
            if (!file.exists() || file.isDirectory()) {
                file = null;
            }
        }

        if (file == null || !file.exists() || LicenseRecoveryStore.isRecoveryFile(file)) {
            Response response = newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found");
            addCorsHeaders(response);
            return response;
        }

        AppLog.i(TAG, "开始传输文件: " + file.getName());

        if (callback != null) {
            callback.onFileRequested(file.getName());
        }

        try {
            String mimeType = getMimeType(file.getName());
            long fileLength = file.length();

            // HTTP Range 支持：视频拖进度条、iOS Safari 播放都依赖 206 分段响应
            String rangeHeader = session.getHeaders().get("range");
            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && fileLength > 0) {
                long[] range = parseRange(rangeHeader, fileLength);
                if (range != null) {
                    long start = range[0];
                    long end = range[1];
                    long length = end - start + 1;

                    FileInputStream fis = new FileInputStream(file);
                    long remaining = start;
                    while (remaining > 0) {
                        long skipped = fis.skip(remaining);
                        if (skipped <= 0) break;
                        remaining -= skipped;
                    }

                    Response response = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mimeType, fis, length);
                    response.addHeader("Content-Range", "bytes " + start + "-" + end + "/" + fileLength);
                    response.addHeader("Accept-Ranges", "bytes");
                    addCorsHeaders(response);

                    if (callback != null) {
                        callback.onFileTransferred(file.getName(), true);
                    }
                    return response;
                }
                // Range 无法满足（起点超出文件大小）时返回 416
                Response response = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "Range not satisfiable");
                response.addHeader("Content-Range", "bytes */" + fileLength);
                addCorsHeaders(response);
                return response;
            }

            FileInputStream fis = new FileInputStream(file);

            Response response = newChunkedResponse(Response.Status.OK, mimeType, fis);
            response.addHeader("Content-Disposition", "attachment; filename=\"" + file.getName() + "\"");
            response.addHeader("Accept-Ranges", "bytes");
            addCorsHeaders(response);

            if (callback != null) {
                callback.onFileTransferred(file.getName(), true);
            }

            return response;
        } catch (Exception e) {
            AppLog.e(TAG, "文件传输失败: " + file.getName(), e);
            if (callback != null) {
                callback.onFileTransferred(file.getName(), false);
            }
            Response response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT,
                    "Error: " + e.getMessage());
            addCorsHeaders(response);
            return response;
        }
    }

    /**
     * 解析 Range 请求头（仅支持单区间，如 "bytes=100-" 或 "bytes=100-200"）。
     * 返回 {start, end}（闭区间），无法满足时返回 null。
     */
    private long[] parseRange(String rangeHeader, long fileLength) {
        try {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) {
                spec = spec.substring(0, comma).trim(); // 多区间只取第一个，浏览器极少使用
            }
            int dash = spec.indexOf('-');
            if (dash < 0) return null;

            String startStr = spec.substring(0, dash).trim();
            String endStr = spec.substring(dash + 1).trim();

            long start;
            long end;
            if (startStr.isEmpty()) {
                // 后缀形式 "bytes=-500"：取文件末尾 500 字节
                long suffix = Long.parseLong(endStr);
                if (suffix <= 0) return null;
                start = Math.max(0, fileLength - suffix);
                end = fileLength - 1;
            } else {
                start = Long.parseLong(startStr);
                end = endStr.isEmpty() ? fileLength - 1 : Long.parseLong(endStr);
            }

            if (start < 0 || start >= fileLength) return null;
            if (end >= fileLength) end = fileLength - 1;
            if (end < start) return null;
            return new long[]{start, end};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public void addFile(String fileId, File file) {
        if (file != null && file.exists()) {
            pendingFiles.put(fileId, file);
        }
    }

    public void removeFile(String fileId) {
        pendingFiles.remove(fileId);
    }

    public void clearFiles() {
        pendingFiles.clear();
    }

    public boolean isRunning() {
        return isAlive();
    }

    public int getPort() {
        return currentPort;
    }

    public String getIp() {
        return currentIp;
    }

    /**
     * 探测本机对外可用的 IPv4 地址。
     *
     * <p>优先顺序：
     * <ol>
     *   <li>Wi-Fi / 热点接口（wlan0、ap0、p2p0）—— 最常见，手机连的就是这个</li>
     *   <li>其他非回环、非虚拟的网卡（以太网、USB 网卡）</li>
     * </ol>
     *
     * <p>过滤掉 169.254.x.x（DHCP 失败时的自分配地址，扫了也连不上）
     * 和 0.0.0.0 这类无效地址。
     */
    private String getHotspotIpAddress() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;

                String name = iface.getName().toLowerCase();
                // 虚拟网卡 / 车联网模块 / USB 调试网卡都不是手机能访问的出口，跳过
                if (name.startsWith("rmnet") || name.startsWith("dummy")
                        || name.startsWith("tun") || name.startsWith("tap")
                        || name.startsWith("ip6tnl") || name.startsWith("sit")
                        || name.startsWith("tbox") || name.startsWith("usb")
                        || name.startsWith("ccmni")) {
                    continue;
                }

                boolean preferred = name.contains("wlan") || name.startsWith("ap")
                        || name.contains("p2p");

                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.isEmpty() || "0.0.0.0".equals(ip)) continue;

                    if (preferred) {
                        AppLog.i(TAG, "找到可用的 IP: " + ip + " (接口: " + name + ")");
                        return ip;
                    }
                    if (fallback == null) {
                        fallback = ip;
                        AppLog.i(TAG, "候选 IP: " + ip + " (接口: " + name + ")");
                    }
                }
            }
        } catch (Exception e) {
            AppLog.e(TAG, "获取本机 IP 失败", e);
        }

        if (fallback != null) return fallback;

        AppLog.w(TAG, "未探测到任何可用 IP，回退到 192.168.43.1");
        return "192.168.43.1";
    }

    /**
     * 列出所有可用于二维码的 IPv4 地址，供界面上的下拉框选择。
     *
     * <p>返回顺序稳定：Wi-Fi/热点类接口排在前面。
     */
    public java.util.List<String> listLocalIpv4() {
        java.util.List<String> preferred = new java.util.ArrayList<>();
        java.util.List<String> others = new java.util.ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                String name = iface.getName().toLowerCase();
                if (name.startsWith("rmnet") || name.startsWith("dummy")
                        || name.startsWith("tun") || name.startsWith("tap")
                        || name.startsWith("tbox") || name.startsWith("usb")
                        || name.startsWith("ccmni")) {
                    continue;
                }
                boolean isWifi = name.contains("wlan") || name.startsWith("ap") || name.contains("p2p");
                Enumeration<InetAddress> addresses = iface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) continue;
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.isEmpty()) continue;
                    if (isWifi) {
                        if (!preferred.contains(ip)) preferred.add(ip);
                    } else {
                        if (!others.contains(ip)) others.add(ip);
                    }
                }
            }
        } catch (Exception e) {
            AppLog.e(TAG, "枚举本机 IP 失败", e);
        }
        preferred.addAll(others);
        return preferred;
    }

    private String getMimeType(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain; charset=UTF-8";
        if (lower.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    private String formatFileSize(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
        if (size < 1024 * 1024 * 1024) return String.format("%.1f MB", size / (1024.0 * 1024));
        return String.format("%.1f GB", size / (1024.0 * 1024 * 1024));
    }

    private String escapeJson(String str) {
        return str.replace("\\", "\\\\")
                  .replace("\"", "\\\"")
                  .replace("\n", "\\n")
                  .replace("\r", "\\r")
                  .replace("\t", "\\t");
    }
}
