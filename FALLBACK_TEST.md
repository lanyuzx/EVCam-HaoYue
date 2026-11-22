# EVCam 24 小时监控录制测试说明

> ⚠️ **历史文档（已废弃）**：这套 360 录屏兜底方案已在 v91 中删除。
> 当前 EVS 车型请使用 EVS HAL 直连方案，见
> [`docs/EVS_HAL_CLIENT_PROBE.md`](../docs/EVS_HAL_CLIENT_PROBE.md)。
> 本文仅保留当时的测试记录。

## APK

`EVCam-monitor-v1.6.6-20261107-release.apk`

- 包名：`com.kooo.evcam`
- 版本：`1.6.6-test-11072120`（versionCode 83）
- 逻辑：
  - `Camera2 getCameraIdList().length > 0` → 走原来的 Camera2 四路逻辑，行为不变
  - `length == 0` → 走 360 画面录屏兜底，并启动 24 小时循环录制

## 24 小时监控逻辑

1. 打开 App，检测到没有 Camera2 摄像头后，弹出系统“录制或投放”授权框。
2. 点“立即开始”后，`FallbackRecordService` 前台服务开始循环录制：
   - 按设置里的分段时长（默认 1 分钟）持续写 mp4
   - Activity 退到后台、被系统回收、从最近任务划掉，录制都继续
   - 通知栏显示“EVCam 监控录制中”，带“停止录制”按钮
3. 每写完一段，检查监控专用目录 `EVCam_Video/Monitor/`：
   - 总大小超过 `视频存储限制`（默认 10GB）时，按修改时间删除最旧的文件
   - 目录剩余空间低于 1GB 时也会删除最旧文件
   - 删除目标为限制的 80%，避免每个分段都触发删除
4. 每 5 分钟重新请求一次车机 360 画面，尽量让录到的是 360 而不是桌面。

文件位置：

```text
/sdcard/DCIM/EVCam_Video/Monitor/yyyyMMdd_HHmmss_front.mp4
```

公共目录不可写时回退到：

```text
/sdcard/Android/data/com.kooo.evcam/files/fallback_videos/
```

## 存储时长估算

当前 1080p / 30fps / 8Mbps：

```text
约 3.4 GB/小时
10GB 上限约 3 小时循环覆盖
```

要保留更久，降低码率或提高“视频存储限制”：

| 码率 | 每小时 | 24 小时 |
| --- | --- | --- |
| 8 Mbps | ~3.4 GB | ~82 GB |
| 4 Mbps | ~1.7 GB | ~41 GB |
| 2 Mbps | ~0.9 GB | ~21 GB |
| 1 Mbps | ~0.45 GB | ~11 GB |

## 车机上测试

1. 安装 APK，打开 App，授予相机、存储、通知权限。
2. 点系统录屏授权框的“立即开始”。
3. 确认通知栏出现“EVCam 监控录制中”。
4. 按 Home 退到后台，确认录制文件仍在增长。

## 快速 15 秒自测

```bash
adb shell am force-stop com.kooo.evcam
adb shell am start -n com.kooo.evcam/.MainActivity \
  --ez force_fallback true --ei fallback_record_seconds 15
# 弹窗出现后点“立即开始”
# 等 15 秒，然后：
adb shell ls -lt /sdcard/DCIM/EVCam_Video | head
adb shell ls -lt /sdcard/Android/data/com.kooo.evcam/files/fallback_videos | head
```

`force_fallback=true` 用于在带摄像头的手机/模拟器上强制走兜底路径。

立即停止：

```bash
adb shell am stopservice -n com.kooo.evcam/.FallbackRecordService
```

或者点通知栏的“停止录制”。

如果 360 画面没有自动出现，手动补一条广播：

```bash
adb shell am broadcast -a com.jsbd.avm.OPEN \
  -n com.ecarx.parking/.AvmEnterService --ei START_SOURCE 1
```

## 重点看

- 有没有生成 `*_360_*.mp4`，文件是否持续增长
- 退到后台后是否继续生成
- 文件能不能播放，里面是不是 360 画面
- 360 被关掉后，5 分钟内是否会被重新拉起
- 超过存储限制后，最旧的文件是否被删除

```bash
adb logcat -d -v time | grep -E "FallbackRecordService|CameraFallback|MediaProjection|EVCam|evs|avm" > fallback_log.txt
```

## 当前边界

- 这条兜底是 **360 合成画面 + UI 的屏幕录制**，不是原始四路。
- 每次 App 进程重启后需要重新点一次系统录屏授权，这是 Android 的限制。
- 车机 360 仍受原生逻辑限制：`ACC 熄火`、`速度 > 30km/h` 时 `openAvm()` 会拒绝。
- 如果车机屏幕关闭/休眠，录到的可能是黑屏。
- 原始四路仍在 root/vendor SDK 逆向阶段，不在这个 APK 里。


## 原始四路 EVS hook 测试（v84 新包）

APK：`EVCam-evs2-v1.6.6-20261108-release.apk`（versionCode 84，2026-11-08）

这个包只改「原始四路测试」入口，不影响上面的 24 小时录屏兜底。

### 这一版修了什么

