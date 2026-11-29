---
name: EVCam 开发规范（豪越 L EVS）
description: EVCam 是吉利豪越 L（ECARX VX11_A3）的四路环视行车记录仪 Android/Java 项目，通过 root EVS HAL daemon 取流。修改本项目代码、加功能、排查取流/录制/授权/远程控制/补盲问题前，先加载本技能获取架构、编码规范、设计与代码风格。
---

# EVCam 开发规范

单模块 Android 项目：`app/`，包名 `com.kooo.evcam`，Java 11，163 个源文件约 7.8 万行。
当前版本线 v1.7.3 / versionCode 152（versionName `1.7.3-test-13011340`，含 2026-11-29 未发版改动，master 全部改动未提交），固定适配 24/25 款豪越 L，Camera2 仅作内部兜底。
26 款适配在分支 `feature/haoyue-l-2026`，方案见 `references/car-profile-plan.md`。

仓库路径：
- **macOS 主力机**：`/Users/lanlan/Desktop/吉利汽车/EVCam/EVCam/EVCam`。
- Windows 备用机：`D:\GREEY\...`（见 `references/environment.md`）。
注意：`/Users/lanlan/Desktop/GREEY_HAOYUE/EVCam` 是同名空壳目录（只有 `.idea`，无源码），**不是本项目**，勿混淆。

## 近期版本要点（v149–v152 + 未发版）

- **v152**：应用图标与启动图标更新。
- **v151**：试用时钟回拨修复（`TrialManager` 引入 `last_seen` 高水位，防调表/重装续命）；旧固定码收紧（仅限已激活设备）。
- **v150**：编码器卡死自愈、360 释放/释放后恢复修复、AVM 检测与预览线程降耗；不改画质参数。
- **v149**：H.265（HEVC）视频压缩、倒挡 360 释放/静默期优化。
- **HEVC 回退（2026-11-28，时间戳构建，未发版）**：车机 HEVC 编码器 P/B 帧参考链缺陷致录像发紫，回退 AVC（High Profile/CBR 保留）；分段时长默认 5 → 3 分钟。
- **UI/体验改版（2026-11-29，时间戳构建 `1.7.3-test-13011340`，未发版）**：《风险与免责声明》弹框上线（首启强制同意）；绿色悬浮录制球（`FloatingWindowService`）整体移除；主界面顶栏与横版按钮条基线对齐修复；到期支付页双机哥微信二维码（见授权决策记录）。

## 编码方案决策记录（2026-11-28，勿回退）

- **HEVC 已在 `EvsVideoRecorder` 硬禁用**（`HEVC_ENABLED = false`）。实测证据：29 秒录像中 I 帧颜色正常、P/B 帧 UV 全画面饱和(≈250)发紫；编码器还无视 GOP/CBR 目标、擅自插 B 帧、帧率仅 6.5fps、均码率仅 500kbps。这是供应商驱动缺陷，不可在 App 层修复。
- 探测代码 `isHevcSupported()` 原样保留，驱动修复后把 `HEVC_ENABLED` 改回 `true` 即可恢复。
- 设置里「强制 H.264」开关只作用于 Camera2 路径（`CodecVideoRecorder`），与 EVS 录制无关。
- 分段时长默认 3 分钟（`migrateSegmentDefault3Min()` 一次性迁移，旧默认 5 的设备自动改为 3；手动设过 1 或 3 的不覆盖，手动设 5 无法与默认区分、也会被改为 3）；UI 仍可选 1/3/5 分钟。
- 体积优化原则：**先保画质（清晰档 4 Mbps 不降），用缩短分段控制单文件大小**；若实车数据显示 AVC 实际码率过高再议降档。

## 授权方案决策记录（2026-11-28，勿回退）

