# 架构参考

> 依据：2026-12-09 源码实测（171 个类 / 82,336 行，含空行）。行号会随改动漂移，优先按类名与方法名定位。
> 性能/内存/存储的最新实测见 `performance-memory-storage.md`；分支问题见 `branch-strategy.md`。
> 完整类清单见 `file-index.md`。

## 1. 运行模型

```text
MainActivity  ──预览──→ EvsRawClient ──┐
                                       ├── @evcam_evs (抽象 socket)
EvsRecordingService ──录制──→ EvsRawClient ──┘
        └─ EvsRecordingManager → 4 × EvsVideoRecorder → MP4
```

- daemon 支持多客户端：**预览与录制各持有一条 socket 连接**。
- Activity 只负责预览与 UI；退后台/被回收不影响录制。
- Camera2 链路（`camera/`）保留但不在豪越 L 启用：`MainActivity.initCamera()` 在 `isEvsMode()` 时直接 return。

`isEvsMode()` 判定（`MainActivity.java:202`）满足任一：
1. `Process.myUid() == 2000`（platform 版 shell uid；system 版 uid=1000 不在判定内，靠 `canRunAsSystem()`）；
2. `AppConfig.isEvsModeEnabled()`；
3. 已订阅预览（`evsPreviewSubscribed`）或 `EvsRecordingService.isRunning()`。

## 2. EVS 主链路

### 2.1 启动

`EvsCaptureStarter`（23.7KB）：

| 方法 | 行为 |
|---|---|
| `ensure(ctx)` | 先查 AVM → 正常启动 → 失败再「强制启动」（停 `evsapp`/`evsrenderengine`） |
| `ensureOrUpgrade(ctx)` | 比对 `DAEMON_VERSION` 与 SharedPreferences `evs_daemon/daemon_version`，不一致就重启 daemon。注意：`DAEMON_VERSION` 是 daemon 二进制自己的标记（当前仍是 `v113-10fps`），不随 App 版本走，只有替换 assets 里的 daemon 时才递增 |
| `restartDaemon(ctx)` | 只杀/拉起 daemon，不动原车 EVS 服务；AVM 活跃时拒绝 |
| `stopDaemon(ctx)` | `killall evs_camera_daemon`，给原生 360 让出摄像头 |

启动优先级：
1. 直接 `su 0 sh <script>`（platform 版 / 有 root）；
2. uid=2000 时直接 `setsid` 起二进制（绕过 su/SELinux 限制）；
3. 本地 ADB `127.0.0.1:5555`（standard 版，adblib，key 落 `files/adb/adbkey.pub`）。

判定成功的标准不是脚本输出，而是 **socket 真的能连上**（`waitSocket(15000)`）。

### 2.2 协议

`EvsRawClient`：抽象 socket 名 `evcam_evs`，连接失败每 2 s 静默重试。

40 字节小端头：

| 偏移 | 字段 |
|---|---|
| 0 | magic `0x45564331` ('EVC1') |
| 4 | cameraId (0..3) |
| 8/12 | width / height |
| 16 | format（`0x56595559`='YUYV'，`0x34325241/58`=RGBA/RGBX） |
| 20 | stride（字节/行，YUYV 1280 像素 = 2560） |
| 24 | size（≤ 64 MB） |
| 28 | flags |
| 32 | timestamp_ns (long) |

读线程规则：**只做一次拷贝，绝不阻塞**。daemon 有发送超时，读线程卡住会像"截图"。
预览：90 ms 节流（`PREVIEW_INTERVAL_MS=90`，源 10 fps，实际约 10 fps）、1/2 边长采样（640×400，不再用 1/4）、每路双缓冲 Bitmap。
录制：`RawListener.onRawFrame()` 先于预览节流回调。

### 2.3 预览

`MainActivity.setupEvsRawPreview()`：在四个 `TextureView` 父容器上叠 `ImageView`（`FIT_CENTER`），
`cam→格子` 映射 `{textureBack, textureRight, textureLeft, textureFront}`。
首次收到帧即持久化 `setEvsModeEnabled(true)`，此后不再打开 Camera2。
状态条 `updateEvsStatus()` 显示：未连接 / 等待出流 / `EVS 出流中 帧=a/b/c/d` / 360 占用暂停。

