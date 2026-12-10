# 设计模式与可复用模板

> 项目不是教科书式分层，而是"按功能切包 + Manager 编排 + 回调驱动"。以下是代码里真实存在的模式，
> 新增功能时照抄同款，比引入新框架更安全。

## 1. Manager 门面（最常用）

一个功能一个 Manager，对外只暴露少量方法，内部持有线程、状态与子组件。

```java
public class EvsRecordingManager {
    private final Context context;
    private final AppConfig appConfig;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final EvsVideoRecorder[] recorders = new EvsVideoRecorder[4];

    public synchronized void start(EvsRawClient client) { /* 绑定回调，等首帧 */ }
    public synchronized void stop() { /* 摘回调、停子组件 */ }
    private void onRawFrame(...) { /* 分流到每路 recorder */ }
}
```

同类：`StorageCleanupManager`、`RemoteServiceManager`、`MjpegStreamManager`、`HeartbeatManager`、
`BlindSpotService`、`SystemMonitorOverlay`。

约定：
- 构造时 `context.getApplicationContext()`，绝不持有 Activity。
- 对外方法尽量 `synchronized`，内部线程回调走主线程 `Handler`。
- 启动/停止成对出现，且幂等（`if (running) return;`）。

## 2. 单例（两种写法并存）

```java
// 写法 A：普通懒加载（CameraManagerHolder / RemoteServiceManager / FileTransferManager）
private static CameraManagerHolder instance;
public static synchronized CameraManagerHolder getInstance() { ... }

// 写法 B：volatile 双检（MjpegStreamManager）
private static volatile MjpegStreamManager sInstance;
public static MjpegStreamManager getInstance(Context ctx) { ... }
```

新增全局单例优先用写法 B；单例里不要放 Activity 引用。

## 3. 模板方法（远程命令）

`RemoteCommandHandler` 定义固定流程，三个平台只实现差异部分：

```text
startRemoteRecording(duration)
  ├─ 校验：已在录 / 无相机 / 无可控 controller
  ├─ 若是手动录制：先停，记录 wasManualRecordingBefore
  ├─ setSegmentDurationOverride()（临时禁用分段）
  ├─ startRecording(timestamp)
  ├─ onFirstDataWritten() → setupAutoStop(duration)
  ├─ 到时 stopRecording(true) → handleRecordingComplete()
  └─ uploadVideos() → findVideoFiles() → 平台上传 → 回调
```

子类只实现：`getPlatform()`、`isApiClientReady()`、`uploadVideos()`、`uploadPhotos()`、`sendMessage()`、`handleUploadError()`。

新增平台 = 新增一个子类 + 在 `RemoteCommandDispatcher` 构造时注册，**不要改基类流程**。

## 4. 回调接口（82 个接口，12 个 default 方法）

命名后缀即语义：

| 后缀 | 用途 | 例子 |
|---|---|---|
| `Listener` | 长期订阅 | `EvsRawClient.Listener`、`DoorSignalListener`、`RecordingStateListener` |
| `Callback` | 一次性结果 | `RecordCallback`、`TransferCallback`、`CommandCallback` |
| `Provider` | 拉取数据 | `StatusProvider`、`CarModelProvider`、`SegmentTimestampProvider` |
| `Observer` | 轮询/回调混合 | `VhalSignalObserver`、`CarSignalManagerObserver` |

```java
public interface Listener {
    void onFrame(int cameraId, Bitmap bitmap);              // 必选
    default void onConnectionChanged(boolean connected) {}   // 可选，Java 8 default
}
```

约定：可选回调必须给 `default` 空实现，避免所有实现类写空方法；回调线程要写清楚（
`RawListener` 明确要求"回调内立即拷贝，data 会被复用"）。

## 5. 适配器（上传层）

`MediaUploadService` 只有两个抽象方法，三个平台各自用私有静态内部类把统一 `ChatIdentifier`
翻译成平台参数：

```java
private static final MediaUploadService ADAPTER = new MediaUploadService() {
    @Override public void uploadVideos(...) { adapter.uploadVideo(chat, file, ...); }
    @Override public void uploadPhotos(...) { ... }
};
```

新增上传能力时，扩展 `MediaUploadService` 接口而不是在 Handler 里直接调 ApiClient。

## 6. 配置包装

```java
public class DingTalkConfig {
    private static final String PREF_NAME = "dingtalk_config";
    private static final String KEY_CLIENT_ID = "client_id";
    private final SharedPreferences prefs;
    public DingTalkConfig(Context c) { prefs = c.getSharedPreferences(PREF_NAME, MODE_PRIVATE); }
}
```

大配置（`AppConfig`）按"分区注释 + 成对 getter/setter"组织，读取时每次 `new AppConfig(context)`
（构造很轻，只做一次性迁移检查）。

## 7. 生产者-消费者 + 对象池（录制）

