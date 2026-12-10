# 环境、构建、发布

> 双机环境：**Windows 主力机（当前工作区）** + macOS 历史机。两仓同源，构建互不影响。
> 本机实测：2026-12-09（v164 测试包 / v163 线上包）。换机器时按本文件逐项对照，可避免重复踩坑。

## 0. 仓库位置

- 当前工作区（Windows）：`D:\HaoYue\EVCam-HaoYue`（分支 `feature/avm-hook-share`）。
- macOS 历史机：`/Users/lanlan/Desktop/GREEY/EVCam/EVCam/EVCam`。
- **注意**：`/Users/lanlan/Desktop/GREEY_HAOYUE/EVCam` 是同名空壳目录（只有 `.idea`，无源码），**不是本项目**，勿混淆。
- 换机器一律用 `git rev-parse --show-toplevel` 确认根目录，不要照抄历史路径。

## 1. 工具链版本

| 组件 | 版本/路径 | 说明 |
|---|---|---|
| Gradle | 9.1.0（wrapper 自带，`distributionSha256Sum` 已固定） | AGP 9.0.0 要求 Gradle 9.1+ |
| AGP | 9.0.0 | `gradle/libs.versions.toml` |
| compileSdk / targetSdk | 36 / 36 | 需要 `platforms/android-36` |
| minSdk | 28 | |
| build-tools | 36.0.0 | AGP 默认 |
| NDK | 28.2.13676358 | `app/build.gradle.kts` 的 `ndkVersion` |
| Java 语言级别 | 11（source/target） | 可用 lambda/default 方法，不用 Kotlin |
| 构建 JDK | 17+（17/21/25 均可） | Gradle 运行 JDK，与 Java 语言级别是两件事 |

### Windows 机（当前主力）

| 组件 | 版本/路径 | 说明 |
|---|---|---|
| Android Studio | 以实际安装路径为准（曾用 `D:\GREEY\Android Studio`） | 配置目录在 `%LOCALAPPDATA%\Google\AndroidStudio*` |
| JetBrains Runtime | `<Android Studio 安装目录>\jbr` | 项目用它作为 Gradle JDK |
| Android SDK | `%LOCALAPPDATA%\Android\Sdk`（换机后以实际为准） | 必须写进 `local.properties` |
| git | 通常在 PATH | 不在时用 `C:\Program Files\Git\cmd\git.exe` |

### macOS 机（历史）

| 组件 | 版本/路径 | 说明 |
|---|---|---|
| Android Studio | `/Applications/Android Studio.app` | 内置 JetBrains Runtime |
| JetBrains Runtime | `/Applications/Android Studio.app/Contents/jbr/Contents/Home` | 构建时以 `JAVA_HOME` 指给它 |
| Android SDK | `~/Library/Android/sdk`（build-tools 已有 36.0.0 / 36.1.0） | 写进 `local.properties` 的 `sdk.dir` |

## 2. 各机必须满足的事

### Windows 机

1. **`local.properties` 存在**（被 `.gitignore` 忽略，每台机器各自维护）：
   ```properties
   sdk.dir=C\:\\Users\\<用户名>\\AppData\\Local\\Android\\Sdk
   ```
   注意 Windows 路径的冒号和反斜杠都要转义；Android Studio 同步时会自动生成。
2. **执行 `gradlew.bat` 前确认 `JAVA_HOME`**（AS 终端通常已设置）：
   ```powershell
   $env:JAVA_HOME="<Android Studio 安装目录>\jbr"
   $env:PATH="$env:JAVA_HOME\bin;$env:PATH"
   ```
3. **命令行参数只用英文**；中文只放代码注释/文档。

### macOS 机

1. **`local.properties` 存在**：
   ```properties
   sdk.dir=/Users/lanlan/Library/Android/sdk
   ```
2. **构建时设置 `JAVA_HOME`**（没有全局 JAVA_HOME 时）：
   ```bash
   JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleStandardRelease
   ```
3. 终端命令参数可直接用中文，commit 信息直接写 `[修复] 中文描述` 没问题。