### 2.4 录制

`EvsRecordingService`（前台服务，`foregroundServiceType="dataSync"`）：

| 机制 | 参数 |
|---|---|
| 看门狗 | 6 s 巡检；出流后断流 >8 s 且连续 2 次、已连接无首帧 >5 s（1 次）；重启冷却 15 s |
| AVM 轮询 | 100 ms（`AVM_WATCH_INTERVAL_MS`） |
| 试用巡检 | 每 60 s（`TRIAL_CHECK_INTERVAL_MS`）：`LicenseManager.isActivated() || TrialManager.isActive()`，都不满足则 `stopSelf()`，避免频繁做 4 处文件的试用 IO |
| 首帧初始化 | 4 个 MediaCodec 放独立线程 `EvsRecInit`，避免阻塞 socket 读线程 |
| 生命周期锁 | `lifecycleLock` 串行化 start/stop，防"幽灵录制" |

服务销毁后延迟 800 ms 才调 `releaseDaemonIfUnused()`：给"停止后立刻重新启动"留窗口，防止误杀新实例的 daemon；
daemon 本身不会因客户端断开而退出，不释放会一直占着 avm 摄像头，导致之后再挂倒挡时原生 360 卡死。

`EvsRecordingManager`：`POSITIONS = {back, right, left, front}`，`CAM_WIDTH/HEIGHT = 1280×800`。
换段时调用 `StorageCleanupManager.cleanupNow(currentTimestamp)`。

`EvsVideoRecorder` 单路管线：

```text
YUYV → NV12/I420（偶数行采样 UV）→ MediaCodec（AVC；HEVC 已禁用，见下）→ MediaMuxer
```

- 缓冲：每路 `ArrayBlockingQueue<EvsFrame>(6)` 吸收编码抖动；帧内存由共享的 `EvsFramePool` 统一管理（引用计数，复用回收），拿不到帧就丢帧，保读线程。
- 落盘：先写 `yyyyMMdd_HHmmss_<pos>.mp4.tmp`，关闭时改名；<1 KB 直接删；启动时清 10 分钟前的 `.tmp`。
- 编码器（2026-11-28 起）：**HEVC 已硬禁用**（`EvsVideoRecorder.HEVC_ENABLED = false`）——车机 HEVC 编码器 P/B 帧参考链有驱动级缺陷（I 帧正常、P/B 帧全画面发紫，且无视 GOP/CBR、擅自插 B 帧），驱动修复前一律 AVC + High Profile + CBR 优先；探测逻辑保留，改回 `true` 可恢复。
- 分段时长：`AppConfig.getSegmentDurationMs()`，默认 3 分钟（2026-11-28 由 5 分钟下调，一次性迁移 `migrateSegmentDefault3Min()`；UI 可选 1/3/5 分钟）。
- 画质（每段重新读 `AppConfig.getEvsQuality()`）：标准 2 Mbps + GOP 2 s / 清晰 4 Mbps + GOP 2 s（默认）/ 证据 6 Mbps + GOP 1 s，均 10 fps；
  ×0.62 折算仅在 HEVC 启用时生效（现已禁用）；优先 CBR，支持则开 High Profile。
- 编码器自愈（v150+）：连续 50 帧送不进编码器即判定卡死，重开分段（10 fps 下约 5 秒，足以区分慢编码和驱动挂死）；重开有 30 s 冷却，避免驱动持续损坏时空耗分段。

### 2.5 360 / 倒车避让

`AvmForegroundMonitor.isAvmConfirmed()` 四重判定（任一命中即暂停）：

1. `VIDEO_REQUEST_AVM` **0→1 边沿**（反射 `SystemProperties`，只认边沿并锁存，避免属性常驻 1 导致永久暂停）；
2. 无障碍窗口包名/类名（`com.ecarx.parking`、`com.geely.avm_app`、`com.ecarx.avm`）；
3. `getRunningTasks(1)` 顶层 Activity（需 `REAL_GET_TASKS`）；
4. UsageStats 事件（2 s 缓存）。

