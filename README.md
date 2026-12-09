<div align="center">
  <img src="assets/logo.png" alt="EVCam Logo" width="180"/>

  # EVCam

  ### 23 款吉利豪越 L 四路环视行车记录仪

  <p>
    基于 ECARX VF11-A2 / IHU518G 车机 AVM 采集的四路录制、远程监看与补盲项目
  </p>

  <p>
    <img src="https://img.shields.io/badge/Android-9-green?style=flat-square&logo=android" alt="Android"/>
    <img src="https://img.shields.io/badge/AVM-Hook-orange?style=flat-square" alt="AVM"/>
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

> **当前版本：v1.7.3 / versionCode 195**
>
> - `platform`：平台签名版，`sharedUserId=android.uid.shell`，装完即用（推荐）
> - `standard`：普通签名版，首次安装后需要一次性 ADB 授权
>
> 工作区（APK、文档、原生采集端、归档）说明见 [`../README.md`](../README.md)。

## 📱 项目简介

EVCam 主要针对 **23 款吉利豪越 L（ECARX VF11-A2 / IHU518G，Android 9）** 定制开发，
同时兼容 24/25 款（VX11_A3，Android 11，EVS HAL）车机。

23 款车机有三条限制：

1. 环视摄像头由原厂 `ecarx_avm` 独占，普通 App 的 Camera2 拿不到；
2. 车机没有对外暴露 EVS HAL，`@evcam_evs` 这条路不存在；
3. 原车 360 受挡位、ACC 和原生 UI 状态影响，无法保证持续录制。

EVCam 在 23 款上的做法是**往原厂 AVM 进程里注入采集 hook**：

```text
Magisk 模块把 /vendor/bin/ecarx_avm 换成 wrapper 脚本
  -> wrapper 设 LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
  -> exec 原厂二进制 ecarx_avm.real（原车 360 完全不受影响）
  -> hook 在进程内镜像环视画面，切出四路 1280×800
  -> 通过抽象 socket @evcam_avm 交给 App
```

App 负责预览、拍照、分段录制、循环覆盖、远程监看和补盲联动，不再依赖原生 360 的界面状态。

> 24/25 款（VX11_A3）车机走的是另一条链路：root daemon 直连 EVS HAL，
> 从 5120×800 YUYV 横幅切四路。两条链路共用同一套预览、录制与远程模块，
> 由 `CarEnvironmentProbe` 在启动时自动识别选择。

### 为什么按"平台代号"识别而不是比对固件号

23 款豪越 L 的固件版本因批次而异（226 / 218 / 230 / 240 / …），
早期版本把 `ro.build.fingerprint` 写死成某个具体版本，导致其它批次的
**模块装不上、采集端永远起不来**。

现在只比较平台代号，不比较版本号：

```text
支持：IHU518*  /  VF11*  /  Haoyue*   （任意大小写、任意版本号）
排除：VX11*（走 EVS 路径）  E5 / BX11 / 未知机型（只读，不动原厂进程）
```

App 侧（`CarEnvironmentProbe`）和 Magisk 模块侧（`customize.sh` / `service.sh`）
使用**完全相同的规则**，避免出现"App 认得出但模块装不上"。

### 项目状态

| 能力 | 状态 |
|---|---|
| 23 款四路 AVM 预览与录制 | ✅ 实车通过 |
| 跨固件号/机型自动识别 | ✅ v195，平台代号匹配 |
| 模块自动安装与自愈 | ✅ v195，装 APK 即装模块 |
| 后台录制 / 开机自启 | ✅ v99+ |
| 360 / 倒车自动避让 | ✅ v102+，v108 强化 |
| 四路拍照与回放 | ✅ v106+ |
| 性能与文件大小优化 | ✅ v107 |
| 低光/运动回放清晰度 | ✅ v113（10fps + 2/4/6Mbps + High Profile） |
| MJPEG 局域网推流（AVM 链路） | ✅ v195 |
| 24/25 款 EVS 链路 | ✅ 保留 |
| 24 小时长跑、温度与内存 | ⏳ 待持续观察 |

## ✨ 功能特性

