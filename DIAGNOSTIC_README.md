# 摄像头诊断版 APK 使用说明

> 📌 **历史文档**：本文对应 v1.6.6（Camera2 诊断版）。
> v102 起 EVS 模式有独立的诊断弹窗与“原始四路测试”入口；
> 当前版本请先看 [`../README.md`](../README.md) 和
> [`../docs/EVS_HAL_CLIENT_PROBE.md`](../docs/EVS_HAL_CLIENT_PROBE.md)。

## 装哪个

| 文件 | 说明 |
| --- | --- |
| `EVCam-diag2-v1.6.6-20261107-release.apk` | 推荐，含厂商接口探测 |
| `EVCam-diag2-v1.6.6-20261107-debug.apk` | 调试版 |

- 包名：`com.kooo.evcam`
- 版本：`1.6.6-diag2-20261107`（versionCode 79）
- 和车上的「灵视记录仪」（`com.yuan.evcam`）**可以共存**，不会覆盖它。
- 首次启动请授予相机、麦克风、存储、悬浮窗权限；车机如果有限制，用应用管家把权限都放开。

## 抓日志步骤（车机上操作）

1. 安装 APK，打开 App，等 15 秒（启动时会自动抓设备信息、权限、所有 Camera2 ID 和能力、打开结果）。
2. 打开左侧菜单 →「系统」→「摄像头诊断」。
   - 也可以从「软件设置」页点橙色按钮「摄像头诊断（抓取关键日志）」。
   - **主界面起不来/闪退时**：直接点桌面上的「摄像头诊断」图标（同一个 APK 注册的独立入口），它不依赖主界面的车型/VHAL 初始化。
3. 进入后会自动扫描，屏幕下方会显示报告保存路径。
4. 如果普通扫描看不出原因，点「逐个探测」：
   - 会先关闭当前预览/录制，再依次尝试打开每个 Camera2 ID，每个最多 3 秒；
   - 探测完成后**退出 App 再重新打开**，否则预览不会自动恢复。
5. 点「分享报告」，选微信/邮件/文件传输；或者直接把下面路径的文件拷到 U 盘：
   - 主报告：`/sdcard/Android/data/com.kooo.evcam/files/diagnostics/camera_diag_*.txt`
   - 副本（有存储权限时）：`/sdcard/Download/EVCam_Log/camera_diag_*.txt`
6. 如果分享/文件都取不出来，用「软件设置 → 保存日志」或「一键上传」，把 `evcam_log_*.txt` 发我。

## 厂商接口探测（diag2 新增）

报告里会多出一段 `---------- 厂商/系统 Camera 接口探测 ----------`，包含：

- `ServiceManager` 中带 camera/evs/avm/video/vision/surround/ecarx/dvr 的服务名
- `getService(...)` 能取到的候选服务
- `ecarxcar_service` 是否可用，`getCarManager("car_camera" / "car_avm" / "car_surround" ...)` 是否存在
- 厂商类候选是否存在，以及它们的公开方法名
- `/dev` 下 `video*`、`evs*`、`v4l*` 节点
- `getprop` 中 camera/evs/avm/ecarx/vx11/se1000 相关属性
- `dumpsys media.camera` 的输出（普通 App 可能被拒绝，会记录结果）

## 我要看的重点

报告里这些关键字最关键：

| 关键字 | 含义 |
| --- | --- |
| `cameraIdList` | 车机到底向普通 App 暴露了几个 Camera2 摄像头 |
| `facing` / `hardwareLevel` | 每个 ID 是前/后/外置，硬件级别 |
| `configured front/back/left/right` | 当前车型配置实际用的 ID |
| `OPEN_ATTEMPT` | 准备打开哪个 ID、有没有相机权限 |
| `OPEN_OK` / `OPEN_FAIL` | 打开成功/失败，失败会带 `CameraAccessException` 的 reason |
| `SESSION_OK` / `SESSION_FAIL` | 打开成功但预览会话配置失败（分辨率/Surface 组合不支持） |
| `OPEN_SUMMARY_3S` / `OPEN_SUMMARY_10S` | 3 秒/10 秒后每路是否真的出帧（fps、lastFrameAgeMs、lastError） |
| `PROBE` | 「逐个探测」的结果：每个 ID 是 `OPENED`、`ERROR x`、`TIMEOUT` 还是 `CameraAccessException` |

## 常见日志对应的判断

- **`cameraIdList.length = 0`**：普通 App 看不到任何 Camera2 摄像头。豪越 L 的环视很可能走 EVS/VHAL/私有 HAL，需要系统权限或换接入方式，不是简单改 ID 能解决。
- **只有一个/两个 ID**：车机只开放了部分摄像头；需要按实际 ID 重新映射或调整布局。
- **`ERROR_CAMERA_DISABLED` / `CAMERA_DISABLED`**：系统策略禁用，检查应用管家/权限/后台限制。
- **`ERROR_CAMERA_IN_USE` / `CAMERA_IN_USE`**：被原车记录仪/其他服务占用，需要先停掉占用方。
- **`ERROR_MAX_CAMERAS_IN_USE` / `MAX_CAMERAS_IN_USE`**：同时打开路数超限，需要减少路数或改打开顺序。
- **`OPEN_OK` 但 `OPEN_SUMMARY_10S` 里 `fps=0.0`、`lastFrameAgeMs` 很大**：相机打开了但没出帧，通常是 HAL/车型映射/输出组合问题。
- **`SESSION_FAIL`**：打开成功但预览会话配置失败，重点看 `streams`、`size`，可能需要换分辨率或减少 Surface。

## 代码里加了什么

- `CameraDiagnostics.java`：设备/权限/Camera2 能力清单、运行状态、报告保存、逐个探测。
- `CameraDiagnosticsActivity.java`：车机端诊断界面（自动扫描、探测、保存、分享）。
- `SingleCamera.java`：`OPEN_ATTEMPT` / `OPEN_OK` / `OPEN_FAIL` / `SESSION_*`，并记录每个摄像头的最后错误。
- `MultiCameraManager.java`：`OPEN_ALL` 映射日志、`getDiagnosticSummary()`。
- `MainActivity.java`：启动即抓环境与能力清单；打开后 3s/10s 输出运行摘要；12s 自动保存完整报告。
- 入口：左侧菜单「系统 → 摄像头诊断」，以及「软件设置 → 摄像头诊断（抓取关键日志）」。
