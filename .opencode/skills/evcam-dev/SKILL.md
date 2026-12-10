---
name: EVCam 开发规范（豪越 L EVS）
description: EVCam 是吉利豪越 L（ECARX VX11_A3）的四路环视行车记录仪 Android/Java 项目，通过 root EVS HAL daemon 取流。修改代码、加功能、排查取流/录制/回放/补盲/360/授权/性能/内存/存储/分支问题前，先加载本技能获取当前分支、架构、编码规范、排障流程（先方案/后代码、ADB 取证）与验证清单。
---

# EVCam 开发规范

> 快照：2026-12-09｜HEAD `6381d01`｜versionCode **164**（测试包）｜`1.7.3-test-12082150`｜线上 v163｜当前分支 `feature/avm-hook-share`｜固定适配 24/25 款豪越 L（VX11_A3，Android 11，EVS 四路）。
> 知识库（推荐先读）：`docs/knowledge-base/README.md`；本技能负责「操作规范 + 决策记录」，知识库负责「系统化阅读 + 按症状检索」。

单模块 Android 项目：`app/`，包名 `com.kooo.evcam`，Java 11，**171 个类 / 82,336 行（含空行）**（2026-12-09 统计口径与 `references/file-index.md` 一致）。
Camera2 仅内部兜底；实车 Camera2 摄像头数为 0，正式路径是 EVS/VHAL。

## 仓库与构建

- 仓库根（当前工作区）：`D:\HaoYue\EVCam-HaoYue`；换机器以 `git rev-parse --show-toplevel` 为准，不要照抄历史路径。
- 外层 `EVS-Archive-20261108` 是早期实验归档，`replica/recon.md` 是同类产品探索，都不是当前 App 行为依据。
- 构建（JDK 17+；Windows 用 `gradlew.bat`，macOS/Linux 用 `./gradlew`）：

```powershell
# Windows
.\gradlew.bat :app:assemblePlatformRelease   # 推荐装车：platform 签名（uid=2000）
.\gradlew.bat :app:assembleSystemRelease     # 可选：system 签名（uid=1000）
.\gradlew.bat :app:assembleStandardRelease   # 普通安装 / 调试

# macOS / Linux
./gradlew :app:assemblePlatformRelease
```

> 本项目有 `standard` / `platform` / `system` 三个 flavor。切换 platform/system 或换签名必须卸载重装（sharedUserId 不同）。

- 签名/密钥默认在 `~/.evcam-private`（可用 `EVCAM_PRIVATE_DIR` 覆盖），**不在仓库内**；缺 keystore 时对应 flavor 不参与构建。
- `platform` 版：`sharedUserId=android.uid.shell`（uid=2000）；`system` 版：`android.uid.system`（uid=1000）。两者都要求车机同款平台签名，能力比 `standard` 强。
- `directSu` 是**运行时探测**（`canExecuteSu()`），不是固定值；实测车机可能 `su` 受限，此时 platform/system 走自身 uid 或本地 ADB。以 `EvsCaptureStarter` 日志为准。
- ADB 地址以 `adb devices -l` 为准；历史记录的 `172.20.10.2:5555` / `emulator-5554` 仅作示例。

## 当前状态（2026-12-09，v164 测试 / v163 线上）

已落地：

