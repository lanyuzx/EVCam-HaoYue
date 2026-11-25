# EVS HAL 直连客户端：探针与 Daemon 结果

> 2026-11-20 实车验证通过
> 对应 APK：`1.7.3-test-11202143`（versionCode 97）

## 1. 结论

方案 2 可行，而且已经跑通：

```text
App 打开
  -> 通过本地 ADB 启动 evs_camera_daemon（root）
  -> daemon 直接 openCamera("avm")
  -> 25fps 原始帧
  -> 切成四路 1280x800 YUYV
  -> 通过 @evcam_evs socket 发给 EVCam
  -> App 预览 + 四路录制
```

不再需要：

- `libevs_hook.so` 注入 `evsrenderengine`
- 原生 360 / `com.ecarx.avm.OPEN`
- R 挡 / ACC 状态
- 360 覆盖 App 界面

## 2. 探针结果（evs_client_probe）

```text
camera[0]=avm
camera[1]=apa
camera[2]=rvc

openCamera(avm) ok
setMaxFramesInFlight(4) ok
startVideoStream ok

frame #1 id=1 1280x3200 stride=1280 fmt=20 fd=6
dump /data/local/tmp/evs_probe_cam1.raw bytes=8196096
initial frames=25
frame #100 / #200 ...
```

说明：

- HAL 允许客户端直接打开 `avm`；
- `BufferDesc` 的 w/h/stride 不可信（和 hook 结论一致），实际 fd 大小是 8,196,096 字节；
- 真实布局是 5120x800 YUYV，四路各 1280 宽；
- `mmap` 在 root daemon 里可用（不需要 `GraphicBufferMapper`）；
- 抽出的 front slice 是真实夜间道路画面；
- 帧率约 25fps，远高于 hook 的 5fps。

## 3. Daemon 设计

源码：`avm_probe/evs_camera_daemon.cpp`

```text
IEvsEnumerator::getService()
  -> getCameraList()
  -> openCamera("avm")
  -> setMaxFramesInFlight(4)
  -> startVideoStream(Stream)

Stream::deliverFrame:
  -> lseek(fd) 取 8196096 字节
  -> DMA_BUF_IOCTL_SYNC
  -> mmap
  -> 切成 4 个 1280x800 YUYV
  -> 塞进发送队列
  -> doneWithFrame
  -> munmap

sender 线程:
  -> @evcam_evs 抽象 socket
  -> 协议与 hook 完全一致（40 字节头 + YUYV）
  -> 10fps 节流（SEND_INTERVAL_MS=100）
```

App 侧 `EvsRawClient` / `EvsRecordingManager` 不需要改协议。

## 4. App 启动方式

`EvsCaptureStarter` 已改为启动 daemon，而不是 hook：

```text
assets/evs_hook/evs_camera_daemon
  -> 复制到 /data/local/tmp/evs_camera_daemon
  -> 通过本地 ADB 执行 su 0 sh start_evs_daemon.sh
  -> 脚本恢复 stock evsapp/evsrenderengine（释放 @evcam_evs）
  -> setsid /data/local/tmp/evs_camera_daemon &
```

App 端已移除 `requestNativeAvm` 调用，所以不会再弹原生 360。

## 5. 实车验证

2026-11-20 21:43 从 stock 状态打开 App：

```text
evs_camera_daemon pid 26514
@evcam_evs 监听
client connected fd=7

状态条：EVS 出流中  帧=46/46/46/46
10 秒后：帧=880/880/880/880
第一段 60 秒：
  back  3.9M
  front 3.9M
  left  4.0M
  right 3.9M
第二段继续：2.8~2.9M ...
```

车机 UI：

```text
打开设置正常
返回 EVCam 正常
lshal: android.hardware.automotive.evs@1.0 ... 1/3
```

说明 daemon 与原生服务可以共存（多客户端），且不再触发 360 覆盖。

## 6. 编译链路（可复现）

### 6.1 获取 hidl-gen

从 AOSP prebuilts 的 GitHub 镜像拿 darwin 版（jsDelivr 可达）：

```text
https://cdn.jsdelivr.net/gh/LineageOS/android_prebuilts_build-tools@lineage-21.0/darwin-x86/bin/hidl-gen
```

### 6.2 获取 HAL 定义

