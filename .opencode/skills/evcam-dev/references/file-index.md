# 文件索引

> 自动生成，请勿手改：`powershell -NoProfile -ExecutionPolicy Bypass -File .opencode/skills/evcam-dev/scripts/gen-file-index.ps1`（macOS/Linux: `bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh`）
>
> 生成时间 2026-12-09 11:16 ｜ 共 **171** 个类 / **82336** 行

## (root)

| 类 | 行数 | 职责 |
|---|---:|---|
| `MainActivity` | 6390 | — |
| `AppConfig` | 4062 | 应用配置管理类 |
| `BlindSpotService` | 2581 | 补盲选项服务 |
| `SettingsFragment` | 2374 | 软件设置界面 Fragment |
| `CustomLayoutManager` | 2320 | 自定义车型布局管理器 |
| `BlindSpotFloatingWindowView` | 1340 | 独立补盲悬浮窗视图 |
| `EvsRecordingService` | 1258 | 四路 EVS 循环录制服务。 |
| `AdbPermissionHelper` | 1210 | ADB 权限授予助手 |
| `CameraDiagnostics` | 1138 | 摄像头诊断工具。 |
| `ResolutionSettingsFragment` | 956 | 画质设置界面 Fragment（分辨率、码率） |
| `EvsVideoRecorder` | 932 | 把 EVS 的一路 YUYV 原始帧编码成 MP4。 |
| `BlindSpotSettingsFragment` | 856 | 补盲选项设置界面 |
| `PermissionSettingsFragment` | 779 | 权限设置界面 Fragment |
| `MainFloatingWindowView` | 746 | 主屏悬浮窗视图 |
| `EvsCaptureStarter` | 745 | App 自己启动 EVS 采集链路。 |
| `StorageHelper` | 737 | 存储帮助类 |
| `ImageAdjustFloatingWindow` | 737 | 亮度/降噪调节悬浮窗 |
| `EvsRawClient` | 694 | 原始四路 EVS 帧客户端（复用组件）。 |
| `RemoteServiceManager` | 677 | 远程服务管理器（单例） |
| `CustomCameraConfigFragment` | 651 | 自定义摄像头配置界面 Fragment |
| `FullscreenPreviewDialog` | 626 | — |
| `AppLog` | 556 | — |
| `VhalSignalObserver` | 540 | 通过车辆API 监听车辆信号（转向灯 + 车门状态）。 |
| `FileTransferManager` | 536 | 文件传输管理器 |
| `CameraForegroundService` | 525 | 前台服务，用于在后台使用摄像头 |
| `MjpegStreamAdjustFragment` | 511 | MJPEG 视频流配置 UI。 |
| `VendorVisionTestActivity` | 456 | 原始四路 EVS 测试：连接 root hook（libevs_hook.so）在 evsrenderengine 里 |
| `StorageCleanupManager` | 448 | 存储清理管理器 |
| `DoorSignalObserver` | 445 | 车门信号观察者（基于吉利L6/L7 CarSignalManager API） |
| `WakeUpHelper` | 434 | 唤醒工具类 |
| `LicenseManager` | 395 | 离线授权（Install ID）。 |
| `KeepAliveReceiver` | 388 | 保活广播接收器（增强版） |
| `FisheyeCorrectionFloatingWindow` | 379 | 鱼眼矫正参数调节悬浮窗 |
| `CarSignalManagerObserver` | 363 | CarSignalManager 转向灯观察者（基于吉利L6/L7真实API） |
| `SecondaryBlindSpotAdjustFragment` | 363 | — |
| `BlindSpotStatusBarView` | 351 | 补盲悬浮窗状态栏 — 纯动效方向指示视图（无文字），半透明叠加在摄像头画面上方。 |
| `AvmStreamTestActivity` | 343 | 直接测试车机私有 evs.render.engine 服务： |
| `EvsHookShareController` | 325 | 实验：接管原厂 360 渲染进程，把四路原始帧旁路到 @evcam_evs_hook。 |
| `BlindSpotCorrectionFragment` | 324 | — |
| `GpuYuyvEncoder` | 321 | Single-lane GPU YUYV->RGB renderer feeding a MediaCodec input Surface. */ |
| `PreviewCorrectionFloatingWindow` | 321 | 预览画面矫正悬浮窗 |
| `AvmForegroundMonitor` | 315 | 判断原生 360 / 倒车影像是否在前台。 |
| `TrialManager` | 287 | 1 天试用期（离线，尽量防止卸载重装续期）。 |
| `RemoteViewFragment` | 280 | — |
| `KeepAliveAccessibilityService` | 280 | 增强版保活无障碍服务 |
| `VideoPlayerActivity` | 276 | 内置视频播放器 |
| `EvsRecordingManager` | 273 | 四路 EVS 录制总控。 |
| `VersionUpdateManager` | 259 | Checks a signed manifest on GitHub Releases and prepares a matching APK for Android's installer. */ |
| `EvsUsbRelay` | 259 | EVS 成片本身就是待转存队列，重启后无需恢复内存任务。 */ |
| `SystemMonitorOverlay` | 253 | 右上角系统状态浮层：CPU 温度 + 内存占用。 |
| `PhotoPlaybackFragment` | 253 | 图片回看Fragment |
| `LicenseActivity` | 251 | 离线授权激活页。 |
| `PlaybackFragment` | 250 | 视频回看Fragment |
| `CameraDiagnosticsActivity` | 228 | 车机端摄像头诊断页面。 |
| `TurnSignalArrowView` | 218 | 转向灯箭头视图 |
| `VideoAdapter` | 211 | 视频列表适配器 |
| `PhotoViewerActivity` | 210 | 内置图片查看器 |
| `PhotoAdapter` | 208 | 照片列表适配器 |
| `LogcatSignalObserver` | 206 | Logcat 信号观察者 |
| `ColorPickerView` | 206 | 扁平化 HSV 色盘选色器。上方色相条 + 下方饱和度/明度面板 + 底部预览条。 |
| `TimeWatermark` | 199 | 录像时间水印：按“秒”缓存 ARGB 贴图，供 {@link EvsVideoRecorder} 在编码前 |
| `TelegramFragment` | 192 | Telegram Bot 配置界面 |
| `FeishuFragment` | 189 | 飞书 Bot 配置界面 |
| `BlindSpotCorrection` | 184 | — |
| `BlindSpotDisclaimerDialogFragment` | 179 | — |
| `LogcatViewerActivity` | 151 | Logcat 实时日志查看工具 |
| `SystemWhitelistHelper` | 149 | 银河E5（E245）系统白名单配置助手 |
| `AdbLocalShell` | 148 | 本地 ADB 客户端：通过 127.0.0.1:5555 连接车机自己的 adbd。 |
| `BlindSpotLabFragment` | 147 | — |
| `BootReceiver` | 135 | 开机启动广播接收器 |
| `AutoFitTextureView` | 130 | 自动适配宽高比的 TextureView |
| `RiskDisclaimerDialogFragment` | 129 | 风险与免责声明弹框 |
| `KeepAliveProvider` | 126 | 高优先级 ContentProvider |
| `EvsYuvNative` | 119 | 原生 YUYV -> NV12 / I420 转换。 |
| `GpsWatermarkProvider` | 113 | GPS/速度水印数据源。 |
| `EvsPreviewWarp` | 112 | EVS 预览的鱼眼矫正（CPU 版）。 |
| `TransparentBootActivity` | 107 | 透明启动 Activity |
| `EvsSetupHelper` | 99 | 车机端一次性授权辅助。 |
| `LicenseRecoveryStore` | 99 | Small, device-bound authorization record in local storage that can survive uninstall. */ |
| `EvccDashcastDisplayResolver` | 95 | 把 EVCC 仪表投屏的"-100"占位符解析成真实 Display ID。 |
| `PreviewCorrection` | 95 | 预览画面矫正工具类 |
| `AspectRatioFrameLayout` | 82 | 自定义FrameLayout，保持16:10的宽高比 |
| `VhalNative` | 78 | JNI bridge to native vehicle signal decoder library. |
| `AspectRatio16x9Container` | 66 | 自定义FrameLayout，保持16:9的宽高比 |
| `KeepAliveManager` | 65 | 保活管理器 |
| `AccessibilityHelper` | 57 | 无障碍服务辅助类 |
| `EvsFramePool` | 55 | 固定上限的 EVS 帧池。 |
| `EvsFrame` | 54 | EVS 原始帧缓冲（读线程、录制、预览共享）。 |
| `KeepAliveWorker` | 41 | 定时保活任务 |
| `AspectRatioImageView` | 34 | 自定义ImageView，保持16:10的宽高比 |
| `RemoteFeatures` | 16 | 远程查看功能总开关。 |

