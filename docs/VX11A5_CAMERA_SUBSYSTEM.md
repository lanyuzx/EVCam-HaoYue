# VX11-A5 摄像头子系统全景（26 款豪越 L）

> 目的：沉淀车机摄像头从硬件到 App 的完整底层逻辑，为后期优化开发做准备。
> 采集日期：2026-11-26，实车 VX11-A5 / IHU631G，Android 9（API 28），SELinux Permissive。
> 配套文档：`EVS_VX11A5_ANDROID9_NOTES.md`（排查）、`EVS_VX11A5_ENGINE_PROBE.md`（逆向与 hook）。

---

## 1. 设备画像

| 项 | 值 |
|---|---|
| 型号 / 设备 | VX11-A5 / IHU631G |
| 平台 | MediaTek `ECARXP`（MT8666 系，`xecarx`），Android 9 / API 28 |
| 系统 | `PQ2A.190405.003` `user/test-keys`，SELinux **Permissive** |
| 屏幕 | 1920×1080 @160dpi |
| ECU | 硬件 `HW0VX110708A0001` / 软件 `SW0VX110427H126300000` / MCU `IHU631G0427AEO` |
| ECARX 平台 | `ECARX_E02_C2_V1.0` |
| VIN | L6T7922Z7SY853030 |
| ADB | 车机热点 `192.168.43.x`，`persist.adb.tcp.port=5555`（热点 IP 会漂移，需 `arp` 重发现） |

---

## 2. 摄像头硬件拓扑

四路环视摄像头 → 串行解串 → MIPI CSI → MTK ISP → 合成 5120×800 横幅。

关键证据：`/vendor/lib64/` 下存在三类**解串器/解码器驱动库**：

| 芯片 | 协议 | 推断 |
|---|---|---|
| `libCamera_max9286mipiyuv_*` | GMSL1 | MAX9286 四路 GMSL 解串器 |
| `libCamera_max96722mipiyuv_*` | GMSL2 | MAX96722 解串器 |
| `libCamera_rn6752mipiyuv_*` | AHD 模拟 | RN6752 AHD 解码器 |

说明：不同车机批次可能用不同串行方案（`persist.camera.type=2` 可能指示当前方案），
但最终都汇成**同一路 MIPI 输入到 ISP**，产出 5120×800 YUYV 横幅，四路各占 1280 宽。

`/dev` 节点（MTK 相机硬件）：

```
camera-isp / camera-mfb / camera-dip / camera-dpe / camera-owe / camera-rsc
camera-wpe / camera-fdvt / kd_camera_hw / MTK_SMI / ion
```

`/sys`：`kd_camera_hw1@1a040000`、`ispdrv`、`camera-fdvt`。

---

## 3. 三条取流通路（核心结论）

| 通路 | 可行性 | 说明 |
|---|---|---|
| **A. Camera2** | ❌ 0 路 | `dumpsys media.camera`：`Number of camera devices: 0`，环视不暴露给 Camera2 |
| **B. EVS HAL 直连** | ❌ 单客户端 | `IEvsEnumerator::openCamera` 能成功，但 vendor 只给原生管线下发 buffer，第三方 `no enq buf` |
| **C. hook 镜像（当前）** | ✅ | 注入 `evsengine`，GOT 拦 `hidl_handle::operator=`，镜像横幅到 `@evcam_evs` |

通路 B 失败的底层原因：`vendor.evs-hal`（`android.hardware.automotive.evs@1.0-service`）内部走
`LiteCameraDevice`，其 buffer 队列只被原生 `evsengine` 的 `CameraDeviceClient` 正确初始化；
第三方 `startVideoStream` 返回 0 但内核 `[ISP] CAMB Lost p1 done_N` 每帧丢弃（无 buffer 入队）。

---

## 4. 软件栈分层

