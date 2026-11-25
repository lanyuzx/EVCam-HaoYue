# EVS 四路原始画面接入 EVCam —— 项目记忆 / 后续计划

> 记录时间：2026-11-08 傍晚（ADB 断开前最后一次车机操作）
> 用途：下次继续时的上下文。所有结论都来自实测，未验证项已明确标注。

---

## 1. 目标与硬约束

**目标**：在 EVCam（`com.kooo.evcam`）基础上改代码，把车机四路环视相机的**原始画面**实时渲染进 App，并用于**停车监控 / 行车监控**。

**用户明确约束（2026-11-08 追加）**：
1. **不要影响现有车机 App**（原生 360 不能黑屏、不能被挤掉）；
2. **不要改动车机系统**（不刷机、不动 `/system`、不替换 vendor APK）；
3. 删除"调用 360 录屏"那套逻辑，只保留四路摄像头逻辑；
4. 桌面只保留一个 EVCam 图标，不要一堆测试入口。

**合规要求**：仅个人学习/非商用；测试后恢复原生 AVM。

---

## 2. 车机与链路事实（已实测）

- 车机：ECARX **VX11_A3**，SoC se1000，Android 11 userdebug，root adb 可用，SELinux Permissive。
- 标准 Android **Camera2 没有暴露任何摄像头**（`cameraIds.length == 0`），所以 EVCam 的 Camera2 录像永远"摄像头未就绪"。
- 四路相机由 vendor 的 `evsrenderengine`（360 引擎）通过 automotive EVS 通道独占管理。
- 帧源真实布局：ION **横幅 buffer 5120×800×2B = 8 196 096 B**（YUYV，fourcc `0x56595559`），四路各占 1280 宽；fd 末尾多 4096 页。
- **机位映射（实测确认）**：
  - `cam0 = 后`，`cam1 = 右`，`cam2 = 左`，`cam3 = 前`（2026-11-14 实车确认前后与早期记录相反）
  - 验证样本：`cam9_s12_banner.raw` 四格渲染（q0 前/q1 右侧白色厢车/q2 左侧紫色轿车/q3 后向道路）
- vendor `BufferDesc` 的 width/height/stride/format **不可信**（实测 1280×3200 / stride=1280 / fmt=1280），必须靠 `lseek(fd,0,SEEK_END)` 判 banner。
- 撕裂根因 = CPU 缓存陈旧 → 读前/读后 `ioctl(fd, DMA_BUF_IOCTL_SYNC, {READ|START/END})`。
- 协议 stride 语义 = **字节/行**（YUYV 1280 像素 = 2560 字节）；App 端按字节解码。
- **vendor 已知 bug**：车门/车窗状态 transact 触发 `sdk_manager::init_sdk` 二次调用，`svm_3rdparty_init` 检测到"未 deinit 再次 init"直接 `abort()` 杀引擎。
  - 修复：hook 里 patch `libvc_avm.so` 中 `svm_3rdparty_init` 的 GOT 槽，第二次调用前先 `svm_3rdparty_deinit()`（vendor 自己的 deinit 路径同款，无参函数）。
- **原生 360 黑屏的真实原因**：不是 hook 抢相机，而是**两个引擎实例并存**（手动 kill 后系统 watchdog 又拉起 stock 实例）。解决：用 init 服务语义 `stop evsapp; stop evsrenderengine` 再手动起 hooked 实例，并确认各只有 1 个进程。
- **hook 是被动读帧**，不打开相机、不占相机资源 → 与原生 360 同时工作**不冲突**（R 挡已验证）。

---

## 3. 已完成的代码/功能

### 3.1 hook（`avm_probe/avm_evs_hook.cpp`，最新 64016 B）
- GOT patch `hidl_handle::operator=`，在 `StreamHandler::deliverFrame` 抓帧；
- banner 模式：`lseek` 判定 + `mmap` + 双拷贝 stable 校验 + `DMA_BUF_IOCTL_SYNC`；
- 四路切片发送，`stride = CAM_W*2 = 2560`（字节）；
- `svm_3rdparty_init` 二次 init 前 deinit（修复引擎被门/窗事件杀）；
- 诊断：`/data/local/tmp/hook_trace.log`、`/data/local/tmp/fdump/cam9_sN.raw`；
- 关键：wrapper 必须转发 `g_real_assign` 返回值；BufferDesc 必须用 `process_vm_readv` 读。