```text
android_hardware_interfaces@lineage-18.1:
  automotive/evs/1.0/{types,IEvsEnumerator,IEvsCamera,IEvsCameraStream,IEvsDisplay}.hal

android_system_libhidl@lineage-18.1:
  transport/base/1.0/{types,IBase}.hal
  transport/manager/1.0/*.hal
```

### 6.3 生成头文件

```bash
hidl-gen -o out -L c++-headers \
  -r android.hardware:hardware/interfaces \
  -r android.hidl:system/libhidl/transport \
  android.hardware.automotive.evs@1.0

hidl-gen -o out -L c++-headers \
  -r android.hidl:system/libhidl/transport \
  android.hidl.base@1.0

hidl-gen -o out -L c++-headers \
  -r android.hidl:libhidl/transport \
  android.hidl.manager@1.0
```

### 6.4 依赖头文件

需要 AOSP 的：

- `libhidl/base/include`、`libhidl/transport/include`
- `libhwbinder/include`
- `system/core/libutils/include`、`libcutils/include`、`liblog/include`
- `libbase/include`（android-base）
- `external/libcxx/include`
- 修补 `libcxx/include/support/android/locale_bionic.h`，注释掉
  `__posix_l_fallback.h`（新版 bionic 已自带这些函数）

### 6.5 编译

必须用 AOSP libc++ 头文件，让符号是 `std::__1`，才能和车机系统库链接：

```bash
aarch64-linux-android30-clang++ -std=c++17 \
  -nostdinc++ -I external/libcxx/include \
  -fPIE -pie -O2 -fno-rtti \
  -I out -I libhidl/base/include -I libhidl/transport/include \
  -I libhwbinder/include -I system/core/libutils/include \
  -I system/core/libcutils/include -I system/core/liblog/include \
  -I libbase/include \
  evs_camera_daemon.cpp \
  android.hardware.automotive.evs@1.0.so \
  -lhidlbase -lhidltransport -lutils -lcutils -lbase -llog -lvndksupport \
  -lc++ -ldl -lm -nostdlib++ \
  -o evs_camera_daemon
```

## 7. 当前限制 / 后续

- daemon 由 App 本地 ADB 启动；App 不打开时 daemon 仍在跑，但重启后需要 App 再拉一次。
- 还未做“daemon 崩溃自动重启”的 App 侧监控。
- 还未做 24 小时长跑记录；需要观察内存/温度/文件循环。
- 原生 360 与 daemon 多客户端共存已验证一次，建议继续观察。
- 之前 hook 方案仍保留（`start_evs_capture.sh`），但 App 默认已改为 daemon。

---

## 8. 后台录制（v98 / v99）

问题：v97 的录制仍在 Activity 进程里，推到后台几分钟后 App 进程会被系统回收，
文件停止增长（实测 21:59 停止，22:04 App 已不在进程列表）。

v98 起新增 `EvsRecordingService`：

- 前台服务（`foregroundServiceType=dataSync`）+ WakeLock；
- 服务自己持有 `EvsRawClient` + `EvsRecordingManager`；
- Activity 只保留预览连接，`onPause` 断开预览，录制不受影响；
- daemon 改为最多 4 个客户端，预览和录制各一条连接；
- 慢客户端 200ms 发送超时，避免冻结的预览连接拖住录制；
- 通知栏“EVCam EVS 录制中”，带“停止录制”。

实测（v99，2026-11-20 22:10）：

```text
按 Home 前：EVS 出流中 帧=113/113/113/113，文件 ~1.2MB
按 Home 40 秒：EvsRecordingService 仍 isForeground=true
               App 进程和 daemon 都存活
               新段文件继续增长（47KB -> 1.35MB）
回到 App：预览重新连接，帧=46/46/46/46
```

结论：**v99 推到后台仍会录制**；前提是服务不被系统强杀。
真正 24 小时还需要长时间观察内存/温度/存储，以及 daemon 崩溃自动重启。

当前 APK：

```text
versionName: 1.7.3-test-11202210
versionCode: 99
SHA-256: 525b7fbe0a12dcae37760400092048777242fd7e9b7462fd713157cf51b4e518
```

---

## 9. 稳定性 / 24 小时优化（v100）

### 9.1 daemon 看门狗

`EvsRecordingService` 新增 `EvsWatchdog` 线程：

- 每 6 秒检查一次；
- 客户端已连接且 15 秒内没有新帧 → 判定断流，重启 daemon；
- 客户端断开且 `@evcam_evs` 不存在 → 判定 daemon 已退出，重启 daemon；
- 重启走 `EvsCaptureStarter.restartDaemon()` 的轻量脚本，只 kill/拉起
  `evs_camera_daemon`，不再 stop/start stock `evsapp` / `evsrenderengine`；
