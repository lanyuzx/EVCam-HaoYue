# VX11-A5 厂商引擎（bdstar.render.engine）探测记录

> 2026-11-25，分支 `feature/haoyue-l-2026`
> 前置结论见 `EVS_VX11A5_ANDROID9_NOTES.md`：EVS HAL 直连方案不可用。
> **安全约束：不修改系统分区、不停止/重启系统服务、不触碰原生 360 的 `avm` 预览槽。**

## 1. 入口

| 项 | 值 |
|---|---|
| binder 服务名 | `bdstar.render.engine`（`service list` 编号 133） |
| 服务端类 | `android::EvsEngineServer`（`BnInterface<IEvsEngineServer>`） |
| 实现库 | `/system/lib64/libevs_service.so` → `/system/lib64/libevs_render.so` |
| 接口描述符符号 | `android::IEvsEngineServer::descriptor` |
| 客户端代理 | `android::BpEvsEngineServer`（在库内） |

## 2. 导出 API（已确认）

```text
EvsEngineServer::openCamera(const char*)
EvsEngineServer::setPreviewParam(sp<Surface>, CAMERA_ID, const char* function)
EvsEngineServer::setEvsServiceListener(sp<IBinder>)
EvsEngineServer::configureEvsPipeline()
EvsEngineServer::setAvmAction(int, int)
EvsEngineServer::setVehicleParam(int, vector<int>|vector<float>)
EvsEngineServer::setTouchEvent(int, int, int)
EvsEngineServer::notifyClient(int, vector<int>, int)
EvsEngineServer::newFrameAvailable(CAMERA_ID, int)

CameraDeviceClient::openCamera(CAMERA_ID) / closeCamera / getNewFrame
CameraDeviceClient::setStatusListener(sp<IStatusListener>)
CameraDeviceClient::isCameraOpen / getAvmCameraStatus / getErrorStatus

RenderPipeline::setPreviewParam(sp<Surface>, CAMERA_ID, const char*)
RenderPipeline::startUpCamera(CAMERA_INFO&) / updateVideoLoop(CAMERA_ID)
RenderPipeline::drawFrame(BufferDesc, CAMERA_ID)
RenderPipeline::drawFrameInsideAvm / InsideRvc / InsideCamera
RenderSdk::startRenderPipeline(CAMERA_INFO&, CAMERA_CONTROL_HANDLER*)
```

## 3. 相机配置（只读）

路径：`/system/etc/automotive/evs_engine/engine_config.json`

```json
{
  "cameras": [
    { "cameraId": "avm", "function": "avm", "videoWidth": 5120, "videoHeight": 800,
      "surfaceWidth": 1920, "surfaceHeight": 936, "format": "yuyv", "surfaceFormat": "rgba", "available": 1 },
    { "cameraId": "avm", "function": "rvc", "surfaceWidth": 1176, "surfaceHeight": 720, "available": 0 },
    { "cameraId": "avm", "function": "dvr", "surfaceWidth": 1920, "surfaceHeight": 800, "available": 0 }
  ]
}
```

要点：

- 只有一个真实摄像头 `avm`，5120×800 YUYV（与 24/25 款一致）。
- 厂商把它复用成三种**功能**：`avm`（预览）、`rvc`（倒车）、`dvr`（记录）。
- 目前只有 `avm` 功能 `available:1`，`rvc`/`dvr` 都是 0。

相关只读状态文件：

```
/sys/devices/platform/odm/odm:internel_avm/avm_link_status   → "f"
/sys/devices/platform/odm/odm:internel_avm/err_status        → 0
```

## 4. `setPreviewParam` 语义（反汇编确认）

`RenderPipeline::setPreviewParam(sp<Surface>, CAMERA_ID, const char* name)`：

