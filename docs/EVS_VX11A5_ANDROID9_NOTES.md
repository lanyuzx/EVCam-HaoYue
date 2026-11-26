# VX11-A5（Android 9）EVS 适配排查记录

> 日期：2026-11-25
> 设备：吉利 VX11-A5 / IHU631G，Android 9（API 28），`user/test-keys`，SELinux Permissive
> 分支：`feature/haoyue-l-2026`
> 结论：**EVS HAL 直连 daemon 方案在这台车机上不可用**，需要走厂商 `libevs_service.so` / `bdstar.render.engine` 或 hook 方案。

## 1. 设备画像

| 项 | 值 |
|---|---|
| 型号 | VX11-A5（不是 24/25 款的 VX11_A3） |
| 系统 | Android 9 / `PQ2A.190405.003` / test-keys |
| 平台 | MediaTek ecarxp（MT8666），arm64-v8a |
| selinux | Permissive，adb shell 直接 `uid=0` |
| 屏幕 | 1920×1080 @160dpi |
| Camera2 | 0 路 |
| EVS HAL | `android.hardware.automotive.evs@1.0::IEvsEnumerator/EvsEnumeratorHw` |
| 360 应用 | `com.ecarx.parking`（`MainAvmActivity`、`AvmEnterService`、`MyAccessibilityService`） |
| 原生 EVS 进程 | `evsapp`、`evsengine`、`android.hardware.automotive.evs@1.0-service` |

## 2. 第一阶段：让 Android 11 的 daemon 跑在 Android 9 上（已解决）

原始报错：

```
CANNOT LINK EXECUTABLE "/data/local/tmp/evs_camera_daemon":
cannot locate symbol "_ZNK7android8hardware7details13return_status16onValueRetrievalEv"
```

`llvm-nm` 对比（daemon 的未定义符号 vs Android 9 系统库导出符号）后只剩 3 个缺失：

| 符号 | 原因 | 处理 |
|---|---|---|
| `return_status::onValueRetrieval()` | AOSP 10 新增 | 恒返回 true |
| `sp_report_stack_pointer()` | 新版 libutils/libhidlbase | 空实现 |
| `memfd_create` | bionic API 30 才有 | 转 arm64 系统调用 279 |

补完后 daemon 能加载，但 `IEvsEnumerator::getService()` 返回 null：`getService()` 无参请求 `default` 实例，而这台车注册的是 `EvsEnumeratorHw`。

最终用 **LD_PRELOAD 拦截 `IEvsEnumerator::getService`** 解决：

- 调用点通过 PLT 导入，可被 preload 抢占；
- 反汇编确认返回 `sp<>` 走 **sret（x8）**，拦截函数用非平凡返回类型匹配 ABI；
- 调用方传入的是栈上临时 `std::string`（SSO），直接用设备 `libc++.so` 的
  `basic_string::assign` 就地改成 `EvsEnumeratorHw`。

成果（`libevs9shim.so`，约 7.3KB）：

```
EvsCameraDaemon: camera[0]=avm
EvsCameraDaemon: camera avm streaming
EvsCameraDaemon: listening @evcam_evs
```

## 3. 第二阶段：无帧，定位到厂商 HAL 限制（阻塞）

daemon 与 HAL 都报告成功，但客户端一帧都收不到：

```
EVS_HAL: EvsCamera::startVideoStream enter
EVS_HAL: startVideoStream ret 0
LiteCameraDevice: getEnqQBufInfo vImgBuf have no invalid imgbuf
LiteCameraDevice: no enq buf            ← 每 40ms 一条
```

内核侧同时出现：

```
[ISP][ISP_BH_Workqueue] CAMB Lost p1 done_N (0x..)   ← 每 40ms 丢一帧
```

说明 ISP 在产帧，但 `LiteCameraDevice` 没有把 buffer 交给它，帧全部丢弃。

### 关键对比实验