## camera

| 类 | 行数 | 职责 |
|---|---:|---|
| `SingleCamera` | 3451 | 单个摄像头管理类 |
| `MultiCameraManager` | 2386 | 四路摄像头管理器 |
| `CodecVideoRecorder` | 1841 | 使用 MediaCodec + MediaMuxer 进行视频编码和录制 |
| `VideoRecorder` | 1269 | 视频录制管理类 |
| `EglSurfaceEncoder` | 905 | EGL/OpenGL 渲染桥接类 |
| `FisheyeCorrector` | 608 | 鱼眼矫正器 |
| `ImageAdjustManager` | 442 | 亮度/降噪调节管理器 |
| `CameraManagerHolder` | 215 | 全局单例，持有 MultiCameraManager 实例。 |
| `RecordCallback` | 66 | 录制回调接口 |
| `CameraCallback` | 35 | 摄像头回调接口 |

## config

| 类 | 行数 | 职责 |
|---|---:|---|
| `RecordingConfig` | 537 | 录制配置类 |
| `BlindSpotConfig` | 373 | 补盲配置类 |

## dingtalk

| 类 | 行数 | 职责 |
|---|---:|---|
| `DingTalkApiClient` | 824 | 钉钉 API 客户端 |
| `DingTalkStreamManager` | 721 | 钉钉 Stream 客户端管理器 |
| `DingTalkStreamClient` | 263 | 钉钉 Stream 客户端 |
| `VideoUploadService` | 144 | 视频上传服务 |
| `DingTalkBotMessageListener` | 137 | 钉钉机器人消息回调监听器（使用官方 SDK） |
| `DingTalkCommandReceiver` | 135 | 钉钉指令接收器 |
| `PhotoUploadService` | 127 | 图片上传服务 |
| `VideoThumbnailExtractor` | 98 | 视频缩略图提取工具 |
| `DingTalkConfig` | 92 | 钉钉配置存储工具类 |
| `DingTalkStreamClientV2` | 15 | DISABLED: This class uses internal DingTalk SDK protocol classes that are not available |

