# 23 款 VF11-A2（IHU518G）AVM 摄像头接入 EVCam

> 适用：23 款吉利豪越 L，车机 `IHU518G / VF11_A2`，Android 9，无 EVS。
> 验证版本：EVCam `1.7.3-test-11272305`（versionCode 142）+ Magisk 模块 `evcam_avm_hook`。
> 结论：**Camera2 不可用；四路原始帧由 `ecarx_avm` 独占。通过 LD_PRELOAD hook
> `liblitecamdev.so` 的 `LiteCameraFrame::getImgBuffer()`，把 5120×800 YUY2 横幅
> 切成四路 1280×800，经 `@evcam_avm` 输出给 EVCam。**

![四路原始帧](23款_AVM四路原始帧.png)

![EVCam 预览](23款_AVM_EVCam预览.png)

---

## 1. 车机事实

| 项 | 值 |
|---|---|
| 设备 | `IHU518G / VF11_A2` |
| 系统 | Android 9（`ro.build.version.release=9`），user 版本 |
| Root | Magisk（`su -c` 可用，`u:r:magisk:s0`） |
| SELinux | Permissive |
| ADB | 车机热点网关，例如 `192.168.43.1:5555` |
| EVS | **不存在**（`lshal/service list` 无 EVS） |
| 相机管理 | vendor `ecarx_avm` + MTK `liblitecamdev.so` |

### 1.1 Camera2 能力

`dumpsys media.camera` 有 3 个物理设备；NDK `ACameraManager` 只暴露 1、2：

| ID | Sensor | 方向 | 能力 | 实际结果 |
|---|---|---|---|---|
| 0（隐藏） | `MAX9286_MIPI_YUV` | BACK | active array 5120×800，YUY2 5120×720 | 普通 App 打不开：`invalid camera ID 0`（root/uid 1000 同样失败） |
| 1 | `UB936_MIPI_YUV` | EXTERNAL | 1920×720，LIMITED | `openCamera` 成功、HAL configure OK，但无 SOF/无帧（外部输入未出信号） |
| 2 | `RN6752_MIPI_YUV` | BACK | 最高 4208×3120，FULL | sensor `powerOn` 失败、`configureStreams -38`，当前不可用 |

结论：23 款不能走普通 Camera2，也**没有 EVS HAL**；四路鱼眼由
**MAX9286 四通道** 经 AVM 引擎取流。

### 1.2 AVM 取流事实

AVM 配置：`/vendor/res/avm/avm_app_res/config.ini`

```ini
[SYSTEM_SETTING]
input_frame_w = 1280
input_frame_h = 800
resolution_w = 1780
resolution_h = 720

[CAMERA_VAILD]
cam_idx0..3 = 1

[CAMERA_SEQ]
cam_right = 2
cam_front = 1
cam_left  = 3
cam_rear  = 0
# MAX9286 通道：0-white(rear) 1-black(front) 2-red(right) 3-blue(left)
```

运行日志（`ecarx_avm`）：

```text
LiteCameraFrame: getImgBuffer:  mID 30 stride 5120
LiteCameraFrame: ~LiteCameraFrame:  releaseBuffer ret 0
...
```

- 帧大小：**5120×800 YUY2 = 8,192,000 B**
- `stride` 字段 = 5120（像素/行；字节行宽 10240）
- 四路各 1280×800，横向拼接
- 帧率：约 25fps（AVM 内部），hook 节流到 10fps

AVM 进程（root）持有：

```text
/dev/camera-isp  /dev/seninf  /dev/ion
anon_inode:dmabuf × 8（8,192,000 B）
/dev/socket/ecarx_avm（车辆状态命令，不是视频）
```

### 1.3 机位映射

2026-11-27 实车要求重排：**前→右、右→左、左→前，后不变**。
banner 的 vendor lane 顺序不变：

```text
lane0 = rear（后）
lane1 = front（旧前）
lane2 = right（旧右）
lane3 = left（旧左）
```

