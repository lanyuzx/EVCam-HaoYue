<div align="center">
  <img src="assets/logo.png" alt="EVCam Logo" width="200"/>

  # EVCam - 电车记录仪

  <p>
    <strong>针对 24 款吉利豪越 L（ECARX VX11_A3）定制开发的车内四路环视行车记录仪，兼顾远程监看与补盲</strong>
  </p>

  <p>
    <img src="https://img.shields.io/badge/Android-9.0+-green?style=flat-square&logo=android" alt="Android"/>
    <img src="https://img.shields.io/badge/API-28+-brightgreen?style=flat-square" alt="API"/>
    <img src="https://img.shields.io/badge/License-GPLv3-blue?style=flat-square" alt="License"/>
    <img src="https://img.shields.io/badge/Language-Java-red?style=flat-square&logo=openjdk&logoColor=white" alt="Java"/>
    <img src="https://img.shields.io/badge/EVS-1.0-orange?style=flat-square" alt="EVS"/>
  </p>
</div>

---

> **当前版本：v1.7.3 / versionCode 107**（2026-11-22）
>
> - `standard`：普通签名版，首次安装后需要一次性 ADB 授权
> - `platform`：平台签名版，`sharedUserId=android.uid.shell`，装完即用（推荐）
>
> 版本更新说明见 [`docs/更新文案_v107.md`](../docs/更新文案_v107.md)，已修复问题见 [`docs/问题清单_已修复.md`](../docs/问题清单_已修复.md)。
>
> 工作区（APK 交付、文档、原生采集端、归档）说明见 [`../README.md`](../README.md)。

## 📱 项目简介

EVCam 是针对 **24 款吉利豪越 L（ECARX VX11_A3）** 定制开发的车内四路环视记录仪。

该车机的 Camera2 摄像头数为 0，四路环视由 vendor EVS HAL 管理。EVCam 的主链路为 **EVS**：通过 root daemon 直接连接 `android.hardware.automotive.evs@1.0`，取出 5120×800 横幅画面并切分为前/后/左/右四路，再交给 App 预览、拍照和分段录制。

同时保留 Camera2 多摄像头链路，其他吉利/ECARX 车型和手机可以尝试；不同车机的摄像头暴露方式和机位映射不同，以实车验证为准。

- **EVS 链路（主支持）**：适用于 Camera2 摄像头数为 0、四路环视由 vendor EVS HAL 管理的车机。
- **Camera2 链路（可尝试）**：适用于向 App 暴露标准 Camera2 摄像头的车型与手机，最多同时使用 4 路摄像头。

两条链路共用同一套存储、回放、远程控制和补盲框架。

### ✨ 核心特性

- 🚗 **双采集链路** - 豪越 L 主用 EVS 四路环视；其他车型可尝试 Camera2 多路
- 🎥 **四路同步录制与拍照** - 前/后/左/右同步分段落盘，文件名按机位区分
- 👁️ **远程监看** - 钉钉、Telegram、飞书机器人远程拍照、录制、预览；支持心跳推图
- 🚦 **补盲与超视模式** - 通过 VHAL/gRPC 监听转向灯、车门信号，自动弹出左右补盲浮层
- 🛡️ **360 / 倒车避让** - 原生 360 或倒车影像进入前台时自动暂停 EVS 并释放摄像头，退出后自动恢复
- 🔁 **后台录制与看门狗** - 前台服务 + WakeLock；daemon 崩溃或断流会自动重启
- 🚀 **开机自启** - 开机拉起录制服务，装完打开一次 App 即可
- 💾 **存储与分段** - 5GB 上限、5 分钟分段、整段循环清理，支持内部存储与 U 盘
- 🎬 **多编码管线** - MediaRecorder 硬编 / OpenGL + MediaCodec 软编 / EVS YUYV → NV12 → H.264
- 🖥️ **局域网预览与互传** - MJPEG 实时流、HTTP 文件互传、二维码扫码下载
- 🎨 **仿 FlymeAuto UI** - 沉浸式状态栏、悬浮窗、时间角标、息屏/锁车录制
- 🧩 **双发行版** - 普通签名版 + 平台签名版，后者无需 ADB 命令即可启动 root daemon

---

## 🚗 支持设备

### ✅ 24 款吉利豪越 L（主支持）