- 30 秒冷却，避免频繁重启；
- 通知栏同步显示：录制中 / 断流重启中 / 采集进程退出重启中。

### 9.2 开机自启

`BootReceiver` 在 `BOOT_COMPLETED` 时同时启动 `EvsRecordingService`。
开机时 adbd 可能还没就绪，服务内看门狗会自动重试。

### 9.3 首帧初始化不再阻塞读线程

`EvsRecordingManager` 把 4 个 MediaCodec 的初始化从 socket 读线程移到
`EvsRecInit` 线程，避免超过 daemon 的 200ms 发送超时被踢下线。

### 9.4 只录制模式

`EvsRawClient` 新增 `previewEnabled=false` 构造：
录制服务不再每 200ms 给四路拷贝帧、转 Bitmap，后台长时间运行更省 CPU/GC。
预览仍由 MainActivity 自己连接。

### 9.5 存储策略

- 视频上限默认 10GB -> **5GB**，旧值一次性迁移；
- 分段默认 1 分钟 -> **5 分钟**，旧值一次性迁移；
- 清理按时间戳整段删除，避免只删掉某一路；
- 最新一段和 60 秒内仍在写的文件不删；
- 复用同一个 `StorageCleanupManager` 实例。

### 9.6 右上角 CPU 温度 / 内存

新增 `SystemMonitorOverlay`，在录制界面右上角显示：

```text
CPU 48°C   RAM 3.2/7.6G
```

- 温度优先读 `/sys/class/thermal/thermal_zone*` 里的 CPU/SOC zone；
- 读不到时退回其他非电池 zone / cpufreq / hwmon；
- ≥70°C 显示黄色，≥80°C 显示红色；
- 每 2 秒刷新，`onResume` 启动、`onPause` 移除。

### 9.7 编码参数

- `FRAME_RATE` 15 -> 10，与 daemon 实际 10fps 出帧一致。

当前 APK：

```text
versionName: 1.7.3-test-11211922
versionCode: 100
SHA-256: df9688734a99c7ae9a044be22b3a947623a315d652336a9564f4414c0d988bf7
```

---

## 10. v101：稳定性修复 + 安装流程优化

### 10.1 审查后修复

- 服务销毁竞态：`client`/`manager` 的发布与 `onDestroy` 用锁串行化，
  `destroyed` 标记阻止“服务已停又继续录”的幽灵录制；`startForeground`
  失败会直接停止服务而不是崩溃。
- 录制器初始化与 `stop()` 用同一把锁，初始化中途停止不会漏掉 MediaCodec。
- 看门狗用 `max(lastFrame, connectedAt)` 判断，断流需连续 2 次确认才重启，
  并等待首次 `ensure()` 完成，避免误杀刚恢复的 daemon。
- 换段清理改为只清视频、静默执行，不再每 5 分钟弹 Toast。
- 整段删除：显式保护当前时间戳，按时间戳升序删除，至少保留最近 2 段，
  遇到最近 60 秒仍在写的段就停止。
- `EvsVideoRecorder.stop()` 修复 HandlerThread 永不退出的泄漏。
- `restartDaemon` 用脚本输出 `DAEMON_OK` + socket 复查判断成功，不再把空输出当成功。

### 10.2 安装流程（普通 APK）

授权失败时 App 会自动生成：

```text
/sdcard/evcam_setup.sh
```

并弹出对话框显示短命令：

```sh
su 0 sh /sdcard/evcam_setup.sh
```

车主只需要在应用管家/甲壳虫终端执行这一条，然后重启车机。
不再需要复制几百字符的一行命令。

### 10.3 零命令安装（平台签名变体）

车机是 test-keys / permissive，且平台签名证书为 `c8a2e9bc...`。
用 AOSP 公共 `platform.pk8` / `platform.x509.pem` 生成
`EVCam/keystore/platform.jks` 后，可以构建：

```bash
cd EVCam
./gradlew :app:assemblePlatformRelease
# 输出 app/build/outputs/apk/platform/release/app-platform-release.apk
```

该变体声明 `sharedUserId=android.uid.shell`，进程属于 shell 组，
可以直接执行 `su`，**不需要 ADB key、不需要 5555、不需要终端命令**。
安装前必须先卸载旧 EVCam（签名和 uid 都变了），/sdcard 录像不受影响。

