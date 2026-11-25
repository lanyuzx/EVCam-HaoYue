# EVS 四路录制问题清单

> 更新时间：2026-11-14
> 对应代码：`feature/reverse-engineering`，提交 `16bbb69`
> 对应 APK：`1.7.3-test-11141332`（versionCode 93）

## P0 — 阻塞目标

### 1. EVS 出流不能长期保持，24 小时连续录制未达成

**现象**

- 原生 AVM 会话有时只出流约 2 秒：
  - 13:03:14 `EVS_HAL: startVideoStream`
  - 13:03:16 `EVS_HAL: stopVideoStream`
- 有时能连续出流约 60 秒：
  - 13:13:12 开始的段正常录满 60 秒
  - 13:14:12 换段后新文件全为 0 字节，说明帧流已停
- 当前 P 挡、ACC OFF 的台架状态下，原生 AVM 不保证持续会话。

**证据**

```text
/data/local/tmp/hook_trace.log
logcat -s EvsHook / EvsRawClient
EVS_HAL: startVideoStream / stopVideoStream
```

**疑似原因**

- 车机 `evsapp`/`evsrenderengine` 的 AVM 状态机在 P 挡或 ACC OFF 时主动关流；
- EVCam 只在打开时请求一次 AVM（`requestNativeAvm`），没有持续保活；
- App 被原生 360 覆盖后退到后台，进程可能被冻结，`EvsRawClient` 读线程停止。

**下一步**

1. 加一个“无帧超过 N 秒就重新请求 AVM”的保活循环；
2. 把 EVS 客户端和录制搬进前台服务，避免 App 退后台被冻结；
3. 最终方案：直接实现 EVS HAL 客户端，自己 `openCamera` + `startVideoStream`，不依赖原生 AVM UI（`lshal` 显示 `0/3`，理论上支持多客户端）。

### 2. EVS 录制没有前台服务，依赖 Activity

**现象**

- `EvsRawClient` / `EvsRecordingManager` 由 `MainActivity` 创建；
- `onPause` 已改为不停止，但 App 退到后台后仍可能被系统冻结；
- 原生 360 在前台时，EVCam 在后台，帧计数会停。

**风险**

- 无法满足 24 小时停车/行车监控；
- 进程被回收后录制直接中断，且没有自动恢复。

**下一步**

- 新建 `EvsRecordingService`（前台服务 + WakeLock），把 `EvsRawClient` 和 `EvsRecordingManager` 移进去；
- Activity 只负责预览和授权，不再持有录制生命周期；
- 服务被杀后自动重启并重新连接 socket。

## P1 — 功能正确性

### 3. 前后映射已修改，但尚未由用户最终确认

**已改**

```text
cam0 = 后
cam1 = 右
cam2 = 左
cam3 = 前
```

同时修改：

- `EvsRecordingManager.POSITIONS = {"back", "right", "left", "front"}`
- `MainActivity.setupEvsRawPreview()` 的四个 `texture` 映射

**状态**

- APK 已安装到车机；
- 用户只确认了“左/右正确、前/后相反”，修改后的版本尚未目视确认。

**验证方法**

- 打开 EVCam 四格预览，看“前/后”两格是否对应车头/车尾；
- 或看录像文件：`..._front.mp4` 应为车头，`..._back.mp4` 应为车尾。

### 4. App 重启后 hook 连接会抖动，重连后可能收不到帧

**现象**

- 日志反复：

```text
EvsHook: client closed fd=5
EvsHook: EVS client connected fd=17
```

- 重新打开 App 后 `EvsRawClient` 显示 connected，但 `frames cam0/1/2/3` 不再增长；
- 彻底重启 hook 引擎 + App 后恢复。

**疑似原因**

- hook 的 `server_thread` 在新客户端连接时会关闭旧客户端；
- App 旧进程/新进程同时重连时形成 fd 抖动；
- 也可能与后台冻结、socket 发送超时有关。

**下一步**

- hook 端支持多客户端或延迟关闭旧客户端；
- App 端连接后加“握手/心跳”，超过 N 秒无帧主动断开重连；
- 在服务化时一并处理。

### 5. `evsapp --test` 保活实验失败，暂不作为方案

**现象**

