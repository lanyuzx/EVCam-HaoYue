# 09 · 构建、打包与发布

> 快照：2026-12-09｜权威来源：`app/build.gradle.kts`、`release.bat`、`.opencode/skills/evcam-dev/references/build-and-release.md`

## 1. 环境

| 项 | 要求 |
|---|---|
| JDK | **17+**（`release.bat` 自动找 17/21/25） |
| Android SDK | `compileSdk = 36`，`targetSdk = 36`，`minSdk = 28` |
| NDK | `28.2.13676358`（CMake 原生编码器） |
| ABI | 仅 `arm64-v8a`（车机是 arm64） |
| Gradle | 用仓库 wrapper `./gradlew` |

## 2. 签名与私有配置

构建从 `EVCAM_PRIVATE_DIR`（默认 `~/.evcam-private`）读取：

```properties
# build.properties 之类
release.storeFile / release.storePassword / release.keyAlias / release.keyPassword
platform.storeFile / platform.storePassword / platform.keyAlias / platform.keyPassword
license.secret=<64 位 hex>
```

- `license.secret` 注入 `BuildConfig.LEGACY_LICENSE_SECRET`，必须与 `tools/license/keygen.py` 一致；为空则授权校验不可用。
- 缺 release/platform keystore 时对应 flavor **不参与构建**（`hasSigning` 判定）。

## 3. Flavor

| flavor | sharedUserId | 能力 | 用途 |
|---|---|---|---|
| `standard` | — | 依赖本地 ADB（`127.0.0.1:5555`） | 通用/调试 |
| `platform` | `android.uid.shell` | 直接 `su`/起 daemon，免 ADB 授权 | **推荐装车** |
| `system` | `android.uid.system` | 以 uid 1000 运行，运行时目录 `/data/system/evcam` | 需系统签名，最强 |

- platform/system 必须与车机平台签名一致（test-keys 车机用 AOSP 公共测试签名）。
- 切换 platform ↔ system 需先卸载（sharedUserId 不同），数据会丢，先备份。

## 4. 构建命令

```powershell
# 测试包
.\gradlew.bat :app:assembleStandardDebug
# 或 release 变体
.\gradlew.bat :app:assemblePlatformRelease
.\gradlew.bat :app:assembleSystemRelease
```

产物：

```text
app/build/outputs/apk/standard/release/app-standard-release.apk
app/build/outputs/apk/platform/release/app-platform-release.apk
app/build/outputs/apk/system/release/app-system-release.apk
```

一键发布：`release.bat`（构建 → 打 tag → GitHub Release 上传 APK）。脚本只做发布，**不会替你提交代码**。

## 5. 版本号规则

| 场景 | versionCode | versionName |
|---|---|---|
| 测试包 | 不变或临时 +1 | `1.7.3-test-MMddHHmm` |
| 正式发布 | +1 | `1.7.3` |

当前：`versionCode = 164`，`versionName = "1.7.3-test-12082150"`（v164 测试包，待 5 次冷启动验证）。

发版必须同步：

1. `app/build.gradle.kts`；
2. `docs/更新文案_vXXX.md`；
3. 知识库 `README.md` / `01-product.md` 的版本快照；
4. `release.bat` 的 tag/说明。

## 6. 安装

```powershell
adb install -r app-platform-release.apk
# sharedUserId 变化时必须先卸载
adb uninstall com.kooo.evcam
adb install app-system-release.apk
```

装后核对：

```powershell
adb shell dumpsys package com.kooo.evcam | findstr userId
adb shell ps -A | findstr evs_camera_daemon
adb shell getprop init.svc.evsrenderengine
adb shell getprop init.svc.evsapp
```

## 7. 常见失败

| 现象 | 原因 | 处理 |
|---|---|---|
| 构建报缺少 keystore | 私有目录未配 | 配 `EVCAM_PRIVATE_DIR` 或跳过该 flavor |
| `Invalid legacy license key` | `license.secret` 非 64 位 hex | 修正 |
| `INSTALL_FAILED_SHARED_USER_INCOMPATIBLE` | 签名不匹配 | 用同平台签名；先卸载 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名/uid 变化 | 卸载重装（备份数据） |
| NDK/CMake 失败 | NDK 版本不对 | 装 `28.2.13676358` |
| 装后无画面 | 未 root/ADB 未授权 | 换 platform/system 版，或先跑权限助手 |
| 开机不启动 | 电池优化/自启未开 | 设置页引导 + 白名单 |

## 8. 发布检查清单

- [ ] 实车验证通过（至少冷启动 5 次、360 避让、停录保留预览）
- [ ] `versionCode` 已 +1，`versionName` 去掉 `-test`
- [ ] 更新文案已写（功能/限制/已知问题）
- [ ] APK SHA-256 记录到更新文案
- [ ] 未提交 `build/`、`local.properties`、个人 keystore
- [ ] 知识库版本快照已更新