### 3.2 EVCam（v91 / versionCode 91 / 1.7.3-evs5，已安装）
- **删除全部 360 录屏逻辑**：
  - 删除 `CameraFallbackController`、`MediaProjectionService`、`ScreenRecordTestActivity`、`FallbackRecordService`、`activity_screen_record_test.xml`；
  - manifest 去掉相关 service/activity/权限；
  - MainActivity 去掉 fallback 分支、MediaProjection 回调、FallbackRecordService 引用。
- **新增 `EvsRawClient.java`**：连接 `@evcam_evs` abstract socket，40 字节小端头（magic `0x45564331`），YUYV→Bitmap，自动重连（2 秒），**读线程 + 独立转换线程**（v91 修复"像截图"问题：原来读/转同线程导致 hook 发送超时 3 秒断链），每机位预览限速 200ms，每 3 秒打印 `frames cam0/1/2/3=` 日志。
- **MainActivity 集成**：`onResume` 把 4 个 `ImageView` 叠加到 `texture_front/back/left/right` 父容器上；`onPause` 断开；无 hook 时透明不影响原功能。
- **布局 `activity_main.xml`** 重写为 2×2 宫格：
  - 前（左上）/ 右（右上）/ 左（左下）/ 后（右下）；底部悬浮小按钮条（菜单/录制/拍照/退出）。
- **桌面收敛**：只有 `MainActivity` 一个 LAUNCHER 入口；摄像头诊断/AVM流测试/原始四路测试保留 adb 启动能力。
- 删除主界面"4路"调试浮标。

### 3.3 脚本
- `avm_probe/build_evs_hook.sh`：NDK 直编。
- `avm_probe/start_evs_capture.sh` / `stop_evs_capture.sh`：启停链路/恢复原生。
- 注意：手动启动建议用下面第 6 节的干净流程（避免双实例）。

### 3.4 交付包（旧，v85 时代）
- `EVCam-evs3-交付包-20261108.zip`（23MB，含 hook 源码/so/APK/截图/样本/README）。
- 注意：包内 APK 是 v85，界面与逻辑早于 v87+；如需给用户新包要重新打。

---

## 4. 方案评估（当前约束下）

| 方案 | 原理 | 改系统 | 影响原生 App | 适用场景 |
|---|---|---|---|---|
| **被动 hook（现状）** | LD_PRELOAD 注入引擎，被动复制已渲染帧 | 否（进程内存，重启即消失） | 需重启引擎加载，短暂中断；用 stop/start 可避免双实例 | R 挡 / 360 打开时四路原始帧；可做 MediaCodec 录制 |
| **B：EVCam 直接开 EVS 相机** | 自己当 EVS HAL 客户端取流 | 否 | **可能抢占相机**（取决于 HAL 是否支持多客户端） | 停车/行车监控（P/D 挡连续取流）的唯一干净路径（若多客户端支持） |
| **A：App 自动拉起 360** | 通知 vendor 打开 360，hook 抓帧 | 否 | 改变 vendor App 运行状态；P 挡可能 1.2 秒自动退出 | 只作备选 |
| **D：MediaProjection 录屏** | 录原生 360 合成画面 | 否 | 否 | 用户已明确删除，仅接受合成画面时考虑 |

**关键待验证**：EVS HAL 是否支持**多客户端同时取流**。
- 支持 → B 可行，EVCam 可 24 小时监控，与原生 360 共存；
- 独占（EBUSY）→ B 不可行；只能 R 挡 hook 录制，或接受 A 的局限。

**P 挡实测现象**：360 会话约 1.2 秒后自动退出（需再次确认是 UI 超时还是硬性策略）。

