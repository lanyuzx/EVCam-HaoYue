# 04 · 录制、编码与存储

> 快照：2026-12-09｜主实现：`EvsRecordingService`、`EvsRecordingManager`、`EvsVideoRecorder`、`GpuYuyvEncoder`、`StorageCleanupManager`、`StorageHelper`、`EvsUsbRelay`

## 1. 录制服务

`EvsRecordingService` 是前台服务（`foregroundServiceType="dataSync"`），负责 EVS 录制全生命周期。

### 1.1 对外动作

| 动作 | 常量 | 行为 |
|---|---|---|
| 启动录制 | `com.kooo.evcam.action.START_EVS_RECORDING` | 起 daemon、连 socket、开编码器 |
| 只预览 | `com.kooo.evcam.action.PREVIEW_ONLY` | 只保 daemon/预览，不录像 |
| 只停录像 | `com.kooo.evcam.action.STOP_EVS_RECORDING_ONLY` | 封片、停编码器，**保留 daemon/预览** |
| 完全停止 | `com.kooo.evcam.action.STOP_EVS_RECORDING` | 停服务并释放 daemon |
| 状态查询 | `isRunning()` / `isRecording()` | 服务活着 / 正在录像 |

静态入口：`EvsRecordingService.start()`、`startPreview()`、`stopRecording()`、`stop()`。
启动前检查授权或试用：`LicenseManager.isActivated() || TrialManager.isActive()`，不满足直接忽略。

### 1.2 状态与保护

- `recordingEnabled`：记录用户是否手动停录，看门狗**不会偷偷恢复**用户停掉的录像。
- `lifecycleLock`：串行化 start/stop，防止“幽灵录制”。
- 服务销毁后延迟 800ms 才 `releaseDaemonIfUnused()`：给“停止后立刻重启”留窗口；daemon 不会因客户端断开自动退出，不释放会一直占 `avm`，导致之后倒挡 360 卡死。
- 试用巡检每 60s，避免频繁做 4 处试用文件 IO。

### 1.3 看门狗

参数见 `03-evs-capture.md` §4。断流会重启 daemon；重启前先封片，避免丢段。

## 2. 四路录制管理

`EvsRecordingManager`：

- `POSITIONS = {"back", "right", "left", "front"}`，对应 cam0..3；
- 固定 `1280×800`；
- 每路一个 `EvsVideoRecorder`，编码器初始化放独立线程 `EvsRecInit`；
- 换段时调用 `StorageCleanupManager.cleanupNow(currentTimestamp)`；
- `setRecordMask(int)`：运行中改勾选，先封片再停该路；重新勾选时用新时间戳补录。

## 3. 单路编码管线

```text
YUYV → NV12/I420（偶数行采样 UV）→ MediaCodec(AVC) → MediaMuxer → .mp4
```

| 项 | 规则 |
|---|---|
| 编码格式 | **AVC/H.264**；`HEVC_ENABLED = false`（硬禁用） |
| 帧率 | 10fps |
| 画质档位 | 标准 2Mbps / 清晰 4Mbps（默认）/ 证据 6Mbps |
| GOP | 标准/清晰 2s，证据 1s |
| 码率模式 | 优先 CBR；不支持则回退 VBR |
| Profile | 支持则开 High Profile |
| 队列 | 每路 `ArrayBlockingQueue<EvsFrame>(6)`，满则丢帧，保读线程 |
| 帧内存 | 共享 `EvsFramePool`（引用计数，复用回收） |
| 编码器自愈 | 连续 50 帧送不进 → 判卡死、重开分段；30s 冷却 |
| 水印 | `TimeWatermark`：编码前混合 Y 平面（CPU/GPU 两条路径） |
| 最小有效文件 | < 1KB 视为失败并删除 |

### 3.1 为什么禁用 HEVC

历史实测：车机 HEVC 编码器 I 帧正常，**P/B 帧 UV 全画面饱和（≈250）导致整幅发紫**；且无视 GOP/CBR、擅自插 B 帧（29 秒仅 2 个 I 帧、均码率约 500kbps、帧率跌到 6.5fps）。驱动修复前一律 AVC。探测逻辑保留，改回 `true` 可恢复，但必须做固件回归。

### 3.2 分段与封片

- 默认 3 分钟（UI 可选 1/3/5；v118 前默认 5 分钟，已一次性迁移）。
- 录制中文件：`yyyyMMdd_HHmmss_<pos>.mp4.tmp`；关闭后改名 `.mp4`。
- `EvsVideoRecorder.stop()` 用 `CountDownLatch` **同步等待 `closeSegment()` 完成（最多 1.5s）**；否则旧 `.tmp` 会成孤儿。
- `startRecorders()` 开头先 `stopRecorders()`，避免新旧段并发。
- 启动时把超过 **10 分钟** 的孤儿 `.tmp` 移到 `Recovered/`，不直接删现场。