## feishu

| 类 | 行数 | 职责 |
|---|---:|---|
| `FeishuBotManager` | 749 | 飞书 Bot 管理器（轻量级实现） |
| `FeishuApiClient` | 470 | 飞书 API 客户端 |
| `FeishuVideoUploadService` | 154 | 飞书视频上传服务 |
| `FeishuPhotoUploadService` | 138 | 飞书图片上传服务 |
| `FeishuConfig` | 128 | 飞书配置存储工具类 |

## feishu/pb

| 类 | 行数 | 职责 |
|---|---:|---|
| `Pbbp2Frame` | 313 | Protobuf Frame 消息（飞书 WebSocket 协议） |
| `ProtobufLite` | 183 | 轻量级 Protobuf 编解码工具类 |
| `Pbbp2Header` | 91 | Protobuf Header 消息 |

## heartbeat

| 类 | 行数 | 职责 |
|---|---:|---|
| `HeartbeatManager` | 864 | 心跳推图管理器 |
| `HeartbeatFragment` | 463 | 心跳推图配置界面 |
| `HeartbeatConfig` | 421 | 心跳推图配置管理类 |
| `HeartbeatImageProcessor` | 225 | 心跳推图图片处理器 |
| `HeartbeatApiClient` | 220 | 心跳推图 API 客户端 |

## panoramic

| 类 | 行数 | 职责 |
|---|---:|---|
| `PanoramicEngine` | 364 | 全景引擎 |

## playback

