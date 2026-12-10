# 13 · 代码地图

> 快照：2026-12-09｜171 个 Java 类 / 约 7.5 万行｜源码根：`app/src/main/java/com/kooo/evcam/`
> 自动索引：`.opencode/skills/evcam-dev/references/file-index.md`（行数可能滞后，以当前源码为准）

## 1. 顶层高频类

| 类 | 约行数 | 职责 |
|---|---:|---|
| `MainActivity` | 6390 | 主界面、导航、预览、生命周期、远程 Intent |
| `AppConfig` | 4062 | 全部配置读写与迁移 |
| `BlindSpotService` | 2581 | 补盲服务（浮层/副屏/信号联动） |
| `SettingsFragment` | 2374 | 设置页 |
| `CustomLayoutManager` | 2320 | 车型布局管理（历史兼容） |
| `BlindSpotFloatingWindowView` | 1340 | 独立补盲悬浮窗 |
| `AdbPermissionHelper` | 1210 | ADB 提权/授权助手 |
| `EvsRecordingService` | 1167 | EVS 录制主服务 |
| `CameraDiagnostics` | 1138 | 摄像头诊断 |
| `ResolutionSettingsFragment` | 956 | 画质设置 |
| `EvsVideoRecorder` | 932 | 单路 YUYV→MP4 |
| `EvsRecordingManager` | — | 四路录制编排 |
| `EvsRawClient` | — | socket 客户端/帧解码 |
| `EvsCaptureStarter` | 738 | 起停 daemon / 提权 |
| `AvmForegroundMonitor` | — | 360/倒车检测 |

## 2. 包职责

| 包 | 关键类 |
|---|---|
| `(root)` | 上述顶层类 + `StorageHelper`、`StorageCleanupManager`、`TrialManager`、`LicenseManager`、`KeepAlive*`、`VhalSignalObserver`、`EvsUsbRelay` |
| `camera/` | `SingleCamera`、`MultiCameraManager`、`VideoRecorder`、`CodecVideoRecorder`、`EglSurfaceEncoder`、鱼眼/亮度调节 |
| `config/` | `RecordingConfig`、`BlindSpotConfig` |
| `remote/` | `RemoteCommandDispatcher`、`core/*`、`handler/*`、`upload/*` |
| `telegram/` `feishu/` `dingtalk/` | Bot 协议、API、上传服务 |
| `heartbeat/` | `HeartbeatManager`、`HeartbeatApiClient`、`HeartbeatImageProcessor`、`HeartbeatConfig` |
| `playback/` | `PlaybackFragmentNew`、`PhotoPlaybackFragmentNew`、`VideoGroup`、`PhotoGroup`、`MultiVideoPlayerManager`、Adapter |
| `recording/` | `RecordingController`（Camera2 链路状态机） |
| `service/` | `CameraRecordingService`、`RecordingFloatingService`、`BlindSpotOverlayService` |
| `stream/` | `MjpegStream*`、`RawTcpStreamServer`、`UdpStreamServer`、`StreamClient`、`Esp32Discovery`、`StreamGlEncoder` |
| `transfer/` | `FileTransferServer`、`QrCodeGenerator`、`QrLinkDialog`、`QrTransferDialog` |
| `panoramic/` | `PanoramicEngine`（仅 Camera2 新链路） |
| `view/` | `MacOSToggleButton` 等自定义控件 |

## 3. 按任务定位

| 任务 | 先看 |
|---|---|
| 改四路预览 | `MainActivity`（预览订阅/布局）、`EvsRawClient`（节流/转换） |
| 改录制参数 | `EvsVideoRecorder.applyQualityConfig()`、`EvsRecordingManager` |
| 改 360 避让 | `AvmForegroundMonitor`、`EvsRecordingService`（暂停/恢复顺序） |
| 改 daemon 启动 | `EvsCaptureStarter`（优先级/脚本/版本标记） |
| 改帧协议 | `EvsRawClient`、`avm_probe/evs_camera_daemon.cpp`、`avm_probe/avm_evs_hook.cpp` |
| 改存储/清理 | `StorageHelper`、`StorageCleanupManager`、`EvsUsbRelay` |
| 改水印 | `TimeWatermark`、`GpsWatermarkProvider`、`EvsVideoRecorder` |
| 改补盲 | `BlindSpotService`、`BlindSpotFloatingWindowView`、`BlindSpotSettingsFragment`、信号 Observer |
| 改车信号 | `VhalSignalObserver`、`CarSignalManagerObserver`、`LogcatSignalObserver`、`DoorSignalObserver` |
| 改远程 | `RemoteCommandDispatcher`、`RemoteCommandHandler`、平台 Handler |
| 改回放 | `PlaybackFragmentNew`、`VideoGroup`、`MultiVideoPlayerManager`、`VideoPlayerActivity` |
| 改设置页 | `SettingsFragment`、各子 Fragment、`AppConfig` |
| 改授权 | `LicenseManager`、`LicenseActivity`、`tools/license/keygen.py` |
| 改试用 | `TrialManager` |
| 改互传 | `transfer/FileTransferServer`、`QrTransferDialog` |
| 改推流 | `stream/*`、`fragment_mjpeg_stream_adjust` |
| 改构建 | `app/build.gradle.kts`、`release.bat`、`app/src/{platform,system}/AndroidManifest.xml` |

## 4. 入口方法速查

| 行为 | 方法 |
|---|---|
| App 启动 | `MainActivity.onCreate` → `initCamera()`（EVS 模式直接 return） |
| 开始录制 | `MainActivity.startRecording()` → `EvsRecordingService.start()` |
| 仅预览 | `EvsRecordingService.startPreview()` |
| 停止录像保留预览 | `EvsRecordingService.stopRecording()` |
| 完全停止 | `EvsRecordingService.stop()` |
| 起 daemon | `EvsCaptureStarter.ensure()/ensureOrUpgrade()/restartDaemon()` |
| 停 daemon | `EvsCaptureStarter.stopDaemon()` |
| 360 检测 | `AvmForegroundMonitor.isAvmActive()/isAvmConfirmed()` |
| hook 恢复 | `EvsHookShareController.restoreIfHooked()` |
| 远程命令 | `MainActivity.handleRemoteCommandFromIntent()` |
| 开机 | `BootReceiver.onReceive()` |
| 存储清理 | `StorageCleanupManager.cleanupNow()` |

## 5. 原生源码（`avm_probe/`）

| 文件 | 作用 |
|---|---|
| `evs_camera_daemon.cpp` | 直连 EVS HAL，切横幅，发 `@evcam_evs` |
| `avm_evs_hook.cpp` | 注入 `evsrenderengine`，旁路帧 + SHM |
| `start_evs_capture.sh` / `stop_evs_capture.sh` | 实验脚本 |
| `build_evs_camera_daemon.sh` | NDK 构建 |
| 产物 | `app/src/main/assets/evs_hook/`（daemon 二进制、脚本） |

## 6. 测试

- `app/src/test/`：少量占位，**不能作为质量依据**。
- `app/src/androidTest/`：instrumented。
- 真实质量靠实车 logcat + 文件校验（见 `11-troubleshooting.md`）。

## 7. 快速统计命令

```powershell
# 类数与行数
(Get-ChildItem -Recurse app/src/main/java -Filter *.java | Measure-Object).Count
(Get-ChildItem -Recurse app/src/main/java -Filter *.java | Get-Content | Measure-Object -Line).Lines
# 单文件行数
(Get-Content app/src/main/java/com/kooo/evcam/MainActivity.java).Count
```