| 功能 | 说明 |
|---|---|
| 四路环视录制 | 前 / 后 / 左 / 右同步录制，1280×800，分段写入 MP4 |
| 四路拍照 | 一次保存 `front/back/left/right` 四张照片 |
| 循环覆盖 | 默认 10GB 上限、3 分钟分段，按整段清理最旧录像；画质可选 2/3/6Mbps |
| 时间角标 | 四路录像右上角烧录 `yyyy-MM-dd HH:mm:ss`，默认开启 |
| 后台录制 | 前台服务 + WakeLock，Activity 退后台或按 Home 继续录 |
| 开机自启 | 开机拉起录制服务，装完打开一次即可 |
| 看门狗 | 采集端断流或退出自动重启，30 秒冷却 |
| 360 / 倒车避让 | 原生 360 进入前台时暂停，退出后恢复 |
| 跨固件自动适配 | 固件号/机型代号任意组合都能识别，不需要手动选车型 |
| 模块自动安装 | APK 内置 Magisk 模块，缺失或版本旧时自动写入 |
| 远程监看 | 钉钉、Telegram、飞书机器人远程拍照、状态、录制 |
| 心跳推图 | 按间隔把前视画面推送到自建 HTTP 服务 |
| 补盲 / 超视模式 | 转向灯、车门信号触发浮层，左转贴左下 / 右转贴右下 |
| 局域网预览 | MJPEG：`http://<车机IP>:<端口>/stream`（AVM 链路已支持） |
| 文件互传 | 内置 HTTP 服务，扫码看回放 `/videos`、看日志 `/logs`，支持 Range 下载 |
| 息屏录制 | 熄屏自动录制、亮屏停止 |
| 诊断与日志 | 采集链路自检、摄像头诊断、原始四路测试、Logcat 查看、CPU/内存浮层 |

## 🚗 支持范围

### ✅ 主支持：23 款吉利豪越 L

| 项目 | 要求 |
|---|---|
| 车型 | 23 款吉利豪越 L（ECARX VF11-A2 / IHU518G） |
| 系统 | Android 9 |
| 屏幕 | 1920×720，左侧 160px 导航栏 |
| 权限 | 已 root（Magisk） |
| 采集方式 | Magisk 模块注入原厂 `ecarx_avm` 进程 |
| 固件号 | **不限**（226 / 218 / 230 / 240 / … 均可） |
| 推荐 APK | `EVCam-23-platform-v1.7.3-test-*.apk` |

支持的车机型号代号（大小写、分隔符不限）：

```text
IHU518G   IHU518A   IHU518   VF11   VF11-A2   VF11A3   Haoyue L
```

### ✅ 兼容：24/25 款吉利豪越 L

| 项目 | 要求 |
|---|---|
| 车型 | 24/25 款吉利豪越 L（ECARX VX11_A3） |
| 系统 | Android 11，userdebug / test-keys |
| 权限 | 可 `adb root`，或车机自带 root |
| EVS HAL | `android.hardware.automotive.evs@1.0`，camera 列表包含 `avm` |
| 采集方式 | root daemon 直连 EVS HAL（`@evcam_evs`） |

### ⚠️ 其他车型

当前版本只验证了上述两类车机。`CarEnvironmentProbe` 对认不出的机型一律标记为
`UNKNOWN`，**只读不写**：不会重启原厂进程、不会安装模块，避免误伤其它车型导致
原厂 360 或倒车影像失效。

> 豪越 L 的两条采集链路都依赖 root，不具备 root 时无法使用四路录制与推流。

## 📦 安装

### 选择版本

| | platform（推荐） | standard |
|---|---|---|
| 签名 | AOSP 平台测试签名 | 项目 release 签名 |
| 进程身份 | `uid=2000`（shell），可直接执行命令 | 普通 App |
| 免授权 | ✅ 不需要 ADB 授权 | ❌ 需要一次性 ADB 授权 |
| 适用车机 | 与车机平台签名一致 | 任意 root 车机 |
| 互相覆盖 | ❌ 不可 | ❌ 不可 |

> 两个版本签名和 uid 不同，切换前必须先卸载旧版。`/sdcard/DCIM` 中的录像不受影响。

### 23 款安装（platform 版，推荐）

```bash
adb install -r -d EVCam-23-platform-v1.7.3-test-12091503.apk
```