1. 打印日志；
2. 用 `name` 前 3 字节与 `"avm"` / `"rvc"` / `"dvr"` 比较（`strncmp`，长度 3）；
3. 三个分支分别把 Surface 存到**不同成员**：
   - `this+0x10` ← avm
   - `this+0x58` ← rvc
   - `this+0x48` ← dvr
   存储方式是 `incStrong(new)` → `decStrong(old)`，即**按槽替换**；
4. 名称不匹配时，遍历 `this+0x60..0x68` 的相机列表，按 `cameraId` 匹配后调用该相机的函数指针
   （`[handler+0x50]`），参数为 surface、format、2、width、height；
5. `this+0xd0`（设备客户端）为空时直接返回 `0x80000000`。

**安全结论**：只要 `name != "avm"`，就不会替换原生 360 的预览面。因此理论上可以只在 `dvr` 槽挂自己的 Surface。

## 5. 待验证的假设

| # | 假设 | 验证方式 | 风险 |
|---|---|---|---|
| H1 | 给 `dvr` 槽设置 Surface 后，引擎会把 5120×800 画面缩放到 1920×800 渲染进去 | binder 调用 `setPreviewParam(surface, id, "dvr")` 后用 ImageReader 收帧 | 中：可能触发管线重建 |
| H2 | `available:0` 会阻止 `dvr` 功能启动 | 同上；若失败再评估（**不允许改 /system 配置**） | — |
| H3 | `CameraDeviceClient::openCamera` 会抢占唯一的 HAL 流 | 不测（已由 EVS HAL 实验证明会抢断） | 高，禁止 |

## 6. 运行时观测通道（只读）

`evsengine` 每秒输出一行，可用来判断流状态与调用影响：

```
EvsEngineServer: checkCameraLoop camera status(15) error(0) stream(1), mCameraLockValue(15)
```

- `stream(1)`：当前有流在跑（原生 360 正常时恒为 1）。
- `error(0)`：无错误。
- `status(15)` / `mCameraLockValue(15)`：位掩码，含义未解码（疑似 avm/rvc/dvr 三路 + 状态位）。

采样命令：

```bash
adb logcat -d | grep EvsEngineServer | tail -5
```

## 7. 接口描述符与 transaction code（静态已解出 code 表）

`BnEvsEngineServer::onTransact` 的调度结构：

```
sub w8, w1, #1        ; code - 1
cmp w8, #6
b.hi default          ; 只接受 code 1..7
跳转表 @ vaddr 0x2EE80（文件偏移 0x2BE80）
```

| code | 反汇编特征 | vtable 槽 | 对应方法（推断） |
|---:|---|---|---|
| 1 | `readCString` | `[+0x28]` | `openCamera(const char*)` |
| 2 | 待确认（0x18820） | ? | **疑似 `setPreviewParam`** |
| 3 | 读 2 个 int32 | `[+0x30]` | `setAvmAction(int,int)` |
| 4 | 读 3 个 int32 | `[+0x38]` | `setTouchEvent(int,int,int)` |
| 5 | `readStrongBinder` | `[+0x40]` | `setEvsServiceListener(sp<IBinder>)` |
| 6 | 待确认（0x18910） | ? | 疑似 `setVehicleParam` |
| 7 | 待确认（0x189C0） | ? | 疑似 `notifyClient` / `newFrameAvailable` |

每个 case 的第一条指令都是 `Parcel::checkInterface(binder)`，因此请求 Parcel 必须携带正确的接口 token。

**解决 descriptor 的办法（待设备在线时执行）**：Android 的 `IBinder.getInterfaceDescriptor()`
会向远端 binder 发送 INTERFACE_TRANSACTION 并返回服务端描述符，无需静态知道字符串。
计划用 App 内 Java 代码：

```java
IBinder b = ServiceManager.getService("bdstar.render.engine");
String desc = b.getInterfaceDescriptor();     // 只读，零风险
Parcel data = Parcel.obtain();
data.writeInterfaceToken(desc);
```

确认 desc 后，再决定是否发 code 2。