- 四路 EVS 预览/录像/回看；3 分钟分段；默认 10GB 上限（5/10/15 可配）。
- 预览机位可多选，并且**预览机位 = 录像机位**：1 路全屏、2 路左右满屏、3 路以上 2×2；未勾选显示灰色占位，不预览、不录像（不建编码器，省 CPU/存储）；默认四路全开；运行中改勾选立即生效。
- 时间水印默认开启（`TimeWatermark`，左上角「机位 + 时间」；CPU/GPU 两条路径）。
- **GPU 直送水印倒置修复**：`GpuYuyvEncoder` 去掉水印纹理多余的 Y 翻转，水印与画面同向。
- GPS/速度水印（`GpsWatermarkProvider`，设置页开关，需要定位权限）。
- 停录只停录像，保留 EVS daemon/预览；`isRecording()` 与 `isRunning()` 分离。
- 录像重启前同步封片；孤儿 `.tmp` 启动时移到 `Recovered/`。
- hook 客户端线程泄漏修复（`join` + connect 后二次检查 + 2s 读超时）。
- hook watchdog quiet：非 360 期间 30s 间隔、跳过 ADB 健康检查。
- **360/倒车稳定优先**：旁路 hook 默认关闭并做一次性安全迁移；360 一出现就停 hook 录制、杀 daemon、退出 hooked engine 恢复 stock；360 期间不再启动 hook；退出静默期 4 秒。
- **偶发无画面自愈**：已连接但 5 秒无首帧、或正常出流后 8 秒断流，看门狗直接重启 daemon；`onResume` 也会主动做一次断流恢复，不用杀 App 重进。
- **首启无 360 无画面**：hook 关闭且无 `evs_hook_takeover.marker` 时，完全不跑 `restoreIfHooked()`/ADB/stock，启动路径与 master 一致；有 marker 时先恢复 stock，等 3 秒再起 daemon，避免 stock 抢占 `avm`。
- **v164 测试包**：已按 A/B 方案实现，待实车冷启动 5 次验证；验证通过后再改回 `1.7.3` 发正式包。
- **桌面图标兜底**：Manifest 增加 `CAR_LAUNCHER` 分类；首次启动尝试 `requestPinShortcut` 固定桌面快捷方式（Launcher 支持时）。
- 补盲代码完整，但**实车触发未验证**（CarSignalManager / VHAL / Logcat）；v163 先隐藏侧边栏「补盲选项 / 超视模式」入口，验证后再放开。
- 无副屏时隐藏“副屏补盲/调整副屏位置”，服务层也跳过。
- 预览双击不再误触发调试信息：调试手势改为 `GestureDetector.onSingleTapConfirmed`，双击不计入 5 连击。

尚未实现/硬限制：

- 录音音轨、RTSP、真正 360 拼接、停车监控低功耗。
- Camera2 直接取流、4K/60fps、控制原厂 360 UI、无副屏时副屏补盲。
- `su` 是否可用因车机而异（`canExecuteSu()` 运行时判断）；不可用时依赖 platform/system uid 或本地 ADB key，不能假设一定能 root。
- daemon 的 SIGTERM 优雅退出 / 内部无帧自愈尚未改二进制，当前靠 App 看门狗重启。

## 分支策略（重要，先读）

当前分支地图：

> 提交号会漂移，下表是 2026-12-09 快照；执行前用 `git branch -a --format='%(refname:short) %(objectname:short)'` 复核。

| 分支 | 用途 | 2026-12-09 位置 |
|---|---|---|
| `master` | 共用基线/24-25 款主线 | `3e08c94` |
| `feature/avm-hook-share` | **当前**；360 hook、GPU、停录保留预览、自动补盲、GPS 水印 | `6381d01` |
| `origin/feature/haoyue-l-2026` | 26 款；右上角纯时间水印、3 Mbps、9 位注册码复用、扫码日志回放 | `9a441af` |
| `origin/feature/haoyue-l-2023` | 24/25 款功能同步 | `b2fd2c2` |
| `origin/feature/haoyue-USB` | U 盘历史线 | `45d58fe` |

规则：

1. **切分支前先 commit 或 stash**；不要在未提交状态下 checkout/reset/clean。
2. **共用功能先落 master**，再 merge/cherry-pick 到车型分支。
3. 并行开发用 `git worktree`，不要来回 checkout。
4. 打包前确认 `git branch --show-current` 和 `versionName`。
5. 不要整段 cherry-pick 大分支；26 款的 `EvsVideoRecorder` 与 AVM 分支差异很大。
6. 典型“代码丢失”：右上角水印 `EvsTimestampOverlay` 只在 `origin/feature/haoyue-l-2026`，当前 AVM 分支只有左上角 `TimeWatermark`。基于 master ≠ 包含侧分支功能。

详细排查/移植见 `references/branch-strategy.md`。

## 排障与实施工作流（强制）

> 用户要求：**先出方案，再按最大可实施性/成功率执行；不要一上来就改代码。**
> 详细模板、命令、证据目录见 `references/debug-workflow.md`。

### 1. 先方案

任何 bug / 需求 / 回归，先输出：

