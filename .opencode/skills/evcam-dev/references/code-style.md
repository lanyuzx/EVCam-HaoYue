# 代码风格

> 基于 171 个源文件（2026-12-09）的实测统计，不是照搬通用规范。目标：新代码看起来和现有代码是同一双手写的。

## 1. 基础格式

| 项 | 取值 |
|---|---|
| 语言/目标 | Java 11（`sourceCompatibility/targetCompatibility = VERSION_11`），可使用 lambda、`default` 方法、`var` 不建议 |
| 缩进 | 4 空格，不使用 Tab |
| 大括号 | K&R（左括号同行） |
| 行宽 | 约 100–120 列；长参数列表按项目现有写法换行对齐 |
| 空行 | 方法之间 1 行；逻辑块之间 1 行；不连续空 2 行 |
| import | 单条 import，不写通配；`android.*` / `androidx.*` / 第三方 / `java.*` 分组（IDE 默认排序即可） |
| 字段顺序 | `static final 常量` → `static 状态` → 实例字段 → 构造 → public → private |
| 类注释 | `/** ... */` 中文，说明"这个类负责什么、为什么存在" |

## 2. 命名

### 2.1 类名后缀即职责（项目强约定）

| 后缀 | 含义 | 例子 |
|---|---|---|
| `Manager` | 生命周期/流程编排 | `EvsRecordingManager`、`StorageCleanupManager` |
| `Service` | Android Service | `EvsRecordingService`、`BlindSpotService` |
| `Helper` | 无状态工具 | `StorageHelper`、`WakeUpHelper`、`EvsSetupHelper` |
| `Config` | 配置读写包装 | `AppConfig`、`DingTalkConfig`、`BlindSpotConfig` |
| `Client` | 连接/协议 | `EvsRawClient`、`DingTalkApiClient`、`StreamClient` |
| `Starter` | 启动器 | `EvsCaptureStarter` |
| `Recorder` | 编码落盘 | `EvsVideoRecorder`、`CodecVideoRecorder` |
| `Observer` | 信号监听 | `VhalSignalObserver`、`DoorSignalObserver` |
| `Activity` / `Fragment` | UI 页 | `MainActivity`、`SettingsFragment` |
| `Adapter` | 列表/上传适配 | `VideoGroupAdapter`、`PhotoAdapter` |
| `View` | 自定义控件 | `BlindSpotFloatingWindowView` |
| `Provider` | 数据提供 | `KeepAliveProvider`、`SegmentTimestampProvider` |
| `Monitor` | 状态监控 | `AvmForegroundMonitor`、`SystemMonitorOverlay` |

### 2.2 变量与方法

- 字段：小驼峰，纯描述性：`evsRawClient`、`recordersStarted`、`avmPaused`。
  - 旧 Camera2 代码里存在 `mXxx`（约 131 处，集中在 `CodecVideoRecorder`/`MultiCameraManager`/`SingleCamera`）。
    **新代码用纯小驼峰**；改旧文件时跟随该文件既有写法，不要混搭。
  - `static` 状态位用 `s` 前缀：`sRunning`、`sInstance`、`sDirectSu`，并配 `volatile`（16 处）。
- 常量：`static final` + 全大写下划线：`WATCHDOG_INTERVAL_MS`、`POSITIONS`、`KEY_EVS_QUALITY`。
- 布尔 getter：`isXxx()` / `hasXxx()` / `canXxx()` / `shouldXxx()`；setter：`setXxx()`。
- 方法动宾：`startRecording()`、`pauseForAvm()`、`ensureOrUpgrade()`、`handleRecordingComplete()`。
- 回调方法：`onXxx`（`onFrame`、`onConnectionChanged`、`onRawFrame`）。

### 2.3 日志 TAG

```java
private static final String TAG = "EvsRecordingService";   // 类名，不加包名
```

106 个类这样写，保持一致。

## 3. 注释

- **中文**，写"为什么"和"坑在哪"，不复述代码。
- 类级 `/** */`：职责 + 关键约束。
- 方法级：只有复杂逻辑才写；私有小方法可省。
- 关键决策必须写原因，例如：
  ```java
  // daemon 支持多客户端：预览和录制各自一条连接。
  // 首帧初始化 4 个 MediaCodec 很慢，不能占住 socket 读线程，
  // 否则 daemon 的 200ms 发送超时会把客户端踢掉。
  ```
- 长文件分区（217 处）：
  ```java
  // ==================== 看门狗 ====================
  // ==================== 360 / 倒车避让 ====================
  // ==================== 生命周期 ====================
  ```
