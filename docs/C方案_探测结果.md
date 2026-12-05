# C 方案探测结果：360 期间能否继续录像

> 2026-12-05，VX11_A3 / 豪越 L，Android 11。通过 `adb connect 172.20.10.2:5555` 实测。
> 车机当时**未安装 EVCam**，探测使用手动推入 `/data/local/tmp` 的 daemon/探针，结果代表固件与 EVS HAL 行为，不代表 App 装机状态。
> 相关方案见 [C方案_360期间继续录像_备用EVS摄像头.md](C方案_360期间继续录像_备用EVS摄像头.md)，星瑞对照见 [调研_25款星瑞车伴_3.1.17_APK.md](调研_25款星瑞车伴_3.1.17_APK.md)。

## 结论

1. **备用摄像头方案（C 方案）在本固件不可行。** `apa`、`rvc` 只是 EVS 配置里的条目，对应的 V4L2 设备不存在或为空。
2. **`avm` 不能双消费者同时出帧。** EVS HAL 在打开新 camera 时会 `Killing previous camera because of new caller`，并暂停原 capture thread。后打开的一方拿到画面，先打开的一方停止收帧。
3. **被抢走的原车 360 不会自动恢复。** 停掉抢占方后没有看到引擎重新 `startVideoStream`，360 画面停在最后一帧；需要退出并重开 360 应用（有时需 force-stop）。
4. 因此豪越 L 上「原车 360 正常 + EVCam 同时连续录像」不能靠共享 `avm` 或备用 camera 实现。现有「检测到 360 就停顿并释放 daemon」仍是唯一稳定路径。
5. 唯一可能改变结构的是**成为原厂渲染服务的画面消费者**（类似星瑞），即接入 `evs.render.engine` 的 Surface 预览路径；其可行性和是否影响原车 360 显示尚未验证。

## 证据

### 1. EVS camera 列表与物理设备

```text
camera[0]=avm
camera[1]=apa
camera[2]=rvc
```

物理节点只有两个：

```text
/dev/video0vicam   se-vicam
/dev/video6cif     se_cif.6.capture
```

`avm` 正常出流时，HAL 日志显示实际采集 `/dev/video6cif`，约 26 fps；BufferDesc 报 1280×3200、stride=1280，与既有结论一致：厂商 w/h/stride 不可信，真实布局仍按 5120×800 四路横幅处理。

### 2. `apa` / `rvc` 打开失败

打开 `apa`：

```text
EVS_HAL: EvsCamera::EvsCamera  cameraId = apa
V4L2Camera: [openCamera 76] Camera[0] opening /dev/video12cif: No such file or directory failed
EVS_HAL: [openCamera 58] Unable to Initialize camera
startVideoStream failed
```

打开 `rvc`：

```text
EVS_HAL: EvsCamera::EvsCamera  cameraId = rvc
V4L2Camera: [connectDevice 202] connect:
V4L2Camera: [openCamera 76] Camera[0] opening : No such file or directory failed
startVideoStream failed
```

`/dev/video12cif` 不存在，`rvc` 的设备路径直接为空。两者都无法在 360 空闲时出帧，更无法在 360 占用 `avm` 时接替录像。

### 3. 双客户端打开 `avm`：第二个客户端会杀死第一个

已有一个 daemon 正常收帧（21:16:39，`frames=100`）时，21:16:44 再启动第二个 `avm` 客户端：

```text
21:16:44.627 W/...evs@1.0-service: Killing previous camera because of new caller
21:16:44.664 D/V4L2Camera: [captureThread 141] Camera[0]capture thread paused
21:16:44.770 I/EvsClientProbe: startVideoStream ok
21:16:45.771 I/EvsClientProbe: initial frames=24
21:16:56.7  （关闭第二个客户端） capture thread paused
```

- 第二个客户端从 21:16:44 到 21:16:56 稳定收帧（约 25 fps）。
- 原 daemon 从 21:16:39 之后再没有打印过新的 `frames=`；关闭第二个客户端后再等 20 秒，仍未恢复，直到被杀掉。
- 反过来先启动 probe、再启动 daemon，结果同样：后启动的一方收帧，先启动的一方停止。

所以「多客户端可以注册」和「两个消费者同时收帧」是两件事。HAL 在每次 `openCamera` 时执行单路仲裁，后到者替换先到者。

### 4. 原车 360 与 daemon 互相抢占：画面冻结可用像素差证明

