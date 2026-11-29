<div align="center">
  <img src="assets/logo.png" alt="EVCam Logo" width="180"/>

  # EVCam / 豪越L四眼卫士

  ### 26 款吉利豪越 L 四路环视行车记录仪

  <p>
    基于 ECARX VX11-A5 车机 <code>evsengine</code> 镜像的四路录制、补盲与本地互传项目
  </p>

  <p>
    <img src="https://img.shields.io/badge/Android-9-green?style=flat-square&logo=android" alt="Android"/>
    <img src="https://img.shields.io/badge/EVS-1.0%20Hook-orange?style=flat-square" alt="EVS"/>
    <img src="https://img.shields.io/badge/Language-Java-red?style=flat-square&logo=openjdk&logoColor=white" alt="Java"/>
    <img src="https://img.shields.io/badge/Version-v1.7.3-blue?style=flat-square" alt="Version"/>
    <img src="https://img.shields.io/badge/License-GPLv3-blue?style=flat-square" alt="License"/>
  </p>

  [项目文档](docs/README.md) · [v157 更新说明](docs/更新文案_v157.md) · [安装教程](docs/ON_CAR_INSTALL_APP_MANAGER.md)
</div>

---

> ⚠️ **实验性项目，严禁用于实际驾驶决策。**
> 视频存在延迟，可能卡顿、撕裂或中断，不能替代原厂后视镜、倒车影像或盲区监测。
> 使用前请阅读 [免责声明](免责声明.md)。

> **当前版本：v1.7.3 / versionCode 157 / `1.7.3-test-11292231`**（2026-11-29）
>
> - `platform`：平台签名版，`sharedUserId=android.uid.shell`，装完即用（推荐）
> - `standard`：普通签名版，首次安装后需要一次性本地 ADB 授权
> - 首次启动自动开始 **1 天试用**；试用结束必须输入与安装码匹配的 **9 位注册码**
> - 本分支只适配 **26 款 VX11-A5（Android 9）**；24/25 款 VX11_A3 请使用 24/25 分支，不要混装
>
> 工作区（APK、归档、原生采集端）说明见 [`../README.md`](../README.md)。

## 📱 项目简介

EVCam 是针对 **26 款吉利豪越 L（ECARX VX11-A5 / IHU631G，Android 9）** 定制开发的车内四路环视记录仪。

26 款车机有三条限制：

1. 普通 App 的 Camera2 摄像头数为 **0**，环视摄像头不暴露给应用层；
2. 车机自带的 EVS HAL 是**单客户端**，第三方 `openCamera("avm")` 能打开但拿不到 buffer；
3. 真正持有帧的是原生渲染引擎 `evsengine`，原生 360 也依赖它。

因此本分支不再使用 24/25 款的 `evs_camera_daemon` 直连方案，而是：

```text
/system/bin/evsengine（原生 360 渲染引擎，root）
  └─ LD_PRELOAD=evs9_hook.so
       └─ GOT hook：hidl_handle::operator=
            └─ 镜像 5120×800 YUYV 横幅
                 └─ 切成 4 × 1280×800
                      └─ @evcam_evs（40 字节头 + YUYV，10fps）
                           ├─ EvsRawClient → 预览
                           └─ EvsRecordingService → 四路录制
```

机位顺序（2026-11-26 实车校准）：

```text
cam0 = front    cam1 = back    cam2 = left    cam3 = right
```

**重要：** 原生 360 是帧源，不是竞争对手。EVCam 只做镜像复制，正常情况下**不要停止 `evsengine` / `evsapp`**；倒挡期间使用“软暂停”，让 hook 停采但保留原生管线。

### 项目状态

| 能力 | 状态 |
|---|---|
| 26 款 hook 取流 + 四路预览 | ✅ 实车通过 |
| 四路分段录制 / 拍照 / 回放 | ✅ |
| 3 分钟分段 / AVC 录制 | ✅ v154 |
| 反复倒挡 360 卡死优化 | ✅ v152（hook 去阻塞 + init 幂等 + 软暂停） |
| 后台录制 / App 启动自恢复 | ✅ |
| 看门狗断流重启 | ✅ 6 秒巡检 / 15 秒无帧 |
| 远程机器人 | ⏸️ 代码保留，`RemoteFeatures.ENABLED=false` 已停用 |
| 24 小时长跑、温度与内存 | ⏳ 待持续观察 |

