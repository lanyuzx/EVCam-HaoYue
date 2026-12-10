# 性能 / 内存 / 存储经验（2026-12-06）

> 适用：豪越 L / VX11_A3 / Android 11 / EVS 四路
> 基线版本：`feature/avm-hook-share`；线上 v163 / `1.7.3`，下列性能数据采自 v162 包（2026-12-06）
> 数据来源：`docs/测试报告_全量功能性能_20261206.md`、`docs/修复说明_停录预览与录像丢段_20261206.md`、`docs/性能信息采集_20261206.md`

---

## 一、当前实测基线

### 1. 四路预览 + 四路录像

| 指标 | 数值 |
|---|---|
| CPU | **约 39–44% 单核** |
| GPU | **106 MHz**，编码时偶尔 **212 MHz** |
| 温度 | 车辆上电/空调下 GPU 54–60°C、AP 59–64°C；未上电时 66–72°C |
| 磁盘写 | **约 0.70 MB/s** |
| 单路码率 | **约 1.4–1.5 Mbps** |
| 四路合计 | **约 43 MB/分钟** |
| 内存 | PSS **107–136 MB**；RSS 280–310 MB；Java Heap 约 30 MB |
| 预览帧率 | **约 10 fps** |
| 冷启动 | **726 ms** |
| 分段轮转 | **180001 ms**（配置 180000） |
| 360 hook 录像 | 约 **29 MB/路/3 分钟** |

### 2. 预览路数对照

| 场景 | CPU |
|---|---|
| 1 路预览 | 约 **29%** 单核 |
| 4 路预览 | 约 **42%** 单核 |

说明：预览转换只做选中机位，未选机位不走转换；mask 越小 CPU 越低。

### 3. 修复前后对照

| 项目 | 修复前 | 修复后 |
|---|---|---|
| PSS | 203 MB+ | **107–136 MB** |
| `EvsRawClient` 线程 | 2 个（hook client 泄漏） | **1 个** |
| hook watchdog ADB 轮询 | 36 次/分钟 | **0**（非 360 期间） |
| 孤立 `.tmp` | 17:17 / 18:08 / 18:18 多组 | 0；旧孤儿进 `Recovered/` |
| 分段间隔 | 44s / 75s 异常 | **180001 ms** |
| 停录预览 | 断流“EVS 相机未连接” | **保持出流** |

---

## 二、已经落地的优化

### 采集/预览

- daemon 固定 10fps（v113-10fps），5120×800 横幅拆 4×1280×800。
- 四路共享内存帧池，避免每帧 2MB 拷贝。
- 预览按 mask 只转换选中机位；未选机位灰色占位。
- **预览机位 = 录像机位**：`EvsRecordingManager.startRecorders()` 只给勾选机位建 `EvsVideoRecorder`；设置页取消勾选时 `setRecordMask()` 在后台线程封片并停编码器，重新勾选用新时间戳补录。默认四路全开，未勾选路不预览也不录像。
- 鱼眼 identity 跳过；预览 1.10x 中心裁切，减少广角畸变。
- 预览目标 640×400 / 90ms 节流，只保留最新显示帧。

### 编码/录像

- 四路 GPU 直送 `MediaCodec` Surface（`GpuYuyvEncoder`）。
- 跨段复用编码器，只在关键帧换 muxer（`switchMuxerAtKeyFrame`）。
- GPU 纹理上传使用 `glTexSubImage2D`，避免整帧重分配。
- `operating-rate` 30 → 10。
- C 原生 `splitBannerDirect` 拆横幅。
- 编码器连续 N 帧送不进 → 判卡死并重开分段（30s 冷却）。

### 生命周期/稳定性