```
[App] com.ecarx.parking (OneOSAvmApp, "360全景影像")
   │  com.geely.sdk.avm (Geely AVM SDK)
   │    └─ EAS 框架 IEASFrameworkService → 模块 "avm"/"AvmService"（方法 openAvm/switchAvmView…）
   │  com.ecarx.xui.adaptapi.dvr (DVR API，本车 dormant)
   ▼
[引擎] /system/bin/evsengine（root, seclabel evsengine）
   │  bdstar.render.engine（EvsEngineServer, binder 133）
   │    ├─ libevs_service.so：CameraDevice / CameraDeviceClient / EvsEngineServer
   │    └─ libevs_render.so：RenderPipeline / RenderSdk（ArcSoft 拼接渲染）
   │         ├─ libarcsoft_avm_algo.so / libarcsoft_avm_sdk.so（ArcSoft AVM 算法）
   │         └─ libmtkavm*.so（MTK AVM：libmtkavm/libmtkavmalgo/libmtkavmcalib/libmtkavmproc…）
   ▼
[应用逻辑] /system/bin/evsapp（root, seclabel evsapp）
   ▼
[HAL] vendor.evs-hal = /vendor/bin/hw/android.hardware.automotive.evs@1.0-service
   │  android.hardware.automotive.evs@1.0::IEvsEnumerator/EvsEnumeratorHw
   │  vendor.mediatek.hardware.avm@1.0（MTK 自研 AVM HAL，本车未注册使用）
   │  LiteCameraMgr / LiteCamDev / LiteCameraDevice
   ▼
[驱动] MTK ISP + MAX9286/MAX96722/RN6752 解串器
```

关键：`evsengine` 是**唯一真正持有 EVS 帧的进程**，`evsapp` 是控制/UI，App 只通过 SDK/EAS 框架间接操作。

---

## 5. 服务 / 二进制 / 库清单

### 5.1 init 服务

| 服务 | 二进制 | user | class | 说明 |
|---|---|---|---|---|
| `evsengine` | /system/bin/evsengine | root | hal, prio -20 | 渲染引擎（帧源） |
| `evsapp` | /system/bin/evsapp | root | core | AVM 应用逻辑/UI |
| `vendor.evs-hal` | /vendor/bin/hw/…evs@1.0-service | automotive_evs | hal | EVS HAL |
| `evs_manager` | /vendor/bin/android.automotive.evs.manager@1.0 | automotive_evs | hal | EVS manager，`onrestart restart evs_app` |
| `mtkfastavm` | /system/bin/mtkfastavm | system | main, oneshot disabled | MTK AVM（未启用） |
| `cameraserver` | /system/bin/cameraserver | — | — | Camera2（0 路） |

### 5.2 binder 服务（`service list`）

| # | 服务 | 接口 |
|---|---|---|
| 2 | car_service | android.car.ICar |
| 10/90 | media.camera(.proxy) | ICameraService |
| 91 | ecarxappservice | IEcarxAppManager |
| 129 | ecarx_core | IECarXPowerProvider |
| 133 | **bdstar.render.engine** | IEvsEngineServer（厂商自定义） |

### 5.3 关键 .so（`/vendor/lib64` + `/system/lib64`）

| 库 | 作用 |
|---|---|
| libevs_service.so | CameraDevice/CameraDeviceClient/EvsEngineServer |
| libevs_render.so | RenderPipeline/RenderSdk（渲染 + ArcSoft 拼接） |
| libevs_client_jni.so / libevs_graphics.so / libmtkevsclient.so | EVS 客户端封装 |
| libarcsoft_avm_algo.so / libarcsoft_avm_sdk.so | ArcSoft AVM 算法 |
| libmtkavm.so / libmtkavmalgo / libmtkavmcalib / libmtkavmfunction / libmtkavmpd / libmtkavmproc / libmtkfastavm_controller | MTK AVM |
| vendor.mediatek.hardware.avm@1.0.so | MTK AVM HAL |
| libCamera_max9286/96722/rn6752mipiyuv_*.so | 解串器相机驱动 |
| libcam.halisp / libcamdrv_isp / libcamalgo.ispfeature | MTK ISP |
| android.hardware.automotive.evs@1.0.so | EVS HIDL 接口 |

