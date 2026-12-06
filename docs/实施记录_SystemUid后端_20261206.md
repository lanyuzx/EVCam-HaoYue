# System UID 特权后端实施记录

> 日期：2026-12-06
> 目标：按方案 2 使用 `android.uid.system`，减少对本地 ADB/银河小助手的依赖
> 结果：已构建并装车，`userId=1000`；daemon 可纯 system uid 启动，hook 引擎仍回退本地 ADB

---

## 1. 新增内容

- 新增 product flavor：`system`
  - 与 `platform` 共用平台签名
  - Manifest：`app/src/system/AndroidManifest.xml`
  - `android:sharedUserId="android.uid.system"`
- APK：`app/build/outputs/apk/system/release/app-system-release.apk`
- 代码调整：
  - `AppConfig.isHookShareSupported()` 支持 `system` flavor
  - `EvsCaptureStarter` 增加 `canRunAsSystem()`、`getRuntimeDir()`
  - `EvsCaptureStarter.runRootCommand()` 对 system uid 直接执行 shell
  - system uid 的运行时目录改为 `/data/system/evcam`（system_app 可写、可执行）
  - daemon/hook 脚本改为使用 `$T = /data/system/evcam`
  - `AdbLocalShell.kickAdbd()` 允许 uid 1000 自启 adbd
  - `EvsHookShareController` 在 system uid hook 失败时自动改用本地 ADB

---

## 2. 装车结果

安装后：

```text
dumpsys package com.kooo.evcam | grep userId
userId=1000
```

说明 system uid 生效。

启动日志：

```text
direct su available=false ... su: can't execute: Permission denied
starting capture via system uid (force=false)
capture start output (force=false): DAEMON_OK
```

说明 **EVS daemon 已经可以不经过 ADB，直接以 system uid 启动**。

hook 日志：

```text
system uid hook failed, retry via local adb
AdbLocalShell: adb command done: HOOK_STOPPED
AdbLocalShell: adb command done: HOOK_STARTED
EvsHookShare: hook share started
EvsRecordingService: hook share ready
```

说明 **system uid 直接启动 hooked evsrenderengine 失败，自动回退本地 ADB 后成功**。

360 模拟验证：

```text
通知栏：360 全景录制中（原厂画面）
```

退出后恢复：

```text
通知栏：四路录制中，存储满后自动覆盖
```

---

## 3. 为什么 hook 仍需要 ADB

system uid 能写 `/data/system/evcam`、能启动 EVS daemon，但 `evsrenderengine` 启动时：

```text
eglCreateWindowSurface() failed: EGL_BAD_ALLOC
```

system_app 域没有 root/graphics 权限，无法创建原厂渲染窗口。因此：

- daemon 路径：**system uid 可以完全不走 ADB**
- hooked engine 路径：**仍需要 root/本地 ADB**
- 当前实现：system uid 先试，失败后自动回退本地 ADB，保证功能可用

---

## 4. 数据迁移

安装 system uid 前已备份并恢复：

```text
/sdcard/evcam_data_20261206_123018.tar
/sdcard/evcam_trial_20261206_123018
/sdcard/evcam_license_20261206_123018
```

恢复后：

```text
/data/data/com.kooo.evcam -> system system
shared_prefs/license.xml、trial.xml、app_config.xml 保留
```

授权/试用状态正常。

---

## 5. 当前结论

| 能力 | 状态 |
|---|---|
| 独立 APK / 桌面入口 | 已实现 |
| system uid（1000） | 已实现并装车 |
| daemon 不依赖 ADB | 已实现 |
| hook 引擎不依赖 ADB | **未实现**，EGL_BAD_ALLOC |
| hook 功能可用 | 已实现（system uid 失败后回退本地 ADB） |
| 不依赖银河小助手手动开 ADB | 依赖 `kickAdbd()`，待重启验证 |

**方案 2 单独不能完全去掉 ADB。**
要彻底去掉 hook 对 ADB 的依赖，需要：

1. root helper（常驻 socket/守护进程），或
2. 自定义 init service（开机以 root 启动 helper），或
3. 修改系统镜像/预装系统应用。

---

## 6. 回退

平台 shell uid 版本仍保留：

```text
app/build/outputs/apk/platform/release/app-platform-release.apk
```

如需回退：

1. 备份 `/data/data/com.kooo.evcam`
2. 卸载 system 版
3. 安装 platform 版
4. 恢复数据并 chown 2000:2000