## 3. SDK 修复流程（Windows 机已踩过）

症状：`platforms\android-XX`、`build-tools\XX`、`platform-tools` 等目录**只有 `.installer\.installData`**，没有
`android.jar` / `aapt2.exe` / `adb.exe`。这是下载中断留下的空壳，AS 会一直提示"安装 SDK"。

修复步骤（网络可用时 10 分钟）：

```powershell
$s="$env:LOCALAPPDATA\Android\Sdk"
# 1. 下载 cmdline-tools（154MB，容易断，用 curl 断点续传）
curl.exe -L --fail --retry 10 --retry-all-errors -C - -o "$env:TEMP\cmdline-tools.zip" `
  https://dl.google.com/android/repository/commandlinetools-win-16111833_latest.zip
# 2. 解压到 $s\cmdline-tools\latest（zip 内层目录就是 cmdline-tools）
# 3. 删除损坏空壳目录（只有 .installer 的）
# 4. 用 package file 安装，避免 PowerShell 把 "platforms;android-36" 按分号拆开
@("platforms;android-36","build-tools;36.0.0","platform-tools") | Set-Content pkgs.txt -Encoding ascii
$env:JAVA_HOME="<Android Studio 安装目录>\jbr"
& "$s\cmdline-tools\latest\bin\sdkmanager.bat" --install --package-file=pkgs.txt
```

验证：`platforms\android-36\android.jar`、`build-tools\36.0.0\aapt2.exe`、`platform-tools\adb.exe` 都存在。

## 4. 构建

```bash
# macOS
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleDebug   # debug，会同时产出各 flavor
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleStandardRelease   # 普通签名 release
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assemblePlatformRelease   # 平台签名（uid=2000）
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleSystemRelease     # 平台签名（uid=1000）