- **停录只停录像**：保留 `EvsRecordingService`、EVS daemon、`EvsRawClient` 和预览。
- 新增 `isRecording()` / `isRunning()` 区分“在录像”和“服务活着”。
- 新增 `startPreview()` / `ACTION_PREVIEW_ONLY`，只预览不启动录像。
- `EvsRecordingService` 增加 `recordingEnabled`，watchdog 不再偷偷恢复用户手动停掉的录像。
- `EvsVideoRecorder.stop()` 同步等待 `closeSegment()`（最多 1.5s），旧 `.tmp` 先封片再开新段。
- 启动时把超过 30s 的孤儿 `.tmp` 移到 `Recovered/`。
- `EvsRawClient.stop()` 增加 `join(500ms)` + connect 后二次检查 `running` + socket 读 2s 超时，修复 hook client 线程/内存泄漏。
- `EvsHookShareController` 增加 quiet 模式：非 360 期间 30s 间隔并跳过 ADB 健康检查；360 期间恢复 5s。
- **v163 360 稳定优先**：旁路 hook 默认关闭并一次性迁移关闭；360/倒车一出现就停 hook 录制、杀 daemon、退出 hooked engine 恢复 stock；退出静默 4 秒再恢复。
- **v163 无画面自愈**：已连接无首帧 5 秒、正常出流后 8 秒断流即重启 daemon；`onResume` 主动触发一次恢复；重启冷却 15 秒。
- **v163 首启 onPause 竞态**：Activity 已置 `isRecording=true`、服务 `sRecording` 还没置位时，权限/桌面图标弹窗触发 `onPause` 会误停服务，导致 FGS 超时；`onPause` 必须同时判断 Activity 的 `isRecording` / `isAutoRecordingPending`。
- **首启无 360 无画面**：hook 关闭且无 `evs_hook_takeover.marker` 时，完全不跑 `restoreIfHooked()`/ADB/stock，启动路径与 master 一致；有 marker 时先恢复 stock，等 3 秒再起 daemon，必要时再 force ensure 停 stock 让出 `avm`。

### 水印 / 补盲

- `TimeWatermark`：左上角「机位 + yyyy-MM-dd HH:mm:ss」，CPU/GPU 两条路径都支持。
- v162 起时间水印默认开启；新增 GPS/速度第二行（`GpsWatermarkProvider`，需定位权限）。
- 2026 分支另有 `EvsTimestampOverlay`：右上角纯时间、默认开启、清晰档 3 Mbps；**未合并到 AVM 分支**。
- 补盲默认“豪越 L 自动探测”（CarSignalManager / VHAL / Logcat）；无副屏时隐藏副屏补盲入口。

---

## 三、内存经验

### 1. hook client 泄漏

现象：

```text
ps -T 里出现 2 个 EvsRawClient
PSS 从 107MB 涨到 203MB+
Dalvik Heap 80–95MB
```

原因：

- `EvsRawClient.stop()` 只 `closeSocket()` + `interrupt()`，没有 join；
- `connectLoop` 在 connect 返回后没有再次检查 `running`，可能把新 socket 赋给字段后阻塞在 `readFully`；
- hook 会话切换后线程不退出，持有预览 Bitmap/像素数组和帧池。

修复：

- `stop()` 中 `join(500ms)`；
- connect 返回后 `if (!running) { local.close(); break; }`；
- `local.setSoTimeout(2000)`；
- 退出 360 后 `stopHookRecording()` 确实调用 `hc.stop()`。

### 2. 分段封片竞态

现象：上一段 `.tmp` 还在写，新段已开始，旧文件成为孤儿。

修复：

- `EvsVideoRecorder.stop()` 用 `CountDownLatch` 等 `closeSegment()` 完成；
- `EvsRecordingManager.startRecorders()` 开头先 `stopRecorders()`；
- 启动清理 `cleanupOrphanedTemps(context, 30_000)`。

### 3. 看门狗空转

现象：`EvsHookWatch` 每 5 秒拉 ADB，日志出现 `avc denied name_connect dest=5555`，CPU/IO 浪费。

修复：

- `EvsHookShareController.setQuiet(true/false)`；
- 非 360：30s 间隔 + 跳过 `isHealthyLocked()`；
- 360：恢复 5s 检查。