---

## 5. 下一步计划（优先级）

### 第一步：ADB 恢复后（只读探测，不动任何逻辑）
1. `lshal | grep -i evs` 确认 EVS HAL 服务名/版本；
2. 查 `/dev/video*` 是否存在、root 能否打开；
3. `lsof`/`fuser` 看 P 挡（360 关闭）时 `evsrenderengine` 是否仍持有相机；
4. **R 挡原生 360 出流时**，用 root 起第二客户端尝试打开同一路 EVS 相机：
   - 成功出帧 → 多客户端支持 → B 可行；
   - `EBUSY` → 独占 → B 否定。
5. 同时验证 v91 异步转换后是否还断链（`logcat | grep EvsRawClient` 不应频繁 `client closed`；`frames cam0/1/2/3` 应持续增长）。

### 第二步：按探测结果决策
- **若多客户端支持**：实现 B（native EVS 客户端 / root daemon → socket → 现有 `EvsRawClient`），加"让行"策略（360 活动时释放），再做 MediaCodec 录制（停车监控循环覆盖、行车监控分段）。
- **若独占**：保留被动 hook；先做 **R 挡录制**（零干扰），停车/行车监控需与用户重新对齐预期。

### 第三步：录制功能（帧源稳定后）
- MediaCodec H.264 + MediaMuxer，YUYV→NV12（COLOR_420）；
- 四路合一（2×2）或分路文件；停车监控建议循环覆盖 + 移动侦测触发（后续）。

---

## 6. 常用命令 / 坑

### ADB 连接
```bash
# 车机热点 IP 常变（192.168.8.x / 192.168.3.x 等），先扫：
for i in $(seq 2 254); do (nc -z -G 1 192.168.8.$i 5555 2>/dev/null && echo "192.168.8.$i:5555 OPEN") & done; wait
adb connect <IP>:5555
adb root
```

### 干净启动 hook 链路（避免双实例）
```bash
D=<IP>:5555
adb -s $D shell 'stop evsapp; stop evsrenderengine; sleep 2; killall evsapp evsrenderengine 2>/dev/null'
adb -s $D push avm_probe/libevs_hook.so /data/local/tmp/
adb -s $D shell 'setsid env LD_PRELOAD=/data/local/tmp/libevs_hook.so /system/bin/evsrenderengine >/data/local/tmp/evs_engine_hook.log 2>&1 </dev/null &'
sleep 5
adb -s $D shell 'setsid /system/bin/evsapp >/data/local/tmp/evsapp_hook.log 2>&1 </dev/null &'
# 验证：各只有 1 个进程 + socket 监听
adb -s $D shell 'ps -A | grep -E "evsrenderengine|evsapp" | grep -v grep'
adb -s $D shell 'ss -xlnp | grep evcam'
```

### 恢复原生 AVM（测试完必须执行）
```bash
./avm_probe/stop_evs_capture.sh
# 或：
adb shell 'killall evsapp evsrenderengine; sleep 2; start evsapp; start evsrenderengine'
```

### 诊断
- `/data/local/tmp/hook_trace.log`：`assign`、`fdump seq/stables`、`svm re-init`、`socket listening`；
- `logcat | grep EvsRawClient`：连接状态与帧计数；
- `logcat | grep EvsHoo`：`EVS client connected` / `client closed`（频繁 close = 客户端读得慢，已由 v91 分离线程修复）；
- `/storage/emulated/0/Android/data/com.kooo.evcam/files/vendor_frames/`：App 每帧落盘（旧逻辑，v87+ 仅测试页使用）。