- `evsapp --test` 在无 VHAL 环境崩溃：

```text
subscribeToVHal -> SIGSEGV
RenderAvmInsideViewVX11::checkCalibrationLoop -> SIGSEGV
```

- 已尝试测试补丁：
  - `EVCAM_PATCH_EVSAPP=1`：NOP 掉 `main` 里的 `subscribeVehicle` 调用；
  - 继续 patch `checkCalibrationLoop`，但仍未稳定运行。

**结论**

- 该路径仅为实验，未进入正式代码路径；
- 生产代码不受影响（需要显式环境变量才启用）。

### 6. `START_PREVIEW_AVM` 不产生 `deliverFrame`

**现象**

- `AvmStreamTestActivity` 调 `evs.render.engine` 的 `START_PREVIEW_AVM` 成功；
- 但 `EvsHook` 的 `assign/deliverFrame` 计数不增长；
- ImageReader 也收不到帧。

**结论**

- 该接口只适合诊断，不能作为录制帧源。

## P2 — 画质/性能/工具

### 7. hook 当前 5fps，录制目标 15fps

**现状**

- `avm_probe/avm_evs_hook.cpp`：`SEND_INTERVAL_MS = 200`（5fps）；
- `EvsVideoRecorder`：`FRAME_RATE = 15`；
- 实际输入只有 5fps，画面会有明显卡顿。

**原因**

- 提高发送频率会增加 hook 的全量拷贝、稳定校验和 socket 带宽；
- 需要在车机上实测 CPU/内存后再决定 10fps 或 15fps。

### 8. 四路编码 + 预览的内存压力

**现象**

- 4 个 MediaCodec 实例 + 4 路 Bitmap 预览 + 每路 3 个 2MB 帧缓冲；
- 在车机上运行 `app_process` 的 Probe 时出现过 `Killed`，怀疑内存压力/系统回收。

**下一步**

- 降低预览转换频率或分辨率；
- 录制缓冲池按实际帧率调整；
- 服务化后观察 `dumpsys meminfo com.kooo.evcam`。

### 9. 大文件抽帧工具会被系统 Killed

**现象**

- 用 `app_process` + `MediaMetadataRetriever` 抽取 60 秒 MP4 的帧时，进程被 `Killed`；
- 97KB 的短片段可以正常抽帧。

**影响**

- 仅影响离线验证工具，不影响 App 录制；
- 后续可改用 `MediaExtractor` 只统计帧数，或降低抽帧分辨率。

### 10. 只验证了 NV12 编码路径

**现状**

- `EvsVideoRecorder.chooseColorFormat()` 优先 NV12，其次 I420；
- 车机 `OMX.hantro.video.encoder.avc` 实测 NV12 可用；
- I420 分支未在车机验证。

**下一步**

- 如果换车型/编码器只支持 I420，需要单独验证。

## P3 — 清理/维护

### 11. 测试残留

- 当前车机跑的是 hook 链路（`evsapp` + `evsrenderengine` 带 `LD_PRELOAD`）；
- `/data/local/tmp` 还留有 `libevs_hook.so`、`probe.jar`、测试 MP4/PNG 等；
- `/sdcard/DCIM/EVCam_Video` 有 2026-11-14 的测试录像。

**恢复原生**

```bash
cd /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam
./avm_probe/stop_evs_capture.sh
```

### 12. `EvsRecordingManager.segmentStartAt` 未使用

- 仅是一个未使用字段，不影响功能；
- 可在下次清理时删除。

## 已确认不可行/暂不采用

| 方案 | 结论 |
| --- | --- |
| Camera2 直接打开四路 | 车机 `cameraIdList.length == 0`，不可行 |
| MediaProjection 录 360 屏 | 用户已明确删除，不再使用 |
| `evs.render.engine` START_PREVIEW_AVM | 无 `deliverFrame`，不可作为帧源 |
| `evsapp --test` 模拟倒挡 | VHAL 空指针崩溃，未稳定 |
| `libvision_sdk` 直接 `vision_init(0)` | 返回 `-110`，需要完整 init 链 |
| 直接 `mmap` vendor gralloc fd | `EBUSY`，需 `GraphicBufferMapper` 或 EVS 客户端 |
