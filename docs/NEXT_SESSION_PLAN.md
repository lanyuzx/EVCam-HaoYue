# 下一阶段方案：直接 EVS HAL 客户端

> 记录时间：2026-11-14 晚
> 状态：已确认采用方案 2，等待用户下次连接 ADB 后继续
> 前置阅读：`docs/SESSION_MEMORY_20261114.md`、`docs/EVS_ISSUES.md`

## 1. 目标

不再依赖：

- `libevs_hook.so` 注入 `evsrenderengine`
- 原生 360 / `com.ecarx.parking` 会话
- P 挡 / R 挡 / ACC 状态

由 root daemon 直接作为 EVS HAL 客户端打开四路相机，持续把 YUYV 帧通过现有
`@evcam_evs` socket 协议发给 EVCam。EVCam 侧 `EvsRawClient` 不需要改协议。

最终效果：

```text
开机 / 启动 daemon 后
  -> 打开 EVCam
  -> 四路画面持续出流
  -> 自动分段录制、循环覆盖
```

## 2. 已确认的硬件事实

```text
车机：ECARX VX11_A3，Android 11，se1000，root ADB
EVS HAL：android.hardware.automotive.evs@1.0::IEvsEnumerator/default
lshal：0/3（最多 3 个客户端，当前 0 个）
Camera2：0 个摄像头
HAL 服务：/vendor/bin/hw/android.hardware.automotive.evs@1.0-service
```

EVS 1.0 关键接口：

```text
IEvsEnumerator.getCameraList() -> vec<CameraDesc>
IEvsEnumerator.openCamera(string id) -> IEvsCamera
IEvsCamera.getCameraInfo() -> CameraDesc
IEvsCamera.setMaxFramesInFlight(uint32_t)
IEvsCamera.startVideoStream(IEvsCameraStream)
IEvsCamera.doneWithFrame(BufferDesc)
IEvsCamera.stopVideoStream()

IEvsCameraStream.deliverFrame(BufferDesc)
```

`BufferDesc` 关键字段：

```text
bufferId
width / height / format / usage / stride
memHandle: hidl_handle（native_handle，含 gralloc fd）
```

## 3. 必须先验证的 3 个风险

| # | 风险 | 通过标准 | 失败后的退路 |
| --- | --- | --- | --- |
| 1 | HAL 是否允许多客户端 | 原生 360 关闭 / 打开两种状态下都能 `openCamera` + 出帧 | 独占时只在 360 关闭时使用，EVCam 录制期间不显示原生 360 |
| 2 | gralloc 帧能否映射 | 探针能 mmap / `GraphicBufferMapper::lock` 读到真实画面 | 改用 `AHardwareBuffer` / `GraphicBufferMapper` |
| 3 | P / ACC OFF 是否持续出流 | 连续 60 秒帧计数持续增长 | 只在 ACC ON / R 挡可用，或需要车辆供电改造 |

## 4. 第一步：`evs_client_probe`

### 4.1 目标

只验证，不接 EVCam：

```text
连接 IEvsEnumerator
  -> getCameraList() 打印 camera id
  -> openCamera(第一个)
  -> setMaxFramesInFlight(4)
  -> startVideoStream(callback)
  -> 收 100 帧
  -> 打印每帧 w/h/format/stride/fd
  -> 映射并 dump 一帧 /data/local/tmp/evs_probe.raw
  -> 连续跑 60 秒，打印帧率
  -> stopVideoStream / doneWithFrame
```

### 4.2 代码位置建议

```text
avm_probe/evs_client_probe.cpp
avm_probe/build_evs_client_probe.sh
```

### 4.3 编译难点与可选路径

1. **首选**：找到/生成 HIDL 1.0 C++ 头文件（`IEvsEnumerator.h`、`IEvsCamera.h`、
   `IEvsCameraStream.h`、`types.h`），用 NDK 编译，链接设备上的
   `android.hardware.automotive.evs@1.0.so`。
2. **备选 A**：AOSP 拉 `hardware/interfaces` + 编 `hidl-gen`（macOS 上需要自己编）。
3. **备选 B**：手写最小 HIDL 客户端（`libhidlbase` + 原始 `Parcel`），按 IDL 顺序
   `transact`；工作量最大，但不依赖 generated headers。