### 坑
1. **不要用 `setsid env ... &` 包装 shell**（`/system/bin/env` 不存在会静默退出）；直接 `setsid env LD_PRELOAD=... /system/bin/evsrenderengine` 可以（当前有效）。
2. `killall evsapp` 后系统可能自动拉起 stock 引擎 → 双实例黑屏；先 `stop` init 服务。
3. `lseek` fd 判 banner（`8196096`）；不要相信 vendor desc 的 w/h/stride。
4. `svm_3rdparty_init` 二次 init 会 abort —— 已由 hook 修复，不要移除该 patch。
5. `EVCam` 主界面四格是叠加 ImageView，`onPause` 必须断开 socket，否则后台转换耗电。
6. 当前 git 分支：`feature/reverse-engineering`；最后一次提交 `3178654`，v87~v91 的改动**尚未提交**（录制删除、布局、EvsRawClient、版本号）。

---

## 7. 当前设备状态（2026-11-08 16:50，ADB 断开前）

- EVCam **v91 (1.7.3-evs5)** 已安装并启动过；
- hook 引擎 pid 1570（带 `LD_PRELOAD`）在运行，socket `@evcam_evs` 监听正常；
- 车机 Wi-Fi/热点随后断开，ADB `192.168.8.130:5555` offline；
- 原生服务最终恢复方式见第 6 节 `stop_evs_capture.sh`；
- 下次开工先确认：是否还有 hooked 引擎残留（`/proc/*/environ` 查 `LD_PRELOAD`），必要时彻底 kill 后按干净流程重来。

---

## 8. 2026-11-14 录制接入（已实现并验证编码）

### 代码

- `EVCam/app/src/main/java/com/kooo/evcam/EvsRawClient.java`
  - 新增 `RawListener`：读线程收到的每一帧先回调给录制器（回调内立即拷贝），
    预览仍然按 5fps 节流，互不影响。
- `EvsVideoRecorder.java`（新增）
  - YUYV -> NV12/I420 -> MediaCodec H.264 -> MediaMuxer。
  - 每路 1280x800、15fps、2Mbps，硬件编码器 `OMX.hantro.video.encoder.avc`。
- `EvsRecordingManager.java`（新增）
  - 四路 cam0..3 映射 `back/right/left/front`（2026-11-14 实车确认）。
  - 文件：`/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_{position}.mp4`。
  - 分段时长复用 `AppConfig.getSegmentDurationMs()`；换段时调用
    `StorageCleanupManager.cleanupNow()`，复用现有存储清理。
  - App 打开后自动 armed，收到第一帧才开始建文件。
- `MainActivity.java`
  - `setupEvsRawPreview()` 里创建并启动 `EvsRecordingManager`。
  - 打开 App 时主动请求一次车机原生 AVM（`MainAvmActivity` + `com.jsbd.avm.OPEN`）。
  - `onPause` 不再停止 EVS 客户端/录制（360 覆盖到前台时继续录）。
- `StorageCleanupManager.java`
  - 新增 `cleanupNow()`，供换段时立即清理。

### 2026-11-14 实测结果

- 车机：VX11_A3 / Android 11 / root ADB。
- 原生 AVM 在 P 挡、ACC 关闭状态下只出流约 2 秒
  （EVS HAL `startVideoStream` -> 2s 后 `stopVideoStream`）。
- 在这 2 秒窗口内，EVCam 成功写出 4 路 MP4：
  `20261114_130920_front/right/left/back.mp4`，
  `MediaMetadataRetriever` 可读出 `1280x800` 并成功抽帧；
  抽出的左摄画面正常（鱼眼、车身、地库环境）。
- 说明编码/封装/分段/存储链路已经可用，剩下的是“让 EVS 持续出流”。

### 当前阻塞

- P 挡 / ACC OFF 时，车机原生 AVM 不保持会话，EVS 相机关流。
- 需要至少满足其一才能 24 小时连续录：
  1. 车辆 ACC ON，且挂 R 挡 / 保持 360 会话；
  2. 实现真正的 EVS HAL 客户端（自己 `openCamera` + `startVideoStream`），
     不依赖车机 AVM UI。HAL `lshal` 显示 `0/3`，理论上支持多客户端；
  3. 继续研究 `libvision_sdk` 完整 init 链（mms/config/nativewindow/app_mode=1）。
- 当前验证 APK：`EVCam-evsrec-v1.7.3-20261114-release.apk`（versionCode 92）。
