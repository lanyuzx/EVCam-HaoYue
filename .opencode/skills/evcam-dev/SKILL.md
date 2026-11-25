---
name: EVCam 开发规范（豪越 L EVS）
description: EVCam 是吉利豪越 L（ECARX VX11_A3）的四路环视行车记录仪 Android/Java 项目，通过 root EVS HAL daemon 取流。修改本项目代码、加功能、排查 EVS 取流/录制/远程控制/补盲问题前，先加载本技能获取架构、编码规范、设计模式与代码风格。
---

# EVCam 开发规范

单模块 Android 项目：`app/`，包名 `com.kooo.evcam`，Java 11，156 个源文件约 7.7 万行。
当前版本线 v1.7.3 / versionCode 113，固定适配 24/25 款豪越 L，Camera2 仅作内部兜底。
26 款适配在分支 `feature/haoyue-l-2026`，方案见 `references/car-profile-plan.md`。

## 改动前必守的 10 条

1. **业务逻辑不进 `MainActivity`**（它已有 6000 行 / 261KB）。新增能力放进 `Manager` / `Handler` / `Helper`，Activity 只做 UI 与生命周期。
2. **改完代码必须更新 `app/build.gradle.kts` 的 `versionName`**：`"1.7.3-test-MMddHHmm"`，只换时间戳，不动基础版本号和 `versionCode`。
3. **Windows 上执行命令的参数只用英文**（中文会乱码）：`git commit -m "fix: ..."`，中文只写在代码注释和文档里。
4. **EVS 与 Camera2 互斥**。`MainActivity.initCamera()` 在 `isEvsMode()` 时直接 return；任何新代码不要在 EVS 模式下打开 Camera2，否则与原生 360 抢 `avm` 摄像头会卡死。
5. **录制不依赖 Activity**。预览归 `MainActivity`，录制归 `EvsRecordingService`（前台服务 + WakeLock + 看门狗）。
6. **daemon 启动/重启必须避让原生 360**：走 `EvsCaptureStarter`，不要绕过 `AvmForegroundMonitor` 的判断。
7. **日志统一 `AppLog.d/i/w/e(TAG, ...)`**，每个类声明 `private static final String TAG = "类名";`，不要用裸 `Log`。
8. **画质/分段/存储参数走 `AppConfig`**，不要在录制器里新写魔法数；画质按分段生效。
9. **系统 API 与线程边界用 `catch (Throwable)` 兜底**（项目中 84 处），业务分支才用 `catch (Exception)`。
10. **注释用中文，写"为什么"**；长文件用 `// ==================== 分区名 ====================` 分段。

## 按任务定位代码

| 任务 | 主改文件 | 先读 |
|---|---|---|
| EVS 取流 / daemon 启动 | `EvsCaptureStarter`、`EvsRawClient` | `references/architecture.md` §2 |
| 录制、分段、画质 | `EvsRecordingService`、`EvsRecordingManager`、`EvsVideoRecorder` | §2、§4 |
| 存储上限 / 清理 | `AppConfig`、`StorageCleanupManager`、`StorageHelper` | §4 |
| 360 / 倒车避让 | `AvmForegroundMonitor`、`EvsRecordingService.checkAvm()` | §2.4 |
| 远程机器人（钉钉/TG/飞书） | `remote/RemoteCommandDispatcher`、`remote/handler/*` | §5（注意 EVS 模式现状缺陷） |
| 心跳推图 | `heartbeat/HeartbeatManager` | §5 |
| 补盲 / 转向灯 | `BlindSpotService`、`VhalSignalObserver`、`config/BlindSpotConfig` | §6 |
| 回放界面 | `playback/PlaybackFragmentNew`、`PhotoPlaybackFragmentNew` | §7 |
| 推流 / 文件互传 | `stream/MjpegStreamManager`、`transfer/FileTransferServer` | §7 |
| 新增设置项 | `AppConfig` + 对应 `*Fragment` | `references/conventions.md` §3 |
| EVS 预览 UI | `MainActivity.setupEvsRawPreview()` | §2.3 |
| 构建 / 发布 / 签名 | `app/build.gradle.kts`、`release.bat` | `references/environment.md` |
| 权限 / 保活 / 被杀 | `PermissionSettingsFragment`、`KeepAlive*` | `references/permissions.md` |
| 取日志 / 现场排查 | `AppLog`、`CameraDiagnostics` | `references/diagnostics.md` |
| 协议 / 文件命名 / 配置 key | 见变更影响表 | `references/data-contracts.md` |
| 布局 / 主题 / 浮层 / 副屏 | `res/layout`、`*FloatingWindowView` | `references/ui-resources.md` |
| 26 款适配 | `car/`（待创建） | `references/car-profile-plan.md` |
| 补单元测试 | `app/src/test` | `references/testing.md` |

