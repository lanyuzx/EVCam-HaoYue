<div align="center">
  <img src="assets/logo.png" alt="EVCam Logo" width="180"/>

  # EVCam

  ### 24/25 款吉利豪越 L 四路环视行车记录仪

  <p>
    基于 ECARX VX11_A3 车机 EVS HAL 的四路录制、远程监看与补盲项目
  </p>

  <p>
    <img src="https://img.shields.io/badge/Android-11-green?style=flat-square&logo=android" alt="Android"/>
    <img src="https://img.shields.io/badge/EVS-1.0-orange?style=flat-square" alt="EVS"/>
    <img src="https://img.shields.io/badge/Language-Java-red?style=flat-square&logo=openjdk&logoColor=white" alt="Java"/>
    <img src="https://img.shields.io/badge/Version-v1.7.3-blue?style=flat-square" alt="Version"/>
    <img src="https://img.shields.io/badge/License-GPLv3-blue?style=flat-square" alt="License"/>
  </p>

  [项目文档](../docs/README.md) · [安装教程](../docs/ON_CAR_INSTALL_APP_MANAGER.md) · [更新说明](../docs/更新文案_v113.md)
</div>

---

> ⚠️ **实验性项目，严禁用于实际驾驶决策。**
> 视频存在延迟，可能卡顿、撕裂或中断，不能替代原厂后视镜、倒车影像或盲区监测。
> 使用前请阅读 [免责声明](免责声明.md)。

> **当前版本：v1.7.3 / versionCode 149**（2026-11-29）
>
> - `platform`：平台签名版，`sharedUserId=android.uid.shell`，装完即用（推荐）
> - `standard`：普通签名版，首次安装后需要一次性 ADB 授权
>
> 工作区（APK、文档、原生采集端、归档）说明见 [`../README.md`](../README.md)。

## 📱 项目简介

EVCam 是针对 **24/25 款吉利豪越 L（ECARX VX11_A3）** 定制开发的车内四路环视记录仪。

24/25 款豪越 L 的车机有两条限制：

1. 普通 App 的 Camera2 摄像头数为 **0**，无法用常规方式打开环视摄像头；
2. 原车 360 受挡位、ACC 和原生 UI 状态影响，无法保证持续录制。

EVCam 的做法是通过 root daemon 直接连接车机的 EVS HAL：

```text
android.hardware.automotive.evs@1.0
  -> openCamera("avm")
  -> 取 5120×800 YUYV 横幅画面
  -> 切分为前 / 后 / 左 / 右四路 1280×800
  -> @evcam_evs socket 交给 App
```

App 负责预览、拍照、分段录制、循环覆盖、远程监看和补盲联动，不再依赖原生 360 的界面状态。

当前版本固定适配 24/25 款吉利豪越 L，不再提供车型选择。Camera2 底层代码仅作为内部开发兜底保留，不参与豪越 L 的运行时逻辑。

### 项目状态

| 能力 | 状态 |
|---|---|
| 四路 EVS 预览与录制 | ✅ 实车通过 |
| 后台录制 / 开机自启 | ✅ v99+ |
| 360 / 倒车自动避让 | ✅ v102+，v108 强化 |
| 四路拍照与回放 | ✅ v106+ |
| 性能与文件大小优化 | ✅ v107 |
| 低光/运动回放清晰度 | ✅ v113（10fps + 2/4/6Mbps + High Profile） |
| 固定豪越 L / 移除车型选择 | ✅ v110 |
| 24 小时长跑、温度与内存 | ⏳ 待持续观察 |

## ✨ 功能特性

| 功能 | 说明 |
|---|---|
| 四路 EVS 录制 | 前 / 后 / 左 / 右同步录制，1280×800，分段写入 MP4 |
| 3 分钟分段 | 默认分段 5 分钟 → 3 分钟，单文件更小，方便回放与转发 |
| 时间角标 | 四路录像右上角烧录 `yyyy-MM-dd HH:mm:ss`，默认开启 |
| AVC 录制 | HEVC 驱动发紫缺陷，固定 AVC；清晰档 3 Mbps/路 |
| 四路拍照 | 一次保存 `front/back/left/right` 四张照片 |
| 循环覆盖 | 默认 10GB 上限、3 分钟分段，按整段清理最旧录像；画质可选 2/3/6Mbps |
| 后台录制 | 前台服务 + WakeLock，Activity 退后台或按 Home 继续录 |
| 开机自启 | 开机拉起录制服务，装完打开一次即可 |
| 看门狗 | daemon 断流或退出自动重启，30 秒冷却 |
| 360 / 倒车避让 | 原生 360 进入前台时暂停并释放摄像头，退出后恢复 |
| 远程监看 | 钉钉、Telegram、飞书机器人远程拍照、状态、录制 |
| 心跳推图 | 按间隔把前视画面推送到自建 HTTP 服务 |
| 补盲 / 超视模式 | VHAL 转向灯、车门信号触发浮层（画面依赖 Camera2） |
| 局域网预览 | MJPEG：`http://<车机IP>:<端口>/stream` |
| 文件互传 | 内置 HTTP 服务，扫码看回放 `/videos`、看日志 `/logs`，支持 Range 下载 |
| 息屏录制 | 熄屏自动录制、亮屏停止（悬浮录制球已移除） |
| 诊断与日志 | 摄像头诊断、原始四路测试、Logcat 查看、CPU/内存浮层 |
| 日志反馈 | 采集链路探测报告 + 扫码下载诊断包（日志/设备/模块/socket/帧），一键发给作者 |