暂停顺序：`stopDaemon()`（先让摄像头）→ `manager.stop()`（保证 moov 完整）。
恢复：静默 4 s（`RESUME_SETTLE_MS=4000`，防止 360 短暂退避后再次弹出）→ 复查 `isAvmConfirmed()` → `restartDaemon()` → `manager.start(client)`。
注意区分：`isAvmConfirmed()` 只判当前是否真的活跃；`isAvmActive()` 额外包含退出后的 4 s 静默期（内部用 `lastAvmSeenAt` 实现）。无障碍命中的信号保持 15 s 有效（`ACCESSIBILITY_HOLD_MS=15_000`）。
`ensure()` / `restartDaemon()` 在 AVM 确认活跃时直接拒绝启动。

## 3. 包职责

| 包 | 职责 |
|---|---|
| `camera/` | Camera2 封装（`SingleCamera` 157KB、`MultiCameraManager` 105KB）、`VideoRecorder`、`CodecVideoRecorder`、`EglSurfaceEncoder`、`FisheyeCorrector`、`ImageAdjustManager`、`CameraManagerHolder` |
| `config/` | `RecordingConfig`、`BlindSpotConfig`（独立 SharedPreferences） |
| `dingtalk/` `telegram/` `feishu/` | 三平台机器人（协议、API、上传） |
| `heartbeat/` | 心跳推图（拼图、压缩、HMAC 签名） |
| `remote/` | 统一命令分发 + 平台 handler + 上传适配 + 文件查找 |
| `playback/` | 视频/图片分组与播放（`PlaybackFragmentNew` 等） |
| `recording/` | `RecordingController` 状态机（Camera2 链路用） |
| `service/` | `CameraRecordingService`、`BlindSpotOverlayService`、`RecordingFloatingService`（"yuan 重构"新链路） |
| `stream/` | MJPEG / TCP / UDP / RTP 推流，ESP32 发现 |
| `transfer/` | NanoHTTPD 文件互传、二维码 |
| `panoramic/` | `PanoramicEngine`（OpenGL 全景渲染） |
| `view/` | `MacOSToggleButton` 等自定义控件 |

顶层高频类：`MainActivity`、`AppConfig`、`Evs*`、`BlindSpotService`、`StorageHelper`、`StorageCleanupManager`、`CameraForegroundService`、`KeepAlive*`、`VhalSignalObserver`。

## 4. 存储

| 项 | 规则 |
|---|---|
| 视频目录 | `<DCIM>/EVCam_Video`，U 盘为 `<根>/DCIM/EVCam_Video` |
| 照片目录 | `<DCIM>/EVCam_Photo` |
| 日志目录 | `<Downloads>/EVCam_Log` |
| 中转写入 | `cache/temp_video` → `FileTransferManager` 搬到最终目录 |
| 上限 | 视频 10 GB 硬顶（`AppConfig.set/getVideoStorageLimitGb` 都夹到 ≤10）；图片默认 10 GB |
| 清理触发 | 冷启动 30 s + 每 1 h；EVS 换段时也会清一次 |
| 清理算法 | 按时间戳整段删；保护当前段、最近 2 段、60 s 内仍在写的段；超限删到 80% |
| 低空间 | 内部存储可用 <3 GB 时各删 20% 已用空间 |

U 盘探测顺序：自定义路径 → 缓存路径 → `/proc/mounts` 中 `/storage/XXXX-XXXX` → `getExternalFilesDirs()`。
失败回退内部存储，5 s 内存缓存。

## 5. 远程控制

```text
钉钉 Stream / Telegram 长轮询 / 飞书 WebSocket
        │  文本指令
        ├─ Activity 在：Callback → RemoteCommandDispatcher.startXxxRecording()
        └─ 仅服务在：WakeUpHelper → Intent(remote_action/...) → MainActivity 解析
                                                      └→ RemoteCommandDispatcher
RemoteCommandHandler（模板方法）
        └─ 平台 Handler（DingTalk/Telegram/Feishu）
                └─ MediaUploadService 适配器 → *UploadService → *ApiClient
```

指令（钉钉为准，其余平台近似）：`拍照/photo`、`状态/status`、`录制 N`/`record N`（5–600 s，
默认 60）、`开始录制/启动录制/start`、`结束录制/停止录制/stop`、`前台/foreground`、
`后台/background`、`退出/exit`（需 `确认退出`）、`帮助/help`。
Telegram 额外支持 `/record` 等斜杠命令。