4. **不推荐**：Java HIDL（设备上没有现成 `evs@1.0-java`，且 gralloc fd 在 Java 层不好映射）。

### 4.4 探针验收输出

```text
camera list: [...]
openCamera ok: id=...
frame #1: w=1280 h=800 fmt=0x56595559 stride=2560 fd=...
dump ok: /data/local/tmp/evs_probe.raw (2048000 bytes)
60s frames: 1500
```

把 raw 拉回电脑转成图片，确认是左/右/前/后中的某一路真实画面。

## 5. 第二步：`evs_camera_daemon`

探针通过后：

```text
main:
  -> 连接 IEvsEnumerator
  -> getCameraList
  -> 打开 4 路（按实测 id 映射）
  -> 每路 startVideoStream
  -> 收到 deliverFrame：
       拷贝/映射 BufferDesc
       按现有协议发到 @evcam_evs
       doneWithFrame
  -> 断线/无帧自动重启
  -> 监听 @evcam_evs，客户端断开不影响相机
```

协议保持不变：

```text
magic=0x45564331, camera_id, width, height, format, stride, size, flags, timestamp_ns
+ size 字节 YUYV
```

EVCam 端 `EvsRawClient` 已实现，不需要改。

### 5.1 机位映射

用户实车确认：

```text
cam0 = 后
cam1 = 右
cam2 = 左
cam3 = 前
```

daemon 直接按这个映射发 `camera_id`；EVCam 的
`EvsRecordingManager.POSITIONS = {"back","right","left","front"}` 已对应。

### 5.2 启动方式

| 方式 | 是否改系统 | 说明 |
| --- | --- | --- |
| 每次开机 ADB 跑 `start_evs_daemon.sh` | 否 | 和现在 hook 一样，但 daemon 不依赖原生 360，跑起来就能持续录 |
| init `.rc` / Magisk 模块 | 是 | 真正开机即用；需要用户确认是否接受 |

## 6. EVCam 侧现状（已完成，不需要重做）

- `EvsRawClient`：读 socket、YUYV 预览、`RawListener` 给录制器
- `EvsVideoRecorder`：YUYV → NV12 → MediaCodec H.264 → MediaMuxer
- `EvsRecordingManager`：四路分段、命名、`StorageCleanupManager.cleanupNow()`
- `MainActivity`：
  - EVS 状态条
  - 断流 3 秒自动重新请求 AVM（`requestNativeAvm`）
  - 打开 App 自动 armed，收到第一帧开始录
- 已实测：1280x800 MP4、60 秒连续段、抽帧正常

## 7. 下次连接 ADB 后的检查清单

```bash
# 1. 找设备（IP 会漂）
adb mdns services
# 或扫当前网段 5555

adb connect <IP>:5555
adb root
adb devices -l

# 2. 确认当前是 stock 还是 hooked
adb shell 'pidof evsapp evsrenderengine com.kooo.evcam'
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# 3. 如果要继续 hook 方案
./avm_probe/start_evs_capture.sh

# 4. 如果要开始方案 2
#    先写/编译 evs_client_probe，再实车跑
```

## 8. 当前代码/交付物状态（2026-11-14 晚）

```text
分支：feature/reverse-engineering
最新提交：
  a6bab4d docs: note reboot/hook dependency for blank page
  03736a7 feat: add EVS status overlay and AVM keep-alive
  07b5f12 docs: archive EVS recording session memory and issues
  16bbb69 fix: swap EVS front and back camera mapping
  f60eccb feat: record four EVS lanes into EVCam storage

APK（已编译，未安装成功，因 ADB offline）：
  /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam/EVCam-evsrec-v1.7.3-20261114-release.apk
  versionName: 1.7.3-test-11141820
  versionCode: 94
  SHA-256: 97bf921194f9e085252c18fe05a6c1cbc8302f1a56b9fbe012db74a7c8b5953b

车机上大概率还是：
  1.7.3-test-11141332（versionCode 93）
```

## 9. 暂停说明

用户要求先暂停，等下次连接 ADB 后继续。

恢复时优先做：

1. 确认 ADB 和车机状态（stock / hooked / daemon）；
2. 装 v94（如果还没装）；
3. 决定是否直接开始方案 2 的 `evs_client_probe`；
4. 如果暂时不写 HIDL 客户端，就继续用 hook + 原生 AVM，验证前后映射和 24h 录制。