## 🚗 支持范围

### ✅ 主支持：24/25 款吉利豪越 L

| 项目 | 要求 |
|---|---|
| 车型 | 24/25 款吉利豪越 L（ECARX VX11_A3） |
| 系统 | Android 11，userdebug / test-keys |
| 权限 | 可 `adb root`，或车机自带 root |
| EVS HAL | `android.hardware.automotive.evs@1.0`，camera 列表包含 `avm` |
| 推荐 APK | `EVCam-evsrec-v1.7.3-platform-20261123-v113-release.apk` |

### ⚠️ 其他车型

当前版本固定为 24/25 款吉利豪越 L，不再提供银河/手机/自定义/多视角的车型切换入口。  
Camera2 底层代码仅作为内部兜底保留，不会在豪越 L 的 EVS 模式下启用。

> 豪越 L 的 EVS 方案依赖 root 和 EVS HAL，不具备这两个条件时无法使用四路 EVS 链路。

## 📦 安装

### 选择版本

| | platform（推荐） | standard |
|---|---|---|
| 签名 | AOSP 平台测试签名 | 项目 release 签名 |
| 启动 daemon | 直接 `su` / shell 身份 | 本地 ADB + 一次性 key 授权 |
| 安装后操作 | 打开一次即可 | 执行 `su 0 sh /sdcard/evcam_setup.sh` 并重启 |
| 适用车机 | 与车机平台签名一致 | 任意 root 车机 |
| 互相覆盖 | ❌ 不可 | ❌ 不可 |

> 两个版本签名和 uid 不同，切换前必须先卸载旧版。`/sdcard/DCIM` 中的录像不受影响。

### 平台签名版（推荐）

```bash
adb install -r -d EVCam-evsrec-v1.7.3-platform-20261123-v113-release.apk
```

1. 安装后打开一次 EVCam；
2. 允许存储、通知等权限；
3. 等待顶部显示 `EVS 出流中 帧=...`；
4. 之后开机会自动启动录制服务。

### 普通签名版

```bash
adb install -r -d EVCam-evsrec-v1.7.3-20261123-v113-release.apk

# 打开一次 App，生成 /data/data/com.kooo.evcam/files/adb/adbkey.pub
# 在车机终端执行一次：
su 0 sh /sdcard/evcam_setup.sh

# 然后重启车机
```

### 不接电脑安装

- [应用管家安装教程](../docs/ON_CAR_INSTALL_APP_MANAGER.md)
- [甲壳虫 ADB 助手教程](../docs/ON_CAR_INSTALL_NO_PC.md)
- [其他豪越 L 部署步骤](../docs/DEPLOY_OTHER_HAOYUE.md)

### 安装后验证

```bash
# 状态条应显示 EVS 出流中
adb logcat -s EvsRawClient:V EvsRecordingService:V

# daemon 和 socket
adb shell 'ps -A | grep evs_camera_daemon'
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# 录像文件
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
```

## 🔨 从源码构建

### 环境要求

| 工具 | 版本 |
|---|---|
| JDK | 17+（推荐 21/25） |
| Android Studio | Hedgehog 2023.1.1+ |
| Gradle | 8.x（项目自带 wrapper） |
| Android SDK | compileSdk 36 / targetSdk 36 / minSdk 28 |
| NDK | 仅重新编译 `avm_probe/` 时需要，28.x |

### 构建命令

```bash
cd EVCam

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
../tools/make_platform_keystore.sh /path/to/aosp/keys
```

`app/src/platform/AndroidManifest.xml` 会为平台版追加：

```xml
android:sharedUserId="android.uid.shell"
```