| 车型 / 设备 | 采集链路 | 系统要求 | 录制编码 | 备注 |
|---|---|---|---|---|
| **24 款吉利豪越 L（ECARX VX11_A3）** | **EVS 1.0** | **Android 11 + root/test-keys** | MediaCodec（四路 1280×800） | 推荐平台签名版；装完打开一次即可 |

### 🧪 其他车型（可尝试，不保证）

| 车型 / 设备 | 采集链路 | 系统要求 | 录制编码 | 备注 |
|---|---|---|---|---|
| 其他 ECARX EVS 1.0 车机 | EVS 1.0 | 以实车为准 | MediaCodec | 需确认 EVS camera id 与机位映射 |
| 银河 E5 / E5-多按钮 | Camera2 | Android 9+ | MediaRecorder | 保留兼容，可尝试 |
| 银河 L6 / L7 / L7-多按钮 | Camera2 | Android 9+ | OpenGL + MediaCodec | 保留兼容，可尝试 |
| 手机 | Camera2 | Android 9+ | MediaRecorder | 前后摄像头 |
| 自定义车型 | Camera2 | Android 9+ | 可选 | 完全自定义摄像头配置 |

> 豪越 L 的硬性前提：车机可 `adb root`（userdebug / test-keys）、存在
> `android.hardware.automotive.evs@1.0`、EVS camera 列表中有 `avm`（或可用的替代 id）。
> 不满足这些条件时只能使用 Camera2 链路。

---

## 🛠️ 技术栈

- **开发语言**：Java（`sourceCompatibility = 11`）
- **最低版本**：Android 9.0（API 28）
- **目标版本**：Android 14+（`compileSdk = 36`，`targetSdk = 36`）
- **构建工具**：Gradle 8.x（Kotlin DSL）
- **Camera2**：Camera2 API、MediaRecorder、OpenGL ES + MediaCodec
- **EVS**：HIDL `android.hardware.automotive.evs@1.0`、C++ daemon（NDK/arm64）
- **UI**：Material Design Components、Glide 4.16.0
- **网络**：OkHttp 4.12.0、NanoHTTPD 2.3.1
- **远程平台**：钉钉 Stream SDK 1.3.12、Telegram Bot API、飞书 WebSocket（自定义 protobuf-lite）
- **本地 ADB**：adblib 1.3（普通版 App 启动 root daemon）
- **车辆信号**：gRPC 1.62.2 + VHAL
- **其他**：Gson 2.10.1、ZXing 3.5.1、WorkManager 2.9.0

---

## 📦 快速开始

### 环境要求

- **JDK**：17 或更高版本（推荐 JDK 21/25）
- **Android Studio**：Hedgehog（2023.1.1）或更高版本
- **Gradle**：8.0+
- **测试设备**：Android 9.0+ 真机；EVS 链路需要 root/test-keys 车机
- **NDK**：仅编译 `avm_probe/` 下的 daemon/探针时需要（NDK 28.x）

### 构建

```bash
cd EVCam

# Debug
./gradlew :app:assembleDebug

# 普通签名 Release（standard）
./gradlew :app:assembleStandardRelease

# 平台签名 Release（platform，需要 keystore/platform.jks）
./gradlew :app:assemblePlatformRelease
```

Windows 使用 `gradlew.bat`。输出位置：

| 变体 | 输出 |
|---|---|
| Debug | `app/build/outputs/apk/debug/app-debug.apk` |
| Standard Release | `app/build/outputs/apk/standard/release/app-standard-release.apk` |
| Platform Release | `app/build/outputs/apk/platform/release/app-platform-release.apk` |

### 两种发行版的区别

| | standard（普通版） | platform（平台签名版，推荐） |
|---|---|---|
| 签名 | `keystore/release.jks` | `keystore/platform.jks`（AOSP 平台测试签名） |
| 启动 daemon | 本地 ADB `127.0.0.1:5555` + 一次性 key 授权 | 直接 `su` / 以 shell 身份启动 |
| 安装后操作 | 需要执行一次 `su 0 sh /sdcard/evcam_setup.sh` | 装完打开一次即可 |
| 适用车机 | 任意 root 车机 | 与车机平台签名一致（test-keys） |
| 互相覆盖 | 不可以 | 不可以 |

平台签名密钥的生成方式：

```bash
# 需要 AOSP 的 platform.pk8 + platform.x509.pem
./tools/make_platform_keystore.sh /path/to/aosp/keys
```