- 固定通用码（作者/售后万能码，含旧 9 位、旧 6 位码）**已全部移除（2026-11-28 执行完毕）**：`LicenseManager` 中的常量与匹配分支、keygen.py 的 6 位校验分支、tools/license/README.md 通用码章节均已删除；任何安装上输入万能码都会被拒绝。
- **旧 6 位码校验逻辑同步删除**：历史上用 6 位码激活过的设备升级后授权将失效（需重新按安装码生成 9 位码），此为决策内的取舍。
- **授权统一为 9 位注册码（2026-11-28 最终决策）**：车主提供安装码 → 用 `tools/license/keygen.py <安装码>` 生成 9 位 HMAC 注册码（永久、绑定安装码）。ECDSA 长授权码已全部移除：App 端（`verify()`、`describeLicense` 长码分支、`PUBLIC_KEY_B64`、UI 长码切换入口）、keygen.py（`--long`/`--days`）、pem 密钥文件全部删除。
- 售后换机/重装：让车主发来新设备的安装码，重新生成即可，没有例外通道。
- **到期支付界面改版（2026-11-29）**：`activity_license.xml` 试用到期面板原「微信支付（pay_wechat.jpg）+ 支付宝（pay_alipay.jpg）」双收款码替换为「机哥微信①（pay_wechat_jige1.png）+ 机哥微信②（pay_wechat_jige2.png）」两个个人微信二维码；面板文案改为「添加任一机哥微信，把上方安装码发给机哥，即可获取 9 位注册码」；到期状态下 `refreshStatus` 提示同步改为「请添加机哥微信获取 9 位注册码并激活」。
- 若代码中新授权分支出现固定等值匹配的“万能码”或绕过安装码校验的路径，视为回归缺陷，立即按本决策移除。

## UI 与体验决策记录（2026-11-29，勿回退）