EVCam 约定（`EvsRecordingManager.POSITIONS`）+ 新映射：

```text
cam0 = back  <- lane0
cam1 = right <- lane1（旧前）
cam2 = left  <- lane2（旧右）
cam3 = front <- lane3（旧左）
```

hook 内重排：

```cpp
// cam -> banner lane（2026-11-27 前→右、右→左、左→前）
static const int LANE_FOR_CAM[4] = {0, 1, 2, 3};
```

> 录像文件名 `_back/right/left/front.mp4` 跟随新标签；
> 物理相机和 MAX9286 通道没有变，只是 UI/文件名映射旋转。

---

## 2. 探测工具（avm_probe/）

| 工具 | 作用 |
|---|---|
| `camera2_probe.cpp` | 枚举 Camera2；`--capture` 抓 JPEG；`--yuyv` 抓原始 YUYV |
| `avm_fd_probe.cpp` | 尝试重开 AVM 的 dmabuf fd（本机 `ENXIO`，不可用） |
| `avm_mem_probe.cpp` | 读取 AVM 的 dmabuf 映射（本机 `/proc/pid/mem` 对 dmabuf 返回 `EIO`） |
| `avm_stream_test.cpp` | 连接 `@evcam_avm`，按 40 字节协议收帧并落盘 |
| `avm_litecam_hook.cpp` | LD_PRELOAD hook + 四路流式发送（核心） |

### 2.1 编译（Windows + NDK 28）

```bat
set NDK=D:\GREEY\SDK\ndk\28.2.13676358
set CXX=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android28-clang++.cmd

%CXX% -O2 -fPIE -pie -o camera2_probe camera2_probe.cpp -lcamera2ndk -lmediandk -landroid -llog
%CXX% -O2 -fPIE -pie -o avm_stream_test avm_stream_test.cpp
%CXX% -O2 -fPIC -shared -fno-exceptions -fno-rtti -nostdlib++ ^
  -o libavm_litecam_hook.so avm_litecam_hook.cpp -ldl -llog
```

### 2.2 实测命令

```bash
adb push camera2_probe avm_stream_test libavm_litecam_hook.so /data/local/tmp/
adb shell 'chmod 755 /data/local/tmp/camera2_probe /data/local/tmp/avm_stream_test'

# 枚举 + 抓单路
adb shell 'su -c "/data/local/tmp/camera2_probe --list"'
adb shell 'su -c "/data/local/tmp/camera2_probe --capture 1 1920 720 /data/local/tmp/cam1.jpg"'

# hook 手动加载后验证四路流
adb shell 'su -c "/data/local/tmp/avm_stream_test"'
# frames=201 counts=51/50/50/50（6 秒）
```

---

## 3. Hook 实现

### 3.1 目标

`liblitecamdev.so`（`/vendor/lib64/`）导出：

```text
Mtk::LiteCameraMgr::openCamera(int)
Mtk::LiteCameraMgr::getCameraList()
Mtk::LiteCameraFrame::getImgBuffer()
Mtk::LiteCameraFrame::getGraphicBuffer()
Mtk::LiteCameraDevice::get_caminfo(int*, int*, int*)
```

`LiteCameraFrame` 继承 `android::RefBase`，`getImgBuffer()` 是虚函数，
在 vtable 的 **slot 9**（`_ZTVN3Mtk15LiteCameraFrameE + 0x48`）。

### 3.2 返回结构（0x40 字节）

```cpp
struct ImgBuffer {
    uint32_t width;    // 0x00
    uint32_t height;   // 0x04
    uint32_t stride;   // 0x08（本机为像素/行：5120）
    uint32_t r0c;      // 0x0c
    uint32_t format;   // 0x10（20 = YUY2）
    uint32_t r14, r18, r1c, r20, r24;
    uint32_t mID;      // 0x28
    uint32_t r2c;
    uint64_t size;     // 0x30（width*height*2）
    void* va;          // 0x38（YUYV 映射地址）
};
```

