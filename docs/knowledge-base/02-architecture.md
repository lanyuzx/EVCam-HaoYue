# 02 · 架构与运行模型

> 快照：2026-12-09｜源码：`app/src/main/java/com/kooo/evcam/`｜171 个 Java 类

## 1. 总览

```text
┌──────────────────────────── App 进程 (com.kooo.evcam) ────────────────────────────┐
│                                                                                   │
│  MainActivity ──预览──┐                                                           │
│   (UI/生命周期)        │                                                           │
│                        ├── EvsRawClient(预览) ──┐                                 │
│  EvsRecordingService ──┤                        │                                 │
│   (前台服务/录制主控)   └── EvsRawClient(录制) ──┤                                 │
│         │                                       │                                 │
│         ├── EvsRecordingManager ── 4 × EvsVideoRecorder ── MP4                    │
│         ├── EvsCaptureStarter ── su / system / 本地 ADB ── daemon                  │
│         ├── AvmForegroundMonitor ── 360/倒车检测                                  │
│         └── EvsHookShareController ── 实验旁路 hook（默认关闭）                    │
│                                                                                   │
│  其他：BlindSpotService、CameraForegroundService、远程/心跳/推流/互传/回放         │
└───────────────────────────────────────────────────────────────────────────────────┘
                    │ 抽象 socket @evcam_evs（40B 头 + YUYV）
                    ▼
        evs_camera_daemon（root / shell / system）
                    │ EVS HIDL 1.0
                    ▼
              avm 摄像头（5120×800 横幅）
```

关键原则：

- **预览与录制各持一条 socket**，daemon 支持多客户端；Activity 退后台不影响录制。
- **录制不依赖 Activity**：预览归 `MainActivity`，录制归 `EvsRecordingService`。
- **EVS 与 Camera2 互斥**：`MainActivity.initCamera()` 在 EVS 模式直接 return。
- **原厂 360 优先**：任何启动/重启 daemon 的路径都要先过 `AvmForegroundMonitor`。

## 2. 启动链路

### 2.1 冷启动

```text
系统开机
  → BootReceiver（BOOT_COMPLETED，延迟 5s）
      → CameraForegroundService.start()（先确保前台服务合法，避免 FGS 超时）
      → 若开启“EVS 开机自动录像”且已授权 → EvsRecordingService.start()
      → KeepAliveManager.startKeepAliveWork()
      → 若开启“开机自启动” → TransparentBootActivity → MainActivity
  → KeepAliveProvider.onCreate()（更早时机）→ CameraForegroundService.start()
```

### 2.2 App 内点“录制”

```text
MainActivity.startRecording()
  → isEvsMode() ? EvsRecordingService.start()
  → EvsRecordingService.startRecording()
      → 检查授权/试用
      → 若 hook 关闭且存在 takeover marker → restoreIfHooked()
          → 恢复 stock 后等 3s
      → AvmForegroundMonitor.isAvmActive() ? 暂停等待 : 启动 daemon
      → EvsCaptureStarter.ensureOrUpgrade()（失败且无 AVM 时 force ensure）
      → 再检查一次 AVM
      → EvsRawClient 连接 → EvsRecordingManager.start()
```

### 2.3 EVS 模式判定（`MainActivity.isEvsMode()`）

满足任一即为 EVS 模式：

1. `Process.myUid() == 2000`（platform/shell 版）；
2. `AppConfig.isEvsModeEnabled()`（默认按 Build 字符串含 `vx11`/`haoyue` 探测）；
3. 已订阅 EVS 预览（`evsPreviewSubscribed`）或 `EvsRecordingService.isRunning()`。

## 3. 组件清单

### 3.1 Activity

| 组件 | 作用 |
|---|---|
| `MainActivity` | 主界面、导航、预览、Camera2 兜底链路、远程 Intent 解析（6390 行） |
| `LicenseActivity` | 授权激活/管理页 |
| `VideoPlayerActivity` / `PhotoViewerActivity` | 内置播放/看图 |
| `TransparentBootActivity` | 开机透明中转，减少启动感知 |
| `CameraDiagnosticsActivity` | 摄像头诊断页 |
| `VendorVisionTestActivity` | 原始四路 EVS 测试 |
| `AvmStreamTestActivity` | 原厂 EVS 渲染服务测试 |
| `LogcatViewerActivity` | 实时日志查看 |

### 3.2 Service

| 组件 | 作用 |
|---|---|
| `EvsRecordingService` | **EVS 录制主服务**，前台 `dataSync`；看门狗 + AVM 避让 + 试用巡检 |
| `CameraForegroundService` | 保活、远程服务自启、Camera2 修复循环；前台 `camera|dataSync` |
| `BlindSpotService` | 补盲浮层/副屏/信号联动 |
| `service.CameraRecordingService` | Camera2 新链路录制（EVS 模式不启用） |
| `service.RecordingFloatingService` / `BlindSpotOverlayService` | 新链路悬浮按钮/补盲 overlay |
| `KeepAliveAccessibilityService` | 保活 + 只读窗口包名供 AVM 检测 |

