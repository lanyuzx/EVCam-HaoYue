# 06 · 远程控制、互传与推流

> 快照：2026-12-09｜主实现：`remote/`、`telegram/`、`feishu/`、`dingtalk/`、`heartbeat/`、`stream/`、`transfer/`、`VersionUpdateManager`

## 1. 远程控制总览

三个平台共用 `RemoteCommandHandler`（约 90% 公共逻辑），子类只做平台差异：

```text
TelegramBotManager / FeishuBotManager / DingTalkStreamManager
  → RemoteCommandDispatcher（统一入口）
  → TelegramHandler / FeishuHandler / DingTalkHandler
  → RemoteCommandHandler（录制/拍照/上传/状态公共流程）
  → MainActivity 提供的 CameraController / RecordingStateListener
```

### 1.1 指令（Telegram 为例）

| 指令 | 别名 | 行为 |
|---|---|---|
| `/record [秒]` | `录制`、`record` | 录制指定时长后上传 |
| `/photo` | `拍照`、`photo` | 拍照并上传 |
| `/status` | `状态` | 返回应用状态 |
| `启动录制` / `开始录制` | `/start_rec`、`start` | 唤醒到前台并持续录制 |
| 停止/退出/待机等 | 各平台文案 | 停录、退后台、保持待机 |

> 三平台文案与解析分散在 `TelegramBotManager`、`FeishuBotManager`、`DingTalkStreamManager` 及旧钉钉类中，改指令要同时改多处（技术债）。

### 1.2 EVS 模式的硬限制（代码确认）

`RemoteCommandHandler` 依赖 `CameraController`，而 `MainActivity` 注入的实现全部判空：

```java
public void takePicture(String timestamp) {
    if (cameraManager != null) cameraManager.takePicture(timestamp);
}
```

EVS 模式下 `cameraManager == null`（`initCamera()` 直接 return），因此：

| 能力 | EVS 模式 |
|---|---|
| 远程录制 | ❌ 不可用 |
| 远程拍照 | ❌ 不可用 |
| 状态 / 前后台 / 退出 / 唤醒 | ✅ 可用 |
| 心跳推图 | ❌ 不可用（依赖 `SingleCamera` 抓图） |

这是**已知限制**，不是 bug；要支持需为 `RemoteCommandHandler` 增加 EVS 分支（读 `EvsRecordingService` 预览帧）。

### 1.3 上传

| 平台 | 视频上限 | 说明 |
|---|---:|---|
| Telegram | 50MB | Bot API 限制 |
| 飞书 | 平台限制 | `FeishuApiClient` |
| 钉钉 | 平台限制 | `DingTalkApiClient` |

- 文件查找：`MediaFileFinder` 按时间戳找四路文件。
- 结构重复：`TelegramVideoUploadService`、`TelegramPhotoUploadService`、`Feishu*`、`DingTalk*` 共 6 个近似类。

## 2. 心跳推图

`heartbeat/`：

| 项 | 默认 |
|---|---|
| 间隔 | 60s（可选 30/60/120/300） |
| 服务器地址 | 空（需手填） |
| 通信密钥 | 空（HMAC 签名） |
| 亮屏推图 | 开 |
| 息屏推图 | 关 |
| 目标大小 | 100KB |

流程：抓图 → `HeartbeatImageProcessor` 压缩/拼图 → `HeartbeatApiClient` 带 HMAC 上传。

**EVS 模式下抓图不可用**，心跳只在 Camera2 链路有效（当前实车无 Camera2，等于不可用）。

## 3. 扫码互传（`transfer/`）

| 项 | 说明 |
|---|---|
| 实现 | NanoHTTPD，`super(0)` **端口自动分配** |
| 地址 | `http://<热点/局域网 IP>:<port><startPath>` |
| 入口 | 回放页“扫码看回放”→ `/videos`；设置页“扫码看日志”→ `/logs` |
| 路由 | `/`、`/videos`、`/api/videos`、`/logs`、`/api/logs`、`/api/files`、`/api/browse`、`/download/<id>` |
| 二维码 | `QrCodeGenerator` + `QrLinkDialog` / `QrTransferDialog` |

- 手机与车机需同一 WiFi/热点。
- 支持浏览 `/storage` 下文件；授权文件（`LicenseRecoveryStore`）也在可下载范围，注意隐私。
- 传输服务生命周期跟随页面，离开页面应停止。

## 4. MJPEG / 裸流推流（`stream/`）

| 类 | 作用 |
|---|---|
| `MjpegStreamManager` | 总控 |
| `MjpegStreamServer` | HTTP MJPEG 服务端 |
| `MjpegFrameHolder` | 帧缓存 |
| `RawTcpStreamServer` | 裸 TCP |
| `UdpStreamServer` | UDP |
| `StreamClient` | 客户端模式（ESP32 等） |
| `Esp32Discovery` | 局域网自动发现 |
| `StreamGlEncoder` | GL 缩放/编码 |

配置键见 `08-config-contracts.md`（`mjpeg_stream_*`）。协议可选 HTTP/TCP/UDP/RTP，模式 SERVER/CLIENT，支持跟随转向灯切换镜头。

## 5. 在线更新（`VersionUpdateManager`）

- 清单来源：GitHub Releases `lanyuzx/EVCam-HaoYue-Releases`。
- 校验：ECDSA 公钥验签清单 + APK 签名/包名/版本校验，`Gson` 解析。
- 下载后交给系统安装器；不静默安装。
- 设置页“检查更新”触发；失败只记日志/提示，不影响录制。

## 6. 故障模式

| 现象 | 检查 |
|---|---|
| Bot 无响应 | Token/网络；Telegram 409 表示同一 Bot 被别处占用（代码会重试 3s，达上限只记日志） |
| 远程录制失败 | 是否 EVS 模式（`cameraManager == null`，属预期） |
| 上传失败 | 文件是否超平台上限；时间戳是否匹配到文件 |
| 扫码打不开 | 是否同一网段；端口是否被防火墙拦；服务是否已停止 |
| 推流卡顿 | 分辨率/质量设置过高；WiFi 带宽；GL 编码线程 |
| 心跳不推 | 服务器地址/密钥为空；EVS 模式无抓图能力 |