> 平台版声明了 `sharedUserId=android.uid.shell`，与普通版 uid 不同，
> 切换前必须先卸载旧版。`/sdcard/DCIM` 中的录像不会丢失。

### 安装（EVS 车机）

平台签名版：

```bash
adb install -r -d EVCam-evsrec-v1.7.3-platform-20261122-v107-release.apk
# 打开一次 App，等待状态条显示 “EVS 出流中 帧=...”
```

普通版：

```bash
adb install -r -d EVCam-evsrec-v1.7.3-20261122-v107-release.apk
# 打开一次 App，生成 /data/data/com.kooo.evcam/files/adb/adbkey.pub
# 在车机终端执行一次：
su 0 sh /sdcard/evcam_setup.sh
# 重启车机
```

不接电脑的安装方式见：

- [`docs/ON_CAR_INSTALL_APP_MANAGER.md`](../docs/ON_CAR_INSTALL_APP_MANAGER.md)（应用管家）
- [`docs/ON_CAR_INSTALL_NO_PC.md`](../docs/ON_CAR_INSTALL_NO_PC.md)（甲壳虫 ADB 助手）
- [`docs/DEPLOY_OTHER_HAOYUE.md`](../docs/DEPLOY_OTHER_HAOYUE.md)（批量部署）

### 远程平台配置

钉钉、Telegram、飞书、心跳推图均通过 App 内界面配置，凭据保存在
`SharedPreferences`，不需要修改源码或创建配置文件：

| 功能 | 菜单入口 | 需要准备 |
|---|---|---|
| 钉钉远程 | 远程查看 → 钉钉远程 | 钉钉企业内部应用 Client ID / Client Secret（Stream 模式） |
| 电报远程 | 远程查看 → 电报远程 | BotFather 的 Bot Token、允许的 Chat ID |
| 飞书远程 | 远程查看 → 飞书远程 | 飞书应用 App ID / App Secret、允许的用户 ID |
| 心跳推图 | 远程查看 → 心跳推图 | 接收端 HTTP 服务地址、车辆 ID、通信密钥 |

---

## 📖 使用指南

### 首次启动

1. **选择车型**：首次启动弹出引导，选择车型或自定义摄像头配置。
2. **授予权限**：相机、麦克风、存储、通知、悬浮窗；车机建议用应用管家放开后台限制。
3. **等待出流**：
   - Camera2 车型：进入预览后检查四格画面。
   - EVS 车型：状态条显示 `EVS 出流中 帧=...` 即正常；若显示失败，点状态条查看诊断与重试。
4. **检查日志**：菜单 → 系统 → 摄像头诊断 / 原始四路测试。

### 录制视频

1. 点击 **“开始录制”**（或悬浮窗）。
2. 所有选中摄像头同步录制，按设定时长自动分段（默认 5 分钟）。
3. 录制中可随时拍照。
4. 点击 **“停止录制”** 结束。

存储位置：

```text
/sdcard/DCIM/EVCam_Video/
```

文件名：

```text
yyyyMMdd_HHmmss_front.mp4
yyyyMMdd_HHmmss_back.mp4
yyyyMMdd_HHmmss_left.mp4
yyyyMMdd_HHmmss_right.mp4
```

EVS 模式下四路分辨率为 **1280×800**；Camera2 模式按摄像头能力协商。

### 拍摄照片

- 预览或录制状态下点击 **“拍照”**。
- EVS 模式一次保存四路，Camera2 模式抓拍所有活动摄像头。
- 可选是否添加时间角标。

```text
/sdcard/DCIM/EVCam_Photo/yyyyMMdd_HHmmss_{position}.jpg
```

### 回放

菜单 → **视频回看** / **图片回看**：

- 按日期分组，支持全屏播放、多选删除。
- 录制中的 `.mp4.tmp` 不会出现在回放列表。
- EVS 拍照按 `front/back/left/right` 分机位成组显示。

### 远程监看

三个平台共用 `remote/RemoteCommandDispatcher`，常用指令：

- `拍照`：远程拍照并上传
- `录制 <秒>`：开始指定时长录制
- `状态`：查询运行状态、EVS 帧计数
- `预览`：获取当前摄像头预览截图

心跳推图可按固定间隔把前视画面推送到自建 HTTP 服务，适合接入自己的看车面板。