- 现象、影响、复现条件；
- 当前分支与 master 的差异（`git diff master..HEAD` / `git log`）；
- 证据（ADB 日志、截图、dumpsys、历史文档）；
- 假设排序（高/中/低）；
- 候选方案 A/B：成功率、风险、回滚；
- 推荐方案与验收标准。

用户确认后再改代码；用户明确说“直接改”才跳过方案。

### 2. 最大可实施性

- 优先复用已验证路径（master / 上一稳定版 / 现有模式）；
- 小改优先，不动系统分区、不改 init/wrapper；
- 多方案先 A/B，不直接合并；
- 兜底可以有，但不能用兜底掩盖根因；
- 360/倒车永远原厂优先，任何改动必须能恢复 stock。

### 3. ADB 可用：先取证

- 证据先落到本机仓库：`docs/evidence/YYYYMMDD_<topic>/`；
- 保存 logcat、dumpsys、getprop、ps、文件列表、daemon log、截图；
- 产出 `docs/排障记录_YYYYMMDD_<topic>.md`，写时间线、命令、原始输出、结论、待验证项；
- 不允许只在终端看一眼就下结论。

### 4. ADB 不可用：经验取证

- 读 `docs/项目调研记忆.md`、历史测试/修复文档、`git log/diff`；
- 对照 master 的已知良好路径做 A/B 推演；
- 本地能跑的模拟器/静态检查/单测先跑；
- 结论必须标注：**已实测 / 代码走查高置信 / 经验判定待实车 / 未验证**；
- 禁止把“经验判定”写成“已通过”。

### 5. Bug 闭环

```text
复现 → 取证 → 假设 → 方案 → 用户确认 → 最小改动
→ L0/L1 → 实车 → 文档 → 提交/版本
```

每个 bug 一份文档；修复提交与文档互相引用。

## 改动前必守的 13 条

1. **业务逻辑不进 `MainActivity`**（6000+ 行）；新增能力放 `Manager`/`Handler`/`Helper`，Activity 只做 UI/生命周期。
2. **改完代码更新 `app/build.gradle.kts` 的 `versionName`**：`"1.7.3-test-MMddHHmm"`；正式发布才 +1 `versionCode`（当前测试 164，线上 163）。
3. **Windows 上 shell 参数只用英文**；中文放代码注释/文档；提交格式仍是 `[修复] 中文描述`。
4. **EVS 与 Camera2 互斥**：EVS 模式不要再开 Camera2，避免和原厂 360 抢 `avm` 摄像头。
5. **录制不依赖 Activity**：预览归 `MainActivity`，录制归 `EvsRecordingService`。
6. **daemon 启动/重启必须避让原厂 360**：一律走 `EvsCaptureStarter` + `AvmForegroundMonitor`。
7. **日志统一 `AppLog.d/i/w/e(TAG, ...)`**，每类声明 `TAG`，不要裸 `Log`。
8. **画质/分段/存储参数走 `AppConfig`**，不要在录制器里写魔法数。
9. **系统 API/线程边界用 `catch (Throwable)` 兜底**，业务分支才用 `Exception`。
10. **注释用中文写“为什么”**；长文件用 `// ==================== 分区 ====================`。
11. **先方案后代码**：没出方案/没确认前，不直接改；修复前先对照 master 与历史记录。
12. **ADB 可用先取证**：日志/截图/文件先落盘并写文档；ADB 不可用必须标注“经验判定/待实车”。
13. **未上机验证通过前，不提交 git 代码**：
    - 代码改动只留在工作区；需要备份用 `git stash` 或本地 `wip/` 临时分支，**不 merge、不打 tag、不 push**。
    - “验证通过”指按本次改动的验收项在**实车**跑通，并把日志/截图/文件证据写进 `docs/`；仅“编译通过 / 单测通过 / 代码看起来没问题 / 模拟器跑过”**不算**。
    - 依赖车机的能力（EVS 取流、360/倒车、hook 接管、补盲、U 盘、温度/CPU）默认都算“必须实车”，没有车机就停在方案 + 待验证，不能提交。
    - 提交时在 commit message 正文写明验证环境与结论（如 `实车 豪越L vX 2026-12-09 20 次进出 0 黑屏`）；没写验证证据的提交视为未验证。
    - 纯文档/规范/注释类改动不涉及运行时行为，不受此条限制。