## ✨ 功能特性

| 功能 | 说明 |
|---|---|
| 四路 EVS 录制 | 前 / 后 / 左 / 右同步录制，1280×800，分段写入 MP4 |
| 3 分钟分段 | 默认分段 5 分钟 → 3 分钟，单文件更小，方便回放与转发 |
| 时间角标 | 四路录像右上角烧录 `yyyy-MM-dd HH:mm:ss`，默认开启 |
| AVC 录制 | 主分支实测 HEVC 驱动发紫，v155 起固定 AVC，清晰档 3 Mbps/路 |
| 四路拍照 | 一次保存 `front/back/left/right` 四张照片 |
| 1 天试用 + 9 位注册码 | 首次启动自动开始；移除通用码/6 位码/长码，仅接受按安装码生成的 9 位注册码 |
| 循环覆盖 | 视频上限 5 / 10 / 15GB（默认 10GB），3 分钟分段，按整段清理最旧录像 |
| 后台录制 | 前台服务 + WakeLock，Activity 退后台继续录 |
| 看门狗 | 客户端断流或 hook 退出自动重启，30 秒冷却 |
| 360 / 倒车软暂停 | 倒挡期间 hook 停采、原生 360 独占管线，退出约 4 秒后恢复 |
| 局域网预览 | MJPEG：`http://<车机IP>:<端口>/stream` |
| 扫码看日志 | 设置/诊断/日志页生成二维码，同一 WiFi 手机浏览、导出日志 |
| 扫码看回放 | 回放页生成二维码，同一 WiFi 手机浏览、播放、下载视频和照片 |
| 悬浮窗 / 息屏录制 | 录制状态悬浮按钮；熄屏自动录制、亮屏停止 |
| 诊断与日志 | 摄像头诊断、原始四路测试、Logcat 查看、CPU/内存浮层 |
| 补盲 / 超视 | VHAL 转向灯、车门信号触发浮层；画面依赖 Camera2，26 款需按实车确认 |

> 远程查看（钉钉 / Telegram / 飞书 / 心跳推图）从 v136 起已停用，代码保留在 `RemoteFeatures.ENABLED=false` 之后。

## 🚗 支持范围

### ✅ 主支持：26 款吉利豪越 L

| 项目 | 要求 |
|---|---|
| 车型 / 设备 | 26 款吉利豪越 L，VX11-A5 / IHU631G |
| 系统 | Android 9 / API 28，`user/test-keys`，SELinux Permissive |
| 平台 | MediaTek MT8666（ECARXP），arm64-v8a |
| 权限 | 可 `adb root`，或车机自带 root / 平台签名 |
| 原生 EVS | `android.hardware.automotive.evs@1.0`，存在 `evsengine` / `evsapp` / `avm` camera |
| 画面 | 5120×800 YUYV 横幅，四路各 1280×800 |
| 推荐 APK | `EVCam-evsrec-v1.7.3-platform-20261127-v152-release.apk` |

### ❌ 不适用

- 24/25 款 VX11_A3（Android 11）：请使用 24/25 分支，EVS 直连 daemon 方案不同；
- Camera2 有可用摄像头的普通手机/车机：本分支固定走 EVS hook；
- `release-keys` 且无法 root 的车机：平台签名版无法获得 shell uid，standard 版也无法启动 hook；
- 原生 EVS 不是 5120×800 横幅、或 `avm` camera 不存在的车型：需要重新适配 hook。

## 📦 安装

### 选择版本

| | platform（推荐） | standard |
|---|---|---|
| 签名 | AOSP 平台测试签名（`c8a2e9bc...`） | 项目 release 签名 |
| 启动 hook | 直接 `su` / shell 身份 | 本地 ADB + 一次性 key 授权 |
| 安装后操作 | 打开一次即可 | 执行 `su 0 sh /sdcard/evcam_setup.sh` 并重启 |
| 适用车机 | 与车机平台签名一致的 test-keys 车机 | 任意可 root 车机 |
| 互相覆盖 | ❌ 不可 | ❌ 不可 |

> 两个版本签名和 uid 不同，切换前必须先卸载旧版。卸载会清除 App 数据和本地 ADB key，
> 但不会删除 `/sdcard/DCIM` 中的录像。

### 平台签名版（推荐）

```bash
adb install -r -d EVCam-evsrec-v1.7.3-platform-20261127-v152-release.apk
```