### 5.4 MTK 相机 HAL（lshal）

```
android.hardware.camera.provider@2.4（mediatek）
vendor.mediatek.hardware.camera.{bgservice,ccap,frhandler,lomoeffect,security}@1.0
android.hardware.automotive.vehicle@2.0（VHAL）
```

---

## 6. 关键属性（getprop）

| 属性 | 值 | 含义 |
|---|---|---|
| `evs.camera.power` | 1 | EVS 相机上电 |
| `evs.camera.request` | 2 | EVS 相机请求状态（2 表示？） |
| `VIDEO_REQUEST_AVM` | 0/1 | 原生 360 请求（边沿检测用） |
| `vendor.evs.status.err` | 1 | vendor EVS 错误状态（非零但 hook 可用） |
| `vendor.camera.error` | 2 | 相机错误状态 |
| `persist.camera.type` | 2 | 相机方案类型 |
| `ro.ecarx.os_avm_qb_supported` | 1 | 支持 AVM 画质 |
| `init.svc.evsengine` | stopped | **注意**：hook 注入后 init 仍认为 stopped（hook 用 setsid 启动，不经 init） |

---

## 7. 帧数据契约（BufferDesc，Android 9 实测）

`BufferDesc` 布局（与 Android 11 旧 hook 假设不同）：

| 偏移 | 字段 | 实测值 |
|---|---|---|
| 0x00 | width | 5120 |
| 0x04 | height | **720（假值，真实是 800）** |
| 0x08 | stride | 5120（像素） |
| 0x0c | pixelSize | 0 |
| 0x10 | format | 0x14 |
| 0x14 | usage | 0x0f |
| 0x18 | bufferId | 递增 |
| 0x20 | memHandle | hidl_handle，numFds=1，fd 为 dma-buf |

真实横幅：**5120×800 YUYV（2B/px）**，`fd lseek` = 8192000 字节（=5120×800×2）。
四路各 1280×800；机位顺序沿用 24/25 的 `cam0=back, cam1=right, cam2=left, cam3=front`。

---

## 8. 逆向 API 清单

### 8.1 libevs_service.so 导出（关键）

```
EvsEngineServer::instantiate / openCamera / setPreviewParam(sp<Surface>,CAMERA_ID,const char*)
EvsEngineServer::setEvsServiceListener(sp<IBinder>) / configureEvsPipeline
EvsEngineServer::setAvmAction / setVehicleParam / setTouchEvent / notifyClient / newFrameAvailable
CameraDeviceClient::openCamera/closeCamera/getNewFrame/setStatusListener/isCameraOpen/getAvmCameraStatus
CameraDevice::deliverFrame/doneWithFrame/startStream/getNewFrame/newFrameAvailable
android::openCameraImpl(CAMERA_ID) / updateFrame(CAMERA_ID) / notifyClient
```

### 8.2 libevs_render.so 导出（关键）

```
RenderSdk::startRenderPipeline(CAMERA_INFO&, CAMERA_CONTROL_HANDLER*)
RenderPipeline::setPreviewParam(sp<Surface>,CAMERA_ID,const char*)   // 按槽：+0x10 avm / +0x58 rvc / +0x48 dvr
RenderPipeline::startUpCamera / updateVideoLoop / drawFrame(BufferDesc,CAMERA_ID)
RenderPipeline::drawFrameInsideAvm / InsideRvc / InsideCamera
RenderInit / ConfigUtils::parseCameraId / getCameraConfig / getSurfaceFormat
```

### 8.3 bdstar.render.engine onTransact code 表

只接受 code 1–7（`sub w8,w1,#1; cmp w8,#6` 跳转表 @文件偏移 0x2BE80）：