配置存 SharedPreferences：`dingtalk_config`、`telegram_config`、`feishu_config`、`heartbeat_config`。

> **已知缺陷（改功能前必看）**：EVS 模式下远程录制/拍照**不可用**。
> `MainActivity.initCamera()` 提前 return，`cameraManager == null`，`RemoteCommandHandler` 没有 EVS 分支，
> 只会回「没有可用的相机」；心跳推图同样依赖 `SingleCamera` 抓图，在 EVS 模式只会 `notifyFailed`。

## 6. 补盲与车辆信号

`BlindSpotService`（约 114KB，主补盲服务）：

- 信号源三选一：`VhalSignalObserver`（gRPC 默认）、`CarSignalManagerObserver`（反射 `ecarxcar_service`）、
  `LogcatSignalObserver`（`logcat -e` 解析，可自定义关键字）。
- 车门：VHAL 复用同一观察者；CarSignalManager 走 `DoorSignalObserver`。
- 转向灯优先级高于车门；触发延迟默认 10 s。
- 显示：`BlindSpotFloatingWindowView`（独立浮层）/ `MainFloatingWindowView`（复用主悬浮窗）/ 副屏 Presentation。
- 配置：`config/BlindSpotConfig`（裁剪区、鱼眼 K1–K4、尺寸位置、圆角）。

补盲画面**仍走 Camera2**，豪越 L 的 Camera2 为 0 路时信号联动可用、画面需实车确认。

## 7. 回放 / 推流 / 互传

- 回放：`PlaybackFragmentNew`、`PhotoPlaybackFragmentNew` 是当前入口；只扫 `.mp4` 与 `.jpg/.jpeg/.png`，
  所以 `.mp4.tmp` 天然不可见。先按时间戳聚成 `VideoGroup`/`PhotoGroup`，再按日期聚成 `DateSection`（"今天"默认展开）。
- 推流：`MjpegStreamManager` 统一生命周期；`MjpegStreamServer`（`/stream` multipart、`/snapshot`）、
  `RawTcpStreamServer`（`[4B len][JPEG]`）、`UdpStreamServer`（16B 头 + ≤1400B）、`StreamClient`（连 ESP32，含 RTP/JPEG）。
- 互传：`FileTransferServer`（NanoHTTPD，端口 0 自动分配）+ `QrTransferDialog`。
- 全景：`PanoramicEngine` 仅服务 Camera2 新链路（`CameraRecordingService`）。

## 8. 服务与保活

| 服务/类 | 触发 | 职责 |
|---|---|---|
| `EvsRecordingService` | App 启动、开机、远程 | EVS 录制主服务 |
| `CameraForegroundService` | 开机、Provider、保活广播 | 保活 + 远程服务自启 + 相机修复循环（10 s） |
| `BlindSpotService` | 补盲开关/定制键 | 补盲浮层与副屏 |
| `service.RecordingFloatingService` → `CameraRecordingService` → `BlindSpotOverlayService` | 新链路 | Camera2 后台录制 + 补盲 overlay |
| `KeepAliveProvider` | `initOrder=2147483647` | 最早时机拉起前台服务、注册 TIME_TICK |
| `KeepAliveReceiver` | 屏幕/电源/蓝牙/USB/网络/时间广播 | 任一系统动静即检查服务 |
| `KeepAliveAccessibilityService` | 用户开启 | 保活 + 只读窗口包名给 `AvmForegroundMonitor` |
| `KeepAliveWorker` | WorkManager 15 min | 心跳式存活检查 |
| `BootReceiver` / `TransparentBootActivity` | 开机 | 拉起服务；配置允许时再拉 Activity |

## 9. 线程模型

| 场景 | 方式 |
|---|---|
| socket 读 | `new Thread(..., "EvsRawClient")` + daemon 线程 |
| 预览转换 | 独立 `EvsRawConvert` 线程，读线程只 `notifyAll` |
| 编码 | 每路 `HandlerThread("EvsRecorder-<pos>")` + 自调度 `encodeLoop` |
| 看门狗 / AVM | 两个独立线程（`EvsWatchdog`、`EvsAvmWatch`） |
| UI 更新 | `view.post()`（149 处）/ `mainHandler.post()`（122 处）/ `runOnUiThread()`（51 处） |
| 批量后台任务 | `Executors.newSingleThreadExecutor()`（清理、心跳、文件搬运） |
| 并发保护 | `synchronized`（106 处）+ 16 个 `static volatile` 状态位 |