## 标准工作流

1. **定位**：按上表读对应类；跨模块改动先读 `references/architecture.md` 的链路图。
2. **写码**：遵守 `references/conventions.md`（分层、命名、日志、线程）与 `references/code-style.md`（格式、异常、性能）。
3. **复用模式**：新平台/新上传/新浮层先看 `references/patterns.md`，照现有模板扩展，不要另起一套。
4. **验证**：
   ```bash
   gradlew.bat :app:assembleStandardRelease   # 或 assembleDebug
   adb logcat -s EvsRawClient:V EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V
   adb shell 'ps -A | grep evs_camera_daemon'
   adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
   ```
   注意：`gradlew.bat` 需要 `JAVA_HOME`，本机用 `D:\GREEY\Android Studio\jbr`。
5. **收尾**：更新 `versionName` 时间戳；`git status` 确认没带上 `local.properties`、`build/`。

## 关键事实速查

- 抽象 socket `@evcam_evs`，40 字节小端头（magic `0x45564331`）+ YUYV 1280×800×4 路。
- 机位映射：`cam0=back, cam1=right, cam2=left, cam3=front`（实车确认，前后与直觉相反）。
- 默认画质「清晰」：4 Mbps/路、10 fps、分段 5 分钟、存储上限 10 GB（硬顶）。
- 看门狗：6 s 巡检，15 s 无帧，连续 2 次判定，30 s 冷却。
- 360 避让：100 ms 轮询，退出后静默 4 s 再恢复。
- 文件命名：`yyyyMMdd_HHmmss_{front|back|left|right}.mp4`；录制中为 `.mp4.tmp`。

## 常见故障速查

| 现象 | 第一步 | 详细排查 |
|---|---|---|
| EVS 启动失败 / 相机未连接 | `adb shell 'ps -A \| grep evs_camera_daemon'` | `references/diagnostics.md` §3 |
| 有连接但无画面 | 看 `EvsRawClient` 的 `frames cam0/1/2/3=` | 同上 |
| 录像 0 字节 / 不可播 | `EvsVideoRecorder` 的 `segment close size=` | `references/conventions.md` §6（释放顺序） |
| 进 360 卡死 / 退出不恢复 | `AvmForegroundMonitor` 的 AVM 命中原因 | `references/diagnostics.md` §4 |
| 远程机器人无响应 | 平台 Manager 连接日志 | `references/architecture.md` §5 |
| 后台停录 | 前台服务通知是否在 | `references/permissions.md` §5 |
| 构建失败 / 依赖下不动 | 先查 SDK 完整性 | `references/environment.md` §3 |
| 找不到类 | 查索引 | `references/file-index.md` |

## 参考文件

| 文件 | 内容 |
|---|---|
| `references/architecture.md` | 运行模型、EVS 链路、服务/保活、配置体系、存储、远程、补盲、线程模型、已知缺陷、车型硬编码 |
| `references/conventions.md` | 分层职责、版本号规则、日志/线程/资源规范、提交风格、EVS 专项约束 |
| `references/patterns.md` | 项目实际使用的 10 类设计模式、可复用模板、反模式与历史包袱 |
| `references/code-style.md` | Java 格式、命名、注释、异常、性能与安卓特有约束 |
| `references/environment.md` | JDK/SDK/Gradle 版本、`local.properties`、SDK 修复、双 flavor 签名、发布流程 |
| `references/diagnostics.md` | AppLog 体系、诊断入口、EVS 专项排查、故障→关键字对照、无 PC 取证 |
| `references/permissions.md` | 权限矩阵、ADB 一键授权、platform vs standard、保活四层、被杀排查 |
| `references/data-contracts.md` | socket 40B 头、推流协议、文件命名、远程指令、心跳 JSON、prefs 清单、变更影响 |
| `references/ui-resources.md` | 布局清单（含废弃资源）、主题配色、文案约定、浮层/副屏、UI 检查单 |
| `references/file-index.md` | 156 个类按包分组的索引（行数 + 职责），由脚本生成 |
| `references/car-profile-plan.md` | 26 款 CarProfile 改造方案：接口设计、8 步迁移、采集命令、验收清单 |
| `references/testing.md` | 零测试现状、8 个可测点、JUnit 骨架、真机验证矩阵 |

## 脚本

```powershell
# 重新生成类索引（改了类名/新增类后运行）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/gen-file-index.ps1
```

脚本必须是 **UTF-8 带 BOM**，否则 PowerShell 5.1 会按 ANSI 读取导致中文解析报错。