1. 安装后打开一次 EVCam；
2. 允许存储、通知等权限；
3. 等待顶部显示 `EVS 出流中 帧=...`；
4. 之后由 App / 前台服务自动拉起 hook。

> 首次启动 hook 会短暂停止并重启 `evsengine`，原生 360 可能黑屏约 2–3 秒，随后恢复。

### 普通签名版

```bash
adb install -r -d EVCam-evsrec-v1.7.3-20261127-v152-release.apk

# 打开一次 App，生成 /data/data/com.kooo.evcam/files/adb/adbkey.pub
# 在车机终端执行一次（App 授权失败时也会自动生成该脚本）：
su 0 sh /sdcard/evcam_setup.sh

# 然后重启车机
```

### 不接电脑安装

- [应用管家安装教程](docs/ON_CAR_INSTALL_APP_MANAGER.md)
- [甲壳虫 ADB 助手教程](docs/ON_CAR_INSTALL_NO_PC.md)
- [其他豪越 L 部署步骤](docs/DEPLOY_OTHER_HAOYUE.md)

### 安装后验证

```bash
# 状态条应显示 EVS 出流中
adb logcat -s EvsHook:V EvsCaptureStarter:V EvsRawClient:V EvsRecordingService:V

# hook / 原生引擎
adb shell 'pidof evsengine evsapp'
adb shell 'ls -l /data/local/tmp/evs9_hook.so'
adb shell 'tail -n 80 /data/local/tmp/hook_trace.log'
adb shell 'tail -n 80 /data/local/tmp/evs9_engine.log'

# socket 与录像
adb shell 'ss -xlnp 2>/dev/null | grep evcam'
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
```

## 🔨 从源码构建

### 环境要求

| 工具 | 版本 |
|---|---|
| JDK | 17+（推荐 21/25） |
| Android Studio | Hedgehog 2023.1.1+ |
| Gradle | 9.1（项目自带 wrapper） |
| Android SDK | compileSdk 36 / targetSdk 36 / minSdk 28 |
| NDK | 28.2.13676358（仅重新编译 hook 时需要） |

### 构建命令

```bash
# Debug
./gradlew :app:assembleDebug

# 普通签名 Release
./gradlew :app:assembleStandardRelease

# 平台签名 Release
./gradlew :app:assemblePlatformRelease
```

| 变体 | 输出 |
|---|---|
| Debug | `app/build/outputs/apk/debug/app-debug.apk` |
| Standard | `app/build/outputs/apk/standard/release/app-standard-release.apk` |
| Platform | `app/build/outputs/apk/platform/release/app-platform-release.apk` |

### 平台签名

平台变体需要 `keystore/platform.jks`。没有该文件时，Gradle 不会创建 platform flavor。

```bash
# 需要 AOSP 的 platform.pk8 + platform.x509.pem
tools/make_platform_keystore.sh /path/to/aosp/keys
```

`app/src/platform/AndroidManifest.xml` 会为平台版追加：

```xml
android:sharedUserId="android.uid.shell"
```

因此平台版可以直接执行 `su`，不需要本地 ADB 授权。
> 请勿把自己的正式 keystore 提交到公开仓库；本项目的 platform key 使用 AOSP 公共 testkey，仅适用于 test-keys 车机。

### 编译 hook

hook 源码：`avm_probe/evs9_hook.cpp`
打包资产：`app/src/main/assets/evs_hook/evs9_hook.so`

Windows：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File avm_probe/build_evs9_hook.ps1
Copy-Item avm_probe/evs9_hook.so app/src/main/assets/evs_hook/evs9_hook.so
```

macOS / Linux：

```bash
NDK=~/Library/Android/sdk/ndk/28.2.13676358
"$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android28-clang++" \
  -shared -fPIC -O2 -std=c++17 -nostdlib++ -pthread \
  -o avm_probe/evs9_hook.so avm_probe/evs9_hook.cpp -llog -ldl
