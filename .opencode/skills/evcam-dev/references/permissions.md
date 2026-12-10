# 权限与保活

> 车机是 Android 11 + userdebug，权限模型比手机更复杂：一部分靠运行时申请，
> 一部分靠 ADB/root 授予，一部分靠平台签名天然获得。

## 1. 权限矩阵

### 1.1 运行时权限（`MainActivity.getRequiredPermissions()`）

| 权限 | 用途 | Android 版本差异 |
|---|---|---|
| `CAMERA` | 补盲/兜底 Camera2 | 全版本 |
| `RECORD_AUDIO` | 预留（EVS 链路无音频） | 全版本 |
| `POST_NOTIFICATIONS` | 前台服务通知 | 13+ |
| `READ/WRITE_EXTERNAL_STORAGE` | 公共目录写入 | ≤32（Manifest 已加 `maxSdkVersion=32`） |

### 1.2 特殊权限（需跳系统设置或 ADB）

| 权限 | 用途 | 获取方式 |
|---|---|---|
| `MANAGE_EXTERNAL_STORAGE` | 访问 U 盘公共目录 | 跳「所有文件访问」设置页 |
| `SYSTEM_ALERT_WINDOW` | 悬浮窗/补盲浮层 | 跳「显示在其他应用上层」 |
| 无障碍服务 | 识别 360 窗口 + 保活 | 跳无障碍设置（`KeepAliveAccessibilityService`） |
| 电池优化白名单 | 防休眠/防杀 | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` |
| `PACKAGE_USAGE_STATS` | UsageStats 检测 360 | 跳「使用情况访问」 |
| `REAL_GET_TASKS` | 顶层 Activity 检测 | **平台签名/shell 身份才有效** |
| `READ_LOGS` | `LogcatSignalObserver` 读转向灯关键字 | 平台签名或 ADB 授予 |
| `BLUETOOTH_CONNECT` | 蓝牙状态触发保活 | 12+ 运行时 |

入口统一在 `PermissionSettingsFragment`（按钮 id 即清单）：

```
btn_camera_permission / btn_microphone_permission / btn_storage_permission
btn_notification_permission / btn_all_files_permission / btn_overlay_permission
btn_accessibility_permission / btn_battery_permission / btn_usage_stats_permission
btn_adb_grant_all / btn_system_whitelist / btn_restore_whitelist
```

## 2. ADB 一键授权（`AdbPermissionHelper`）

不用电脑，App 自己通过 TCP 连本机 `127.0.0.1:5555` 的 adbd，走完整 ADB 协议（CNXN/AUTH/OPEN）。
前提：adbd 已监听 5555，且 App 的 `adbkey.pub` 已被 `adb_keys` 接受。

```java
new AdbPermissionHelper(ctx).grantAllPermissions(callback);   // pm grant / appops / settings
helper.executeScriptFile(path, callback);                     // 跑 root 脚本
helper.installApk(apkPath, callback);                         // 自升级
```

首次授权的落地方式：`EvsSetupHelper.writeSetupScript()` 生成 `/sdcard/evcam_setup.sh`，
车主执行 `su 0 sh /sdcard/evcam_setup.sh`，脚本会：检查安装 → 补存储权限 → 启动一次 App 生成 key
→ 追加到 `/data/misc/adb/adb_keys` → 打开 5555 → 提示重启。

## 3. platform / system vs standard

| | platform | system | standard |
|---|---|---|---|
| uid | 2000（shell） | 1000（system） | 普通 App uid |
| `su` | 运行时探测，可用则直接执行 | 运行时探测；不可用时走 `canRunAsSystem()` 直接 exec | 需本地 ADB 代执行 |
| Camera2/任务栈等受限 API | 可读 | 可读 | 多数被拒 |
| 360 检测 | 4 种手段全可用 | 4 种手段全可用 | 主要靠无障碍 + UsageStats |
| 安装 | 车机须为同款平台签名（test-keys） | 同左 | 任意 root 车机 |
| 覆盖安装 | 三者互斥，必须先卸载 | 同左 | 同左 |

代码里的判定：`isEvsMode()` 判 `Process.myUid() == 2000`；特权执行走 `canExecuteSu() || canRunAsSystem()`（`canRunAsSystem()` 判 uid==1000），system 版运行时目录为 `/data/system/evcam`。

## 4. 保活四层

| 层 | 组件 | 触发 | 动作 |
|---|---|---|---|
| 1 | `KeepAliveProvider`（`initOrder=2147483647`） | 进程启动最早阶段 | 拉 `CameraForegroundService`、注册 TIME_TICK |
| 2 | `KeepAliveReceiver`（静态注册 20+ 广播） | 屏幕/电源/蓝牙/USB/网络/时间/安装包 | 任一动静即 `ensureServicesRunning()` |
| 3 | `KeepAliveAccessibilityService` | 用户开启 | 保活 + 只读窗口包名交付 `AvmForegroundMonitor` |
| 4 | `KeepAliveWorker` | WorkManager 每 15 分钟 | 存活检查 |

补充：
- `CameraForegroundService.startCameraRepairLoop()` 每 10 s 检查相机，`onTaskRemoved`/`onDestroy` 会延迟重启。
- `BootReceiver` 开机先无条件起前台服务，再按 `isEvsAutoRecordOnBoot()`（默认 true）起 `EvsRecordingService`。
- `TransparentBootActivity` 用于绕过 Android 10+ 后台启动 Activity 限制，无 UI 立即 finish。

## 5. 系统白名单（仅银河 E5 / E245）

`SystemWhitelistHelper` 通过 ADB 改三个 XML：
`geely_lifectl_start_list.xml`、`ecarx_str_policies.xml`、`bgms_config.xml`，
脚本来自 `assets/add_evcam_config.sh` 与 `restore_evcam_config.sh`。

**豪越 L 不需要这一步**，不要在新车型上误用。

## 6. 后台被杀排查顺序

1. 通知栏是否有前台服务通知（没有 = `startForeground` 失败，看 `EvsRecordingService`）；
2. 无障碍服务是否在运行（`KeepAliveAccessibilityService.isRunning()`）；
3. 电池优化是否已忽略；
4. 是否开了「防止休眠」（`WakeUpHelper` / `PARTIAL_WAKE_LOCK`）；
5. 车机是否每次熄火都清后台（部分车机会，属系统行为）；
6. 平台版是否被系统升级覆盖（签名失效 → uid 变化 → su 失效）。

## 7. 新增功能时的权限检查

- [ ] 用到新权限先加 `<uses-permission>`，再考虑是否要 `tools:ignore="ProtectedPermissions"`
- [ ] 是否需要在 `getRequiredPermissions()` 里申请
- [ ] 是否需要在 `PermissionSettingsFragment` 加状态/跳转
- [ ] 非 platform/system 版能否降级工作（不能就明确提示用户装对应版本）
- [ ] 权限被拒时不崩溃、有可读提示