## 按任务定位代码

| 任务 | 主改文件 | 先读 |
|---|---|---|
| EVS 取流/daemon | `EvsCaptureStarter`、`EvsRawClient`、`EvsFramePool` | `references/architecture.md` §2 |
| 录制/分段/编码器自愈 | `EvsRecordingService`、`EvsRecordingManager`、`EvsVideoRecorder`、`GpuYuyvEncoder` | architecture §2、§4 |
| 停录保留预览/仅预览 | `EvsRecordingService`（`isRecording`/`startPreview`/`recordingEnabled`）、`MainActivity` | 本页“当前状态” |
| 时间水印 | `TimeWatermark`、`EvsVideoRecorder` | `references/performance-memory-storage.md` |
| GPS/速度水印 | `GpsWatermarkProvider`、`SettingsFragment`、`TimeWatermark` | 同上 |
| 360/hook | `AvmForegroundMonitor`、`EvsHookShareController`、`EvsRecordingService` | architecture §2.5 |
| 补盲/转向灯/车门 | `BlindSpotService`、`BlindSpotSettingsFragment`、`VhalSignalObserver`、`CarSignalManagerObserver`、`LogcatSignalObserver` | `docs/补盲选项功能清单_20261206.md` |
| 回放/扫码 | `PlaybackFragmentNew` / `PhotoPlaybackFragmentNew`、`FileTransferServer`、`QrLinkDialog` | architecture §7 |
| 远程机器人 | `remote/RemoteCommandDispatcher`、`remote/handler/*` | architecture §5 |
| 授权/试用 | `TrialManager`、`LicenseManager`、`tools/license/keygen.py` | architecture §12 |
| 存储/U 盘 | `AppConfig`、`StorageCleanupManager`、`StorageHelper`、`EvsUsbRelay` | performance-memory-storage §4 |
| 性能/内存/线程 | `EvsRawClient`、`EvsVideoRecorder`、`EvsRecordingService` | performance-memory-storage |
| 新增设置项 | `AppConfig` + 对应 `*Fragment`/布局 | `references/conventions.md` §3 |
| 构建/签名/安装 | `app/build.gradle.kts`、`~/.evcam-private/platform.jks` | `references/environment.md` |
| 权限/保活 | `PermissionSettingsFragment`、`KeepAlive*` | `references/permissions.md` |
| 诊断/日志 | `AppLog`、`CameraDiagnostics` | `references/diagnostics.md` |
| 文件命名/协议 | 见 data-contracts | `references/data-contracts.md` |
| 布局/主题/浮层 | `res/layout`、`*FloatingWindowView` | `references/ui-resources.md` |
| 文件索引 | 重新生成 | `references/file-index.md` |

## 性能 / 内存 / 存储速查

详细数据与命令见 `references/performance-memory-storage.md`。

- 四路预览+录像：CPU **39–44% 单核**；GPU 106/212MHz；PSS **107–136MB**；磁盘 **0.70MB/s**；单路 **1.4–1.5Mbps**；四路 **43MB/分钟**；预览 **10fps**；冷启动 **726ms**。
- 1 路预览约 29%，4 路约 42% 单核；预览按 mask 只转换选中机位。
- 3 分钟轮转实测 `elapsedMs=180001`；360 hook 约 29MB/路/3 分钟。
- 内存泄漏教训：`EvsRawClient.stop()` 必须 join + connect 后二次检查 + 读超时；否则 hook client 线程持有 Bitmap/帧池，PSS 203MB+、Dalvik 80–95MB。
- 封片竞态：`EvsVideoRecorder.stop()` 必须同步等 `closeSegment()`；否则旧 `.tmp` 孤儿。
- watchdog：非 360 期间 quiet（30s、跳过 ADB）；否则每 5s 拉 ADB、日志刷 `name_connect`。
- 存储：3 分钟、10GB（5/10/15 可配）、`.mp4.tmp`→`.mp4`、孤儿进 `Recovered/`；U 盘需 FAT32 MBR/exFAT，0x83 不挂载。

## 标准工作流