cp avm_probe/evs9_hook.so app/src/main/assets/evs_hook/evs9_hook.so
```

替换 `.so` 后记得同步递增 `EvsCaptureStarter.HOOK_VERSION`，否则覆盖安装不会重新注入。

### 资产说明

```text
app/src/main/assets/evs_hook/
├── evs9_hook.so          # 26 款当前主链路（LD_PRELOAD 注入 evsengine）
├── evs_camera_daemon     # 24/25 款 EVS 直连 daemon，仅兜底/参考
└── libevs_hook.so        # 旧版 hook，仅兜底/参考
```

## 📖 使用说明

### 录制与拍照

1. 打开 App，等待 `EVS 出流中 帧=...`；
2. 点击 **开始录制**，四路同步分段落盘；
3. 录制中可点击 **拍照**，一次保存四路；
4. 点击 **停止录制** 结束。

```text
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_front.mp4
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_back.mp4
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_left.mp4
/sdcard/DCIM/EVCam_Video/yyyyMMdd_HHmmss_right.mp4

/sdcard/DCIM/EVCam_Photo/yyyyMMdd_HHmmss_{position}.jpg
```

录制先写 `.mp4.tmp`，分段关闭后再改名为 `.mp4`，回放会跳过未完成的临时文件。

### 回放与互传

菜单 → **视频回看** / **图片回看**：

- 按日期分组；
- 支持全屏播放、多选删除；
- 四路照片按机位成组显示；
- 支持“扫码互传”，手机浏览器直接下载原文件。

### 远程监看

从 v136 起已停用，左侧菜单不再显示远程入口。代码仍保留在：

```java
com.kooo.evcam.RemoteFeatures.ENABLED = false
```

需要恢复时改为 `true` 并重新打包。

### 补盲 / 超视模式

- 菜单 → 系统 → **补盲选项**；
- 支持转向灯联动、车门联动、副屏显示、悬浮窗位置和透明度；
- **超视模式** 同时显示左右补盲浮层；
- 车辆信号来自 VHAL（gRPC）；
- 补盲画面目前仍走 Camera2，26 款 Camera2 为 0，信号联动可用，但画面来源需要按实车确认。

### 360 / 倒车避让（26 款专用）

26 款不能像 24/25 款那样“杀掉 daemon 让出摄像头”，因为**原生 360 就是帧源**。v152 的行为是：

1. 检测到 360/倒车活跃；
2. App 写入软暂停标记：`/data/local/tmp/evcam_hook_pause`；
3. hook 只丢帧，不 mmap、不拷贝，原生 360 独占 `evsengine` / ISP；
4. 360 退出并静默约 4 秒后，删除标记，恢复镜像采集；
5. 软暂停期间看门狗不会把“无帧”误判为断流而重启 hook。

检测来源：

- `VIDEO_REQUEST_AVM` 的 `0 → 1` 边沿；
- 无障碍窗口包名/类名（`com.ecarx.parking` 等）；
- 顶层 Activity / UsageStats；
- 100ms 轮询。

### 存储策略

| 项目 | 默认值 |
|---|---|
| 视频上限 | 5 / 10 / 15 GB 三档，默认 **10GB** |
| 分段时长 | 5 分钟 |
| 清理方式 | 按时间戳整段删除，保护最新段和正在写的段 |
| 存储位置 | 内部存储 / U 盘 |
| 画质档位 | 标准 / 清晰 / 证据（下个分段生效） |
| 编码 | 固定 H.264/AVC；HEVC 因车机驱动发紫已禁用 |
| 估算大小 | 清晰档 AVC 约 5.4GB/小时（3 分钟分段） |

### 软件设置

菜单 → 系统 → **软件设置**，可配置：

- 分段时长、存储位置、存储上限（5/10/15GB）
- **EVS 录像画质**：标准 / 清晰 / 证据
- **强制 H.264 编码**：当前固定 AVC，开关仅保留兼容
- 悬浮窗、时间角标
- 开机自启、启动自动录制、息屏录制
- 保活服务、防止休眠

## 🏗️ 架构

### 26 款 EVS hook 链路

```text
v4l2 / MIPI CSI / MTK ISP
  └─ 5120×800 YUYV 横幅（四路各 1280 宽）
       │
       ▼
/system/bin/evsengine（root，原生 360 渲染引擎）
  └─ LD_PRELOAD=evs9_hook.so
       └─ GOT hook：hidl_handle::operator=
            ├─ 原生赋值先执行（不阻塞帧线程）
            └─ capture_thread
                 ├─ dup(fd) + mmap dma-buf
                 ├─ 20ms 稳定帧判断
                 ├─ 切 4 路 1280×800
                 └─ @evcam_evs（40 字节头 + YUYV，10fps）
                      ├─ EvsRawClient → MainActivity 预览
                      └─ EvsRecordingService
                           └─ EvsRecordingManager
                                └─ 4 × EvsVideoRecorder
                                     YUYV → NV12 → MediaCodec H.264 → MP4