### 3.3 取流逻辑

- hook `getImgBuffer()`，先调用原函数，原返回值不改
- 仅在 banner 为 5120×800 时处理
- 按 `LANE_FOR_CAM` 切四路 1280×800
- 通过抽象 socket `@evcam_avm` 发送，协议与 EVS daemon 相同：

```text
magic=0x45564331 | camera_id | width | height | format | stride | size | flags
| timestamp_ns（40 字节，小端）
+ size 字节 YUYV
```

- 10fps 节流（`SEND_INTERVAL_MS=100`），最多 4 个客户端，200ms 发送超时
- 首次收到真实帧时才 bind socket（只有真正拿到相机的进程会监听）

### 3.4 加载方式与 linker namespace

vendor 进程的 linker namespace 只允许：

```text
permitted_paths=/odm:/vendor
```

所以 `LD_PRELOAD=/data/local/tmp/libavm_litecam_hook.so` 会被拒绝。
两种加载方式：

1. **手动测试**：把 hook bind-mount 到未使用的 vendor 库路径
   （如 `libCamera_max9286mipiyuv_Face_Capture.so`），再把该路径作为
   `LD_PRELOAD`，启动带 hook 的 AVM。
2. **正式**：Magisk 模块 overlay，把 hook 作为**新文件**
   `/vendor/lib64/evcam_avm_hook.so` 加入，不覆盖任何原库。

> 注意：手动 `killall ecarx_avm` 后，MTK ISP pipe 可能卡在
> `configPipe fail / attach IRQ failed`，重启 `camerahalserver` 也无效，
> 需要**重启车机**恢复。正式模块用 init 的 `stop/start` 重启，已实测正常。

---

## 4. EVCam 接入

### 4.1 车型识别与 socket

`AppConfig`：

```java
public static boolean isAvmHookDevice() {
    // VF11_A2 / IHU518G -> true
}
public String getEvsSocketName() {
    return isAvmHookDevice() ? "evcam_avm" : "evcam_evs";
}
```

- `isEvsModeEnabled()` 默认对 VF11 开启（否则会回退 Camera2，必然黑屏）
- `EvsRawClient` 增加第三个构造参数 `socketName`；默认仍是 `evcam_evs`

### 4.2 不再管理 EVS daemon

`EvsCaptureStarter` 在 hook 模式下：

- `ensure/ensureOrUpgrade/restartDaemon`：只检查 `@evcam_avm` 是否可连，
  **不启动、不重启、不杀** `evs_camera_daemon`
- `stopDaemon`：空操作（保留 hook）

### 4.3 录制服务

`EvsRecordingService` 在 hook 模式下：

- 不执行 AVM 前台检查
- 不启动 360 暂停监控（hook 与原生 360 共用相机，不存在抢占）
- 看门狗不回退到 EVS daemon 重启；`EvsRawClient` 自己每 2 秒重连
- 客户端连接 `@evcam_avm`

`MainActivity`：

- 不再自动拉起 EVS daemon
- 未连上时显示“等待 AVM hook 出流…”；已连上则不覆盖状态条（v11272305 修复）

### 4.4 实测结果

```text
EvsRawClient: connected @evcam_avm
EvsRawClient: frames cam0/1/2/3=84/83/83/83
EvsRecordingManager: EVS recorders started, segment=20261127_221532
EvsVideoRecorder: segment open .../back.mp4.tmp fmt=21 bitrate=4000000 fps=10 gop=2s
```

- 四路预览：右/左/前 已按 2026-11-27 新映射旋转
- 四路 MP4：**H.265 优先**；本车 4 路并发 HEVC 资源不足，自动回退
  **H.264 High Profile 4Mbps**、10fps、5 分钟分段
- 测试段文件约 15–50MB/路（随时长增长）

### 4.5 H.265（HEVC）压缩

`EvsVideoRecorder` 的编码选择：