### 3.3 Receiver / Provider

| 组件 | 作用 |
|---|---|
| `BootReceiver` | 开机广播，拉起前台服务/录制/保活 |
| `KeepAliveReceiver` | 屏幕/电源/蓝牙/USB/网络/时间等广播触发存活检查 |
| `KeepAliveProvider` | `initOrder` 最高，在 `Application.onCreate` 前拉起前台服务 |
| `FileProvider` | `authorities=${applicationId}.fileprovider`，分享视频/日志 |

## 4. 线程模型

| 场景 | 方式 |
|---|---|
| socket 读 | `Thread("EvsRawClient")`，只做一次拷贝、绝不阻塞 |
| 预览转换 | 独立 `EvsRawConvert` 线程；无预览订阅时休眠，不空转 |
| 编码 | 每路 `HandlerThread("EvsRecorder-<pos>")` + 自调度 `encodeLoop` |
| 编码初始化 | 4 个 `MediaCodec` 放独立线程 `EvsRecInit`，避免阻塞读线程 |
| 看门狗 / AVM | `EvsWatchdog`、`EvsAvmWatch` 两个独立线程 |
| AVM 恢复 | `EvsAvmResume` 线程，5s 内不重复尝试 |
| UI 更新 | `view.post()` / `mainHandler.post()` / `runOnUiThread()` |
| 清理/搬运 | `Executors.newSingleThreadExecutor()` |
| 并发保护 | `synchronized` + 关键状态 `volatile`；生命周期用 `lifecycleLock` 串行化 |

## 5. 包职责

| 包 | 职责 |
|---|---|
| `camera/` | Camera2 封装（`SingleCamera`、`MultiCameraManager`）、`VideoRecorder`、`CodecVideoRecorder`、`EglSurfaceEncoder`、鱼眼/亮度调节 |
| `config/` | `RecordingConfig`、`BlindSpotConfig`（独立 SharedPreferences） |
| `dingtalk/` `telegram/` `feishu/` | 三平台机器人协议、API、上传 |
| `heartbeat/` | 心跳推图：拼图、压缩、HMAC 签名 |
| `remote/` | 统一命令分发 + 平台 handler + 上传适配 + 文件查找 |
| `playback/` | 视频/图片分组与播放 |
| `recording/` | `RecordingController`（Camera2 链路状态机） |
| `service/` | Camera2 新链路的录制/补盲/悬浮服务 |
| `stream/` | MJPEG / 裸 TCP / UDP / RTP 推流、ESP32 发现 |
| `transfer/` | NanoHTTPD 文件互传、二维码 |
| `panoramic/` | `PanoramicEngine`（仅 Camera2 新链路） |
| `view/` | 自定义控件（`MacOSToggleButton` 等） |

顶层高频类：`MainActivity`、`AppConfig`、`Evs*`、`BlindSpotService`、`StorageHelper`、`StorageCleanupManager`、`CameraForegroundService`、`KeepAlive*`、`VhalSignalObserver`。

## 6. 保活体系

| 层 | 触发 | 行为 |
|---|---|---|
| `KeepAliveProvider` | 进程启动最早 | 直接拉起 `CameraForegroundService` |
| `BootReceiver` | 开机 | 延迟 5s 拉起服务/录制/保活 |
| `KeepAliveReceiver` | 系统广播 | 任一系统动静即检查服务 |
| `KeepAliveWorker` | WorkManager 15 分钟 | 心跳式存活检查 |
| `KeepAliveAccessibilityService` | 用户开启 | 保活 + 窗口包名给 AVM 检测 |
| 电池优化白名单 / 自启动 | 设置页引导 | 减少被系统杀进程 |

## 7. 权限（运行时关键项）

存储、通知、相机、定位、悬浮窗、`MANAGE_EXTERNAL_STORAGE`、`PACKAGE_USAGE_STATS`、`REAL_GET_TASKS`、`READ_LOGS`、电池优化白名单、开机自启。完整矩阵和授权方式见 `08-config-contracts.md` 与 `.opencode/skills/evcam-dev/references/permissions.md`。

## 8. 已知技术债

1. `MainActivity` 6390 行，`AppConfig` 4062 行，`SettingsFragment` 2374 行——配置与 UI 高度集中。
2. 两套补盲/悬浮体系并存（`BlindSpotService` 与 `service/*`）。
3. 钉钉存在死代码：`DingTalkStreamClient`、`DingTalkStreamClientV2`、`DingTalkCommandReceiver`、`DingTalkBotMessageListener`。
4. 指令解析在钉钉旧类、Telegram、飞书等多处重复。
5. 6 个 `*UploadService` 结构近似，仅 API 不同。
6. EVS 模式远程录制/拍照、心跳推图不可用。
7. 单测薄弱：`app/src/test` 仅少量占位；主要靠 instrumented + 真机 logcat（见 `.../references/testing.md`）。
8. 旧文档/根 README 版本号滞后，容易误导，需以本知识库和源码为准。