代码里 `EvsCaptureStarter.canExecuteSu()` 会优先尝试直接 `su`，
失败才回退到本地 ADB；两个变体共用同一套代码。

已用 AOSP 公共平台密钥构建并通过证书校验（2026-11-21）：

```text
平台密钥证书 SHA-256: c8a2e9bc...（与车机平台签名一致）
平台 APK: EVCam-evsrec-v1.7.3-platform-20261121-release.apk
平台 APK SHA-256: 31caa270b169219cf0970896c4bcb189b62cfb9e3ffa0037091e6c9fbcaf38b4
manifest: sharedUserId=android.uid.shell
签名方案: v2
```

> 平台签名 APK 与普通 APK 不能互相覆盖安装；切换前先卸载旧 EVCam。
> `/sdcard/DCIM` 里的录像不受影响。

当前普通 APK：

```text
versionName: 1.7.3-test-11211934
versionCode: 101
SHA-256: 027292d72623560f13bd6b6f6b6d624716fd96cf78339f79c25046469ecd3cb7
```

---

## 11. v102：卡死 / 录制失败 / 回放 / 文件过大修复

### 11.1 录制失败（启动、点击录制）

根因：EVS 模式下仍会初始化 Camera2，录制按钮也走 Camera2，
但本车 Camera2 录制不可用，于是弹“录制失败”。

修复：

- 新增 `AppConfig.isEvsModeEnabled()`，VX11/豪越 L 默认开启；
- EVS 模式下 `initCamera()` 直接返回，不再打开 Camera2；
- 录制按钮、自动录制、停止录制全部改走 `EvsRecordingService`；
- 拍照按钮在 EVS 模式下直接保存当前前视预览帧。

### 11.2 360 / 倒车卡死

根因：EVS daemon 一直占着 `avm` 摄像头，原生 360/倒车再打开同一个
EVS camera 时冲突，导致两边卡死。

修复：

- 新增 `AvmForegroundMonitor`：
  - 优先读 `VIDEO_REQUEST_AVM` 系统属性（最快）；
  - 其次 `getRunningTasks` 顶层 Activity（平台/Shell 身份有 `REAL_GET_TASKS`）；
  - 最后 `UsageStatsManager` 事件；
- `EvsRecordingService` 每 200ms 检查一次；
- 检测到 360/倒车在前台时：
  1. 立即 `killall evs_camera_daemon`，释放 EVS camera；
  2. 关闭当前 mp4 分段；
  3. 通知栏显示“360 占用摄像头，EVS 录制已暂停”；
- 360 退出后自动重启 daemon 并恢复录制。

### 11.3 文件过大

- daemon 出帧 10fps -> 5fps；
- 编码 5fps / 每路 1.2Mbps；
- 预览 Bitmap 改为 1/4 分辨率（640x400），转换 CPU 和内存降到 1/4。

### 11.4 回放 bug

- 录制先写 `yyyyMMdd_HHmmss_position.mp4.tmp`，
  分段关闭后再改名 `.mp4`；
- 回放/上传只扫描 `.mp4`，不会看到正在写入、没有 moov 的半成品；
- 清理逻辑识别 `.mp4.tmp`，当前段仍受保护；
- 启动时清理超过 10 分钟的残留 `.tmp`。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261121-v102-release.apk
SHA-256: 4af37191fe3d2f4d7016be6cdf3aadfa1e83ef55c720b739e63f34e4b6390cb3

平台版: EVCam-evsrec-v1.7.3-platform-20261121-v102-release.apk
SHA-256: f5c9ac5ea834e49400afaf9ca8eb5574d87ae61169d66c35f793600ca7c7ee90
versionCode: 102
versionName: 1.7.3-test-11212034
```

---

## 12. v103：空白界面 / 360 误判修复

v102 在部分车上出现“装完一片空白，只显示 EVS 相机未连接”：

1. `VIDEO_REQUEST_AVM` 在部分车常驻为 1，被当成 360 正在占用，
   daemon 一直不启动；
2. 启动时先判断 AVM 再启动 daemon，误判时会永久空白；
3. 普通版未授权时，界面只有一行“未连接”，没有告诉车主怎么办。

v103 修复：

- `VIDEO_REQUEST_AVM` 只作为“可能有 AVM”的提示，必须由顶层 Activity
  或 UsageStats 再次确认才暂停；
- 启动时**无条件**拉起 daemon，AVM 真在前台时 200ms 内再暂停释放；
- EVS 启动失败会弹窗显示：
  - 当前是平台版还是普通版；
  - 具体失败原因；
  - 一次性授权短命令；
  - “重试”按钮；
- 状态条显示具体错误；点状态条可重新打开诊断弹窗；
- 360 占用时状态条显示“360 占用摄像头，EVS 录制已暂停”。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v103-release.apk
SHA-256: 363b98d0a8d9a7e5a620a409c1d05069a604d15a8410e0cb3893ba1b146e6b53

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v103-release.apk
SHA-256: ffbeb25bf8c12312ed2d1f48ceb98080d1fd13a9ea0068ea3d1a69bd7929376d
versionCode: 103
versionName: 1.7.3-test-11221354
```