| 场景 | 结果 |
|---|---|
| 干净重启后只跑 daemon | `no enq buf`，0 帧 |
| 先起原生 360，再跑 daemon | daemon 一 `openCamera`，原生流立即断（`Lost p1` 恢复），daemon 仍 0 帧 |
| 只跑原生 360 | `Lost p1` **停止**，画面正常 |

结论：**这个 vendor EVS HAL 是单客户端，且只服务于原生 `evsengine/evsapp` 管线**。
第三方 `openCamera` 会抢断原生会话，但不会继承 buffer 配置，因此永远收不到 `deliverFrame`。

HAL 二进制里的字符串也印证了单流语义：

```
ignoring startVideoStream call when a stream is already running.
ignoring setMaxFramesInFlight call when camera has been lost.
Rejecting buffer request in excess of internal limit
```

另外，daemon 源码只处理了 `SIGPIPE`，没有 `SIGTERM` 处理；被 `killall` 时不会调用
`stopVideoStream()`，在 Android 11 上靠 HAL 的 binder 死亡清理兜底，但这台车机会留下孤儿流。

## 4. 厂商真实入口（后续方向）

`evsengine` 链接了 `/system/lib64/libevs_service.so`，该库导出了：

```
android::EvsEngineServer::instantiate()
android::EvsEngineServer::openCamera(const char*)
android::EvsEngineServer::setPreviewParam(sp<Surface>, const char*, const char*)
android::EvsEngineServer::setEvsServiceListener(sp<IBinder>)
android::EvsEngineServer::configureEvsPipeline()
android::CameraDeviceClient::openCamera(CAMERA_ID)
android::CameraDeviceClient::getNewFrame(CAMERA_ID)
android::CameraDeviceClient::setStatusListener(sp<IStatusListener>)
android::openCameraImpl(CAMERA_ID) / android::updateFrame(CAMERA_ID)
```

`service list` 中的注册名：**`bdstar.render.engine`**（不是 `evsengine`）。

即原生 360 走的是「Surface 预览 + 厂商引擎服务」路径，而不是 `android.hardware.automotive.evs@1.0` 的客户端 API。

## 5. 方案评估

| 方案 | 做法 | 可行性 | 风险 |
|---|---|---|---|
| A. EVS HAL daemon | 直接 `IEvsEnumerator` 客户端 | ❌ 已验证不可用 | 单客户端 + buffer 不下发 |
| B. hook `evsengine` | 旧 `libevs_hook.so` GOT hook | 待验证（Permissive 有利） | 需确认符号与 Android 9 兼容；依赖原生 360 运行 |
| C. 厂商引擎客户端 | 连 `bdstar.render.engine` / link `libevs_service.so`，用 `setPreviewParam(Surface)` | 高（接口明确） | 需要逆向 binder transaction code / 接口头 |
| D. 录屏兜底 | MediaProjection 录原生 360 | 可用但画质/延迟差 | 已被 v91 删除，不建议 |

**建议优先 C**：`setPreviewParam(Surface, ...)` 天然支持把画面渲染到我们提供的 Surface，
可以用 `ImageReader`/`SurfaceTexture` 接帧，四路切分逻辑可复用现有 `EvsVideoRecorder`。

## 6. 已产出的工具（临时目录，未入库）

| 文件 | 用途 |
|---|---|
| `%TEMP%\opencode\evs9\shim\evs9_hidl_shim.cpp` | 兼容层源码（3 符号 + getService 拦截） |
| `%TEMP%\opencode\evs9\shim\build_shim.ps1` | NDK 交叉编译脚本 |
| `%TEMP%\opencode\evs9\shim\symbol_diff.ps1` | 未定义符号 vs 设备库对比 |
| `%TEMP%\opencode\evs9\shim\evs_reader.cpp` | 抽象 socket 读帧验证 |
| `%TEMP%\opencode\evs9\libs\` | 从设备拉取的 Android 9 运行库 |

## 7. 车机当前状态

原生 `evsapp/evsengine` 已恢复运行，`VIDEO_REQUEST_AVM=1`，原生 360 正常出图；
`evs_camera_daemon` 已停止，不影响原车功能。
