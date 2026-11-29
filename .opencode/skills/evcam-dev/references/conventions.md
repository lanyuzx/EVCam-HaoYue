# 编码规范

> 来源：`AGENTS.md`、`CLAUDE.md`、`.cursor/rules/*.mdc`，并对照 163 个源文件的实际写法。

## 1. 分层职责

| 类型 | 职责 | 现有例子 |
|---|---|---|
| Activity / Fragment | UI 交互、相机操作、生命周期 | `MainActivity`、`SettingsFragment` |
| Manager | 平台/业务逻辑、命令处理、生命周期编排 | `RemoteServiceManager`、`EvsRecordingManager`、`StorageCleanupManager`、`BlindSpotService` |
| Handler | 单平台命令实现（模板方法子类） | `remote/handler/DingTalkHandler` 等 |
| ApiClient / CloudManager | 网络通信、Token 管理 | `DingTalkApiClient`、`FeishuApiClient`、`TelegramApiClient` |
| Helper / Util | 通用工具 | `StorageHelper`、`WakeUpHelper`、`MediaFileFinder`、`EvsSetupHelper` |
| Config | 配置读写包装 | `AppConfig`、`DingTalkConfig`、`RecordingConfig` |

硬规则：**不要把"查文件 + 上传 + 拼消息"这类流程塞进 `MainActivity`**。

```java
// ❌ 反例：MainActivity 里做上传编排
private void uploadVideos(String commandId, String timestamp) { /* ... */ }

// ✅ 正例：委托给分发层
remoteCommandDispatcher.handleRecordingComplete(commandId, timestamp, callback);
```

新增远程平台时，先照 `DingTalkHandler` / `TelegramHandler` / `FeishuHandler` 三件套复制结构，
再实现 `RemoteCommandHandler` 的抽象方法；不要改 `RemoteCommandDispatcher` 的公共流程。

## 2. 版本号规则（每次改代码必做）

文件：`app/build.gradle.kts`

文件：`app/build.gradle.kts`

```kotlin
versionCode = 152                       // 仅正式发布时递增
versionName = "1.7.3-test-11290030"     // 每次改代码后只换时间戳
```

- 格式：`"<基础版本号>-test-MMddHHmm"`。
- 已有 `-test-` 后缀就替换为新时间；没有就追加。
- 基础版本号 1.7.3 与 `versionCode` 平时不动；正式发布时 `versionCode` 由作者 +1（当前 152）。
- 例：11 月 25 日 14:30 → `"1.7.3-test-11251430"`；11 月 28 日 23:56 → `"1.7.3-test-11282356"`；11 月 29 日 00:30 → `"1.7.3-test-11290030"`（当前值）。

## 3. 新增配置项的三步

1. 在 `AppConfig` 里加 `private static final String KEY_XXX = "xxx";` + `getXxx()/setXxx()`；
   写入统一 `prefs.edit().putXxx(...).apply()`（只有窗口位置等需要立即持久化的才用 `commit()`）。
2. 在对应 Fragment 的 `loadSettings()` / `setupListeners()` 里读写。
3. 消费方通过 `new AppConfig(context).getXxx()` 每次读取（不要长期缓存 AppConfig 实例）。

需要默认值迁移时，照 `migrateEvsLoopDefaults()` / `migrateEvsQualityDefaults()` 的写法：
用一次性布尔标记 `KEY_XXX_MIGRATION`，只覆盖旧默认值，不覆盖用户手动改过的值。

补盲/录制的复杂参数放 `config/BlindSpotConfig`、`config/RecordingConfig`（独立 prefs），不要都堆进 `AppConfig`。

## 4. 日志

```java
private static final String TAG = "EvsRecordingService";   // 类名，不用全限定名

AppLog.i(TAG, "EVS recording service started, force=" + force);
AppLog.w(TAG, "stopDaemon failed: " + t.getMessage());
AppLog.e(TAG, "start recording failed", t);                 // 带堆栈
```

- 一律 `AppLog`（5000 行内存缓冲 + 会话文件 + 崩溃落盘 + 一键上传）；**不要用裸 `Log`**（`EvsRawClient` 里仅一处遗留）。
- 高频路径要限流：参考 `EvsRawClient` 每 10 s 打一次帧计数、`AvmForegroundMonitor.logActive` 每 2 s 最多一条。
- 异常日志带上下文（谁、哪个参数、哪个状态）。

## 5. 线程

