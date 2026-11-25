# 环境、构建、发布

> 本机实测：2026-11-25。换机器时按本文件逐项对照，可避免重复踩坑。

## 1. 工具链版本

| 组件 | 版本/路径 | 说明 |
|---|---|---|
| Android Studio | 2026.2.2（`D:\GREEY\Android Studio`） | 配置目录 `%LOCALAPPDATA%\Google\AndroidStudio2026.2.2` |
| JetBrains Runtime | 25.0.4（`D:\GREEY\Android Studio\jbr`） | 项目用它作为 Gradle JDK |
| Gradle | 9.1.0（wrapper 自带，`distributionSha256Sum` 已固定） | AGP 9.0.0 要求 Gradle 9.1+ |
| AGP | 9.0.0 | `gradle/libs.versions.toml` |
| Android SDK | `C:\Users\ZQ\AppData\Local\Android\Sdk` | 必须写进 `local.properties` |
| compileSdk / targetSdk | 36 / 36 | 需要 `platforms\android-36` |
| minSdk | 28 | |
| build-tools | 36.0.0 | AGP 默认 |
| Java 语言级别 | 11（source/target） | 可用 lambda/default 方法，不用 Kotlin |

## 2. 本机必须满足的三件事

1. **`local.properties` 存在**（被 `.gitignore` 忽略，每台机器不同）：
   ```properties
   sdk.dir=C\:\\Users\\ZQ\\AppData\\Local\\Android\\Sdk
   ```
   注意 Windows 路径的冒号和反斜杠都要转义。
2. **执行 `gradlew.bat` 前设置 `JAVA_HOME`**（本机没有全局 JDK，也没有 `JAVA_HOME`/`ANDROID_HOME` 环境变量）：
   ```powershell
   $env:JAVA_HOME="D:\GREEY\Android Studio\jbr"
   $env:PATH="$env:JAVA_HOME\bin;$env:PATH"
   ```
3. **git 不在 PATH**：用完整路径 `C:\Program Files\Git\cmd\git.exe`，或用 Android Studio 内置终端。

