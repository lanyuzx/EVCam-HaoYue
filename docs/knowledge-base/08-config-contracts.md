# 08 · 配置、协议与数据契约

> 快照：2026-12-09｜用途：改代码前先查这里，避免破坏跨进程/跨版本契约

## 1. SharedPreferences

| 文件 | 用途 | 入口 |
|---|---|---|
| `app_config` | 主配置（画质、存储、补盲、启动、远程、水印…） | `AppConfig.PREF_NAME` |
| `recording_config` | Camera2 链路录制配置 | `config/RecordingConfig` |
| `blind_spot_config` | 补盲配置（旧链路） | `config/BlindSpotConfig` |
| `app_settings` | 少量 UI/杂项 | `MainActivity` |
| 心跳配置 | 间隔/服务器/密钥 | `heartbeat/HeartbeatConfig` |
| 试用状态 | `start_at`、`last_seen` | `TrialManager` |
| 授权状态 | `install_id`、`install_code_v2`、失败计数/锁定 | `LicenseManager` |

> 所有键都是**持久契约**：改名必须做迁移，否则升级后用户设置丢失。已有迁移键示例：`evs_quality_migration_v1/v2`、`evs_loop_*`、`segment_*`、`evs_hook_share_safe_migration_v1`。

### 1.1 常用键（节选）

| 键 | 默认 | 说明 |
|---|---|---|
| `evs_quality` | 1（清晰） | 0 标准/1 清晰/2 证据 |
| `segment_duration_minutes` | 3 | 1/3/5 |
| `video_storage_limit_gb` | 10 | 5/10/15 |
| `photo_storage_limit_gb` | 10 | — |
| `timestamp_watermark_enabled` | true | 时间/机位水印 |
| `gps_watermark_enabled` | false | GPS 第二行 |
| `evs_mode_enabled` | 自动探测 | 默认 `detectVx11()` |
| `evs_auto_record_on_boot` | — | 开机自动录像 |
| `auto_start_on_boot` | — | 开机自启界面 |
| `evs_hook_share_enabled` | false（v163 迁移关闭） | 实验旁路 hook |
| `blind_spot_global_enabled` | false | 补盲总开关 |
| `turn_signal_trigger_mode` | `auto` | 见 05 |
| `turn_signal_timeout` | 10 | 秒 |
| `mjpeg_stream_*` | 见代码 | 推流参数 |

## 2. 文件与目录命名

| 项 | 规则 |
|---|---|
| 视频目录 | `<DCIM>/EVCam_Video`（或 `U盘/DCIM/EVCam_Video`） |
| 照片目录 | `<DCIM>/EVCam_Photo` |
| 日志目录 | `<Downloads>/EVCam_Log` |
| 视频文件 | `yyyyMMdd_HHmmss_<front|back|left|right>.mp4` |
| 录制中 | 同名的 `.mp4.tmp` |
| 孤儿恢复 | `EVCam_Video/Recovered/` |
| U 盘待转存 | `EVCam_Video/UsbPending/` |
| U 盘写入临时 | `*.evs-relay.part` |
| 试用标记 | `.evcam_trial`（多处落盘） |
| hook 接管标记 | `cacheDir/evs_hook_takeover.marker` |
| 运行时目录 | `/data/local/tmp`（普通/platform）或 `/data/system/evcam`（system） |
| daemon 日志 | `evs_camera_daemon.log` |
| daemon 版本标记 | `evs_daemon/daemon_version` |

## 3. Socket 协议（`@evcam_evs`）

抽象 Unix domain socket，40 字节小端头 + 帧数据：

| 偏移 | 字段 | 值 |
|---:|---|---|
| 0 | magic | `0x45564331`（EVC1）；SHM 帧 `0x45564332` |
| 4 | cameraId | 0 后 / 1 右 / 2 左 / 3 前 |
| 8 | width | 1280 |
| 12 | height | 800 |
| 16 | format | YUYV `0x56595559`；ARGB `0x34325241`；RGBX `0x34325258` |
| 20 | stride | 字节/行（YUYV 1280 → 2560） |
| 24 | size | 帧长度；上限 64MB |
| 28 | flags | 未用 |
| 32 | timestampNs | 单调时钟，录制 PTS |

- SHM 变体仅 hook：路径 `files/evcam_hook_shm`，控制 magic `0x45565332`，4 槽，握手 `EVS2`；daemon 不用。
- 客户端连接失败每 2s 重试；读超时 2s；`stop()` 必须 join。

## 4. 服务 Action / Intent

| Action | 常量 | 说明 |
|---|---|---|
| `com.kooo.evcam.action.START_EVS_RECORDING` | `ACTION_START_RECORDING` | 起录 |
| `com.kooo.evcam.action.PREVIEW_ONLY` | `ACTION_PREVIEW_ONLY` | 只预览 |
| `com.kooo.evcam.action.STOP_EVS_RECORDING_ONLY` | `ACTION_STOP_RECORDING` | 只停录像 |
| `com.kooo.evcam.action.STOP_EVS_RECORDING` | `ACTION_STOP` | 全停 |

### 远程 Intent extras（`MainActivity.handleRemoteCommandFromIntent`）

`remote_action`、`remote_source`、`remote_conversation_id`、`remote_conversation_type`、`remote_user_id`、`feishu_chat_id`、`feishu_message_id`。

## 5. 权限矩阵

| 权限 | 用途 | 获取方式 |
|---|---|---|
| `CAMERA` / `RECORD_AUDIO` | Camera2 兜底（EVS 不需要） | 运行时 |
| `MANAGE_EXTERNAL_STORAGE` | 直接读写视频/日志 | 设置页跳转 |
| `READ/WRITE_EXTERNAL_STORAGE` | 旧系统兼容 | 运行时 |
| `READ_MEDIA_VIDEO/IMAGES` | Android 13+ 媒体读 | 运行时 |
| `POST_NOTIFICATIONS` | 前台服务通知 | 运行时 |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗/补盲 | 设置页跳转 |
| `PACKAGE_USAGE_STATS` | AVM 前台检测（UsageStats） | 设置页跳转 |
| `REAL_GET_TASKS` | 顶层 Activity 检测 | 平台签名/特权 |
| `READ_LOGS` | Logcat 触发 + 日志导出 | ADB `pm grant` 或系统签名 |
| `RECEIVE_BOOT_COMPLETED` | 开机自启 | 清单 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 保活 | 设置页 |
| `REQUEST_INSTALL_PACKAGES` | 在线更新 | 清单 |
| `FOREGROUND_SERVICE_CAMERA/DATA_SYNC` | 前台服务类型 | 清单 |

ADB 提权：`AdbPermissionHelper` 连 `127.0.0.1:5555`，按 flavor 执行 `pm grant` / `appops` / `settings`；platform/system 版可跳过。

## 6. 改动影响速查

| 你要改 | 必须同步 |
|---|---|
| 帧头字段 | `EvsRawClient`、`evs_camera_daemon.cpp`、`avm_evs_hook.cpp`、`11-troubleshooting` |
| 机位顺序 | `Positions`、mask、四路布局、回放分组、`EvsRecordingManager` |
| 文件名 | 回放扫描、`MediaFileFinder`、`EvsUsbRelay`、清理器 |
| 配置键 | 迁移逻辑、设置页、`AppConfig` 默认值 |
| 服务 Action | `MainActivity`、`BootReceiver`、远程/心跳调度 |
| 版本号 | `app/build.gradle.kts`、`release.bat`、`docs/更新文案_vXXX.md` |