> 结论：code 表已经拿到，剩两件事：确认 code 2 的 Parcel 顺序、确认 descriptor。
> 两者都可以用**只读**方式完成，不需要任何写操作。


## 8. Phase 1 反编译结论（jadx，OneOSAvmApp.apk）

| 项 | 结论 |
|---|---|
| 包名 | `com.ecarx.parking`（`360全景影像`），APK `/system/app/OneOSAvmApp/OneOSAvmApp.apk` |
| 取流方式 | 通过 Geely AVM SDK（`com.geely.sdk.avm`）→ EAS 框架（`IEASFrameworkService`，模块 `avm` / `AvmService`） |
| 调用的方法 | `openAvm` / `closeAvm` / `switchAvmView` / `switchAvmDimension` …（`AvmServer.Method`） |
| Surface 传递 | **App 侧不传 Surface**，由框架服务端处理；App 里搜不到 `setPreviewParam` / `setSurface` |
| DVR 出口 | `com.ecarx.xui.adaptapi.dvr`（`SERVICE_DVR="dvr"`）与 `engine_config.json` 的 `dvr` 功能存在，但 **设备上无 DVR 应用、`available:0`、无 dvr 相关属性** → 休眠状态 |
| 设备服务 | `service list` 里只有 `bdstar.render.engine`；无 `AvmService`/`dvr`/`eas` 独立 binder 名 |

**Phase 1 总结论**：

1. 原生 360 的取流链路是「App → EAS 框架(avm) → `bdstar.render.engine` → `setPreviewParam(...,"avm")` → EVS HAL」，App 不直接碰引擎；
2. `dvr` 槽在固件里是关闭的（`available:0`，无消费方应用），启用它属于改系统；
3. **方案 C（第三方挂 dvr/avm 槽取流）在当前固件下没有可用的只读出口**——要么替换 avm（破坏原生 360），要么启用 dvr（改系统），均违反约束。

因此方案 C 到此为止，转 **方案 B（hook `evsengine` 镜像帧）** 或 **SurfaceFlinger 只读镜像**。

## 10. 方案 B：hook `evsengine` 镜像帧（进行中）

### 旧 hook 的 Android 9 兼容检查（`libevs_hook.so`）

符号对比结果：78 个未定义符号，Android 9 上缺 **7 个**：

| 缺失 | 原因 |
|---|---|
| `std::__ndk1::{mutex,condition_variable}::…` ×6 | 旧 hook 链了 **NDK 的 `libc++_shared.so`**（`std::__ndk1`），设备上是 AOSP `libc++.so`（`std::__1`） |
| `memfd_create` | 同上，libc++ 内部或源码引用，API 30 才有 |

### hook 机制（已读懂 `avm_evs_hook.cpp`）

- 不是 LD_PRELOAD 符号拦截，而是 **GOT 槽打补丁**：在目标进程里扫描所有可读段，把指向
  `hidl_handle::operator=` 真实地址的 GOT/JUMP_SLOT 槽替换成 `hook_hidl_assign`；
- 拦截 `hidl_handle::operator=(const hidl_handle&)`：`x0=self`、`x1=desc+0x20`（帧的 native_handle）；
  hook 里 mmap dma-buf → 切 5120×800 成 4×1280×800 → 发到 `@evcam_evs`；
- `BufferDesc` 布局：`0x00 w / 0x04 h / 0x08 fmt / 0x0c usage / 0x10 stride / 0x20 handle`。

### Android 9 需要的 5 处适配

| # | 改动 | 原因 |
|---|---|---|
| 1 | 去掉 std::（mutex/condition_variable/vector/move）→ pthread + malloc | 消除 libc++ 依赖 |
| 2 | `is_engine_process()` 增加 `evsengine` | 进程名从 `evsrenderengine` 变为 `evsengine` |
| 3 | GOT 补丁目标从 `g_exe_path` 改为 `libevs_service.so` | 调用 `hidl_handle::operator=` 的是 `CameraDeviceClient::updateFrame`（在 libevs_service），不是引擎可执行文件 |
| 4 | 保留 `hidl_handle::operator=` 目标符号（Android 9 仍在 0x1b34c 使用） | 符号存在且语义一致 |
| 5 | `patch_engine_keep_stream` 的硬编码偏移仅 Android 11 生效，且受 `EVCAM_KEEP_STREAM` 门控 | 默认不启用，无需处理 |