| 场景 | 写法 |
|---|---|
| 常驻循环 | `new Thread(this::loop, "EvsWatchdog")` + `setDaemon(true)` + `volatile boolean running` |
| 编码/串行任务 | `HandlerThread("EvsRecorder-front", Process.THREAD_PRIORITY_BACKGROUND)` + `Handler` |
| 一次性后台 | `new Thread(this::work, "EvsAutoStart").start()` |
| 队列型后台 | `Executors.newSingleThreadExecutor()`，静态常量复用，不要每次 new |
| 回到 UI | `view.post(...)` / `mainHandler.post(...)` / `runOnUiThread(...)` |

硬规则：
- **socket 读线程里不做重活**（不发 Bitmap、不初始化编码器、不 IO）。
- 停止线程必须 `interrupt()` + 置 `volatile` 标志，并在 `finally` 里复位。
- 跨线程共享状态用 `volatile` 或 `synchronized`；项目里 `synchronized` 有 106 处，别随意删。
- 后台线程访问 UI 前先判空（`view.post` 时 View 可能已 detach）。

## 6. 异常与资源

- 系统 API / 反射 / 第三方 SDK / 线程边界：`catch (Throwable t)` 兜底并记录（项目 84 处）。
- 业务分支：`catch (Exception e)`，给出可读提示。
- 资源：优先 try-with-resources（项目 58 处）；`MediaCodec`/`MediaMuxer`/`LocalSocket` 走 `try/finally`，`release()` 再 `null`。
- **释放顺序很重要**：`EvsVideoRecorder.closeSegment()` 先 `drainEncoder → encoder.stop/release`，再 `muxer.stop/release`，最后改名。
  顺序错会让 MP4 没有 moov（0 字节或不可播）。

## 7. 命令与提交（跨平台）

- **Windows 机**：所有 shell 命令参数**只用英文**（中文会乱码）：`git commit -m "fix: resume after AVM"`。
- **macOS 主力机**：终端对中文参数无乱码问题，可直接 `git commit -m "[修复] 中文描述"`。
- 提交信息沿用项目风格：`[优化]`、`[修复]`、`[新功能]`、`[文档]`、`[界面]`、`[配置]` + 中文描述。
  近期示例：`[新功能] 1天试用、9位注册码与试用持久化`、`[修复] v151 试用时钟回拨与旧通用码`、`[界面] 更新应用图标与启动图标`。
- 不要提交：`local.properties`、`build/`、`.gradle/`、`keystore/*.jks`（均已在 `.gitignore` 或按约定排除）。
- 不硬编码任何 Token / Secret；凭据只存 SharedPreferences，由用户在 App 内填写。

## 8. EVS 相关专项约束

1. **先避让再启动**：任何启动/重启 daemon 的代码路径都要先过 `AvmForegroundMonitor.isAvmConfirmed()`。
2. **不要动原车 EVS 服务**：正常启动/重启只操作 `evs_camera_daemon`；只有「强制启动」才允许停
   `evsapp`/`evsrenderengine`，且必须在日志和通知里明确告知「原生 360 暂停，重启车机恢复」。
3. **改 daemon 二进制必须改 `DAEMON_VERSION`**，否则覆盖安装后旧进程仍在跑新代码不生效。
4. **画质参数只在分段边界生效**：`EvsVideoRecorder.applyQualityConfig()` 在 `openSegment()` 里调用。
5. **机位映射不要凭直觉改**：`cam0=后、cam3=前` 是实车确认结果，改动必须重新验证四路画面与回放标签。
6. **文件命名是三处契约**：录制（`EvsVideoRecorder`）、清理（`StorageCleanupManager.segmentKey`）、回放分组（`VideoGroup/PhotoGroup`）。
   改命名必须三处同步，否则清理会误删、回放会缺通道。

## 9. 车型硬编码清单

见 `architecture.md` §10。原则：新车型差异应集中到配置/profile，而不是在每个类里写 `if (isHaoyue26)`。

## 10. 验证清单

```bash
# 构建（macOS 主力机，JBR 在 Android Studio.app 内）
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleDebug
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew :app:assembleStandardRelease

# 构建（Windows 备用机）
gradlew.bat :app:assembleDebug
gradlew.bat :app:assembleStandardRelease

# EVS 出流
adb logcat -v time -s EvsRawClient:V EvsCaptureStarter:V EvsRecordingService:V EvsRecordingManager:V EvsVideoRecorder:V

# daemon / socket / 文件
adb shell 'ps -A | grep evs_camera_daemon'
adb shell 'ss -xlnp 2>/dev/null | grep evcam'
adb shell 'tail -n 100 /data/local/tmp/evs_camera_daemon.log'
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
```

回归重点：四路画面方向、分段文件成组、360 进出避让、重启后自动录制、存储上限清理。