---

## 13. v104：空白界面诊断增强

v103 在部分车上仍只有“EVS 相机未连接”，但日志里没有 EVS 信息。
v104 增强：

- 画面中央新增大提示，不再只有顶部一行小字：
  - 显示具体失败原因；
  - “点这里查看原因 / 授权方法”，点一下打开诊断弹窗；
- 诊断报告新增 `EVS / daemon 状态` 段：
  - uid / 平台版还是普通版；
  - evsMode / 开机自启；
  - evsServiceRunning / evsAvmPaused；
  - `@evcam_evs` socket 是否可连；
  - direct su 是否可用、路径、uid；
  - `EvsCaptureStarter` 最后一次状态；
  - `evs_camera_daemon` pid；
  - AVM 检测结果；
  - `ro.boot.selinux`、`VIDEO_REQUEST_AVM`、`evs_app.camera_status`；
  - `/data/local/tmp/evs_camera_daemon.log` 尾部。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v104-release.apk
SHA-256: 9b4fa11e2f13c51378e75df8d9e22d75d9d3d9ba7d07495405343470e4e5be84

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v104-release.apk
SHA-256: 70ef99b6b8558e193eebff8b107c42095acd7e5f390d3cf0b9a101bfad10df9e
versionCode: 104
versionName: 1.7.3-test-11221359
```

---

## 14. v105：平台版 su 不可用时的直启 / 强制启动

v104 实测：平台版车机上 `su` 不可用，`canExecuteSu()` 返回 false，
App 回退到本地 ADB，但 5555 没开 → `ECONNREFUSED`，界面空白。

v105 新增两级兜底：

1. **直接以 shell uid 启动 daemon（不需要 su、不需要 adb）**
   - App 已经是 `android.uid.shell`；
   - 把 daemon 复制到 `/data/local/tmp`；
   - `setsid /data/local/tmp/evs_camera_daemon &` 直接启动；
   - 如果 SELinux 允许 shell 打开 EVS，就直接出流。
2. **强制启动（需要 su 或已授权的 ADB）**
   - 普通启动 15 秒内没有 socket → 自动尝试：
     `stop evsapp; stop evsrenderengine; sleep 2; killall;`
     再启动 daemon，把 EVS camera 让出来；
   - 代价：原生 360 暂停，重启车机恢复；
   - 通知栏显示“EVS 已强制启动，原生 360 暂停”。

另外：

- `su` 候选路径增加 `/sbin/su`、`/su/bin/su`、`/debug_ramdisk/su`；
- daemon 启动后必须等到 `@evcam_evs` 真正可连才算成功；
- 诊断报告新增 `forceUsed`、`lshal EVS`、`ps EVS`、`lastStatus`、daemon 日志尾部。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v105-release.apk
SHA-256: a9ae3720078558b1d5a3075188fcfd56082358c1340c07202e2f1e94560f3fdd

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v105-release.apk
SHA-256: ae2070bd7d369c88782bc7676c17b6872b79920f16219097df7d24a8e44f5cb4
versionCode: 105
versionName: 1.7.3-test-11221407
```

---

## 15. v106：EVS 拍照四路命名修复

问题：EVS 模式拍照只保存了一张 `yyyyMMdd_HHmmss_evs.jpg`，
回放按 `yyyyMMdd_HHmmss_front/back/left/right.jpg` 分组，
`evs` 不是合法机位，所以四格全部显示“无图片”。

修复：

- 拍照一次保存四路：
  `yyyyMMdd_HHmmss_back/right/left/front.jpg`
  （索引与 `EvsRecordingManager.POSITIONS` 一致）；