因此平台版可以直接执行 `su`，不需要本地 ADB 授权。

### EVS daemon

daemon 二进制已放在：

```text
app/src/main/assets/evs_hook/evs_camera_daemon
```

源码与 HIDL 编译链在上一层工作区：

```text
../avm_probe/evs_camera_daemon.cpp
../docs/EVS_HAL_CLIENT_PROBE.md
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

### 回放

菜单 → **视频回看** / **图片回看**：

- 按日期分组；
- 支持全屏播放、多选删除；
- 四路照片按机位成组显示，跳过没有合法机位的空组。

### 远程监看

菜单 → **远程查看**：

| 平台 | 入口 | 需要准备 |
|---|---|---|
| 钉钉 | 钉钉远程 | 企业内部应用 Client ID / Client Secret（Stream 模式） |
| Telegram | 电报远程 | Bot Token、允许的 Chat ID |
| 飞书 | 飞书远程 | App ID / App Secret、允许的用户 ID |
| 心跳推图 | 心跳推图 | HTTP 服务地址、车辆 ID、通信密钥 |

常用指令（中英文均可）：

```text
拍照 / photo
状态 / status          # 包含 EVS 帧计数
录制 60 / record 60    # 录制 60 秒
开始录制 / 启动录制
停止录制 / 结束录制
帮助 / help
```

凭据在 App 内填写，保存在 `SharedPreferences`，不需要修改源码。

### 补盲 / 超视模式

- 菜单 → 系统 → **补盲选项**；
- 支持转向灯联动、车门联动、副屏显示、悬浮窗位置和透明度；
- **超视模式** 同时显示左右补盲浮层。

车辆信号来自 VHAL（gRPC）。补盲画面目前走 Camera2 摄像头，因此在 Camera2 摄像头数为 0 的纯 EVS 环境下，信号联动可用，但画面来源需要按实车确认。

### 360 / 倒车避让

原生 360 或倒车影像进入前台时：

1. EVCam 立即停止 daemon，释放 EVS camera；
2. 关闭当前 MP4 分段；
3. 通知栏显示「360 占用摄像头，EVS 录制已暂停」；
4. 360 退出后等待约 4 秒，再重启 daemon 并恢复录制。

v108 起，检测同时使用：

- `VIDEO_REQUEST_AVM` 的 `0 → 1` 边沿（不再只把它当提示）；
- 无障碍窗口包名/类名（`com.ecarx.parking` 等）；
- 顶层 Activity / UsageStats；
- 100ms 轮询，启动、重试、看门狗重启都会避让 360。

这是为了避免两边同时打开 `avm` 摄像头导致原车 360 卡死。

### 存储策略

| 项目 | 默认值 |
|---|---|
| 视频上限 | 10GB（固定最大 10GB，v113 起） |
| 分段时长 | 5 分钟 |
| 清理方式 | 按时间戳整段删除，保护最新段和正在写的段 |
| 存储位置 | 内部存储 / U 盘 |
| 画质档位 | 标准 2Mbps/路、清晰 4Mbps/路、证据 6Mbps/路（均为 10fps） |
| 估算大小 | 标准约 3.6GB/小时；清晰约 7.2GB/小时；证据约 10.8GB/小时 |

### 软件设置

菜单 → 系统 → **软件设置**，可配置：

- 分段时长、存储位置、存储上限
- **EVS 录像画质**：标准 / 清晰 / 证据（下个分段生效）
- 悬浮窗、时间角标
- 开机自启、启动自动录制、息屏录制
- 保活服务、防止休眠

> v110 起固定豪越 L，已隐藏车型选择、录制模式、录制摄像头和 Camera2 分辨率入口。

## 🏗️ 架构

### EVS 采集链路

```text
24/25 款豪越 L EVS HAL
  camera: avm
  原始画面: 5120×800 YUYV，约 25fps
        │
        ▼
evs_camera_daemon（root，/data/local/tmp）
  切四路 1280×800
  @evcam_evs，5fps 节流
        │
        ├── EvsRawClient ──→ MainActivity 预览
        │
        └── EvsRecordingService
              └── EvsRecordingManager
                    └── 4 × EvsVideoRecorder
                          YUYV → NV12 → MediaCodec H.264 → MP4
