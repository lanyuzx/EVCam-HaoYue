# 数据契约

> 协议、文件名、配置 key、JSON 结构。**改动任何一项都要同步改所有生产方与消费方**。

## 1. EVS socket（App ↔ daemon）

抽象 socket：`@evcam_evs`，帧 = 40 字节小端头 + `size` 字节数据。

| 偏移 | 类型 | 字段 | 说明 |
|---|---|---|---|
| 0 | uint32 | magic | 固定 `0x45564331`（'EVC1'） |
| 4 | uint32 | cameraId | 0..3，其他值视为坏帧 |
| 8 | uint32 | width | 1280 |
| 12 | uint32 | height | 800 |
| 16 | uint32 | format | `0x56595559`='YUYV'，`0x34325241`='ARGB'，`0x34325258`='RGBX' |
| 20 | uint32 | stride | 字节/行；YUYV 1280 像素 = 2560 |
| 24 | uint32 | size | 帧数据长度，上限 64 MB |
| 28 | uint32 | flags | 当前未用 |
| 32 | int64 | timestampNs | 单调时钟，录制 PTS 基准 |

机位映射（实车确认，勿凭直觉改）：`0=back, 1=right, 2=left, 3=front`。

格式转换：
- `EvsRawClient`：YUYV → ARGB（预览，1/2 边长采样 640×400）或 RGBA/RGBX 直转。
- `EvsVideoRecorder`：YUYV → NV12（`COLOR_FormatYUV420SemiPlanar`）优先，I420 兜底；
  UV 取偶数行，属标准 4:2:0 下采样。
- 未知 format → 灰度兜底（仅预览，便于定位）。

## 2. 文件命名与分组

```text
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_{front|back|left|right}.mp4
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_{...}.mp4.tmp     # 录制中
/sdcard/DCIM/EVCam_Photo/yyyyMMdd_HHmmss_{front|back|left|right}.jpg
```

三处契约必须同时满足：

| 生产/消费方 | 依赖 |
|---|---|
| `EvsVideoRecorder` / `MultiCameraManager` | 生成 `时间戳_机位.ext` |
| `StorageCleanupManager.segmentKey()` | 去掉 `.tmp` → 去扩展名 → 去 `_机位` → 时间戳即分段键；四路整段删 |
| `VideoGroup` / `PhotoGroup` | 按最后一个 `_` 拆时间戳前缀聚组，再按日期聚 `DateSection` |

因此：**新增机位名或改命名格式，必须同时改这三处**，否则清理会误删、回放会缺通道。

## 3. 推流协议

### 3.1 MJPEG（HTTP，`MjpegStreamServer`）

| 路由 | 内容 |
|---|---|
| `/`、`/index.html` | HTML 预览页 |
| `/stream`、`/mjpeg` | multipart/x-mixed-replace MJPEG |
| `/snapshot`、`/shot` | 单帧 JPEG |

### 3.2 裸 TCP（`RawTcpStreamServer`）

```text
[4 字节小端 uint32 length][JPEG bytes]
```

与项目外的 Python 脚本协议一致，改动需同步脚本。

### 3.3 UDP（`UdpStreamServer`）

```text
[16B 头][≤1400B 数据]
头：uint16 magic(0x5354) | uint16 flags | uint32 total | uint32 index | uint32 n
```

客户端需先发心跳；服务端 10 s 无心跳移除该客户端。

### 3.4 RTP（`StreamClient`，推给 ESP32/外部地址）

- RFC 2435 JPEG payload，payload type **26**；
- MTU 1400；RTP 头 12B + JPEG 头 8B + quant 头 4B；
- 仅作为客户端推流模式（`SERVER/CLIENT` 由 `AppConfig` 的 MJPEG 配置决定）。

## 4. 文件互传（`FileTransferServer`，NanoHTTPD）

| 路由 | 说明 |
|---|---|
| `/` | 文件浏览页（HTML） |
| `/api/browse` | 目录/文件 JSON |
| `/download/{fileId}` | 按 id 下载 |
| 上传 | 表单 POST，保存到临时目录 |

端口 `0` 表示自动分配，实际端口显示在 `QrTransferDialog` 二维码页。

## 5. 远程指令

| 指令（中/英） | 行为 |
|---|---|
| `拍照` / `photo` | 触发拍照，固定等 5 s 后上传 |
| `状态` / `status` | 返回状态文本（含 EVS 帧计数） |
| `录制 N` / `record N` | 录制 N 秒，默认 60，解析后 clamp 5–600 |
| `开始录制` / `启动录制` / `start` | 持续录制 |
| `结束录制` / `停止录制` / `stop` | 停止 |
| `前台` / `foreground` | 把 App 拉前台 |
| `后台` / `background` | 退后台继续录 |
| `退出` / `exit` | 需二次确认 `确认退出` |
| `帮助` / `help` | 指令列表 |

Telegram 额外支持 `/record`、`/photo`、`/status`、`/start_rec`、`/stop_rec`、`/exit`、`/confirm_exit`、`/foreground`、`/background`、`/help`、`/start`。
飞书只有中文 + 英文单词，无斜杠命令。

上传限制（超限给用户提示，不会截断）：

| 平台 | 限制 |
|---|---|
| Telegram Bot API | 50 MB |
| 飞书 | 30 MB |
| 钉钉 | 需先抽首帧封面再作为视频消息发送（封面失败会跳过该视频） |

## 6. Intent 唤醒契约（服务 → Activity）