- 回放跳过没有合法机位的空组，旧的 `_evs.jpg` 不再显示“无图片”；
- 四路缺哪一路就只保存哪几路，回放对应格子显示“无图片”。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v106-release.apk
SHA-256: da90ff43821339bda13e06a5b38662c0298dea203c1e31189f33d8488df9082f

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v106-release.apk
SHA-256: 8e0932e0e6934dc914364f46749f1918525f3287fa7e80c9afd34b8a66bde8f6
versionCode: 106
versionName: 1.7.3-test-11221418
```

---

## 16. v107：性能降载

车机实测 CPU 64°C / RAM 4.4/11.9G，主要负载来自 EVS 预览转换和 4 路编码。

v107 降载：

- 预览从 5fps 降到约 3fps；
- 预览 `int[]` + Bitmap 双缓冲复用，不再每帧 new，GC 抖动明显降低；
- 录制从 5fps 降到约 3fps（daemon 仍 5fps，录制端按时间戳丢帧）；
- 每路码率 1.2Mbps -> 1.0Mbps；
- 帧日志 3 秒 -> 10 秒；
- 右上角 CPU/内存刷新 2 秒 -> 5 秒。

本地验证：

```text
./gradlew test                          BUILD SUCCESSFUL
./gradlew :app:assembleStandardRelease  BUILD SUCCESSFUL
./gradlew :app:assemblePlatformRelease  BUILD SUCCESSFUL
./gradlew lint                          23 个历史 lint error（与本次 EVS 改动无关）
```

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v107-release.apk
SHA-256: a79e66e679b8df460e406d3c3e51c85045118786862ba54b2caf37a5232c6291

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v107-release.apk
SHA-256: 304f09b65c0d2e167158c8051e9000efcba500159e47af5400b10efb36bdb66a
versionCode: 107
versionName: 1.7.3-test-11221431
```

---

## 17. v108：倒挡触发 360 卡死修复

车友实测：挂 R 挡触发原车 360 后，原车 360 卡死/死机。

定位到的 App 侧原因：

1. `VIDEO_REQUEST_AVM` 只作为提示，必须由顶层 Activity 或 UsageStats 确认；
   24/25 款豪越 L 上 `getRunningTasks` 可能拿不到 360，用户没授权 UsageStats 时，
   EVCam 会一直认为没有 AVM，daemon 继续占着 `avm`。
2. 顶层 Activity 缓存 1 秒、轮询 200ms，释放摄像头太晚。
3. 360 退出后立即重启 daemon，原车引擎可能还在释放摄像头。
4. App 自动启动、失败重试、看门狗重启都可能在 360 期间重新拉起 daemon。

v108 改动：

- `VIDEO_REQUEST_AVM` 改为 **0→1 边沿触发**；常驻 1 不再导致永久暂停；
- 无障碍服务只读取窗口**包名/类名**，识别到 `com.ecarx.parking` 等立即记录；
- 轮询 200ms → 100ms，顶层 Activity 缓存 1s → 200ms；
- 录制服务启动时如果 360 已确认在前台，不启动 daemon；
- `EvsCaptureStarter.ensure()` / `restartDaemon()` 增加 AVM 避让；
- MainActivity 自动启动和失败重试增加 AVM 避让；
- 360 退出后保持 4 秒静默期再恢复。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v108-release.apk
SHA-256: 164236b1d162f6a4a706948ededb449be5ba173816146528e02665e1d02bbc9c

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v108-release.apk
SHA-256: da63435b71a283183d26a9caea67b13312b8c532ffc256a343d6967b86331708
versionCode: 108
versionName: 1.7.3-test-11222003
```

> 如果实车仍然卡死，下一步是给 `evs_camera_daemon` 增加 SIGTERM/SIGINT
> 优雅退出：先 `stopVideoStream()` 释放 IEvsCamera，再退出进程。
> 当前暂停仍然是 `killall evs_camera_daemon`，部分 vendor HAL 可能不会完整清理。

---

## 18. v109：低光回放清晰度

车友反馈低光环境回放有马赛克。原参数：

```text
1280×800 / H.264 / 1.0Mbps/路 / 3fps / I 帧 2 秒
```

低光噪点多，1Mbps 会把细节压成块；3fps 也不利于看清运动画面。

v109 改动：

- 新增 `AppConfig.EVS_QUALITY_*` 三档画质：
  - 标准：2Mbps/路，5fps，I 帧 2 秒
  - 清晰（默认）：4Mbps/路，5fps，I 帧 1 秒
  - 证据：6Mbps/路，5fps，I 帧 1 秒
- `EvsVideoRecorder` 按设置选择码率/帧率/I 帧，优先 CBR；
- 画质修改后下个分段生效；
- 视频上限默认 5GB → 20GB（一次性迁移）；
- 估算：清晰约 7.2GB/小时，证据约 10.8GB/小时。

设置入口：菜单 → 系统 → 软件设置 → **EVS 录像画质**。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261122-v109-release.apk
SHA-256: ee805ad8de205ba498341db8a6965915969188d32dbdcd7a498fbb60aedea3c0

平台版: EVCam-evsrec-v1.7.3-platform-20261122-v109-release.apk
SHA-256: 1ea4cf94f071c357354d7bda816922f7962ad9a0a25aa2656f800b0e19d66ca0
versionCode: 109
versionName: 1.7.3-test-11222116
```