- **《风险与免责声明》弹框（已上线，勿回退）**：`RiskDisclaimerDialogFragment` + `dialog_risk_disclaimer.xml`，六条卡片式条款与官网 `hyauto.soutai.cloud` 免责声明同源（01 非官方项目 / 02 风险自担 / 03 录像不保+红色警示 / 04 合法使用 / 05 功能与更新 / 06 下载即视为同意）。首次启动强制弹出，`setCancelable(false)` + 不可点外部关闭，必须点「我已阅读并同意」。更新文案时以官网页面源码为准（site.js `const nv` 数组，每条 `{no,title,text}`，03 条含 warn）。
- **旧首启引导与打赏二维码已整体删除（勿回加）**：`dialog_first_launch_guide.xml`、MainActivity 的 `showFirstLaunchGuideDialog()`、两处 `loadQrcodeImage()`（Base64 混淆 URL 下载打赏码）已全部移除；设置页「使用提示」按钮改为弹出《风险与免责声明》；白名单配置前的「风险提醒」文案改为引用声明第 02/06 条。
- **绿色悬浮录制球整体移除**：`FloatingWindowService.java` 与 Manifest 服务声明已删，MainActivity（启动/录制状态广播/前后台通知/退出清理）、`CameraForegroundService`（启动与自启检查）、`RemoteCommandHandler`（远程录制广播）、`SettingsFragment`（开关/大小/透明度整套设置 UI）的引用全部清理。注意与仍保留的 `RecordingFloatingService`（录制悬浮按钮）、`BlindSpotService` 补盲浮层区分。AppConfig 的 `isFloatingWindowEnabled` 等 key 与 getter 保留（`TransparentBootActivity` 仅打日志、`CameraDiagnostics` 输出诊断用，无害）。
- **顶栏基线对齐教训**：横排 `LinearLayout` 默认 `baselineAligned=true`，混合 `textSize`（28sp 与 24sp）会让按钮按文字基线对齐、上下错位约 2px。凡横排文字按钮行混合字号必须加 `android:baselineAligned="false"`；已修 `activity_main.xml` 顶栏 ☰/○/◉/✕ 行与 `layout_custom_buttons_standard.xml` 横版按钮条。验证：`uiautomator dump` 对比各按钮 bounds，y 范围一致即平齐。
- **鱼眼矫正维持现状（决策）**：矫正只作用预览画面，不做视频矫正；等车机 adb 可连后再评估。
- **扫码看日志 / 扫码看回放（2026-11-29 完成，勿回退）**：复用 `FileTransferServer`（NanoHTTPD）新增路由 `/videos`+`/api/videos`（视频+照片库页）与 `/logs`+`/api/logs`（日志页），`/download/` 支持 HTTP Range（206/416，视频拖进度条与 iPhone Safari 必需）。四个入口共用新组件 `QrLinkDialog`（`dialog_qr_link.xml`，与按文件分享的 `QrTransferDialog` 区分，后者构造器强制 files 非空勿混用）：设置页 Debug 区「扫码看日志」按钮（`btn_qr_logs`，Debug 开关打开才显示）、LogcatViewerActivity「扫码」按钮（`btn_qr_log`）、视频回看页与图片回看页「扫码」按钮（`btn_qr_view`，注意回看布局有 layout/layout-port/layout-sw600dp/layout-sw600dp-port 四套均需改）。二维码 URL 通过 `server.setStartPath("/logs"|"/videos")` 定向。**弹框 UI（用户拍板勿回改）**：无 IP 选择 Spinner（已删，二维码直接用 FileTransferServer 回调返回的 IP，勿回加）；无复制链接按钮，底部只有单个「完成」按钮；紧凑窗口（宽 = min(屏宽×0.62, 408dp)，二维码 196dp 装 `bg_qr_link_container` 浅灰圆角卡），状态文字绿色。手机端网页（/videos、/logs、/transfer）的 `<title>` 与 `<h1>` 统一为「豪越L四眼卫士」（2026-11-29 用户要求，勿改回 EVCam 字样）。日志页列出 filesDir/logs 会话日志（current/previous_session.log，`AppLog.getLogSessionDir()` 提供）+ Download/EVCam_Log 导出日志，支持内联查看+关键字过滤+下载（会话日志通过 api 高亮在前）。媒体库页视频/照片 Tab 切换，按日期分组（解析文件名 yyyyMMdd_HHmmss），机位解析支持 front/back/left/right 及 cam0~3（映射 cam0=后 cam1=右 cam2=左 cam3=前）；目录采集覆盖内部存储 DCIM/EVCam_Video、EVCam_Photo + 当前配置目录（U 盘）+ 遍历 /storage 所有挂载点。页面 JS 已通过 node --check 校验，模拟器 curl 全链路验证（HTTP 200/206/416 均正常）。
- **模拟器扫码测试Bridge技巧**：模拟器 IP（10.0.2.x）是 NAT 内部地址，局域网手机扫码访问不了。桥接方法：`adb forward tcp:PORT tcp:PORT` 后再在 Mac 跑一个 0.0.0.0→127.0.0.1 的 TCP 转发脚本，手机扫 Mac 局域网 IP（`ipconfig getifaddr en0`）+ 同端口的二维码即可；端口每次开弹框都会变，桥要重架。真机车机不受此限。
- **Java 字符串拼 HTML/JS 的转义陷阱**：JS 层字符串内双引号（如 `onclick=\"...\"`）在 Java 源码中需要写成反斜杠×3 + 引号（`\\` + `\"` 共 4 个源码字符）；误写成反斜杠×2 + 引号（3 字符）会让 Java 字符串提前闭合，产生大量「非法字符」编译错误。生成复杂页面建议先写 HTML 模板再转 Java 字符串，构建后可用 `node --check` 校验从页面抽取出的 JS。
- **模拟器 UI 验证技巧（无车机时）**：`adb shell pm clear com.kooo.evcam` 复现首启全流程（会重置试用/激活，仅测试机用）；回看列表需 `appops set com.kooo.evcam MANAGE_EXTERNAL_STORAGE allow` + push 测试 mp4 到 `/storage/emulated/0/DCIM/EVCam_Video/`；`uiautomator dump` 坐标是渲染尺寸（2000×1250），`input tap` 前要 ×1.28 换算到实际屏幕 2560×1600。

## 改动前必守的 10 条

1. **业务逻辑不进 `MainActivity`**（它已有 6000+ 行，是全项目最大文件）。新增能力放进 `Manager` / `Handler` / `Helper`，Activity 只做 UI 与生命周期。
2. **改完代码必须更新 `app/build.gradle.kts`**：`versionName` 换时间戳 `"1.7.3-test-MMddHHmm"`；正式发布时 `versionCode` +1（当前 **152**），日常改代码不动 versionCode。
3. **Windows 上 shell 参数只用英文**（PowerShell/编码会乱码）：中文只写在代码注释和文档里；macOS 终端无乱码问题，提交格式仍用 `[修复] 中文描述`。
4. **EVS 与 Camera2 互斥**。`MainActivity.initCamera()` 在 `isEvsMode()` 时直接 return；任何新代码不要在 EVS 模式下再开 Camera2，否则与原生 360 抢 `avm` 摄像头会卡死。
5. **录制不依赖 Activity**。预览归 `MainActivity`，录制归 `EvsRecordingService`（前台服务 + WakeLock + 看门狗 + 试用巡检）。改录制只动服务/Manager/Recorder；别把录制挂到 Activity 生命周期上。
6. **daemon 启动/重启必须避让原生 360**：一律走 `EvsCaptureStarter`，不要绕过 `AvmForegroundMonitor.isAvmConfirmed()` 的判断。
7. **日志统一 `AppLog.d/i/w/e(TAG, ...)`**，每个类声明 `private static final String TAG = "类名";`，不要用裸 `Log`。
8. **画质/分段/存储参数走 `AppConfig`**，不要在录制器里新写魔法数；画质改完按分段生效。
9. **系统 API 与线程边界用 `catch (Throwable)` 兜底**，业务分支才用 `catch (Exception)`。
10. **注释用中文，写"为什么"**；长文件用 `// ==================== 分区名 ====================` 分段。