---

## 四、存储经验

### 1. 分段与容量

- 默认 3 分钟；UI 可选 1/3/5；`StorageCleanupManager` 按整段清理。
- 存储上限默认 10GB，AppConfig 支持 5/10/15GB。
- 四路约 43MB/分钟 → 约 2.6GB/小时；按 10GB 约 3.8 小时。
- 单路文件：`yyyyMMdd_HHmmss_{front|back|left|right}.mp4`；录制中 `.mp4.tmp`。

### 2. 孤儿 `.tmp`

- 进程被杀后 muxer 无法再 `stop()`，`.tmp` 无法正常封片。
- 启动时移动到：

```text
/storage/emulated/0/DCIM/EVCam_Video/Recovered/
```

- 不要直接删除现场；便于用户/作者排查。
- 回看只扫 `.mp4`，`Recovered/` 不会污染列表。

### 3. U 盘

- 当前测试 U 盘分区 `0x83`，vold 不挂载；需要 FAT32 MBR `0x0c` 或 exFAT。
- 支持中转写入：先写内部存储，分段后异步转存。
- 插入检测只记录状态，不每次弹 Toast；设置页/日志可查。
- 不要用“49GB 空闲”直接推算录制时长，按实际挂载和上限算。

---

## 五、采样命令

```bash
# CPU
adb shell top -b -n 1 | grep com.kooo.evcam

# GPU 频率
adb shell cat /sys/class/devfreq/e5000000.gpu/cur_freq

# 温度
adb shell 'for z in /sys/class/thermal/thermal_zone*; do echo "$(cat $z/type):$(cat $z/temp)"; done'

# 内存
adb shell dumpsys meminfo com.kooo.evcam | grep -E "TOTAL PSS|TOTAL RSS|Dalvik Heap|Native Heap"

# 磁盘写
adb shell grep ' sda ' /proc/diskstats

# 预览帧计数
adb shell 'uiautomator dump /sdcard/f.xml >/dev/null 2>&1; grep -o "帧=[0-9/]*" /sdcard/f.xml'

# 录像文件
adb shell su 0 ls -lt /storage/emulated/0/DCIM/EVCam_Video | head

# 分段日志
adb logcat -d | grep -E "EVS segment rotate|EVS recorders started|segment close"
```

> `top` 的 %CPU 是**单核百分比**；不要和整机 8 核百分比混用。

---

## 六、回归检查单

| 项 | 通过标准 |
|---|---|
| 停录 | 预览仍出流；日志 `recording stopped only, preview kept` |
| 再开录 | `recording re-armed`，新段生成 |
| 10 次起停 | 无新增孤儿 `.tmp`，每段都封片 |
| 3 分钟轮转 | `elapsedMs` ≈ 180000 |
| 内存 | PSS 稳定在 110–140MB，`EvsRawClient` 只有 1 个 |
| 360 | 原厂画面优先；hook 默认关闭；360 期间暂停 EVS；退出 4s 后恢复 |
| 水印 | 新段四路都有时间；GPS 开启时有第二行 |
| U 盘 | FAT32 MBR/exFAT 可挂载、可转存 |
| 孤儿 | 旧 `.tmp` 在 `Recovered/`，回看列表干净 |

---

## 七、当前硬限制

- Camera2 摄像头数 = 0，只能走 EVS/VHAL。
- EVS 源头 1280×800@10fps；4K/60fps 不现实。
- 本车只有 display 0，无副屏；副屏补盲入口隐藏。
- 原厂 360 永远优先；只能避让/hook，不能接管 UI。
- `su` 不是固定可用：`EvsCaptureStarter.canExecuteSu()` 运行时探测；实测存在 `su: setgid failed`，此时靠 platform/system 自身 uid 或本地 ADB key。不要写死 `directSu`。
- 录音、RTSP、真正 360 拼接、停车监控低功耗尚未实现。