> 微信转发会二次压缩视频。证据视频请直接从
> `/sdcard/DCIM/EVCam_Video/` 拷贝原始 MP4。

---

## 20. v113：保守模式（10GB + 10fps）

用户要求不要占满车机磁盘，且当前没有 ADB。v113 改为保守组合：

- 视频上限固定最大 10GB，禁止 20/50GB；
- 画质档回调：标准 2Mbps、清晰 4Mbps、证据 6Mbps；
- daemon 出帧 5fps → 10fps；
- 编码帧率同步 5fps → 10fps；
- 保留 H.264 High Profile/CABAC；
- 覆盖安装后通过 `DAEMON_VERSION` 自动替换旧 daemon，不需要 ADB。

10fps 的实现：

```cpp
// avm_probe/evs_camera_daemon.cpp
SEND_INTERVAL_MS = 100;  // 原 200
```

预编译 daemon 已同步替换到：

```text
app/src/main/assets/evs_hook/evs_camera_daemon
```

同时新增 `EvsCaptureStarter.ensureOrUpgrade()`：如果设备上旧 daemon 还在运行，
但版本标记不是 `v113-10fps`，会自动重启并替换。

负载：

- 码率不变，文件大小不变；
- CPU/内存带宽/温度会上升，约 2 倍编码帧数；
- 如果出现断流、卡顿或高温，回退 v112（5fps）。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261123-v113-release.apk
SHA-256: a139b2669312e8fb1186edc27d0d60e75f921686e9562b93840e5a50ddbfbfab

平台版: EVCam-evsrec-v1.7.3-platform-20261123-v113-release.apk
SHA-256: 25b4d5483139a28b98fdbfc44acfaf46387fc365af19915a69e895c2e36072a7
versionCode: 113
versionName: 1.7.3-test-11232157
```



---

## 19. v112：运动/低光画质再提升

车友反馈车移动时原始回放仍有马赛克。v112 在 v109 基础上继续提高码率：

| 画质 | v109 | v112 |
|---|---|---|
| 标准 | 2Mbps/路 | 3Mbps/路 |
| 清晰 | 4Mbps/路 | 6Mbps/路 |
| 证据 | 6Mbps/路 | 10Mbps/路 |

其他改动：

- `EvsVideoRecorder` 在编码器支持时设置 H.264 High Profile + Level 4.1（CABAC）；
- 继续优先 `BITRATE_MODE_CBR`；
- 视频上限 20GB → 50GB（一次性迁移）；
- 估算：标准约 5.4GB/小时，清晰约 10.8GB/小时，证据约 18GB/小时。

仍然存在的限制：

- daemon 仍按 5fps 出帧，编码帧率无法超过 5fps；
- 如果画面是拖影/运动模糊，而不是方块，需要把 daemon 提到 10～15fps；
- 如果原生 360 画面也糊，说明是 EVS 源画面/曝光问题，编码无法完全修复。

当前 APK：

```text
普通版: EVCam-evsrec-v1.7.3-20261123-v112-release.apk
SHA-256: 60b7727c955906abe77ecb17a611c7e20d850da58b093891a268e8ea2f04139a

平台版: EVCam-evsrec-v1.7.3-platform-20261123-v112-release.apk
SHA-256: 4fa0db6bc0fb7d58d7d900cd213c717d781dbad189bf7141a0963e28ad09c488
versionCode: 112
versionName: 1.7.3-test-11232150
```