## 3. SDK 修复流程（已踩过）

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
$env:JAVA_HOME="D:\GREEY\Android Studio\jbr"
& "$s\cmdline-tools\latest\bin\sdkmanager.bat" --install --package_file=pkgs.txt
```

验证：`platforms\android-36\android.jar`、`build-tools\36.0.0\aapt2.exe`、`platform-tools\adb.exe` 都存在。

## 4. 构建

```bash
gradlew.bat assembleDebug                  # debug，会同时产出两个 flavor
gradlew.bat :app:assembleStandardRelease   # 普通签名 release
gradlew.bat :app:assemblePlatformRelease    # 平台签名 release（需 keystore/platform.jks）
```

| 变体 | 输出路径 | 签名 |
|---|---|---|
| debug | `app/build/outputs/apk/{standard,platform}/debug/app-*-debug.apk` | 调试签名 |
| standard | `app/build/outputs/apk/standard/release/app-standard-release.apk` | `keystore/release.jks`（alias `apkeasytool`） |
| platform | `app/build/outputs/apk/platform/release/app-platform-release.apk` | `keystore/platform.jks`（alias `platform`） |

- `platform` flavor **只有在 `keystore/platform.jks` 存在时才注册**（`build.gradle.kts` 里 `hasPlatformKey` 判断）。
- 两个 flavor 签名与 uid 不同，**不能互相覆盖安装**，切换必须先卸载。
- platform 版 Manifest 追加 `android:sharedUserId="android.uid.shell"`，因此 uid=2000、可直接 `su`。
- 平台签名生成：`tools/make_platform_keystore.sh <AOSP keys 目录>`（需要 `platform.pk8` + `platform.x509.pem`）。

首次构建约 8 分钟（下载 AGP + 全部依赖）；之后增量 1–2 分钟。

## 5. 发布流程（注意：`release.bat` 已与现状不符）

`release.bat` 当前做的是：`gradlew assembleRelease` → 取 `app/build/outputs/apk/release/app-release.apk`
→ 改名为 `EVCam-v<versionName>-release.apk` → 打 tag `v<versionName>` → `gh release create`。

**但它已经跑不通**，原因有三：

1. 项目现在只有 `standard` / `platform` 两个 flavor，没有默认 `release` 变体，
   `assembleRelease` 不会产出 `app-release.apk`；
2. APK 实际路径已变成 `apk/standard/release/...` 或 `apk/platform/release/...`；
3. 脚本里 `gh release` 指向 GitHub（`suyunkai/EVCam`），而当前 `origin` 是 Gitee。

在脚本修好之前，用「手动发布清单」：

```bash
# 0. 确认版本：versionName 去掉 -test-，versionCode +1
# 1. 构建两个 release
gradlew.bat :app:assembleStandardRelease :app:assemblePlatformRelease
# 2. 按既有命名规范改名（README 中的实际文件名）
#    EVCam-evsrec-v1.7.3-platform-20261123-v113-release.apk
#    EVCam-evsrec-v1.7.3-20261123-v113-release.apk        （standard）
# 3. tag + 推送
git tag -a v1.7.3 -m "Release v1.7.3"
git push origin v1.7.3
# 4. 在 Gitee 建 Release 并上传两个 APK（不要只传一个）
```

修复 `release.bat` 的最小改动（如需）：

| 位置 | 现在 | 改为 |
|---|---|---|
| 第 98 行 | `call gradlew.bat assembleRelease` | `call gradlew.bat :app:assembleStandardRelease :app:assemblePlatformRelease` |
| 第 104 行 | `apk\release\app-release.apk` | `apk\standard\release\app-standard-release.apk` |
| 新增 | — | 复制 platform APK 并分别命名 |
| 第 164/166 行 | `gh release` | 换 Gitee API 或改为手动上传提示 |

## 6. 网络坑

| 现象 | 原因 | 对策 |
|---|---|---|
| 下载 SDK/Gradle 组件在几十 MB 处中断 | `dl.google.com` 长连接被重置 | `curl -C -` 断点续传，Gradle 自身会重试小文件 |
| AS 里 Gradle 同步超时，但浏览器能开网页 | AS 配了 PAC 代理（`proxy.settings.xml: USE_PROXY_PAC=true`），**Gradle 不走 PAC** | AS 设置里改为 No proxy 或手动 HTTP 代理 |
| 依赖解析失败 | 仓库只声明了 `google()` + `mavenCentral()`，且 `FAIL_ON_PROJECT_REPOS` | 新增依赖前确认在 Maven Central / Google Maven 可查；不要往 `allprojects` 塞仓库 |

已确认 Maven Central 可解析的私有依赖：`com.tananaev:adblib:1.3`、`com.dingtalk.open:app-stream-client:1.3.12`。

## 7. 本地文件（不在 git 内）

| 文件 | 说明 |
|---|---|
| `local.properties` | SDK 路径 |
| `keystore/release.jks` | standard 签名（密码写在 `build.gradle.kts`） |
| `keystore/platform.jks` | platform 签名，缺失则不构建 platform 变体 |
| `app/src/platform/AndroidManifest.xml` | platform 覆盖（sharedUserId） |
| `app/build/`、`.gradle/` | 构建产物与缓存，已忽略 |

## 8. 构建后自检

```bash
# APK 是否含四种 ABI 之外的 native 库（项目只有 libvhal_decoder.so）
unzip -l app/build/outputs/apk/standard/release/app-standard-release.apk | grep "\.so"

# 平台版必须带 sharedUserId（aapt2 查看）
"%LOCALAPPDATA%\Android\Sdk\build-tools\36.0.0\aapt2.exe" dump xmltree --file AndroidManifest.xml \
  app/build/outputs/apk/platform/release/app-platform-release.apk | findstr sharedUserId
```