`WakeUpHelper` / 平台 Manager 通过 Intent 拉起 `MainActivity`，extra：

| key | 类型 | 含义 |
|---|---|---|
| `remote_action` | String | 指令原文/动作 |
| `remote_wake_up` | boolean | 是否由远程唤醒 |
| `remote_source` | String | `dingtalk` / `telegram` / `feishu` |
| `remote_conversation_id` | String | 钉钉会话 id |
| `remote_conversation_type` | String | 会话类型 |
| `remote_user_id` | String | 用户 id |
| `telegram_chat_id` | long | Telegram 会话 |
| `feishu_chat_id` / `feishu_message_id` | String | 飞书会话/消息 |

`MainActivity.handleRemoteCommandFromIntent()` 解析后转 `RemoteCommandDispatcher`。
新增平台时保持"新 key 前缀化"，不要复用别人的 key。

## 7. 心跳推图

请求：`POST {serverUrl}`，`Content-Type: application/json`，附加头：

```
X-Vehicle-Id / X-Timestamp / X-Nonce / X-Signature
```

Body 字段：

```json
{
  "vehicleId": "EV-xxxxxxxx",
  "timestamp": 1764000000000,
  "nonce": "uuid",
  "signature": "hex",
  "imageBase64": "...",
  "imageWidth": 1280,
  "imageHeight": 800,
  "imageSizeBytes": 123456,
  "cameraCount": 4,
  "status": { }
}
```

签名：`HMAC-SHA256(vehicleId + timestamp + nonce, secretKey)` → 小写十六进制。
`vehicleId` 由 `SHA256(ANDROID_ID + FINGERPRINT + BOARD + DEVICE + HARDWARE)` 前 8 位加 `EV-` 前缀生成。

失败只计数（`success_count` / `fail_count` / `last_error`），**没有重试与退避**。

## 8. 版本更新

- 检查：`{updateServerUrl}/version.txt`（纯文本版本号）。
- 下载：`{updateServerUrl}/EVCam-v{version}-release.apk`。
- 比较规则：主版本优先；同主版本 `-test-` 版 > 正式版；两个 test 版比时间戳。
- 注意：这是 App 内自更新通道，与 Gitee 发布互不依赖。

## 9. SharedPreferences 清单

| 文件名 | 归属 | 主要 key |
|---|---|---|
| `app_config` | `AppConfig` | `evs_quality`、`segment_duration_minutes`、`video_storage_limit_gb`、`photo_storage_limit_gb`、`evs_mode_enabled`、`auto_start_on_boot`、`evs_auto_record_on_boot`、`screen_off_recording`、`evs_hook_share_enabled`、`evs_hook_share_safe_migration_v1`、`evs_hook_preview_mask`、浮动窗/补盲/推流各域 |
| `evs_daemon` | `EvsCaptureStarter` | `daemon_version` |
| `trial` | `TrialManager` | `start_at`（试用开始）、`last_seen`（高水位，防时钟回拨）；另有外部副本：App 外部 media 目录、公共存储根目录 `.evcam_trial`、`/data/local/tmp/evcam_trial`，均绑定设备指纹，读取取最早 start |
| `license` | `LicenseManager` | `install_id`（安装码）、`install_code_v2`、`short_license`（9 位码）、`short_fail_count`（连错计数）、`short_lock_until`（锁定到期，错 5 次锁 30 s / 错 10 次锁 5 min）|
| `dingtalk_config` | `DingTalkConfig` | `client_id`、`client_secret`、`access_token`、`token_expire_time`、`webhook_url`、`auto_start` |
| `telegram_config` | `TelegramConfig` | `bot_token`、`allowed_chat_ids`、`auto_start`、`last_update_id`、`bot_api_host` |
| `feishu_config` | `FeishuConfig` | `app_id`、`app_secret`、`access_token`、`token_expire_time`、`auto_start`、`allowed_user_ids` |
| `heartbeat_config` | `HeartbeatConfig` | `enabled`、`interval_seconds`、`server_url`、`vehicle_id`、`secret_key`、`target_size_kb`、`screen_on_push`、`screen_off_push` |
| `blind_spot_config` | `BlindSpotConfig` | 裁剪区、鱼眼 K1~K4、窗口尺寸位置、圆角 |
| `recording_config` | `RecordingConfig` | Camera2 录制参数（兜底链路） |

约定：key 一律 `private static final String KEY_XXX`；凭据只在 App 内写入，不写死、不导出。

## 10. 变更影响速查

| 改这个 | 必须一起改 |
|---|---|
| EVS 帧头字段 | daemon 源码（`../avm_probe/`）+ `EvsRawClient` + `DAEMON_VERSION` |
| 文件命名/机位名 | `EvsVideoRecorder` + `StorageCleanupManager.segmentKey` + `VideoGroup/PhotoGroup` |
| 机位映射 | `EvsRecordingManager.POSITIONS` + `MainActivity.setupEvsRawPreview` + 布局标签 |
| 远程指令词 | 三个平台 Manager 的解析 + `RemoteCommandHandler` + 帮助文案 |
| 上传接口 | `*ApiClient` + `*UploadService` + Handler 的限额判断 |
| 心跳签名 | `HeartbeatApiClient` + 服务端（外部） |
| 画质档位 | `AppConfig` 常量 + `EvsVideoRecorder.applyQualityConfig` + 设置页文案 |
| 注册码/授权码格式 | `LicenseManager` 校验 + `tools/license/keygen.py` 两侧 secret 必须一致；禁止新增内置万能码 |
