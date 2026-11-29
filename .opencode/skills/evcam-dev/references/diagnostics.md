# 诊断、日志与车机取证

> 自动化测试有限（androidTest 5 个类 13 个用例，覆盖帧池/YUV 转换/预览管线/试用授权；JVM 单测仅占位），**验证高度依赖真机日志**。这份文档决定出问题时你能否在 5 分钟内拿到证据。

## 1. 日志体系（`AppLog`）

| 能力 | 方法 | 说明 |
|---|---|---|
| 内存缓冲 | 自动 | 最近 5000 行，崩溃时自动落盘 |
| 会话文件 | `current_session.log` / `previous_session.log` | 启动时轮换 |
| 保存到文件 | `AppLog.saveLogsToFile(context)` → `File` | 返回 `evcam_log_*.txt` |
| 一键上传 | `AppLog.uploadLogsToServer(ctx, nickname, desc, cb)` | 上传到自建 Gotify（地址/Token 硬编码在 `AppLog` 内） |
| 上次会话 | `hasPreviousSessionLogs()` / `getPreviousSessionLogInfo()` | 用于"上次异常退出"提示 |
| Debug 转 Info | `setDebugToInfoEnabled(ctx, true)` | 临时把 `d` 提到 `i` 级别抓细节 |

约定：**新代码一律 `AppLog`，不要用裸 `Log`**（仅 `EvsRawClient` 有一处遗留 `Log.e`）。
需要堆栈时传 `Throwable`：`AppLog.e(TAG, "msg", t)`。

## 2. 诊断入口一览

| 入口 | 类/位置 | 产出 |
|---|---|---|
| 菜单 → 系统 → 摄像头诊断 | `CameraDiagnosticsActivity`（`exported=true`，可 adb 拉起） | `camera_diag_*.txt`：设备、App、配置、权限、CameraService、Camera2 能力、vendor 探测、运行时状态、EVS 信息 |
| 菜单 → 系统 → 原始四路测试 | `VendorVisionTestActivity` | 直连 `@evcam_evs`，显示/保存四路原始帧 |
| 菜单 → 系统 → AVM 流测试 | `AvmStreamTestActivity` | binder 调车机私有 `evs.render.engine`，验证原生 AVM 通路 |
| 菜单 → 系统 → 软件设置 → 保存日志 / 一键上传 | `SettingsFragment` → `AppLog` | `evcam_log_*.txt` |
| 日志查看器 | `LogcatViewerActivity` | 车机端直接看 logcat（横屏） |
| 右上角性能浮层 | `SystemMonitorOverlay` | CPU 温度（`/sys/class/thermal/thermal_zone*`）+ RAM |
| EVS 状态条 | `MainActivity.updateEvsStatus()` | 未连接 / 等待出流 / `帧=a/b/c/d` / 360 暂停 |
| 状态条点击 | `MainActivity.showEvsSetupDialog()` | 版本、失败原因、授权命令、重试 |

诊断报告路径：
1. `context.getExternalFilesDir("diagnostics")/camera_diag_*.txt`
2. 兜底 `Download/EVCam_Log/`（有存储权限时）

adb 拉起诊断页（桌面不注册图标）：
```bash
adb shell am start -n com.kooo.evcam/.CameraDiagnosticsActivity
```

## 3. EVS 专项排查

```bash
# 1. App 侧
adb logcat -v time -s EvsRawClient:V EvsCaptureStarter:V EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V

# 2. daemon 是否活着
adb shell 'ps -A | grep evs_camera_daemon'

# 3. socket 是否在监听
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# 4. daemon 日志
adb shell 'tail -n 100 /data/local/tmp/evs_camera_daemon.log'

# 5. EVS HAL 是否存在
adb shell 'lshal | grep -i evs'

# 6. 文件是否在写
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
```

App 内还可直接调：
- `EvsCaptureStarter.diagnoseSu()` → su 可用性、路径、uid、错误；
- `EvsCaptureStarter.findDaemonPid()` → 扫 `/proc/*/cmdline`；
- `EvsCaptureStarter.readDaemonLog(ctx)` → 读日志尾部。

## 4. 故障 → 关键字对照

| 现象 | 先看 | 关键日志/命令 |
|---|---|---|
| 显示「EVS 启动失败」 | `EvsCaptureStarter` 状态 | `direct su available=`、`skip EVS daemon start: AVM active`、`socket timeout` |
| 状态条有连接但无画面 | `EvsRawClient` | `frames cam0/1/2/3=` 是否增长；`bad magic`、`bad frame size` |
| 录像 0 字节 / 不可播 | `EvsVideoRecorder` | `segment open` / `segment close size=` / `drop empty segment`；检查释放顺序 |
| 360 或倒挡卡死 | `AvmForegroundMonitor` | `AVM active: prop/accessibility/top/usage`；`pause EVS recording`；`stopDaemon` |
| 360 退出后不恢复 | `EvsRecordingService` | `AVM left, resume`、`AVM re-entered before resume`、`settle=`；恢复前有 7 s 静默期（`RESUME_SETTLE_MS=7000`）属正常 |
| 后台一段时间停录 | 通知栏 + 保活 | 是否有「EVCam EVS 录制中」；`watchdog restart:`；电池优化/无障碍状态 |
| 远程机器人无响应 | 平台 Manager | WebSocket/poll 错误、`allowed_chat_ids` 为空会放行所有人但也可能被 409 顶掉 |
| 远程录制回「没有可用的相机」 | 已知缺陷 | EVS 模式下 `cameraManager == null`，属预期（见 architecture §5） |
| 回放看不到刚录的 | 文件状态 | `.mp4.tmp` 不展示；确认是否已触发换段 |
| 存储不清理 | `StorageCleanupManager` | `当前占用 / 限制`、`整段清理完成`；上限被强制 10GB |

## 5. 无 PC 取证（车主场景）

1. 车机装「应用管家」或「甲壳虫 ADB 助手」；
2. 终端执行 `su 0 sh /sdcard/evcam_setup.sh`（由 `EvsSetupHelper` 生成）完成一次性 ADB 授权；
3. App 内：软件设置 → 保存日志（或一键上传）；摄像头诊断 → 分享报告；
4. 或用 U 盘拷 `DCIM/EVCam_Video` 与 `Download/EVCam_Log`。

## 6. 日志脱敏

`AppLog` 的会话日志可能包含：Client ID/Secret、Bot Token、Chat ID、心跳密钥、服务器地址。
对外发送日志前，提醒用户删除或打码；**不要把日志内容直接贴进公开 issue**。