1. 安装后打开一次 EVCam；
2. 允许存储、通知、悬浮窗等权限；
3. App 会自动检测 Magisk 模块：
   - 没装或版本旧 → **自动写入** `/data/adb/modules/evcam_avm_hook`；
   - 提示「已自动安装 AVM 采集模块，需要重启车机一次」；
4. **重启车机一次**（Magisk 只在下一次开机把模块挂到 `/vendor`）；
5. 再次打开 EVCam，采集端自动接管，出现画面即成功。

> 模块安装全部在 App 内完成，**不需要手动刷 Magisk 模块**。
> 解压用 Java 实现，不依赖车机是否有 `unzip` / `busybox`。

### 23 款安装（standard 版）

```bash
adb install -r -d EVCam-23-standard-v1.7.3-test-12091503.apk

# 打开一次 App，生成 /data/data/com.kooo.evcam/files/adb/adbkey.pub
# 在车机终端执行一次：
su 0 sh /sdcard/evcam_setup.sh

# 然后重启车机
```

> standard 版靠本地 ADB 拿 root。如果提示「本地 ADB 未授权」，
> 说明 ADB key 没写入，或开发者选项里的 USB 调试被关掉了。

### 24/25 款安装

```bash
adb install -r -d EVCam-evsrec-v1.7.3-platform-20261123-v113-release.apk
```

流程与 23 款基本一致，但采集端是 `evs_camera_daemon`（直连 EVS HAL），
由 `EvsCaptureStarter` 复制并启动，不经过 Magisk 模块。

### 不接电脑安装

- [应用管家安装教程](../docs/ON_CAR_INSTALL_APP_MANAGER.md)
- [甲壳虫 ADB 助手教程](../docs/ON_CAR_INSTALL_NO_PC.md)
- [其他豪越 L 部署步骤](../docs/DEPLOY_OTHER_HAOYUE.md)

### 安装后验证

**23 款（AVM 链路）**

```bash
# App 侧：识别结果与采集状态
adb logcat -s CarProfile:V AvmColdStart:V EvsRecordingService:V

# 模块是否装上
adb shell 'cat /data/adb/modules/evcam_avm_hook/module.prop'

# /vendor 里是不是 wrapper（首行 #! 即已生效）
adb shell 'head -c 4 /vendor/bin/ecarx_avm'

# hook socket
adb shell 'cat /proc/net/unix | grep evcam_avm'

# 开机自检日志
adb shell 'cat /data/adb/evcam_avm_boot.log'
```

**24/25 款（EVS 链路）**

```bash
adb logcat -s EvsRawClient:V EvsRecordingService:V
adb shell 'ps -A | grep evs_camera_daemon'
adb shell 'ss -xlnp 2>/dev/null | grep evcam'
```

**录像文件（两者相同）**

```bash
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

因此平台版可以直接在进程内执行命令，不需要本地 ADB 授权。

### 23 款 AVM 模块

模块源码在：

```text
magisk/evcam_avm_hook/
├── customize.sh                    # 安装时校验平台代号
├── service.sh                      # 开机自检 + 一次性安全注入
├── module.prop
└── system/vendor/
    ├── bin/ecarx_avm               # wrapper 脚本（设 LD_PRELOAD 后 exec 原厂）
    ├── bin/ecarx_avm.real          # 原厂二进制副本
    └── lib64/evcam_avm_hook.so     # 采集 hook
```

构建 APK 时，Gradle 任务 `packageAvmModule` 会把整个目录打包成
`assets/avm/evcam_avm_hook_selfheal.zip` 塞进 APK：

```bash
./gradlew :app:packageAvmModule
```

App 启动时会自动比较内置版本与车机已装版本，不一致就自动重装。

hook 的 `.so` 由 NDK 编译，源码在上一层工作区：

```text
../avm_probe/
../avm_probe/avm_hook_points.h     # 含 kSendIntervalMs（采集帧间隔）
```

修改后重新编译：

```bash
./gradlew :app:buildAvmHookSo
```

### EVS daemon（24/25 款）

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

1. 打开 App，等待采集端出画面（状态条显示帧计数在增长）；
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

**23 款**：补盲画面复用 AVM 采集链路的预览帧，不需要额外开摄像头；
转向灯与车速从车机日志读取（车机 VHAL 在此车型拿不到真实信号）。

**24/25 款**：车辆信号来自 VHAL（gRPC），补盲画面走 Camera2。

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

### 23 款 AVM 采集链路（主路径）

```text
开机 / App 启动
  │
  ▼