```java
// 生产者：socket 读线程，满了就丢，绝不阻塞
public void pushFrame(byte[] data, int size, long ts) {
    byte[] buf = freeBuffers.poll();
    if (buf == null) return;              // 编码跟不上，丢帧
    System.arraycopy(data, 0, buf, 0, size);
    if (!queue.offer(frame)) freeBuffers.offer(buf);
}

// 消费者：HandlerThread 自调度，先 drain 再取一帧
private void encodeLoop() {
    drainEncoder(false);
    Frame f = queue.poll(20, TimeUnit.MILLISECONDS);
    if (f != null) { encodeFrame(f); freeBuffers.offer(f.data); }
    drainEncoder(false);
    handler.post(this::encodeLoop);
}
```

配套：`ArrayBlockingQueue(2)` 控制延迟上限；`freeBuffers(3)` 复用 byte[]；`lastQueuedNs` 按目标帧率节流。

## 8. 显式状态机（`RecordingController`）

```java
public enum RecordingState { IDLE, INITIALIZING, RECORDING, PAUSED, STOPPING, ERROR }
```

切换集中在 `setState()`，在其中统一 `notifyStateChanged()`（`mainHandler.post` 分发）。
避免在业务代码里散落布尔开关。

EVS 服务另有轻量状态位：`sRunning` / `sAvmPaused`（`static volatile`，供 Activity 查询）。

## 9. 看门狗 / 守护线程

`EvsRecordingService` 是范例：

| 线程 | 周期 | 判据 | 动作 |
|---|---|---|---|
| `EvsWatchdog` | 6 s | 出流后断流 >8 s 且连续 2 次；已连接无首帧 >5 s（1 次） | `restartDaemon()`，15 s 冷却 |
| `EvsAvmWatch` | 100 ms | `isAvmActive()` | 暂停/恢复 |

要点：
- 用 `Math.max(lastFrameUptime, connectedAtUptime)` 做参考时间，避免重连后误判。
- daemon 仍在（socket 可连）时只让客户端自己重连，不重启进程。
- 重启前检查冷却时间与 `initialStartDone`，避免和首轮启动打架。

## 10. 多级降级（这个项目的核心思路）

| 场景 | 降级顺序 |
|---|---|
| daemon 启动 | 直接 su → uid=2000/1000 直接 exec → 本地 ADB → 强制启动（停原车 EVS） |
| 360 检测 | 属性边沿 → 无障碍窗口 → 顶层 Activity → UsageStats |
| 转向灯信号 | VHAL gRPC → CarSignalManager 反射 → logcat 关键字 |
| 编码器 | 像素格式 NV12 → I420；码率模式 CBR → VBR；High Profile → 默认；编码器 HEVC → AVC 兜底（仅一次，`codecFallbackTried`） |
| 存储 | U 盘 → 自定义路径 → 缓存路径 → /proc/mounts → 内部存储 |
| 上传 | 封面视频 → 无封面视频 → 文件消息 → 失败汇总 |

新增能力时照此设计：**每一级都记录为什么降级**，不要静默失败。

## 11. 轮询替代事件（车机限制所致）

`AvmForegroundMonitor`、`BlindSpotService` 的 AVM 避让、`CarSignalManagerObserver` 都是轮询，
因为系统不提供可靠回调。轮询要注意：

- 分层缓存：属性直读（每轮）、顶层 Activity（200 ms）、UsageStats（2 s）。
- 去抖：`RESUME_SETTLE_MS=4000`（360 退出后 4 s 静默期）、`ACCESSIBILITY_HOLD_MS=15000`。
- 只在状态变化时打日志（`lastActiveLogAt` 节流）。

## 12. 反模式（别复制）

| 反模式 | 现状 | 正确做法 |
|---|---|---|
| Activity 过重 | `MainActivity` 6,390 行，含远程编排、息屏策略 | 下沉到 Manager |
| 超大类 | `AppConfig` 约 159KB、`BlindSpotService` 约 114KB | 新领域另建 Config/Service |
| 逻辑重复 | 指令解析 4 份、上传服务 6 个近似 | 抽公共解析器/基类 |
| 死代码 | 钉钉 4 个未引用类 | 新增前先确认是否已有实现 |
| 魔法数字 | 部分帧率/分辨率写死 | 进 AppConfig 或 `static final` 常量 |
| 主线程阻塞 | `RemoteCommandHandler` 里 `Thread.sleep(500)`；`TelegramBotManager.stop()` 里 `join(35000)` | 放到后台线程，用回调收尾 |
| 固定 sleep 等结果 | 拍照后固定 5 s 再上传 | 优先用"首帧写入/文件就绪"事件回调 |

## 13. 新增功能检查表

- [ ] 新逻辑放在 Manager / Handler / Helper，不新增 Activity 方法
- [ ] 有启动就有停止，且幂等；线程有名字、有 `volatile` 标志、能 `interrupt`
- [ ] 回调接口给 `default` 空实现
- [ ] 新配置进 `AppConfig`（或对应 Config 类），有 KEY 常量与默认值
- [ ] 日志走 `AppLog`，高频路径限流
- [ ] 改到 EVS 链路：先确认 AVM 避让、daemon 版本、文件命名三处契约
- [ ] 更新 `versionName` 时间戳