## 按任务定位代码

| 任务 | 主改文件 | 先读 |
|---|---|---|
| EVS 取流 / daemon 启动 | `EvsCaptureStarter`、`EvsRawClient`、`EvsFramePool` | `references/architecture.md` §2 |
| 录制、分段、画质、编码器自愈 | `EvsRecordingService`、`EvsRecordingManager`、`EvsVideoRecorder` | §2、§4 |
| 存储上限 / 清理 | `AppConfig`、`StorageCleanupManager`、`StorageHelper` | §4 |
| 360 / 倒车避让 | `AvmForegroundMonitor`、`EvsRecordingService.checkAvm()` | §2.5 |
| 试用 / 授权 | `TrialManager`、`LicenseManager`、`tools/license/keygen.py` | 架构 §12 |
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
| 26 款适配 | `car/`（待建） | `references/car-profile-plan.md` |
| 运行 / 补充测试 | `app/src/androidTest`（已有 5 类 13 例） | `references/testing.md` |

## 标准工作流

1. **定位**：按上表读对应类；跨模块改动先读 `references/architecture.md` 的链路图。
2. **写码**：遵守 `references/conventions.md`（分层、版本号、日志、线程）与 `references/code-style.md`（格式、异常、性能）。
3. **复用模式**：新平台/新上传/新浮层先看 `references/patterns.md`，照现有模板扩展，不要另起一套。
4. **验证（双机对照）**：
   ```bash
   # macOS 主力机
   JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleStandardRelease
   # Windows 备用机
   gradlew.bat :app:assembleStandardRelease

   adb logcat -s EvsRawClient:V EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V EvsCaptureStarter:V
   adb shell 'ps -A | grep evs_camera_daemon'
   adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
   ```
5. **收尾**：更新 `versionName` 时间戳；`git status` 确认没带上 `local.properties`、`build/`。

## 关键事实速查

- 抽象 socket `@evcam_evs`，40 字节小端头（magic `0x45564331`）+ YUYV 1280×800×4 路。
- 机位映射：`cam0=back, cam1=right, cam2=left, cam3=front`（实车确认，前后与直觉相反）。
- 画质档位（v149 起，daemon 10 fps）：标准 2 Mbps/GOP 2 s；清晰 4 Mbps/GOP 2 s（默认）；证据 6 Mbps/GOP 1 s。分段默认 3 分钟（2026-11-28 起，UI 可选 1/3/5），存储硬顶 10 GB。
  （源码注释里「清晰 1 秒 I 帧」为历史遗留，以实际代码 `iFrameIntervalSec=2` 为准。）
- 编码器：**AVC（H.264）High Profile + CBR 优先**。HEVC/H.265 已于 2026-11-28 硬禁用（车机编码器 P/B 帧驱动缺陷致录像发紫，详见「编码方案决策记录」）；`×0.62` 折算逻辑随之失效，驱动修复后改 `HEVC_ENABLED = true` 可恢复。daemon 侧恒定 10 fps。
- 编码器自愈（v150+）：连续 50 帧送不进编码器即判卡死并重开分段；重开冷却 30 s。
- 看门狗：6 s 巡检，15 s 无帧，连续 2 次判定，30 s 冷却。
- 360 避让：100 ms 轮询（四重检测：属性 0→1 边沿锁存 / 无障碍窗口包名命中保持 15 s / 顶层 Activity 200 ms 缓存 / UsageStats 兜底每 2 s），退出后静默 7 s 复查再恢复；`isAvmActive()` 含静默期，`isAvmConfirmed()` 不含。
- daemon 释放：服务停止/销毁后延迟 800 ms 才 `releaseDaemonIfUnused()`，防误杀刚重启的实例。
- 试用与授权：1 天试用，`trial_start` 四处落盘 + `last_seen` 高水位防时钟回拨；`EvsRecordingService` 每 60 s 巡检，未激活且逾期即 `stopSelf()`；授权一律用按安装码生成的 9 位注册码（HMAC），固定万能码与 ECDSA 长授权码均已取消（见决策记录）；连错 5 次锁 30 s，错 10 次锁 5 分钟。
- 文件命名：`yyyyMMdd_HHmmss_{front|back|left|right}.mp4`；录制中为 `.mp4.tmp`。