### 补盲 / 超视模式

- 菜单 → 系统 → **补盲选项**：配置转向灯联动、车门联动、副屏显示、悬浮窗位置与透明度。
- **超视模式**：同时显示左右两个补盲悬浮窗，适合窄路会车。
- 车辆信号来自 VHAL（gRPC）；补盲画面目前走 **Camera2** 摄像头。
  在 Camera2 摄像头数为 0 的 EVS 车型上，信号联动与浮层可以启动，
  但需要按实车确认画面来源；EVS 四路录制不受影响。

### 悬浮窗与息屏录制

- 悬浮窗：红点=未录制，绿闪=录制中；可拖动、调整大小和透明度。
- 息屏录制：熄屏自动开始、亮屏自动停止，适合锁车监控。
- 保活：前台服务 + WorkManager + 无障碍服务 + 开机自启 + 防止休眠。

### 局域网预览与文件互传

- **MJPEG**：浏览器打开 `http://<车机IP>:<端口>/stream` 查看实时画面。
- **文件互传**：App 内启动 HTTP 服务，手机扫码后浏览/下载录像和照片。

### 软件设置

菜单 → 系统 → **软件设置**：

| 设置项 | 说明 |
|---|---|
| 车型选择 | 车型或自定义摄像头配置 |
| 录制模式 | 自动 / MediaRecorder / OpenGL + MediaCodec |
| 分段时长 | 1 / 3 / 5 分钟（EVS 默认 5 分钟） |
| 存储位置 | 内部存储 / U 盘 |
| 存储限制 | 视频与照片上限（默认 5GB） |
| 录制摄像头 | 选择参与录制的机位 |
| 悬浮窗 | 开关、大小、透明度 |
| 时间角标 | 视频/照片时间戳 |
| 开机自启 | 开机后自动启动 |
| 启动自动录制 | 打开 App 后自动录制 |
| 息屏录制 | 熄屏自动录制 |
| 保活服务 | 防止后台被系统杀死 |
| 防止休眠 | 保持设备唤醒 |

### 分辨率 / 码率 / 图像调节

- 菜单 → **分辨率设置**：分辨率、码率（低/标准/高）、帧率。
- 主界面调节按钮：曝光补偿、白平衡、色调映射、边缘增强、降噪、特效。
- EVS 链路的帧率与码率由 daemon 和 `EvsVideoRecorder` 固定（约 3fps / 1.0Mbps/路）。

---

## 🏗️ 架构说明

### 仓库结构

```text
EVCam/
├── app/
│   ├── src/main/java/com/kooo/evcam/
│   │   ├── camera/       # Camera2 封装、多路编排、双编码管线
│   │   ├── config/       # 录制与补盲配置
│   │   ├── dingtalk/     # 钉钉 Stream 机器人
│   │   ├── telegram/     # Telegram Bot
│   │   ├── feishu/       # 飞书机器人（WebSocket + protobuf-lite）
│   │   ├── remote/       # 远程命令统一分发与上传
│   │   ├── heartbeat/    # 心跳推图
│   │   ├── playback/     # 视频/照片分组回放
│   │   ├── recording/    # 录制控制器
│   │   ├── service/      # 补盲/录制/悬浮窗服务
│   │   ├── stream/       # MJPEG / TCP / UDP 推流
│   │   ├── transfer/     # HTTP 互传 + 二维码
│   │   └── panoramic/    # 全景/副屏引擎
│   ├── src/main/assets/evs_hook/
│   │   ├── evs_camera_daemon   # EVS HAL 直连 daemon（arm64）
│   │   └── libevs_hook.so      # 旧 hook 方案（保留兜底）
│   └── src/platform/     # 平台签名变体 Manifest（sharedUserId）
├── keystore/             # release.jks / platform.jks
├── assets/               # 图标与赞赏码
└── README.md
```

### EVS 关键类