0. **先出方案**：按上节“排障与实施工作流”，写清现象/证据/假设/A-B/验收；用户确认后再动代码。
1. **确认分支**：`git branch --show-current`；按 `references/branch-strategy.md` 确认功能是否在该分支。
2. **取证**：ADB 可用先落盘到 `docs/evidence/...`；不可用则读历史文档 + 代码走查，标注置信度。
3. **定位**：按上表读对应类；跨模块先读 `references/architecture.md`。
4. **写码**：只做确认过的最小改动；遵守 `references/conventions.md`/`code-style.md`。
5. **版本号**：测试包更新 `versionName` 时间戳；正式发布才 +1 `versionCode`。
6. **构建/测试**：

```bash
# macOS / Linux
./gradlew :app:assemblePlatformRelease
./gradlew test

# Windows（PowerShell / cmd）
.\gradlew.bat :app:assemblePlatformRelease
.\gradlew.bat test
```

7. **实车验证**（可用 ADB）：

```bash
adb devices -l
adb install -r app/build/outputs/apk/platform/release/app-platform-release.apk
adb logcat -s EvsRawClient:V EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V EvsHookShare:V
adb shell 'ps -A | grep -E "kooo|evsrender"'
adb shell 'su 0 ls -lt /storage/emulated/0/DCIM/EVCam_Video | head'
```

8. **收尾**：`git diff --check`、`git status`、更新 `docs/排障记录_...md` / 测试记录 / 更新文案。
   **提交是最后一步，且必须先过第 7 步实车验证**（见铁律第 13 条）：验证没通过只留在工作区或 `wip/` 分支，不 commit 到功能分支、不 push。
9. **不要**把 `build/`、`local.properties`、个人 keystore 提交进仓库。

## 关键事实速查

- 抽象 socket `@evcam_evs`（hook 为 `@evcam_evs_hook`）；40 字节小端头 + YUYV 1280×800×4。
- 机位映射：`cam0=back, cam1=right, cam2=left, cam3=front`（实车确认）。
- daemon 固定 **10fps**。
- 画质：标准 2Mbps / 清晰 4Mbps（当前分支默认）/ 证据 6Mbps；GOP 2/2/1s；HEVC 硬禁用（`HEVC_ENABLED=false`，驱动 P/B 帧发紫），AVC High Profile + CBR 优先。
- 2026 分支另有：右上角 `EvsTimestampOverlay`、清晰 3Mbps、默认开启；不要和当前分支的 `TimeWatermark` 混为一谈。
- 分段默认 3 分钟；存储上限默认 10GB（5/10/15）；文件 `yyyyMMdd_HHmmss_{front|back|left|right}.mp4`，录制中 `.mp4.tmp`。
- 预览/录像共用一份机位 mask（`AppConfig.getHookPreviewMask()`，默认 `0xF`）：勾选才建编码器；运行中改勾选走 `EvsRecordingManager.setRecordMask()`，先封片再停，恢复勾选用新时间戳补录。
- 看门狗：6s 巡检；出流后断流 >8s 且连续 2 次、已连接无首帧 >5s（1 次）；重启冷却 15s。
- 360/倒车：100ms 轮询；原厂优先；hook 默认关闭；360 期间停 hook + daemon，退出静默 4s 再恢复。
- 试用/授权：1 天试用，4 处落盘 + `last_seen` 高水位；9 位 HMAC 注册码；无万能码；连错 5 次锁 30s、10 次锁 5 分钟。
- 时间水印：当前分支左上角「机位+时间」，v162 起默认开启；GPS 第二行默认关闭。
- 补盲：默认“豪越 L 自动探测”；无副屏时副屏入口隐藏。

## 常见故障速查