```

启动方式：

```text
platform 版：直接 su / shell 身份执行 start_evs_daemon.sh
standard 版：本地 ADB 127.0.0.1:5555 → su 0 sh ...
```

### 关键类

| 类 | 作用 |
|---|---|
| `EvsCaptureStarter` | 复制 daemon、启动/重启/停止、直连 su 或本地 ADB |
| `EvsRawClient` | 连接 `@evcam_evs`，解析 40 字节头 + YUYV 帧 |
| `EvsRecordingService` | 前台服务 + WakeLock + 看门狗，持有录制生命周期 |
| `EvsRecordingManager` | 四路机位映射、分段切换、存储清理 |
| `EvsVideoRecorder` | 单路 YUYV → NV12 → H.264 → MP4 |
| `AvmForegroundMonitor` | 检测 360/倒车前台状态，触发暂停与恢复 |
| `SystemMonitorOverlay` | 右上角 CPU 温度 / 内存 |
| `BlindSpotService` | 补盲浮层、转向灯/车门联动 |
| `VhalSignalObserver` | VHAL gRPC 车辆信号 |
| `RemoteCommandDispatcher` | 钉钉 / Telegram / 飞书统一命令分发 |
| `StorageCleanupManager` | 整段清理、空间保护 |
| `MainActivity` | UI、预览、菜单与权限 |

### 目录结构

```text
EVCam/                              # 本仓库（Android 工程根目录）
├── app/
│   ├── src/main/java/com/kooo/evcam/
│   │   ├── camera/                 # Camera2 封装与双编码管线
│   │   ├── dingtalk/ telegram/ feishu/ remote/ heartbeat/
│   │   ├── playback/ recording/ service/ config/
│   │   ├── stream/ transfer/ panoramic/
│   │   └── Evs*.java               # EVS 采集、录制、服务
│   ├── src/main/assets/evs_hook/   # daemon 与旧 hook 兜底
│   └── src/platform/               # 平台签名 Manifest
├── keystore/                       # release.jks / platform.jks
├── assets/                         # logo、赞赏码
└── README.md
```

工作区上一层还有：

```text
../docs/         项目文档与安装教程
../avm_probe/    EVS daemon/探针源码与编译脚本
../tools/        部署、签名工具
```

### 稳定性设计

- **前台服务**：录制不依赖 Activity；
- **看门狗**：每 6 秒检查，15 秒无帧或 daemon 退出则重启，30 秒冷却；
- **360 避让**：每 200ms 检查一次前台状态；
- **首帧初始化**：四个 MediaCodec 放到独立线程，避免阻塞 socket 读线程；
- **只录制模式**：后台服务不转 Bitmap，降低 CPU 和 GC；
- **存储清理**：换段时清理，保护最新段和 60 秒内仍在写的文件。

## 🔍 调试

```bash
# App 侧 EVS 日志
adb logcat -v time -s EvsRawClient:V EvsCaptureStarter:V \
  EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V

# daemon 状态与日志
adb shell 'ps -A | grep -E "evs_camera_daemon|evsapp|evsrenderengine"'
adb shell 'ss -xlnp 2>/dev/null | grep evcam'
adb shell 'tail -n 100 /data/local/tmp/evs_camera_daemon.log'

# EVS HAL
adb shell 'lshal | grep -i evs'