| 类 | 作用 |
|---|---|
| `EvsCaptureStarter` | 复制 daemon 到 `/data/local/tmp`，通过直连 `su` 或本地 ADB 拉起/重启/停止 |
| `EvsRawClient` | 连接 `@evcam_evs`，解析 40 字节头 + YUYV 帧；支持只录制模式 |
| `EvsRecordingManager` | 四路 `cam0..3 → back/right/left/front`，分段、命名、清理 |
| `EvsVideoRecorder` | YUYV → NV12 → MediaCodec H.264 → MediaMuxer |
| `EvsRecordingService` | 前台服务 + WakeLock + 看门狗，Activity 退后台继续录 |
| `AvmForegroundMonitor` | 检测原生 360/倒车是否在前台，触发暂停/恢复 |
| `EvsSetupHelper` | 生成 `/sdcard/evcam_setup.sh`，普通版一次性授权 |
| `SystemMonitorOverlay` | 右上角 CPU 温度 / 内存浮层 |

### EVS 采集流程

```text
App 打开
    ↓
EvsRecordingService 启动（前台服务 + WakeLock）
    ↓
EvsCaptureStarter 把 assets/evs_hook/evs_camera_daemon 复制到 /data/local/tmp
    ↓
platform 版：直接 su / shell 身份执行 start_evs_daemon.sh
standard 版：本地 ADB 127.0.0.1:5555 → su 0 sh ...
    ↓
daemon 连接 IEvsEnumerator → openCamera("avm") → startVideoStream
    ↓
25fps 5120×800 YUYV 横幅 → 切四路 1280×800 → @evcam_evs（5fps 节流，录制端约 3fps）
    ↓
EvsRawClient 读帧 ──→ 预览（Activity）
                  └──→ EvsRecordingManager → 4 × MediaCodec → MP4
    ↓
看门狗每 6 秒检查；15 秒无帧或 daemon 退出 → 自动重启
    ↓
360 / 倒车进入前台 → 暂停 daemon、关闭当前分段 → 退出后恢复
```

### Camera2 初始化流程

```text
1. 权限检查 → 相机、音频、存储
2. TextureView 就绪
3. CameraManager 探测可用摄像头
4. 按车型配置分配前/后/左/右
5. 顺序打开摄像头（受系统并发限制）
6. 建立 CaptureSession，开始预览
```

### Camera2 录制流程

```text
开始录制
  → MultiCameraManager 为每个机位创建 VideoRecorder / CodecVideoRecorder
  → 录制器 prepare() 返回 Surface
  → SingleCamera 将 Surface 加入 CaptureSession
  → 同步启动 → 定时分段
  → 停止后清除 Surface，重建预览 Session
```

### 线程模型

- **主线程**：UI、按钮、TextureView 回调
- **Camera HandlerThread**：每个 `SingleCamera` 独立的 Camera2 线程
- **Codec 编码线程**：`CodecVideoRecorder` / `EvsVideoRecorder`
- **EVS 读线程**：`EvsRawClient` 读 socket + 独立 Bitmap 转换
- **EVS 初始化线程**：`EvsRecInit`，避免 MediaCodec 初始化阻塞读线程
- **看门狗线程**：daemon 断流/退出检测与重启
- **AVM 前台监控线程**：360/倒车避让
- **远程线程**：钉钉 WebSocket、Telegram 轮询、飞书 WebSocket、心跳
- **WorkManager**：保活任务
- **存储清理线程**：分段切换时清理超限文件

---

## 🔍 开发调试

### Camera2 日志

```bash
adb logcat -v time -s CameraService:V Camera3-Device:V MainActivity:D \
  MultiCameraManager:D SingleCamera:D VideoRecorder:D
```

### EVS 日志与状态

```bash
# App 侧
adb logcat -v time -s EvsRawClient:V EvsRecordingService:V \
  EvsCaptureStarter:V EvsRecordingManager:V EvsVideoRecorder:V

# daemon 是否在跑
adb shell 'ps -A | grep -E "evs_camera_daemon|evsrenderengine|evsapp"'

# socket 是否在监听
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# daemon 日志
adb shell 'tail -n 100 /data/local/tmp/evs_camera_daemon.log'

# EVS HAL 客户端数
adb shell 'lshal | grep -i evs'
```

### 设备与文件

```bash
adb devices
adb uninstall com.kooo.evcam

adb shell ls -la /sdcard/DCIM/EVCam_Video/
adb pull /sdcard/DCIM/EVCam_Video/ ./recordings/
adb shell ls -la /sdcard/DCIM/EVCam_Photo/
adb pull /sdcard/DCIM/EVCam_Photo/ ./photos/
```

### 测试

```bash
./gradlew test
./gradlew connectedAndroidTest   # 需要连接设备
```

### 原生采集端（avm_probe）