| 现象 | 第一步 | 详细 |
|---|---|---|
| EVS 启动失败/相机未连接 | `ps -A \| grep evs_camera_daemon`；`canExecuteSu()`/本地 ADB key | diagnostics §3 |
| 停录后预览断流 | 确认走 `stopRecording()` 而非 `stop()`；看 `recording stopped only, preview kept` | 本页“当前状态” |
| 首启崩溃 FGS 超时 | `onPause` 是否只看 `sRecording`；权限/图标弹窗误停服务 | performance-memory-storage §2 |
| 首启无 360 无画面 | 无 marker 时不应跑 `restoreIfHooked`/ADB/stock；有 marker 才恢复 stock 并等 3 秒 | debug-workflow §8、performance-memory-storage §2 |
| 录像 0 字节/不可播 | `EvsVideoRecorder` 的 `segment close size=`；`muxer.stop()` 是否成功 | performance-memory-storage §3 |
| 录像频繁换段 | 看 `STALL`/`segment rotate` 日志；检查 hook/360 是否触发重启 | architecture §2.4 |
| 孤儿 `.tmp` | `ls .../*.tmp`；启动后看 `Recovered/` | performance-memory-storage §4 |
| 内存持续涨 | `ps -T \| grep EvsRawClient` 是否 >1；`dumpsys meminfo` | performance-memory-storage §3 |
| ADB 日志刷 `name_connect` | `EvsHookWatch` 是否 quiet；非 360 应 0 次 | performance-memory-storage §3 |
| 水印不见了 | 设置是否关闭；当前分支是 `TimeWatermark` 还是 2026 的 `EvsTimestampOverlay`；GPU/CPU 路径 | branch-strategy §2 |
| 360 卡死/退出不恢复 | `AvmForegroundMonitor` 命中原因；hook fail-open | diagnostics §4 |
| 副屏补盲没有入口 | 本车只有 display 0；已按 `DisplayManager` 隐藏 | performance-memory-storage §7 |
| 车主无法激活 | `tools/license/keygen.py <安装码>`；无万能码 | architecture §12 |
| 远程机器人无响应 | 平台 Manager 连接日志；网络/地库信号 | architecture §5 |
| U 盘不识别 | 分区是否 FAT32 MBR/exFAT；0x83 不挂载 | performance-memory-storage §4 |
| 构建失败 | JDK 17+、SDK 完整性、平台 keystore 路径 | environment §3 |
| 找不到类 | 重新生成/查 `references/file-index.md` | file-index |

## 参考文件

| 文件 | 内容 |
|---|---|
| `references/debug-workflow.md` | **强制排障流程：先方案、后代码；ADB 取证目录/命令；离线经验判定；A/B 与 Bug 文档模板** |
| `references/architecture.md` | 运行模型、EVS 链路、服务/保活、配置、存储、远程、补盲、线程、授权、已知缺陷 |
| `references/performance-memory-storage.md` | **v162 实测性能（2026-12-06）、内存泄漏、封片竞态、存储/U 盘、采样命令、回归单** |
| `references/branch-strategy.md` | **分支地图、merge-base、代码丢失案例、worktree/cherry-pick 规则、移植方案** |
| `references/conventions.md` | 分层职责、版本号、日志/线程/资源、提交风格、EVS 约束 |
| `references/patterns.md` | 10 类设计模式、模板、反模式与历史包袱 |
| `references/code-style.md` | Java 格式、命名、注释、异常、性能 |
| `references/environment.md` | 双机环境、JDK/SDK/Gradle、签名、发布 |
| `references/diagnostics.md` | AppLog、诊断入口、EVS 排查、故障→关键字 |
| `references/permissions.md` | 权限矩阵、ADB 授权、platform/system vs standard、保活 |
| `references/data-contracts.md` | socket 头、推流协议、文件命名、远程指令、prefs |
| `references/ui-resources.md` | 布局、主题、文案、浮层/副屏、UI 检查单 |
| `references/file-index.md` | 类索引（脚本生成） |
| `references/car-profile-plan.md` | 26 款 CarProfile 方案（**存档，未实施**） |
| `references/testing.md` | 测试现状、可测点、JUnit、真机矩阵 |
| `docs/knowledge-base/README.md` | **系统化知识库**：产品/架构/取流/录制/补盲/远程/UI/契约/构建/授权/排障/历史/代码地图/术语 |

## 脚本

```bash
# 重新生成类索引（改类名/新增类后）
bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh

# Windows
powershell -NoProfile -ExecutionPolicy Bypass -File .opencode\skills\evcam-dev\scripts\gen-file-index.ps1
```

> 本技能是“当前状态 + 决策记录”。版本、分支、性能数字变化后，先更新本页和对应 reference，再提交。