CarEnvironmentProbe 识别车机
  IHU518* / VF11* / Haoyue*  -> AVM_HOOK
  VX11*                      -> EVS
  其它                       -> UNKNOWN（只读，不动原厂进程）
  │
  ▼
CarProfileStore 探测并缓存实际名字
  进程名   ecarx_avm（17 个候选 + 动态发现）
  包名     ecarx.pdc
  socket   evcam_avm
  │
  ▼
AvmColdStartRecovery 自愈
  ① 模块缺失/版本旧 -> AvmModuleInstaller 自动安装（Java 解压）
  ② overlay 未生效  -> 提示重启车机一次
  ③ 重启原厂 AVM    -> stop/start，wrapper 加载 hook
  ④ 校验原厂健康    -> 失败则强制拉起，保住原车 360
  │
  ▼
原厂 AVM 进程内
  ecarx_avm（wrapper）
    └── LD_PRELOAD=evcam_avm_hook.so
          └── exec /vendor/bin/ecarx_avm.real
                └── hook 镜像环视画面，切四路 1280×800
                      └── @evcam_avm
  │
  ├── EvsRawClient ──→ MainActivity 预览
  │                └──→ 补盲窗 / 桌面卡片 / MJPEG 推流
  │
  └── EvsRecordingService
        └── EvsRecordingManager
              └── 4 × EvsVideoRecorder
                    YUYV → NV12 → MediaCodec H.264 → MP4
```

关键点：**hook 跑在原厂进程内部**，不额外打开摄像头，
所以不会和原车 360 抢资源，原厂 360 / 倒车影像完全不受影响。

### 24/25 款 EVS 采集链路（兼容路径）

```text
EVS HAL（camera: avm）
  原始画面: 5120×800 YUYV
        │
        ▼
evs_camera_daemon（root，/data/local/tmp）
  切四路 1280×800
  @evcam_evs
        │
        └── 同上：预览 / 录制 / 推流