```text
优先 video/hevc（Main profile，CBR）
  -> 码率 = 画质预设 × 0.70
     标准 2.0 -> 1.4 Mbps
     清晰 4.0 -> 2.8 Mbps
     证据 6.0 -> 4.2 Mbps
  -> 失败/不支持则回退 video/avc（原码率、High profile）
```

- 文件仍为 `.mp4`，`MediaMuxer` 写 HEVC track；
- 回放需要设备/车机支持 HEVC 解码（MTK Android 9 硬件解码）；
- 日志：`EvsVideoRecorder: encoder video/hevc bitrate=...`、
  `segment open ... codec=video/hevc`；
- 如果 HEVC 编码器存在但配置失败，会自动回退，不会中断录制。

**本车实测限制**：VF11 的 MTK HEVC 编码器在 **4 路 1280×800@10fps 并发**时
报 `MediaCodec err 0x80001005`（资源不足），没有输出。App 会在 3 秒无输出后
自动切回 AVC，并把 `hevc_disabled=true` 持久化；之后启动/分段直接使用 AVC，
避免反复产生空段。因此**这台车实际写的是 H.264 4Mbps**；HEVC 在支持 4 路
并发的设备上才会真正生效。

如需重新尝试 HEVC（例如系统升级后）：

```bash
adb shell 'su -c "rm -f /data/data/com.kooo.evcam/shared_prefs/evs_encoder.xml"'
# 重启 App
```

### 4.6 安装注意

- 首次安装需授予 **存储权限**，否则 `EvsVideoRecorder` 报
  `EACCES (Permission denied)`、文件不生成：

```bash
adb shell pm grant com.kooo.evcam android.permission.WRITE_EXTERNAL_STORAGE
adb shell pm grant com.kooo.evcam android.permission.READ_EXTERNAL_STORAGE
```

- 离线授权：作者通用短码 `687465`（见 `tools/license/README.md`），
  仅测试用，勿公开传播。

### 4.7 防卡死 / 安全重启

- hook 使用 **4 块预分配帧缓冲（4 × 8MB）**：相机线程只做拷贝，不在
  `getImgBuffer()` 里 malloc；缓冲耗尽/队列满时直接丢帧，不阻塞 AVM。
- 发送线程独立；慢客户端 200ms 发送超时后断开，不影响相机线程。
- Magisk `service.sh` 只通过 init `stop/start`，**绝不 kill -9**；
  stop 超时就拒绝再起第二个实例；启动失败只重试一次并提示重启。
- 新增：
  - `avm_probe/avm_guard.sh`：只读体检（pid/exe/socket/service/module log）；
  - `avm_probe/restart_avm_safe.sh`：安全 stop/start，拒绝重复实例。
- **不要** `killall ecarx_avm`；如果 ISP pipe 已经卡住
  （`configPipe fail / attach IRQ failed`），只能重启车机。
- App 的 hook 模式不 pause、不杀 daemon（见 4.2/4.3）。

---

## 5. Magisk 开机自启模块

目录：`magisk/evcam_avm_hook/`，zip：`magisk/evcam_avm_hook.zip`。

```text
module.prop
customize.sh
service.sh
system/vendor/bin/ecarx_avm          # wrapper（覆盖原启动入口）
system/vendor/bin/ecarx_avm.real     # 原厂二进制
system/vendor/lib64/evcam_avm_hook.so # hook（新增文件）
```

### 5.1 启动时序

```text
开机
  -> init 启动 /vendor/bin/ecarx_avm（此时 Magisk overlay 可能还没挂好，
     实际执行的是原厂二进制）
  -> Magisk 挂载模块 overlay
  -> service.sh 等 sys.boot_completed 后：stop ecarx_avm; start ecarx_avm
  -> 这次 init 执行到 wrapper：
        LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
        exec /vendor/bin/ecarx_avm.real
  -> hook 监听 @evcam_avm，原生 360 正常
```

wrapper：

```sh
#!/system/bin/sh
if [ -f /vendor/lib64/evcam_avm_hook.so ]; then
    export LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
fi
exec /vendor/bin/ecarx_avm.real "$@"
```