```

启动方式：

```text
platform 版：直接 su / shell 身份执行 start_evs9_hook.sh
standard 版：本地 ADB 127.0.0.1:5555 → su 0 sh start_evs9_hook.sh
```

hook 启动脚本会：

```text
stop evsapp
stop evsengine
killall evsengine evsapp
setsid env LD_PRELOAD=/data/local/tmp/evs9_hook.so /system/bin/evsengine
start evsapp
```

因此首次注入会短暂打断原生 360（约 2–3 秒），之后 hook 只复制帧，不影响原生输出。

### 关键类

| 类 | 作用 |
|---|---|
| `EvsCaptureStarter` | 复制/启动/重启 hook；`HOOK_MODE=true` |
| `EvsRawClient` | 连接 `@evcam_evs`，解析 40 字节头 + YUYV 帧 |
| `EvsRecordingService` | 前台服务 + WakeLock + 看门狗 + 倒挡软暂停 |
| `EvsRecordingManager` | 四路机位映射、分段切换、存储清理 |
| `EvsVideoRecorder` | 单路 YUYV → NV12 → H.264 → MP4 |
| `AvmForegroundMonitor` | 检测 360/倒车前台状态 |
| `LicenseManager` / `TrialManager` | 1 天试用 + 9 位注册码（按安装码生成） |
| `BlindSpotService` | 补盲浮层、转向灯/车门联动 |
| `VhalSignalObserver` | VHAL gRPC 车辆信号 |
| `StorageCleanupManager` | 整段清理、空间保护 |
| `MainActivity` | UI、预览、菜单与权限 |

### 目录结构

```text
EVCam/                              # 本仓库（Android 工程根目录）
├── app/
│   ├── src/main/java/com/kooo/evcam/
│   │   ├── camera/                 # Camera2 封装（内部兜底，26 款不启用）
│   │   ├── dingtalk/ telegram/ feishu/ remote/ heartbeat/  # 远程模块（已停用）
│   │   ├── playback/ recording/ service/ config/
│   │   ├── stream/ transfer/ panoramic/
│   │   └── Evs*.java               # EVS 采集、录制、服务
│   ├── src/main/assets/evs_hook/   # evs9_hook.so / daemon / 旧 hook
│   └── src/platform/               # 平台签名 Manifest
├── avm_probe/                      # evs9_hook.cpp、探针、编译脚本
├── docs/                           # 项目文档与安装教程
├── tools/                          # 部署、签名、授权码工具
├── keystore/                       # release.jks / platform.jks（不要公开）
├── assets/                         # logo、赞赏码
└── README.md
```

### 稳定性设计

- **前台服务**：录制不依赖 Activity；
- **看门狗**：每 6 秒检查，15 秒无帧或 hook 退出则重启，30 秒冷却；
- **倒挡软暂停**：倒挡期间只停镜像采集，不杀 `evsengine`；
- **hook 去阻塞**：引擎线程只做 `dup + 入队`，稳定帧判断和切片在 worker 线程；
- **init 幂等**：`svm_3rdparty_init` 同 mode 重复调用直接返回，避免 vendor abort；
- **首帧初始化**：四个 MediaCodec 放到独立线程，避免阻塞 socket 读线程；
- **只录制模式**：后台服务不转 Bitmap，降低 CPU 和 GC；
- **存储清理**：换段时清理，保护最新段和 60 秒内仍在写的文件。

## 🔍 调试

```bash
# App 侧 EVS 日志
adb logcat -v time -s EvsHook:V EvsCaptureStarter:V EvsRawClient:V \
  EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V

# 原生引擎与 hook
adb shell 'pidof evsengine evsapp'
adb shell 'ls -l /data/local/tmp/evs9_hook.so'
adb shell 'tail -n 100 /data/local/tmp/hook_trace.log'
adb shell 'tail -n 100 /data/local/tmp/evs9_engine.log'

# socket
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# 倒挡软暂停
adb shell 'ls -l /data/local/tmp/evcam_hook_pause'
adb logcat -d -s EvsRecordingService | grep "hook capture"

# 录像
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'