### 注入方式（运行时测试，需确认）

与旧方案一致：`stop evsapp/evsengine` → 带 `LD_PRELOAD=evs9_hook.so` 重启 `evsengine`（+`evsapp`）
→ 触发 360（`am broadcast -a com.jsbd.avm.OPEN -n com.ecarx.parking/.AvmEnterService`）→ 看 `@evcam_evs`。

**代价**：重启期间原生 360 黑屏约 2–3 秒，之后恢复正常（hook 只复制帧、不改输出）。回滚 = `start evsapp; start evsengine`。

### 构建结果

`avm_probe/evs9_hook.cpp`（由 `avm_evs_hook.cpp` 复制改写）已构建为 `avm_probe/evs9_hook.so`：

- 去掉 std::（mutex/condition_variable/vector）→ pthread + malloc；
- `is_engine_process()` 兼容 `evsengine`；
- GOT 补丁目标改为「引擎可执行文件 + `libevs_service.so`」两处；
- 内置 `memfd_create` 系统调用兜底。

**符号对比：Android 9 上 0 个缺失符号** ✅

脚本：`avm_probe/start_evs9_capture.sh` / `stop_evs9_capture.sh`（启动/回滚）。

### 验证结果（2026-11-26 22:50，实车 VX11-A5）✅

1. hook 拦截生效：`hook_trace.log` 持续输出 `assign in self=... other=...`；
2. 读到真实 ION 横幅：`fdsize=8192000` = **5120×800×2**（YUYV），
   `desc.height=720` 是假值，以 fdsize 为准；
3. 落盘验证：`/data/local/tmp/fdump/cam9_s*.raw` 共 14 个，每个 **8192000 字节**，
   内容为 YUYV（前 64 字节 `1c 80 1c 7f...` 为 YUYV 像素对）；
4. `@evcam_evs` socket 监听正常；
5. 原生 360 未破坏：恢复 `evsapp` 后 `init.svc.evsapp=running`，内核 `Lost p1` 停止
   （原生在正常消费 ISP 帧）。

**发现并修复的坑**：
- Android 9 `BufferDesc` 布局 = `width(0) height(4) stride(8) pixelSize(12) format(16) usage(20) bufferId(24) memHandle(0x20)`，与 Android 11 旧 hook 的字段假设不同；
- `sane` 检查 `w<=4096` 会拒绝 `w=5120`，需放宽到 8192；
- `desc.height=720` 是假值，真实是 800（fdsize 证明）。

**遗留问题（改造阶段处理）**：
- `MAX_FRAMES_PER_CAMERA=120` / `DUMP_FRAMES_PER_CAMERA=2` / `fdump seq<16` 是调试上限，需去掉；
- 单槽 `g_pending`（newest wins）导致一次横幅只送最后一 quarter（cam3），需改 4 槽队列。

## 11. 下一步（按顺序）

1. **静态**：从 `libevs_service.so` 读出 `IEvsEngineServer::descriptor` 字符串与
   `BpEvsEngineServer::setPreviewParam` 的 transaction code、Parcel 写入顺序；
2. **静态**：确认 `CAMERA_ID` 的枚举值（`parseCameraId` 的输入映射）；
3. **最小运行时探测**：只调用 `setPreviewParam(..., "dvr")`，传入一个自建 Surface，
   观察 render 日志与原生 360 是否受影响；一旦异常立即释放 Surface；
4. 若 H1 成立 → 接 `ImageReader` 取 RGBA 帧 → 复用现有四路切分与编码。

任何一步失败，都保持原生 360 可用，不修改系统分区。