原车 360 正在显示并出流时（`VIDEO_REQUEST_AVM=1`、`evs_app.camera_status=15`，HAL `calculateFrameRate` 约 26 fps），对屏幕画面做两次间隔 1.4 秒的截图，统计视频区域的平均绝对像素差：

| 状态 | 视频区域平均差（R/G/B） | 说明 |
|---|---|---|
| 360 单独运行 | 0.749 / 0.625 / 0.775 | 传感器噪声和编码变化，画面在动 |
| 启动 EVCam daemon 后 | 0.0 / 0.0 / 0.0 | 画面完全静止；同时 daemon `frames=100` 正常增长 |
| 杀掉 daemon 后 10 秒 | 0.0 / 0.0 / 0.0 | 360 没有自动恢复，仍停在最后一帧 |

启动 daemon 时 HAL 同步打印：

```text
Killing previous camera because of new caller
Camera[0]capture thread paused
EvsCameraDaemon: frames=100
```

注意：daemon 被抢占后，HAL 的 `calculateFrameRate` 仍会继续打印 26 fps，这只是 V4L2 采集线程的状态，不能当作 360 或第二个消费者仍在收帧的证据。

这与历史「挂倒挡后原车 360 卡死」一致，根因在 HAL 的单路仲裁，不在 App 的暂停逻辑。

### 5. 旧记录里的「共存」为什么不等于双消费者可用

[EVS_HAL_CLIENT_PROBE.md](EVS_HAL_CLIENT_PROBE.md) 第 5 节的记录是：

```text
daemon 正常出帧（帧=880/880/880/880）
车机 UI：打开设置正常、返回 EVCam 正常
lshal: android.hardware.automotive.evs@1.0 ... 1/3
说明 daemon 与原生服务可以共存（多客户端）
```

当时验证的是 **daemon 能出帧、系统 UI 不崩、lshal 里能看到客户端**，没有验证原车 360 画面是否仍在刷新。今天的像素差测试补上了这一项：daemon 出帧时，360 窗口仍可显示，但画面是冻结的。这正是「看起来共存、实际已被抢占」的情况。

### 6. `evs.render.engine` 的 Surface 接口

`service list` 可见 `evs.render.engine`。二进制字符串显示这些 Binder 事务：

```text
START_PREVIEW_AVM surface: g_sur_avm
STOP_PREVIEW_AVM
SET_PREVIEW_MODE_AVM type mode vertical
RVC_PREVIEW_START surface: g_sur_avm
```

它只用单个 `g_sur_avm` 作为渲染目标，没有看到独立的 DVR/第二消费者接口。历史记录中 `START_PREVIEW_AVM` 返回成功但 ImageReader 无帧，尚不能证明可安全旁路取流。

## 对现有实现的影响

- 保留 `pauseForAvm()`：检测到 360/倒车即停录并释放 daemon，退出后延迟恢复。这是本固件唯一不会让原车 360 卡死的路径。
- 不建议实现 C 方案的备用摄像头切换：没有可用 camera，也没有第二路物理输入。
- 不建议做「不杀 daemon、只停编码」：HAL 不会因为 App 停止读取就保留画面，360 仍会抢走 camera，恢复时同样要重开。
- 若要进一步缩短空档，可优化的是停顿/恢复的时序（更早释放、更快重建分段），但无法消除 360 期间的录像空白。

## 后续可选方向（都需要单独决策）

1. **接入 `evs.render.engine`**：逆向 `START_PREVIEW_AVM` 的参数与生命周期，确认能否在不替换原车显示 Surface 的前提下拿到帧；若只能替换，则会影响原车 360，不能采用。
2. **Hook 原厂渲染进程**：在 `evsrenderengine`/`evsapp` 内截获帧。历史上 hook 方案出现过停流和黑屏，风险和兼容性最高。
3. **录 360 屏幕**：用 MediaProjection/SurfaceControl 录原车 360 画面。画质与 UI 元素会进入视频，且此前已明确不作为默认方案。
4. **维持现状**：360 期间暂停，退出后恢复；把资源投入到画质、稳定性和 U 盘转存。

## 现场状态

- 探测进程已全部结束；`evs_camera_daemon` 未运行。
- 原车 360 应用已 force-stop，当前在 Launcher。
- 临时探针留在 `/data/local/tmp`：`evs_client_probe`、`evs_camera_daemon`、`evs_probe_cam_apa`、`evs_probe_cam_rvc`。