| 问题 | 修复 |
| --- | --- |
| `native_handle_t` 偏移读错，fd 实际取成了 `numInts` | 按 `version@0 / numFds@4 / numInts@8 / data@12` 正确取 fd |
| 大帧用非阻塞 socket 发送，几乎必然半包后断开 | 独立发送线程 + 阻塞 `send_all`，失败才断开；新帧覆盖旧帧 |
| 主程序 `dl_iterate_phdr` 名称匹配不可靠 | 用第一个 phdr 条目取主程序基址 + `/proc/self/exe` 校验 |
| 偏移写错会直接打崩 evsrenderengine | 安装前校验前 4 条指令（`sub sp` / `stp` ×3），不匹配只记日志 |
| App 必须手动点连接，hook 重启后不会恢复 | 打开页面自动连接，断线每 2 秒重连 |
| 只能看一路 | 2×2 四路预览 + 每路帧数 / 元数据帧数 / 最后一帧信息 |
| mmap 失败时什么都看不到 | 发送 `size=0` 的元数据帧，App 会显示「收到元数据（无像素数据）」 |

`BufferDesc` 偏移（已用车上 `evsrenderengine` 反汇编确认）：

```text
0x00 width  0x04 height  0x08 format  0x0c usage  0x10 stride
0x20 memHandle (hidl_handle → native_handle_t*)
```

### 1. 安装 APK

```bash
adb install -r EVCam-evs2-v1.6.6-20261108-release.apk
```

和旧版同包名，直接覆盖安装；如果提示签名不同，先卸载旧版。

### 2. 启动 root hook

车机 ADB 连上后，在工作区根目录 `EVCam/EVCam` 执行：

```bash
./avm_probe/start_evs_capture.sh
```

脚本会：

- `adb root`，推 `avm_probe/libevs_hook.so` 到 `/data/local/tmp`
- 停掉系统 `evsapp` / `evsrenderengine`
- 用 `LD_PRELOAD` 重新拉起两个进程（`nohup` 脱离 adb shell，避免退出就死）
- 打印 `evsrenderengine` / `evsapp` 的 pid
- 触发 `com.jsbd.avm.OPEN`
- 打印 `EvsHook` 日志和 `/data/local/tmp/evs_engine_hook.log`

正常应该看到：

```text
libevs_hook loaded pid=...
engine base=0x... target=0x...
hook installed target=... replacement=... trampoline=...
EVS socket listening @evcam_evs
```

### 3. 打开 App

左侧菜单 →「系统」→「原始四路测试」。页面会自动连接 `@evcam_evs`，2×2 显示四路。

预期状态文本：

```text
已连接 12s  总帧=8
cam0/1/2/3=2/2/2/2  元数据=0/0/0/0
最后一帧: cam=1 1920x1080 fmt=35(YCbCr_420_888) stride=...
```

每路第一帧会保存到：

```text
/sdcard/Android/data/com.kooo.evcam/files/vendor_frames/camX_..._fmtX_strideX.raw
```

hook 侧还会额外 dump 两帧到：

```text
/data/local/tmp/evs_cam0_...raw
```

### 4. 失败时把这几样发回来

```bash
adb logcat -d -s EvsHook > evs_hook_log.txt
adb shell cat /data/local/tmp/evs_engine_hook.log > evs_engine_hook.log
adb shell cat /data/local/tmp/evsapp_hook.log > evsapp_hook.log
adb shell ls -l /data/local/tmp/evs_cam*.raw
adb pull /sdcard/Android/data/com.kooo.evcam/files/vendor_frames
```

### 5. 日志对照表

| 日志 | 含义 / 下一步 |
| --- | --- |
| `not evsrenderengine, skip hook` | .so 被加载到了别的进程；确认 `LD_PRELOAD` 只给了 evsrenderengine |
| `prologue mismatch` | 车机 `evsrenderengine` 版本和 dump 的不一致，需要重新算 `deliverFrame` 偏移 |
| `client connected` 但没有 `deliver` | hook 装上了但 360 没出帧；确认 360 画面已经打开 |
| `numFds=0` | `BufferDesc` 里没有 fd；需要改走 `libvideocat` / gralloc 映射 |
| `mmap ... failed errno=16`（EBUSY） | buffer 正被 GPU/显示占用；App 会显示「收到元数据」，下一步走 buffer pool |
| `fmt=35` / `fmt=0x3231564e` | YUV420；App 先按 NV12/Y 平面显示，确认画面后再做正式转换 |
| 每路帧数一直是 0 | 把 `evs_hook_log.txt` + `vendor_frames` 发回来 |

### 6. 恢复系统 AVM

```bash
./avm_probe/stop_evs_capture.sh
```

或手动：

```bash
adb shell 'killall evsapp evsrenderengine; start evsapp; start evsrenderengine'
```

### 7. 当前边界

- 只 hook `evsrenderengine` 的 `StreamHandler::deliverFrame`，需要 root。
- 发送限流：每路 2 秒 1 帧、最多 120 帧，避免拖垮渲染线程。
- 如果 fd 能拿到但 `mmap` 一直 EBUSY，下一步要接 `libvideocat` 的 `vc_bp_get_buffer` / `vc_sp_get_buffer_pool`，不能继续靠 mmap。
- 这一版仍然不是最终的四路实时预览，只用于验证「能不能拿到原始帧」。