### 3.3 跨段优化

- 编码器跨段复用，只在关键帧切换 muxer（`switchMuxerAtKeyFrame`）；
- GPU 纹理上传用 `glTexSubImage2D`；`operating-rate` 30 → 10；
- 原生 `splitBannerDirect` 拆横幅，减少 Java 层拷贝。

## 4. 水印

| 水印 | 实现 | 默认 | 说明 |
|---|---|---|---|
| 时间/机位 | `TimeWatermark` | **开启**（v161/162） | 左上角 `机位 + yyyy-MM-dd HH:mm:ss`；每机位按秒缓存 ARGB |
| GPS/速度 | `GpsWatermarkProvider` | 关闭 | 第二行 `速度 + 经纬度`；需定位权限；无权限自动退回单行 |

- 只影响**新分段**，历史视频不补写。
- GPU 直送路径曾有水印上下倒置，v163 已通过去掉多余 Y 翻转修复。
- 2026 款分支另有右上角 `EvsTimestampOverlay`（纯时间、清晰档 3Mbps），**未合并到当前分支**，不要混用。

## 5. 存储

### 5.1 目录

| 类型 | 路径 |
|---|---|
| 视频 | `<DCIM>/EVCam_Video`（内部存储或 `U盘/DCIM/EVCam_Video`） |
| 照片 | `<DCIM>/EVCam_Photo` |
| 日志 | `<Downloads>/EVCam_Log` |
| 孤儿分段 | `EVCam_Video/Recovered/` |
| U 盘待转存 | `EVCam_Video/UsbPending/` |
| 中转写入 | `cache/temp_video`，由 `FileTransferManager` 搬到最终目录 |

### 5.2 容量与清理

- 视频上限：**5/10/15GB 三档，默认 10GB**（`AppConfig` 夹取；旧版本 20/50GB 已迁移）。
- 图片默认 10GB。
- 清理触发：冷启动 30s、每 1 小时、EVS 换段时。
- 清理算法：按时间戳整段删；保护当前段、最近 2 段、60s 内仍在写的段；超限删到 80%。
- 内部存储可用 < 3GB：各删 20% 已用空间（保留 80%）。

### 5.3 U 盘

探测顺序：自定义路径 → 缓存路径 → `/proc/mounts` 的 `/storage/XXXX-XXXX` → `getExternalFilesDirs()`；失败回退内部存储，5s 内存缓存。

- 支持中转写入：分段先落 `UsbPending`，每 5s 转存 U 盘。
- U 盘不在/空间不足（保留 64MB）→ 暂存车机；待转存上限 2GB。
- 写入用 `.evs-relay.part` 临时文件 + 原子改名；服务快速重启时加锁避免重复写。
- **分区要求**：FAT32 MBR（类型 0x0c）或 exFAT；**0x83 分区 vold 不挂载**。
- 插入检测只记录状态，不每次弹 Toast。

### 5.4 容量估算

四路约 43MB/分钟（实测约 1.4–1.5Mbps/路），约 2.6GB/小时；10GB 约 3.8 小时。不要用 U 盘“49GB 空闲”直接推算录制时长。

## 6. 并发与故障模式

| 现象 | 根因 | 处理 |
|---|---|---|
| 停录后预览断流 | 调用了 `stop()` 而不是 `stopRecording()` | 用 `stopRecording()`；日志应见 `recording stopped only, preview kept` |
| 录像 0 字节/不可播 | muxer stop 失败、编码器未出关键帧 | 看 `segment close size=`；检查编码器自愈日志 |
| 频繁换段（44s/75s） | 编码器卡死重开、360 触发重启 | 查 `STALL` / `segment rotate` / AVM 状态 |
| 孤儿 `.tmp` | 进程被杀、封片未同步 | 启动后看 `Recovered/`；确认 `stop()` 等 `closeSegment()` |
| 内存持续涨 | `EvsRawClient` 线程泄漏、Bitmap 未复用 | `ps -T \| grep EvsRawClient` 应为 1；`dumpsys meminfo` |
| U 盘不识别 | 分区 0x83、文件系统不支持 | 改为 FAT32 MBR 0x0c 或 exFAT |
| 水印不见了 | 设置关闭 / 新段才生效 / 走了错误分支 | 查 `isTimestampWatermarkEnabled()`；区分 `TimeWatermark` 与 `EvsTimestampOverlay` |