| 类 | 行数 | 职责 |
|---|---:|---|
| `PlaybackFragmentNew` | 1065 | 视频回看Fragment（新版） |
| `PhotoPlaybackFragmentNew` | 856 | 图片回看Fragment（新版） |
| `MultiVideoPlayerManager` | 679 | 多路视频同步播放管理器 |
| `ExpandableVideoGroupAdapter` | 427 | 可展开的视频分组适配器 |
| `ExpandablePhotoGroupAdapter` | 351 | 可展开的图片分组适配器 |
| `VideoGroup` | 257 | 视频分组模型 |
| `VideoGroupAdapter` | 201 | 视频分组列表适配器 |
| `PhotoGroup` | 196 | 图片分组模型 |
| `PhotoGroupAdapter` | 182 | 图片分组列表适配器 |
| `DateSection` | 166 | 日期分组模型 |

## recording

| 类 | 行数 | 职责 |
|---|---:|---|
| `RecordingController` | 230 | 录制控制器 |

## remote

| 类 | 行数 | 职责 |
|---|---:|---|
| `RemoteCommandDispatcher` | 286 | 远程命令分发器 |

## remote/core

| 类 | 行数 | 职责 |
|---|---:|---|
| `ChatIdentifier` | 145 | 聊天标识接口 |
| `RecordingContext` | 113 | 录制上下文 |
| `RemotePlatform` | 39 | 远程平台枚举 |
| `RemoteUploadCallback` | 26 | 远程上传回调接口 |

## remote/handler

| 类 | 行数 | 职责 |
|---|---:|---|
| `RemoteCommandHandler` | 538 | 远程命令处理器抽象基类 |
| `TelegramHandler` | 173 | Telegram 远程命令处理器 |
| `FeishuHandler` | 173 | 飞书远程命令处理器 |
| `DingTalkHandler` | 168 | 钉钉远程命令处理器 |

## remote/upload

| 类 | 行数 | 职责 |
|---|---:|---|
| `MediaFileFinder` | 222 | 媒体文件查找工具 |
| `MediaUploadService` | 30 | 媒体上传服务接口 |

## service

| 类 | 行数 | 职责 |
|---|---:|---|
| `RecordingFloatingService` | 722 | 录制悬浮按钮服务 |
| `CameraRecordingService` | 485 | 摄像头录制服务 |
| `BlindSpotOverlayService` | 416 | 补盲悬浮窗服务 |

## stream

| 类 | 行数 | 职责 |
|---|---:|---|
| `MjpegStreamManager` | 643 | MJPEG 流生命周期管理器。 |
| `StreamGlEncoder` | 631 | 独立 GL 编码管线：把摄像头 OES 纹理经"鱼眼矫正 + cover 等比缩放 + pan 位置偏移"渲染到 |
| `StreamClient` | 380 | 客户端推流：EVCam 主动连接 ESP32 推流。 |
| `MjpegStreamServer` | 214 | MJPEG over HTTP 服务器。 |
| `UdpStreamServer` | 169 | UDP 分片流服务器。 |
| `RawTcpStreamServer` | 128 | 裸 TCP 流服务器。 |
| `Esp32Discovery` | 88 | ESP32 自动发现：监听 8444 端口的 UDP 广播，解析 ESP32 上报的 JSON。 |
| `MjpegFrameHolder` | 29 | 持有最新一帧 JPEG 数据。 |
| `FrameStreamServer` | 18 | 统一流服务器接口，MJPEG HTTP / 裸 TCP / UDP 三种实现。 |

## telegram

| 类 | 行数 | 职责 |
|---|---:|---|
| `TelegramBotManager` | 496 | Telegram Bot 消息轮询管理器 |
| `TelegramApiClient` | 310 | Telegram Bot API 客户端 |
| `TelegramConfig` | 156 | Telegram 机器人配置存储工具类 |
| `TelegramPhotoUploadService` | 152 | Telegram 图片上传服务 |
| `TelegramVideoUploadService` | 140 | Telegram 视频上传服务 |

## transfer

| 类 | 行数 | 职责 |
|---|---:|---|
| `FileTransferServer` | 1859 | 文件传输 HTTP 服务器 - 使用 NanoHTTPD |
| `QrTransferDialog` | 597 | 扫码互传对话框 V2 |
| `QrLinkDialog` | 149 | 扫码链接对话框：用于「扫码看日志」「扫码看回放」等只展示一个入口 URL 的场景。 |
| `QrCodeGenerator` | 78 | 二维码生成器 |

## view

| 类 | 行数 | 职责 |
|---|---:|---|
| `MacOSToggleButton` | 185 | macOS 风格的扁平化开关按钮 |