daemon 与探针源码不在 Android 工程内，位于工作区 `avm_probe/`：

```text
avm_probe/evs_camera_daemon.cpp      # 当前 daemon 源码
avm_probe/evs_client_probe.cpp       # EVS HAL 探针
avm_probe/avm_evs_hook.cpp           # 旧 hook 方案源码
avm_probe/build_evs_direct_clients.sh
```

编译与 HIDL 头文件生成步骤见
[`docs/EVS_HAL_CLIENT_PROBE.md`](../docs/EVS_HAL_CLIENT_PROBE.md)。

---

## ❓ 常见问题

### 1. EVS 状态显示“启动失败 / 相机未连接” / 界面空白

按顺序检查：

1. **发行版**：平台签名版可直接 `su`；普通版必须先完成一次性授权。
2. **root**：`adb shell su 0 id` 应返回 `uid=0(root)`。
3. **EVS HAL**：`lshal | grep -i evs` 应看到 `android.hardware.automotive.evs@1.0`。
4. **daemon**：`ps -A | grep evs_camera_daemon`，并查看
   `/data/local/tmp/evs_camera_daemon.log`。
5. **360 占用**：原生 360/倒车在前台时会主动暂停，退出后自动恢复。
6. **普通版权限**：重新打开 App，确认 `/sdcard/evcam_setup.sh` 生成后执行
   `su 0 sh /sdcard/evcam_setup.sh`，再重启车机。
7. 仍失败时点状态条查看诊断弹窗（平台版/普通版、失败原因、授权命令、重试）。

### 2. 打开 360 或倒车时录制暂停/卡顿

这是设计行为：EVS daemon 与原生 360 共用 `avm` 摄像头，同时打开会卡死。
v102 起检测到 360/倒车在前台会自动暂停 daemon 并关闭当前分段，退出后恢复。
如果 360 死机，重启车机可恢复原生状态。

### 3. 录制失败或文件为 0 字节

- 确认 `EVS 出流中 帧=` 在增长；
- 检查存储权限与剩余空间；
- 查看 `EvsVideoRecorder` / `MediaCodec` 日志；
- EVS 模式不会初始化 Camera2，Camera2 旧逻辑不参与；
- daemon 断流时看门狗会在 15 秒后重启，期间可能产生空段。

### 4. 回放显示“无图片”或看不到视频

- v106 起拍照按四机位命名，v107 已修复历史空组；
- 录制文件先写 `.mp4.tmp`，关闭分段后才改名为 `.mp4`，回放会跳过临时文件；
- 旧版 `_evs.jpg` 不再参与分组。

### 5. 录像文件太大

v107 默认约 **1.0Mbps/路、约 3fps、5 分钟分段、5GB 上限**，四路合计约
1.8GB/小时，循环覆盖。需要更小可在设置中降低码率/分辨率，或修改
`EvsVideoRecorder` 的编码参数后重新编译。

### 6. 摄像头无法打开（Camera2 车型）

- 确认 TextureView 已触发 `onSurfaceTextureAvailable`；
- 检查权限与摄像头占用；
- `adb shell dumpsys media.camera` 查看可用摄像头；
- 并发路数超限时减少打开路数；
- 豪越 L 等 EVS 车型的 Camera2 摄像头数可能为 0，应使用 EVS 链路。

### 7. 应用被系统杀掉

- 启用前台服务与通知；
- 关闭电池优化，允许自启动；
- 启用无障碍保活服务；
- 启用“防止休眠”；
- EVS 录制由前台服务持有，Activity 退后台不影响录制。

### 8. 钉钉 / Telegram / 飞书无响应

- 在对应菜单中重新保存凭据；
- 确认车机联网；
- Telegram 检查 Bot Token 与允许的 Chat ID；
- 飞书检查 App ID / Secret 与事件订阅；
- 查看 `adb logcat` 中的 WebSocket / HTTP 错误。

### 9. U 盘存储问题

- 使用 FAT32 / exFAT；
- U 盘写入慢时应用会自动走中转写入；
- U 盘不可用时自动回退内部存储。

### 10. 平台版与普通版互相安装失败

两者签名和 uid 不同，必须先卸载旧版再安装。卸载会清除 App 数据和 ADB key，
但不会删除 `/sdcard/DCIM` 中的录像。

---

## 📋 路线图