| code | 特征 | 方法（vtable 槽） |
|---:|---|---|
| 1 | readCString | openCamera (`+0x28`) |
| 2 | 未确认 | 疑似 setPreviewParam |
| 3 | 2×int32 | setAvmAction (`+0x30`) |
| 4 | 3×int32 | setTouchEvent (`+0x38`) |
| 5 | StrongBinder | setEvsServiceListener (`+0x40`) |
| 6 | 未确认 | 疑似 setVehicleParam |
| 7 | 未确认 | 疑似 notifyClient |

接口描述符：`IEvsEngineServer::descriptor` 为 BSS 指针，运行时赋值；`getInterfaceDescriptor()` = `ldr [0x4f050]`。库内字符串 `evs.engine.callback` 可能即描述符（待确认）。

### 8.4 配置文件

`/system/etc/automotive/evs_engine/engine_config.json`：单摄像头 `avm`，三功能 avm(1920×936)/rvc(1176×720)/dvr(1920×800)，仅 avm `available:1`。

---

## 9. hook 机制（当前方案）

- 目标符号：`android::hardware::hidl_handle::operator=(hidl_handle const&)`（`_ZN7android8hardware11hidl_handleaSERKS1_`）。
- 方式：LD_PRELOAD `evs9_hook.so` 注入 `evsengine`，构造函数里 `dl_iterate_phdr` + 扫 GOT 槽打补丁
  （补丁目标 = 引擎可执行文件 + `libevs_service.so`，因为调用点在 `CameraDeviceClient::updateFrame`）。
- 拦截点：`x0=self`（队列 hidl_handle）、`x1=desc+0x20`（帧 native_handle）→ mmap dma-buf → 切 4 路 → 发 `@evcam_evs`。
- 缺失符号兼容：`memfd_create`（syscall 279）、去 std::（pthread）、`evsengine` 进程名。
- 4 槽队列（8 容量）+ 10fps 节流 + 撕裂检测（双拷贝比对）。

---

## 10. 已知坑 / 结论（后期开发必读）

1. **EVS HAL 是单客户端**：第三方 `openCamera` 抢断原生流且拿不到 buffer。
2. **`desc.height=720` 是假的**，真实 buffer 5120×800（以 fd 大小为准）。
3. **hook 单客户端 vs App 双客户端**：预览 + 录制两个 `EvsRawClient` 会互踢连接（待改多客户端广播）。
4. **`init.svc.evsengine` 恒为 stopped**：hook 用 setsid 启动不经 init，诊断时别被误导。
5. **hook 注入会短暂打断原生 360**（stop evsapp/evsengine 再起，约 2–3 秒）。
6. **车机热点 IP 漂移**（.9/.118/.133…），adbd 掉线需 `arp` 重发现。
7. **`vendor.camera.error=2` / `vendor.evs.status.err=1`**：非零但 hook 录制正常，属 vendor 自留状态位。
8. **LicenseManager / TrialManager**：首次安装只有 1 天试用；v154 起只接受按安装码生成的 9 位注册码，固定通用码、旧 6 位码和长授权码全部移除。

---

## 11. 优化方向（备查）

- [ ] hook 改多客户端广播（预览+录制并存，不互踢）。
- [ ] 确认 `dvr` 功能能否启用（config `available:0`，启用需改 /system，违反不改系统约束）。
- [ ] 探索 `vendor.mediatek.hardware.avm@1.0`（MTK 自研 AVM HAL，可能提供更优通路）。
- [ ] 探索 `evs.engine.callback` 描述符与 code 2（setPreviewParam）——若可挂 dvr Surface 则能绕开 hook。
- [ ] 帧率/码率：hook 10fps，EvsVideoRecorder 再采样；可评估 hook 直接出 20fps。
- [ ] 撕裂检测的 20ms 双拷贝延迟能否优化（如 DMA_BUF_SYNC 更精确的 fence）。
- [ ] 车机休眠/热点稳定性：考虑 USB 直连优先。