- TODO 要带条件或负责人信息，例：`// TODO: 26 款机位顺序实车确认后修改`。

## 4. 异常处理

```java
// 系统边界 / 反射 / 第三方 SDK / 线程入口
try {
    ...
} catch (Throwable t) {
    AppLog.w(TAG, "stopDaemon failed: " + t.getMessage());
}

// 需要堆栈时
} catch (Throwable t) {
    AppLog.e(TAG, "start recording failed", t);
}

// 业务分支
} catch (Exception e) {
    Toast.makeText(this, "保存失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
}
```

统计：`catch (Exception)` 462 处，`catch (Throwable)` 84 处。
规则：**吞异常必须留日志**；能恢复的降级，不能恢复的返回 `Result(false, msg)`。

## 5. 结果返回

项目有两种风格，按模块跟随：

```java
// 1) Result 对象（EVS 启动链）
public static class Result {
    public final boolean ok;
    public final String message;
}

// 2) 布尔 + 回调（录制/上传）
recordCallback.onRecordingStarted(timestamp);
```

不要用异常做正常流程控制。

## 6. 性能（这台车机是 4 核低功耗，必须守）

- **不要每帧 new**：Bitmap、`int[]`、`byte[]` 全部复用（`EvsRawClient` 双缓冲、`EvsVideoRecorder` 缓冲池）。
- 预览降采样：1/2 边长（640×400）+ 90 ms 节流（`PREVIEW_INTERVAL_MS=90`，源 10 fps），不再用 1/4。
- 后台只录制模式关掉预览转换（`new EvsRawClient(listener, false)`）。
- 大文件/扫描放后台线程；`File.listFiles()` 不在主线程跑。
- 日志限流：10 s / 2 s 一类的节流模式。
- 避免在主线程 `SharedPreferences.commit()`。

## 7. 资源与生命周期

```java
// 顺序：先停生产，再停消费，最后释放
public synchronized void stop() {
    running = false;
    if (client != null) { client.setRawListener(null); client = null; }
    handler.removeCallbacks(rotateRunnable);
    stopRecorders();
}
```

- `HandlerThread` 必须 `quitSafely()`，且要在置空字段前捕获局部引用（`EvsVideoRecorder.stop()` 有注释说明该坑）。
- 注册的广播/监听在 `onDestroy` 反注册。
- `WakeLock` 成对 acquire/release。

## 8. Android 特有约束

- `startForegroundService` 后必须尽快 `startForeground`（`EvsRecordingService.startForegroundInternal()` 失败即 `stopSelf()`）。
- Android 13+ 后台启动摄像头前台服务受限：`KeepAliveProvider` 做了版本判断。
- 悬浮窗用 `TYPE_APPLICATION_OVERLAY`，所有 WindowManager 操作 catch `Throwable`（权限被回收会抛）。
- `PendingIntent` 一律带 `FLAG_IMMUTABLE`。
- 存储路径不要硬编码 `/sdcard`，走 `StorageHelper`。
- 明文 HTTP 已在 Manifest 开启（`usesCleartextTraffic=true`），内网服务可用。

## 9. 命名对照：写之前先搜

| 你要写 | 先搜 | 大概率已存在 |
|---|---|---|
| 找文件 | `MediaFileFinder` | 视频/照片查找、去重 |
| 唤醒/保活 | `WakeUpHelper`、`KeepAlive*` | WakeLock、Intent 拉起 |
| 路径/空间 | `StorageHelper` | U 盘、空间、格式化 |
| 清理 | `StorageCleanupManager` | 整段清理、低空间 |
| 通知 | 各 Service 内 `buildNotification` | 渠道 id 约定 |
| 浮层 | `BlindSpotFloatingWindowView`、`MainFloatingWindowView` | 拖动/尺寸持久化 |
| 日志 | `AppLog` | 保存/上传日志 |
| 配置 | `AppConfig` + `Config` 子类 | 先加 KEY 常量 |

## 10. 代码评审自查（提交前过一遍）

- [ ] 没有把业务逻辑写进 Activity/Fragment
- [ ] 新类有 `TAG`，日志走 `AppLog`
- [ ] 线程有名字、可停止、`setDaemon` 或正确 `quit`
- [ ] 所有 `new` 的重对象在循环/回调里被复用
- [ ] 系统 API 调用有兜底，异常有日志
- [ ] 资源释放顺序正确（编码器 → muxer → 文件改名）
- [ ] 新配置有默认值，老用户升级不炸（必要时加迁移）
- [ ] `versionName` 时间戳已更新
- [ ] `git status` 无 `local.properties`、`build/`、临时日志