- [x] Camera2 多路录制、拍照、回放
- [x] EVS HAL 直连 daemon，四路 1280×800 录制
- [x] EVS 后台录制服务 + 看门狗 + 开机自启
- [x] 360 / 倒车自动避让
- [x] 钉钉 / Telegram / 飞书 / 心跳推图
- [x] 补盲、超视模式、副屏显示
- [x] 平台签名零命令安装
- [ ] EVS 24 小时长跑与温度/内存观察
- [ ] daemon 独立开机自启（不依赖打开 App）
- [ ] 车外扬声器喊话
- [ ] 更多远程车控（空调、车窗、车门）
- [ ] 根据车辆状态自动启动录制
- [ ] 手动选择上传录制内容

---

## 📚 相关文档

| 文档 | 内容 |
|---|---|
| [`docs/README.md`](../docs/README.md) | 全部文档索引 |
| [`docs/EVS_HAL_CLIENT_PROBE.md`](../docs/EVS_HAL_CLIENT_PROBE.md) | EVS HAL 探针、daemon、后台录制与稳定性演进（v97→v107） |
| [`docs/EVS_ISSUES.md`](../docs/EVS_ISSUES.md) | EVS 四路录制问题清单（历史） |
| [`docs/EVS_MONITOR_NOTES.md`](../docs/EVS_MONITOR_NOTES.md) | EVS 接入项目记忆（历史） |
| [`docs/EVS_RESEARCH_PLAN_AND_RESULTS.md`](../docs/EVS_RESEARCH_PLAN_AND_RESULTS.md) | EVS 逆向调研方案与结果（历史） |
| [`docs/ON_CAR_INSTALL_APP_MANAGER.md`](../docs/ON_CAR_INSTALL_APP_MANAGER.md) | 车机应用管家安装教程 |
| [`docs/ON_CAR_INSTALL_NO_PC.md`](../docs/ON_CAR_INSTALL_NO_PC.md) | 甲壳虫 ADB 助手安装教程 |
| [`docs/DEPLOY_OTHER_HAOYUE.md`](../docs/DEPLOY_OTHER_HAOYUE.md) | 其他豪越 L 批量部署 |
| [`docs/更新文案_v107.md`](../docs/更新文案_v107.md) | v107 更新说明 |
| [`docs/问题清单_已修复.md`](../docs/问题清单_已修复.md) | 截至 v107 的已修复问题 |

---

## 🤝 贡献指南

欢迎提交代码、问题与建议：

1. Fork 本仓库
2. 创建特性分支（`git checkout -b feature/AmazingFeature`）
3. 提交更改（`git commit -m 'Add some AmazingFeature'`）
4. 推送分支（`git push origin feature/AmazingFeature`）
5. 提交 Pull Request

修改代码后请遵循 `AGENTS.md` 中的约定，尤其是：

- 业务逻辑不要堆积在 `MainActivity`，远程/录制/工具逻辑各自归位；
- 每次修改后更新 `app/build.gradle.kts` 的 `versionName` 时间戳；
- Windows 下 Shell 命令参数避免中文字符。

---

## 📄 许可证

本项目采用 **GPL-3.0** 开源协议。

你可以自由地使用、修改和分发本项目，但需要遵守 GPL-3.0 的条款。

### 必须遵守

- 保留版权与许可声明，随分发提供 GPL-3.0 文本（LICENSE）。
- 任何修改或衍生作品在对外分发时，必须以 GPL-3.0 许可发布并提供对应源代码。
- 不得添加额外限制或技术手段，阻止他人行使 GPL 权利。

### 商业用途

GPL-3.0 **允许** 商业目的使用与分发/销售，但只要对外分发，就需要遵守上面的
开源义务（提供源代码、保留声明、同许可等）。

详细条款请参阅 [LICENSE](LICENSE) 文件。

> EVS 相关功能仅用于个人学习与研究。使用前请确认符合当地法规，
> 并自行承担对车机、车辆与隐私的影响。

---

## 💖 支持作者

本项目 100% Vibe Coding，已耗费数百元 AI Agent 订阅成本。如果这个项目对你有帮助，欢迎打赏支持！

<div align="center">
  <img src="assets/donate.jpg" alt="支付宝赞赏码" width="300"/>
  <p><em>支付宝扫码支持作者 ☕</em></p>
</div>

---

## 📧 联系方式

- **wechat**: lanyuzx（请备注来意）