# EVS HAL
adb shell 'lshal | grep -i evs'
```

> `init.svc.evsengine` 在 hook 模式下恒为 `stopped` 是正常的：hook 用 `setsid` 启动引擎，
> 不再经过 init。诊断时以 `pidof evsengine` 和 `@evcam_evs` 为准。

App 内入口：

- 菜单 → 系统 → **摄像头诊断**
- 菜单 → 系统 → **原始四路测试**
- 菜单 → 系统 → **软件设置** → 保存日志 / 一键上传

## ❓ 常见问题

### 1. hook 启动失败 / `hook socket timeout`

按顺序检查：

1. `adb shell su 0 id` 是否返回 `uid=0(root)`；
2. `/system/bin/evsengine` 是否存在；
3. `/data/local/tmp/evs9_hook.so` 是否已复制；
4. `adb shell 'tail -n 100 /data/local/tmp/evs9_engine.log'` 是否有 `cannot locate symbol` / `SELinux` 错误；
5. `adb shell 'cat /data/local/tmp/hook_trace.log'` 是否出现 `patched=1+`；
6. 原生 360 是否被其他进程占用；
7. standard 版是否执行过 `su 0 sh /sdcard/evcam_setup.sh` 并重启。

### 2. App 启动后原生 360 黑屏 2–3 秒

这是 hook 注入的正常代价：需要短暂停止 `evsapp/evsengine`，再带 `LD_PRELOAD` 启动引擎。
注入完成后原生 360 会恢复正常；如果一直不恢复，执行：

```bash
adb shell 'killall evsengine evsapp; start evsapp; start evsengine'
```

### 3. 反复挂倒挡后原车 360 卡死

v152 已做三层优化：

- hook 不再在 `evsengine` 帧线程里做 20ms 休眠和 8MB 比对；
- `svm_3rdparty_init` 同 mode 重复调用幂等返回；
- 倒挡期间软暂停镜像采集，原生 360 独占管线。

如果仍然卡死，请导出：

```bash
adb shell 'tail -n 200 /data/local/tmp/hook_trace.log'
adb shell 'tail -n 100 /data/local/tmp/evs9_engine.log'
adb logcat -d -s EvsHook EvsRecordingService EvsCaptureStarter
```

重点看 `svm re-init`、`svm first hooked init`、`hook capture pause/resume`。重启车机可恢复原生状态。

### 4. 录像文件太大

v155 默认 AVC「清晰」档 3 Mbps/路，四路约 **5.4GB/小时**，3 分钟分段。
如果仍然偏大：

- 设置 → EVS 画质 → **标准**；
- 或把存储上限设为 5GB；
- 当前固定 AVC，HEVC 因车机驱动发紫已禁用；可切到「标准」档降低码率。

### 5. 为什么不是 H.265 了

主分支实车验证发现车机 HEVC 硬编码器帧间预测有驱动缺陷：I 帧正常，P/B 帧 UV 饱和导致整幅发紫，且帧率/GOP 不可控。
v154 起固定 AVC，等待供应商驱动修复后再恢复 HEVC。

### 6. 录像 0 字节 / 录制失败

- 确认 `EVS 出流中 帧=` 在增长；
- 检查存储权限和剩余空间；
- 查看 `EvsVideoRecorder` / `MediaCodec` 日志；
- hook 断流期间可能产生空段，看门狗恢复后会重新开始。

### 7. platform / standard 互相安装失败

两者签名和 uid 不同，必须先卸载旧版。卸载会清除 App 数据和 ADB key，但不会删除 `/sdcard/DCIM` 中的录像。

### 8. 远程机器人无响应

v136 起远程模块已停用，不是配置问题。需要恢复时把 `RemoteFeatures.ENABLED` 改回 `true` 并重新打包。

### 9. 试用 / 未激活 / 安装码变化

- 首次启动自动开始 **1 天试用**，试用期间不需要输入注册码；
- 试用结束会跳转注册码页，必须输入与安装码匹配的 **9 位注册码**；
- 清除应用数据不会重新获得一天试用：试用开始时间同时写在公共存储和 `/data/local/tmp`；
- 卸载或清除应用数据会生成新的安装码，旧授权失效；覆盖安装不会失效；
- v154 起已移除固定通用码、旧 6 位码和长授权码，不再存在“任何车都能用”的码。

## 🗺️ 路线图

- [x] 26 款 VX11-A5 hook 取流
- [x] 四路预览、录制、拍照、回放
- [x] 倒挡软暂停与反复倒挡优化
- [x] H.265 试制（v154 因驱动发紫回退 AVC）
- [x] 1 天试用与 9 位注册码统一
- [x] 新应用图标 / 启动图标
- [x] 扫码看日志 / 扫码看回放
- [x] 3 分钟分段与 AVC 录制
- [x] 四路录像右上角时间角标
- [x] 后台录制、看门狗、平台签名零命令安装
- [ ] 24 小时长跑、温度与内存验证
- [ ] hook 系统级开机自启（不依赖 App 启动）
- [ ] 补盲画面接入 EVS
- [ ] 车外扬声器喊话
- [ ] 更多远程车控
- [ ] 按车辆状态自动启动录制

## 📚 文档

| 文档 | 内容 |
|---|---|
| [`docs/README.md`](docs/README.md) | 全部文档索引 |
| [`docs/更新文案_v157.md`](docs/更新文案_v157.md) | v157：时间角标改用采集时间 |
| [`docs/更新文案_v156.md`](docs/更新文案_v156.md) | v156：四路录像右上角时间角标（历史） |
| [`docs/更新文案_v155.md`](docs/更新文案_v155.md) | v155：清晰档 3 Mbps、3 分钟分段，单路约 67.5MB |
| [`docs/更新文案_v154.md`](docs/更新文案_v154.md) | v154：9 位注册码、扫码看日志/回放、加微到期页 |
| [`docs/更新文案_v153.md`](docs/更新文案_v153.md) | v153：24 小时试用、移除通用码、新图标（历史） |
| [`docs/更新文案_v152.md`](docs/更新文案_v152.md) | v152：H.265 试制 + 倒挡 360 优化（H.265 已回退） |
| [`docs/VX11A5_CAMERA_SUBSYSTEM.md`](docs/VX11A5_CAMERA_SUBSYSTEM.md) | **26 款主文档**：VX11-A5 摄像头子系统全景 |
| [`docs/EVS_VX11A5_ANDROID9_NOTES.md`](docs/EVS_VX11A5_ANDROID9_NOTES.md) | Android 9 EVS 适配排查记录 |
| [`docs/EVS_VX11A5_ENGINE_PROBE.md`](docs/EVS_VX11A5_ENGINE_PROBE.md) | `bdstar.render.engine` 探测与 hook 方案 |
| [`docs/EVS_HAL_CLIENT_PROBE.md`](docs/EVS_HAL_CLIENT_PROBE.md) | 24/25 款 EVS 直连 daemon 历史记录 |
| [`docs/离线授权使用说明.md`](docs/离线授权使用说明.md) | 安装码 / 授权码流程 |
| [`docs/ON_CAR_INSTALL_APP_MANAGER.md`](docs/ON_CAR_INSTALL_APP_MANAGER.md) | 应用管家安装教程 |
| [`docs/DEPLOY_OTHER_HAOYUE.md`](docs/DEPLOY_OTHER_HAOYUE.md) | 其他豪越 L 部署 |
| [`../README.md`](../README.md) | 工作区目录、APK 与归档说明 |

## ⚠️ 免责声明

本软件为实验性开源项目，未经任何汽车功能安全认证。

- 视频存在延迟，可能卡顿、撕裂、色彩失真或中断；
- 与车机系统资源竞争可能影响原厂倒车影像、360 或 ADAS；
- 不能替代原厂后视镜、盲区监测或任何法定安全设备；
- 禁止依据本软件画面判断车距、障碍物位置或进行变道/倒车；
- 因安装或使用本软件导致的人身伤害、财产损失或交通事故，开发者不承担法律责任。

完整条款见 [免责声明](免责声明.md)。

## 📄 许可证

本项目采用 **GPL-3.0** 协议。

- 保留版权与许可声明，随分发提供 GPL-3.0 文本；
- 对外分发修改版或衍生作品时，必须以 GPL-3.0 发布并提供对应源代码；
- 不得添加额外限制阻止他人行使 GPL 权利。

详细条款见 [LICENSE](LICENSE)。

## 💖 支持作者

如果这个项目对你有帮助，欢迎打赏支持。

<div align="center">
  <img src="assets/donate.jpg" alt="支付宝赞赏码" width="300"/>
  <p><em>支付宝扫码支持作者 ☕</em></p>
</div>

## 📧 联系方式

- **wechat**: 909434933（请备注来意）