## 常见故障速查

| 现象 | 第一步 | 详细排查 |
|---|---|---|
| EVS 启动失败 / 相机未连接 | `adb shell 'ps -A \| grep evs_camera_daemon'` | `references/diagnostics.md` §3 |
| 有连接但无画面 | 看 `EvsRawClient` 的 `frames cam0/1/2/3=` | 同上 |
| 录像 0 字节 / 不可播 | `EvsVideoRecorder` 的 `segment close size=` | `references/conventions.md` §6（释放顺序） |
| 录像频繁换段（疑似编码器卡死） | `EvsVideoRecorder` 的 STALL 日志（50 帧 / 30 s 冷却） | `references/architecture.md` §2.4 |
| 进 360 卡死 / 退出不恢复 | `AvmForegroundMonitor` 命中原因；`isAvmActive` 含 7 s 静默属正常 | `references/diagnostics.md` §4 |
| 录制自动停止 | `EvsRecordingService` 的「试用期已届满，停止 EVS 录制服务」日志 | `references/architecture.md` §12 |
| 车主无法激活 | 用 `tools/license/keygen.py <安装码>` 重新生成注册码；没有万能码可兜底 | `references/architecture.md` §12 |
| 远程机器人无响应 | 平台 Manager 连接日志 | `references/architecture.md` §5 |
| 后台停录 | 前台服务通知是否在 | `references/permissions.md` §5 |
| 构建失败 / 依赖下不动 | 先查 SDK 完整性 | `references/environment.md` §3 |
| 找不到类 | 查索引 | `references/file-index.md` |

## 参考文件

| 文件 | 内容 |
|---|---|
| `references/architecture.md` | 运行模型、EVS 链路、服务/保活、配置体系、存储、远程、补盲、线程模型、试用与授权、已知缺陷、车型硬编码 |
| `references/conventions.md` | 分层职责、版本号规则、日志/线程/资源规范、提交风格、EVS 专项约束 |
| `references/patterns.md` | 项目实际使用的 10 类设计模式、可复用模板、反模式与历史包袱 |
| `references/code-style.md` | Java 格式、命名、注释、异常、性能与安卓特有约束 |
| `references/environment.md` | 双机环境（macOS 主力 + Windows 备用）、JDK/SDK/Gradle 版本、`local.properties`、SDK 修复、双 flavor 签名、发布流程 |
| `references/diagnostics.md` | AppLog 体系、诊断入口、EVS 专项排查、故障→关键字对照、无 PC 取证 |
| `references/permissions.md` | 权限矩阵、ADB 一键授权、platform vs standard、保活四层、被杀排查 |
| `references/data-contracts.md` | socket 40B 头、推流协议、文件命名、远程指令、心跳 JSON、授权相关 prefs、变更影响 |
| `references/ui-resources.md` | 布局清单（含废弃资源）、主题配色、文案约定、浮层/副屏、UI 检查单 |
| `references/file-index.md` | 163 个类按包分组的索引（行数 + 职责），由脚本生成 |
| `references/car-profile-plan.md` | 26 款 CarProfile 改造方案：接口设计、8 步迁移、采集命令、验收清单 |
| `references/testing.md` | 测试现状（instrumented 13 用例）、可测点、JUnit 骨架、真机验证矩阵 |

## 脚本

技能现位于仓库内 `.opencode/skills/evcam-dev/`，索引脚本默认仓库根＝脚本目录向上 4 层，在仓库根目录执行无需传参：

```bash
# macOS/Linux：重新生成类索引（改了类名/新增类后运行）
bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh

# Windows：
powershell -NoProfile -ExecutionPolicy Bypass -File .opencode\skills\evcam-dev\scripts\gen-file-index.ps1
```