`service.sh`：

```sh
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
sleep 3
stop ecarx_avm
sleep 2
start ecarx_avm
```

### 5.2 安装 / 验证 / 回退

```bash
adb push magisk/evcam_avm_hook.zip /data/local/tmp/
adb shell 'su -c "magisk --install-module /data/local/tmp/evcam_avm_hook.zip"'
adb reboot
```

验证：

```bash
adb shell 'su -c "ps -A | grep ecarx_avm"'
# 期望进程名：ecarx_avm.real
adb logcat -d -s AvmHook | tail
# 期望：patched LiteCameraFrame vtable slot 9 -> ...
#       listening @evcam_avm
adb logcat -d -s EvsRawClient | tail
# 期望：connected to @evcam_avm，frames 持续增长
```

回退：

```bash
adb shell 'su -c "touch /data/adb/modules/evcam_avm_hook/disable"'
adb reboot
# 或
adb shell 'su -c "rm -rf /data/adb/modules/evcam_avm_hook"'
adb reboot
```

模块是 systemless overlay，不改 `/vendor` 分区；进入 Magisk 安全模式时
wrapper 不生效，原生 AVM 正常，但 EVCam 会等待 hook。

---

## 6. 已知问题 / 后续

| 项 | 说明 |
|---|---|
| 开机 AVM 重启 | `service.sh` 会在 boot 完成后 stop/start 一次 AVM，原生 360 约中断 3–5 秒；目前实车验证正常 |
| ISP 卡死 | 手动 kill 带 hook 的 AVM 可能导致 ISP pipe 卡住，需要重启车机；正常 `stop/start` 未复现 |
| 诊断 root 弹窗 | hook 模式下 `CameraDiagnostics` 仍会执行 `su` 检测，触发一次 Magisk 授权弹窗；可改为跳过 |
| 存储权限 | 首次安装必须授予读写存储，否则录制 `EACCES`；可在 App 内补引导 |
| 长时间运行 | 尚未做 24 小时长跑/高温测试；建议观察 CPU 温度与断流 |
| HEVC 4 路并发 | VF11 的 MTK HEVC 编码器资源不足（`0x80001005`），App 3 秒无输出后回退 AVC 并持久化；本车实际为 H.264 4Mbps |
| 机位确认 | 2026-11-27 已按 **前→右、右→左、左→前** 重排；如实车不符只改 `LANE_FOR_CAM` |
| 模块依赖 | 需要 Magisk；卸载 Magisk 后回到原厂 AVM，EVCam 无流 |

---

## 7. 文件清单

```text
avm_probe/
  camera2_probe.cpp/.bin
  avm_fd_probe.cpp/.bin
  avm_mem_probe.cpp/.bin
  avm_stream_test.cpp/.bin
  avm_litecam_hook.cpp
  libavm_litecam_hook.so
  avm_litecam_hook_start.sh

magisk/evcam_avm_hook/
  module.prop
  customize.sh
  service.sh
  system/vendor/bin/ecarx_avm
  system/vendor/bin/ecarx_avm.real
  system/vendor/lib64/evcam_avm_hook.so
magisk/evcam_avm_hook.zip

app/src/main/java/com/kooo/evcam/
  AppConfig.java
  EvsRawClient.java
  EvsCaptureStarter.java
  EvsRecordingService.java
  MainActivity.java
```

构建 APK：

```bat
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
gradlew.bat :app:assembleStandardRelease
```

---

## 8. 快速命令

```bash
# 当前是否 hook 成功
adb shell 'su -c "ps -A | grep ecarx_avm"'
adb logcat -d -s AvmHook | tail

# 当前流帧数
adb logcat -d -s EvsRawClient | tail

# 录像目录
adb shell ls -l /sdcard/DCIM/EVCam_Video/

# 禁用模块
adb shell 'su -c "touch /data/adb/modules/evcam_avm_hook/disable"'
adb reboot
```