```

### 关键类

| 类 | 作用 |
|---|---|
| `CarEnvironmentProbe` | 按平台代号识别车机（AVM_HOOK / EVS / UNKNOWN），不比对固件号 |
| `CarFirmwareAdapter` | AVM 进程名、socket 名、原厂包名的候选表与动态发现 |
| `CarProfileStore` | 探测一次并持久化；hook 没起时下次启动补探 |
| `AvmModuleInstaller` | 用 Java 解压内置模块并写入 `/data/adb/modules`，失败可回滚 |
| `AvmColdStartRecovery` | 采集端自愈：装模块、重启 AVM、校验原厂健康 |
| `EvsCaptureStarter` | root 三级回退（shell → su → 本地 ADB），EVS daemon 管理 |
| `EvsRawClient` | 连接 `@evcam_avm` / `@evcam_evs`，解析 40 字节头 + YUYV 帧 |
| `EvsRecordingService` | 前台服务 + WakeLock + 看门狗，持有录制生命周期 |
| `EvsRecordingManager` | 四路机位映射、分段切换、存储清理 |
| `EvsVideoRecorder` | 单路 YUYV → NV12 → H.264 → MP4 |
| `AvmForegroundMonitor` | 检测 360/倒车前台状态，触发暂停与恢复 |
| `MjpegStreamManager` | 两条链路共用的推流管理（AVM 链路走 `startFromEvs()`） |
| `MjpegFraming` | MJPEG multipart 分帧（纯逻辑，可独立测试） |
| `BlindSpotService` | 补盲浮层、转向灯/车门联动 |
| `RemoteCommandDispatcher` | 钉钉 / Telegram / 飞书统一命令分发 |
| `StorageCleanupManager` | 整段清理、空间保护 |
| `MainActivity` | UI、预览、菜单与权限 |

### 目录结构

```text
EVCam/                                  # 本仓库（Android 工程根目录）
├── app/
│   ├── src/main/java/com/kooo/evcam/
│   │   ├── Car*.java                   # 平台识别与名字适配
│   │   ├── AvmModuleInstaller.java     # 模块自动安装
│   │   ├── AvmColdStartRecovery.java   # 采集端自愈
│   │   ├── camera/                     # Camera2 封装与双编码管线
│   │   ├── dingtalk/ telegram/ feishu/ remote/ heartbeat/
│   │   ├── playback/ recording/ service/ config/
│   │   ├── stream/ transfer/ panoramic/
│   │   └── Evs*.java                   # 采集、录制、服务
│   ├── src/main/assets/evs_hook/       # EVS daemon 与旧 hook 兜底
│   └── src/platform/                   # 平台签名 Manifest
├── magisk/evcam_avm_hook/              # 23 款 AVM 注入模块源码
│   ├── customize.sh                    # 安装时平台校验
│   ├── service.sh                      # 开机自检与一次性注入
│   ├── module.prop
│   └── system/vendor/                  # wrapper / 原厂二进制 / hook 库
├── keystore/                           # release.jks / platform.jks
├── assets/                             # logo、赞赏码
└── README.md
```

工作区上一层还有：

```text
../docs/         项目文档与安装教程
../avm_probe/    原生采集端源码（EVS daemon + AVM hook 编译脚本）
../tools/        部署、签名工具
```

### 稳定性设计

- **前台服务**：录制不依赖 Activity；
- **看门狗**：每 6 秒检查，15 秒无帧或采集端退出则重启，30 秒冷却；
- **360 避让**：AVM 链路靠 hook 共存，EVS 链路每 200ms 检查前台状态；
- **原厂健康校验**：每次重启 AVM 后确认进程仍在，失败立即拉起，绝不让原车 360 失效；
- **只录制模式**：后台服务不转 Bitmap，降低 CPU 和 GC；
- **存储清理**：换段时清理，保护最新段和 60 秒内仍在写的文件。

### 安全边界

| 识别结果 | 允许的操作 |
|---|---|
| `AVM_HOOK` | 安装模块、重启原厂 AVM、注入 hook |
| `EVS` | 只用 EVS daemon，不动 AVM |
| `UNKNOWN` | **只读**：不装模块、不重启任何原厂进程 |

## 🔍 调试

```bash
# 23 款：平台识别与采集自愈
adb logcat -v time -s CarProfile:V CarEnvironmentProbe:V \
  AvmColdStart:V AvmModuleInstaller:V EvsRecordingService:V

# 23 款：模块与 hook 状态
adb shell 'cat /data/adb/modules/evcam_avm_hook/module.prop'
adb shell 'head -c 4 /vendor/bin/ecarx_avm'          # 期望 "#!/s"
adb shell 'pidof ecarx_avm ecarx_avm.real'
adb shell 'cat /proc/net/unix | grep evcam_avm'
adb shell 'cat /data/adb/evcam_avm_boot.log'

# 24/25 款：EVS daemon
adb logcat -v time -s EvsRawClient:V EvsCaptureStarter:V \
  EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V
adb shell 'ps -A | grep evs_camera_daemon'
adb shell 'tail -n 100 /data/local/tmp/evs_camera_daemon.log'