## 10. 车型相关硬编码（做 26 款适配时改这些）

| 位置 | 内容 |
|---|---|
| `AppConfig.CAR_MODEL_HAOYUE_L` / `getCarModel()` | 单一车型常量 |
| `AppConfig.isEvsModeEnabled()` | 依赖 Build 字符串含 `vx11`/`haoyue` |
| `AppConfig.getCameraCount()` | 固定 4 |
| `EvsRecordingManager` | `1280×800` + 机位顺序 |
| `EvsCaptureStarter.DAEMON_VERSION` | daemon 版本标记 |
| `AvmForegroundMonitor` | 360 包名/Activity |
| `MainActivity` | `activity_main` 四宫格 + cam 映射 + 原生 360 intent |
| `SettingsFragment` | 按机型隐藏 Camera2 设置 |

## 11. 已知技术债

1. `MainActivity` 6,390 行，`onCreate` ~300 行、`initCamera` ~370 行。
2. `AppConfig` 约 159KB（4,062 行）、`SettingsFragment` 约 108KB（2,374 行），配置域高度集中。
3. 两套补盲/悬浮体系并存（`BlindSpotService` 与 `service/*`）。
4. 钉钉存在死代码：`DingTalkStreamClient`、`DingTalkStreamClientV2`、`DingTalkCommandReceiver`、`DingTalkBotMessageListener`。
5. 指令解析逻辑在 4 处重复（钉钉两个旧类 + Telegram + 飞书）。
6. 6 个 `*UploadService` 结构近似，仅 API 不同。
7. EVS 模式远程录制/拍照、心跳推图不可用（见 §5）。
8. 自动化测试薄弱：`app/src/test` 仅占位（`ExampleUnitTest`）；instrumented 测试 5 个文件 13 个用例
   （`EvsFramePoolTest`×2、`EvsRawClientPreviewTest`×1、`EvsYuvNativeTest`×3、`TrialAndLicenseTest`×6、
   `ExampleInstrumentedTest`×1），覆盖帧池、预览管线、YUV 转换和试用/授权，其余仍靠真机 logcat。

## 12. 试用与授权（v149–v152 新增）

**试用（`TrialManager`）**：首次打开开始 1 天试用，功能完整；到期进注册码页（附收款码）。
- `trial_start` 同时写 4 处：App 私有 prefs、App 外部 media 目录、公共存储 `.evcam_trial`（需 MANAGE_EXTERNAL_STORAGE）、`/data/local/tmp/evcam_trial`（平台 shell 可写时）；全部绑定设备指纹，读取时取最早 start，任一有效即算已开始。
- 防时钟回拨（v151）：维护 `last_seen` 高水位，`now` 取 `系统时间/last_seen/start` 的最大值，卸载重装或回拨 clocks 都无法重置试用。
- 极限：用户同时删净所有外部文件并清应用数据仍可重置，属离线方案固有弱点。

**授权（`LicenseManager`）**：
- 默认 9 位注册码：`code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1e9`，绑定安装码、永久有效；secret 同时存在于 APK 与 keygen，防普通转发不防逆向。
- 长授权码（ECDSA 签名、有效期）已于 2026-11-28 随长码路径整条移除；授权只剩 9 位生成码一种。
- 固定通用码与旧 6 位码**已全部移除（2026-11-28 执行完毕，勿回退）**：`LicenseManager` 无任何万能码常量/分支，授权只剩「9 位 HMAC 生成码（绑定安装码、永久）」一种，全部由 `tools/license/keygen.py` 按安装码生成；售后换机/重装一律重新生成，没有例外通道。新代码不得重新引入固定码。
- 防爆破：连续错 5 次锁 30 s，连错 10 次锁 5 分钟。
- 生成端：`python3 tools/license/keygen.py <安装码>`（支持 `--verify`）；macOS 双击 `生成授权码.command`（剪贴板有安装码时直接读取，生成 9 位注册码并写回剪贴板）。