# Windows
gradlew.bat assembleDebug
gradlew.bat :app:assembleStandardRelease
gradlew.bat :app:assemblePlatformRelease
gradlew.bat :app:assembleSystemRelease
```

| 变体 | 输出路径 | 签名 |
|---|---|---|
| debug | `app/build/outputs/apk/{standard,platform,system}/debug/app-*-debug.apk` | 调试签名 |
| standard | `app/build/outputs/apk/standard/release/app-standard-release.apk` | `~/.evcam-private/release.jks`（`standard.*` 见 `build.properties`） |
| platform | `app/build/outputs/apk/platform/release/app-platform-release.apk` | `~/.evcam-private/platform.jks`（`platform.*`） |
| system | `app/build/outputs/apk/system/release/app-system-release.apk` | 同 `platform.jks`，Manifest 覆盖 `android.uid.system` |

- 签名材料统一从 `~/.evcam-private` 读取（可用 `EVCAM_PRIVATE_DIR` 覆盖）：`release.jks` / `platform.jks` / `build.properties`。
  **不在仓库内**，仓库里也没有 `keystore/` 目录。
- `platform` / `system` flavor **只有 `platform.jks` + `build.properties` 齐全时才注册**（`build.gradle.kts` 的 `hasPlatformKey`）；`standard` 同理依赖 `hasReleaseKey`。
- `platform`：`sharedUserId=android.uid.shell`（uid=2000）；`system`：`android.uid.system`（uid=1000）。
  两者 **uid 不同（签名相同，都用 `platform.jks`）**，**不能互相覆盖安装**；切换必须先卸载（数据会丢，先备份）。
- `su` 是否可用是**运行时探测**（`EvsCaptureStarter.canExecuteSu()`），不要假设 platform/system 一定能 `su`。
- 平台签名生成：`tools/make_platform_keystore.sh <AOSP keys 目录>`（需要 `platform.pk8` + `platform.x509.pem`）。

首次构建约 8 分钟（下载 AGP + 全部依赖）；之后增量 1–2 分钟。

## 5. 发布流程（注意：`release.bat` 已与现状不符）

`release.bat` 当前做的是：`gradlew assembleRelease` → 取 `app/build/outputs/apk/release/app-release.apk`
→ 改名 → 打 tag → `gh release create`。

**但它已经跑不通**，原因有三：

1. 项目现在有 `standard` / `platform` / `system` 三个 flavor，没有默认 `release` 变体，`assembleRelease` 不会产出 `app-release.apk`；
2. APK 实际路径已变成 `apk/standard/release/...`、`apk/platform/release/...` 或 `apk/system/release/...`；
3. 脚本里提示的发布地址仍是旧仓库 `suyunkai/EVCam`；`gh release` 本身未指定仓库，会按当前 `origin` 走。

在脚本修好之前，用「手动发布清单」（任一台机器执行）：

```bash
# 0. 确认版本：versionName 换新时间戳；正式发布时 versionCode +1（当前 164，线上 v163 / 1.7.3）
# 1. 构建 release（按目标机型选 platform 或 system）
#    Windows
gradlew.bat :app:assemblePlatformRelease
#    macOS
./gradlew :app:assemblePlatformRelease
# 2. 按既有命名规范改名（README 中的实际文件名）
#    EVCam-evsrec-v<versionName>-platform-<日期>-v<versionCode>-release.apk
#    EVCam-evsrec-v<versionName>-<日期>-v<versionCode>-release.apk        （standard）
# 3. tag + 推送
git tag -a "v<versionName>" -m "Release v<versionName>"
git push origin "v<versionName>"
# 4. 在远端建 Release 并上传 APK；docs/ 更新文案与哈希同步提交
```

> 应用内更新走 GitHub Releases 的签名 manifest，流程见 `docs/github-updates.md`；`tools/make_update_manifest.py` 生成清单。

## 6. 网络坑

| 现象 | 原因 | 对策 |
|---|---|---|
| 下载 SDK/Gradle 组件在几十 MB 处中断 | 长连接被重置 | `curl -C -` 断点续传，Gradle 自身会重试小文件 |
| AS 里 Gradle 同步超时，但浏览器能开网页 | AS 配了 PAC 代理 | AS 设置里改为 No proxy 或手动 HTTP 代理 |
| 依赖解析失败 | 仓库只声明了 `google()` + `mavenCentral()`，且 `FAIL_ON_PROJECT_REPOS` | 新增依赖前确认在 Maven Central / Google Maven 可查；不要往 `allprojects` 塞仓库 |

已确认 Maven Central 可解析的私有依赖：`com.tananaev:adblib:1.3`、`com.dingtalk.open:app-stream-client:1.3.12`。

## 7. 本地文件（不在 git 内）

| 文件 | 说明 |
|---|---|
| `local.properties` | SDK 路径（每台机器各自维护，不互相拷贝） |
| `~/.evcam-private/release.jks` | standard 签名；密码/别名在 `build.properties` 的 `standard.*` |
| `~/.evcam-private/platform.jks` | platform/system 签名；密码/别名在 `build.properties` 的 `platform.*` |
| `~/.evcam-private/build.properties` | 签名口令与 `license.secret`（缺失时标准版无签名、平台变体不注册） |
| `app/src/platform/AndroidManifest.xml` | platform 覆盖（sharedUserId，随 git 管理） |
| `app/src/system/AndroidManifest.xml` | system 覆盖（sharedUserId，随 git 管理） |
| `app/build/`、`.gradle/` | 构建产物与缓存，已忽略 |

## 8. 构建后自检

```bash
# 列出 APK 内的 native 库，确认只有预期的 .so（Windows 把 grep 换成 findstr）
unzip -l app/build/outputs/apk/standard/release/app-standard-release.apk | grep "\.so"

# 平台版必须带 sharedUserId（aapt2 查看）
# macOS：
~/Library/Android/sdk/build-tools/36.0.0/aapt2 dump xmltree --file AndroidManifest.xml \
  app/build/outputs/apk/platform/release/app-platform-release.apk | grep sharedUserId
# Windows：
"%LOCALAPPDATA%\Android\Sdk\build-tools\36.0.0\aapt2.exe" dump xmltree --file AndroidManifest.xml \
  app/build/outputs/apk/platform/release/app-platform-release.apk | findstr sharedUserId
```