# Camera2 诊断（内部兜底路径）
adb logcat -v time -s CameraService:V MultiCameraManager:D SingleCamera:D
```

App 内入口：

- 菜单 → 系统 → **摄像头诊断**（含「采集链路自检」逐项结果）
- 菜单 → 系统 → **原始四路测试**
- 菜单 → 系统 → **软件设置** → 保存日志 / 一键上传

## ❓ 常见问题

### 1. 弹窗提示「AVM 采集端没有启动」

先看弹窗里的**采集链路自检**，它会逐项列出卡在哪：

| 自检项 | 正常值 | 异常处理 |
|---|---|---|
| 身份 | `uid=2000（平台版 shell）` | 若显示「普通 App」，说明装的是 standard 版或签名未生效 |
| root | `direct shell (platform)` | 若显示 `local adb unauthorized`，见下面第 2 条 |
| 模块 | `v5-self-heal` | 若「未安装」，App 会自动装，随后提示重启 |
| hook 注入 | `已加载` | 若「未加载」，说明原厂进程不是 wrapper 启动，需重启 AVM |
| 采集 socket | `已监听` | 未监听且上面都正常时，重启车机 |

### 2. 提示「本地 ADB 未授权」

说明 App 拿不到 root。按优先级处理：

1. **改用 platform 版**（需要先卸载 standard 版）；platform 版进程本身就是 shell uid，
   可以直接执行命令，不依赖 ADB；
2. 或者打开车机「开发者选项 → USB 调试」，重新做一次 ADB 授权。

### 3. 提示「需要重启车机一次」

这是正常的。Magisk 只在下一次开机把模块挂到 `/vendor`，
重启后再次打开 EVCam 即可，不需要任何手动操作。

### 4. 提示「AVM 采集模块未生效」

`/vendor/bin/ecarx_avm` 还是原厂 ELF 而不是 wrapper 脚本。检查：

```bash
adb shell 'ls -l /data/adb/modules/evcam_avm_hook'
adb shell 'cat /data/adb/modules/evcam_avm_hook/module.prop'
adb shell 'head -c 4 /vendor/bin/ecarx_avm'
```

如果模块目录存在但 `/vendor` 没变，重启车机一次。

### 5. 更换固件版本 / 刷了其它批次的包之后

不需要重新配置。重新打开 EVCam 会自动识别新固件并按平台代号匹配，
模块版本不一致时也会自动更新。

### 6. 360 / 倒车时录制暂停或卡死

- **23 款**：hook 在原厂进程内部，不额外打开摄像头，理论上不会冲突；
  如果出现异常，看 `AvmForegroundMonitor` 与 `EvsRecordingService: AVM` 日志；
- **24/25 款**：EVS daemon 与原生 360 共用 `avm` 摄像头，同时打开会冲突。
  EVCam 会在 360 前台时暂停，退出约 4 秒后恢复。

若原车 360 已经卡住，重启车机即可恢复原生状态。

### 7. 录像文件为 0 字节或录制失败

- 确认采集端已出画面；
- 检查存储权限和剩余空间；
- 查看 `EvsVideoRecorder` / `MediaCodec` 日志；
- 采集端断流期间可能产生空段，看门狗恢复后会重新开始。

### 8. 回放看不到视频 / 显示「无图片」

- 录制中的 `.mp4.tmp` 不会出现在回放列表；
- v106 起拍照按 `front/back/left/right` 命名，v107 已跳过空组；
- 旧版 `_evs.jpg` 不再参与分组。

### 9. 文件太大或车机温度高

v113 默认「清晰」画质：4Mbps/路、10fps、5 分钟分段、10GB 上限，四路约 7.2GB/小时。

| 画质 | 码率 | 估算大小 |
|---|---|---|
| 标准（省空间） | 2Mbps/路 | 约 3.6GB/小时 |
| 清晰（默认） | 4Mbps/路 | 约 7.2GB/小时 |
| 证据（最高） | 6Mbps/路 | 约 10.8GB/小时 |

> 微信转发会二次压缩视频。证据视频请直接从 `/sdcard/DCIM/EVCam_Video/`
> 拷贝原始 MP4，不要只保留微信转发后的版本。

### 10. platform / standard 互相安装失败

两者签名和 uid 不同，必须先卸载旧版。卸载会清除 App 数据和 ADB key，
但不会删除 `/sdcard/DCIM` 中的录像，也不会删除已安装的 Magisk 模块。

### 11. 后台一段时间后停止录制

- 确认通知栏有「EVCam 录制中」；
- 关闭电池优化，允许自启动；
- 开启无障碍保活服务；
- 开启「防止休眠」；
- 平台版通常比普通版更稳定。

### 12. 远程机器人无响应

- 重新保存 Client ID / Token / App Secret；
- 确认车机联网；
- Telegram 检查允许的 Chat ID；
- 飞书检查事件订阅和用户 ID；
- 查看 Logcat 中的 WebSocket / HTTP 错误。

## 🗺️ 路线图

- [x] 四路环视预览与录制
- [x] 后台录制、开机自启、看门狗
- [x] 360 / 倒车避让
- [x] 四路拍照与回放修复
- [x] 平台签名零命令安装
- [x] 三平台远程监看与心跳推图
- [x] 23 款 AVM hook 采集链路
- [x] 跨固件号/机型自动识别
- [x] APK 内置模块自动安装
- [x] AVM 链路 MJPEG 推流
- [ ] 24 小时长跑、温度与内存验证
- [ ] 补盲画面全部迁移到 AVM 链路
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