# Camera2 诊断
adb logcat -v time -s CameraService:V MultiCameraManager:D SingleCamera:D
```

App 内入口：

- 菜单 → 系统 → **摄像头诊断**
- 菜单 → 系统 → **原始四路测试**
- 菜单 → 系统 → **软件设置** → 保存日志 / 一键上传

## ❓ 常见问题

### 1. 显示「EVS 启动失败」或「EVS 相机未连接」

按顺序检查：

1. 使用的是 platform 还是 standard 版；
2. `adb shell su 0 id` 是否返回 `uid=0(root)`；
3. `lshal | grep -i evs` 是否有 EVS 1.0；
4. `ps -A | grep evs_camera_daemon` 是否在运行；
5. `/data/local/tmp/evs_camera_daemon.log` 是否有错误；
6. 原生 360 是否正在前台占用摄像头；
7. standard 版是否执行过 `su 0 sh /sdcard/evcam_setup.sh` 并重启。

失败时点状态条可打开诊断弹窗，里面会显示版本、失败原因、授权命令和重试按钮。

### 2. 360 / 倒车时录制暂停或卡死

这是设计行为：EVS daemon 与原生 360 共用 `avm` 摄像头，同时打开会冲突。EVCam 会在 360 前台时主动暂停，退出约 4 秒后恢复。

v108 已强化检测：`VIDEO_REQUEST_AVM` 边沿、无障碍窗口、100ms 轮询、启动/重试避让。如果升级 v108 后原车 360 仍然卡死，请用「软件设置 → 保存日志 / 一键上传」导出日志，重点看 `AvmForegroundMonitor`、`EvsRecordingService: AVM`、`EvsCaptureStarter: skip`。若 360 已经死机，重启车机即可恢复原生状态。

### 3. 录像文件为 0 字节或录制失败

- 确认 `EVS 出流中 帧=` 在增长；
- 检查存储权限和剩余空间；
- 查看 `EvsVideoRecorder` / `MediaCodec` 日志；
- daemon 断流期间可能产生空段，看门狗恢复后会重新开始。

### 4. 回放看不到视频 / 显示「无图片」

- 录制中的 `.mp4.tmp` 不会出现在回放列表；
- v106 起拍照按 `front/back/left/right` 命名，v107 已跳过空组；
- 旧版 `_evs.jpg` 不再参与分组。

### 5. 文件太大或车机温度高

v113 默认「清晰」画质：4Mbps/路、10fps、5 分钟分段、10GB 上限，四路约 7.2GB/小时。
车动、夜间或地库建议切到「证据（最高）」（6Mbps/路，约 10.8GB/小时）。
需要更小可切到「标准（省空间）」（2Mbps/路，约 3.6GB/小时）。

> v113 的视频上限固定最大 10GB，避免占满车机磁盘；10fps 会让 CPU/温度比 5fps 高，
> 如果出现断流、卡顿或温度明显升高，请回退到 v112（5fps）。
>
> 微信转发会二次压缩视频。证据视频请直接从 `/sdcard/DCIM/EVCam_Video/`
> 拷贝原始 MP4，不要只保留微信转发后的版本。

### 6. platform / standard 互相安装失败

两者签名和 uid 不同，必须先卸载旧版。卸载会清除 App 数据和 ADB key，但不会删除 `/sdcard/DCIM` 中的录像。

### 7. 后台一段时间后停止录制

- 确认通知栏有「EVCam EVS 录制中」；
- 关闭电池优化，允许自启动；
- 开启无障碍保活服务；
- 开启「防止休眠」；
- 平台版通常比普通版更稳定。

### 8. 远程机器人无响应

- 重新保存 Client ID / Token / App Secret；
- 确认车机联网；
- Telegram 检查允许的 Chat ID；
- 飞书检查事件订阅和用户 ID；
- 查看 Logcat 中的 WebSocket / HTTP 错误。

## 🗺️ 路线图

- [x] EVS 四路预览与录制
- [x] 后台录制、开机自启、看门狗
- [x] 360 / 倒车避让
- [x] 四路拍照与回放修复
- [x] 平台签名零命令安装
- [x] 三平台远程监看与心跳推图
- [ ] 24 小时长跑、温度与内存验证
- [ ] daemon 真正的系统级开机自启
- [ ] 补盲画面接入 EVS
- [ ] 车外扬声器喊话
- [ ] 更多远程车控
- [ ] 按车辆状态自动启动录制

## 📚 文档

| 文档 | 内容 |
|---|---|
| [`../docs/README.md`](../docs/README.md) | 全部文档索引 |
| [`../docs/EVS_HAL_CLIENT_PROBE.md`](../docs/EVS_HAL_CLIENT_PROBE.md) | EVS HAL 探针、daemon、后台录制与 v97→v113 演进 |
| [`../docs/更新文案_v113.md`](../docs/更新文案_v113.md) | v113 保守模式：10GB + 10fps |
| [`../docs/更新文案_v112.md`](../docs/更新文案_v112.md) | v112 运动/低光画质再提升 |
| [`../docs/更新文案_v111.md`](../docs/更新文案_v111.md) | v111 文案统一为 24/25 款 |
| [`../docs/更新文案_v110.md`](../docs/更新文案_v110.md) | v110 固定豪越 L、移除车型选择 |
| [`../docs/更新文案_v109.md`](../docs/更新文案_v109.md) | v109 低光回放清晰度 |
| [`../docs/更新文案_v108.md`](../docs/更新文案_v108.md) | v108 倒挡 360 卡死修复 |
| [`../docs/更新文案_v107.md`](../docs/更新文案_v107.md) | v107 性能优化说明 |
| [`../docs/问题清单_已修复.md`](../docs/问题清单_已修复.md) | 截至 v113 的已修复问题 |
| [`../docs/ON_CAR_INSTALL_APP_MANAGER.md`](../docs/ON_CAR_INSTALL_APP_MANAGER.md) | 应用管家安装教程 |
| [`../docs/DEPLOY_OTHER_HAOYUE.md`](../docs/DEPLOY_OTHER_HAOYUE.md) | 其他豪越 L 部署 |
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
