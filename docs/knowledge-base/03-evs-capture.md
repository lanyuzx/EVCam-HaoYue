# 03 · EVS 取流链路

> 快照：2026-12-09｜主实现：`EvsCaptureStarter`、`EvsRawClient`、`EvsRecordingService`、`AvmForegroundMonitor`、`EvsHookShareController`
> 原生源码：`avm_probe/evs_camera_daemon.cpp`、`avm_probe/avm_evs_hook.cpp`；产物在 `app/src/main/assets/evs_hook/`

## 1. 正式链路（daemon）

```text
evs_camera_daemon
  → IEvsEnumerator::openCamera("avm")
  → 5120×800 YUYV 横幅（8,192,000 B；历史探针曾见额外 4096 B 缓冲）
  → 按 x 切成 4 × 1280×800
  → 抽象 socket @evcam_evs，10fps（SEND_INTERVAL_MS=100，发送队列上限 8）
  → 每个客户端独立接收（预览/录制各一条连接）
```

### 机位映射（实车确认，勿凭直觉改）

| cameraId | 画面 |
|---:|---|
| 0 | back 后 |
| 1 | right 右 |
| 2 | left 左 |
| 3 | front 前 |

对应 mask：`bit0=后, bit1=右, bit2=左, bit3=前`，默认 `0xF`。

## 2. 帧协议（`@evcam_evs`）

40 字节小端头 + `size` 字节数据：

| 偏移 | 类型 | 字段 | 说明 |
|---:|---|---|---|
| 0 | uint32 | magic | `0x45564331`（'EVC1'） |
| 4 | uint32 | cameraId | 0..3，其他视为坏帧 |
| 8 | uint32 | width | 1280 |
| 12 | uint32 | height | 800 |
| 16 | uint32 | format | `0x56595559`='YUYV'；`0x34325241`='ARGB'；`0x34325258`='RGBX' |
| 20 | uint32 | stride | 字节/行；YUYV 1280 像素 = 2560 |
| 24 | uint32 | size | 帧长度，上限 64 MB |
| 28 | uint32 | flags | 当前未用 |
| 32 | int64 | timestampNs | 单调时钟，录制 PTS 基准 |

**SHM 变体**：仅 hook 路径使用（`avm_evs_hook.cpp`）。共享内存文件
`/storage/emulated/0/Android/data/com.kooo.evcam/files/evcam_hook_shm`，magic
`0x45565332`（控制区）/ `0x45564332`（帧槽），4 个 banner 槽；客户端连接后先写
`EVS2` 握手。daemon 不使用 SHM。

### 读线程规则（重要）

- 只做一次拷贝，**绝不阻塞**；daemon 有发送超时，读线程卡住会像“截图”。
- 预览：90ms 节流（约 11fps 上限）、1/2 边长采样到 640×400、每路双缓冲 Bitmap。
- 录制：`RawListener.onRawFrame()` 先于预览节流回调；帧由共享 `EvsFramePool` 引用计数管理，拿不到帧就丢帧，保读线程。
- `EvsRawClient`：连接失败每 2s 静默重试；`stop()` 必须 `join` + connect 后二次检查 + 2s 读超时（修复过线程/内存泄漏）。

## 3. 启动与保活

### 3.1 入口

| 方法 | 行为 |
|---|---|
| `ensure(ctx)` | 先查 AVM；正常启动失败后自动“强制启动”（停 `evsapp`/`evsrenderengine` 让出 `avm`） |
| `ensureOrUpgrade(ctx)` | 比对 `DAEMON_VERSION` 与 `evs_daemon/daemon_version`，不一致就重启 daemon |
| `restartDaemon(ctx)` | 只杀/拉起 daemon，不动原车 EVS 服务；AVM 活跃时拒绝 |
| `stopDaemon(ctx)` | `killall evs_camera_daemon`，给原厂 360 让摄像头 |

- `DAEMON_VERSION = "v113-10fps"`：这是 **daemon 二进制自己的标记**，不随 App 版本走；只有替换 assets 里的 daemon 时才递增。
- 判定成功不是看脚本输出，而是 **socket 真的能连上**（`waitSocket(15000)`）。

### 3.2 启动优先级

1. 直接 `su 0 sh <script>`（platform 版 / 有 root）；
2. `uid == 2000` 时直接 `setsid` 起二进制（绕过 su/SELinux 限制）；
3. `uid == 1000`（system flavor）直接以 system uid 执行；
4. 本地 ADB `127.0.0.1:5555`（standard 版，adblib，key 落 `files/adb/adbkey.pub`）。

运行时目录：普通/平台版 `/data/local/tmp`，system 版 `/data/system/evcam`；daemon 日志 `evs_camera_daemon.log`。

### 3.3 强制启动的代价

强制脚本会：

```text
killall evs_camera_daemon
stop evsapp
stop evsrenderengine
sleep 2; killall evsapp evsrenderengine
sleep 1; setsid evs_camera_daemon
```

这会让原厂 360 **暂停，需重启车机恢复**。通知文案会明确提示“EVS 已强制启动，原生 360 暂停（重启车机恢复）”。只在正常启动失败且 AVM 未激活时使用。

## 4. 看门狗与自愈

`EvsRecordingService` 参数（代码确认）：

| 项 | 值 |
|---|---|
| 巡检间隔 | 6s |
| 正常出流后断流阈值 | 8s |
| 已连接但无首帧阈值 | 5s |
| 重启冷却 | 15s |
| AVM 轮询 | 100ms |
| 试用巡检 | 60s |

行为：

- 断流/无首帧 → 重启 daemon；重启失败记录状态并等待下一轮。
- `onResume` 主动做一次断流恢复，不用杀 App 重进。
- 非 360 期间 hook watchdog 静默（30s、跳过 ADB 健康检查），避免日志刷 `name_connect`。

## 5. 360 / 倒车避让

`AvmForegroundMonitor.isAvmConfirmed()` 四重判定，任一命中即暂停：

1. `VIDEO_REQUEST_AVM` **0→1 边沿**（反射 `SystemProperties`；只认边沿并锁存，避免属性常驻 1 导致永久暂停）；
2. 无障碍窗口包名/类名（`com.ecarx.parking`、`com.geely.avm_app`、`com.ecarx.avm` 等）；
3. `getRunningTasks(1)` 顶层 Activity（需 `REAL_GET_TASKS`）；
4. UsageStats 事件（2s 缓存）。

语义区分：

- `isAvmConfirmed()`：当前是否真的活跃；
- `isAvmActive()`：包含退出后的静默期（`RESUME_SETTLE_MS = 4000`，v163 由 7s 降回 4s）；
- 无障碍命中信号保持 15s（`ACCESSIBILITY_HOLD_MS`）。

暂停顺序：**先 `stopDaemon()` 让出摄像头，再 `manager.stop()` 保证 moov 完整**。

恢复：静默 4s → 复查 AVM → `restartDaemon()` → `manager.start()`；5s 内不重复尝试。
`ensure()` / `restartDaemon()` 在 AVM 活跃时直接拒绝启动。

## 6. 旁路 hook（实验，默认关闭）

`EvsHookShareController` 通过本地 ADB 注入 `libevs_hook.so` 到原厂 `evsrenderengine`，在 360 出流时旁路四路帧到 `@evcam_evs_hook`。

现状（v163+）：

- **默认关闭**，并通过 `evs_hook_share_safe_migration_v1` 对旧版本做一次性关闭迁移；设置页保留实验开关，但提示“部分车型开启后倒车 360 可能黑屏”。
- 只有 platform/system flavor 支持（`AppConfig.isHookShareSupported()`）。
- 360 一出现就：停 hook 录制 → 杀 daemon → 退出 hooked engine 恢复 stock；360 期间不再启动 hook。
- 接管成功后在 `cacheDir/evs_hook_takeover.marker` 留标记；关闭 hook 且标记存在时才执行 `restoreIfHooked()`。
- **首启 A/B 修复（v164 测试包）**：
  - 无 marker：完全不碰 ADB/stock，启动路径与 master 一致（`no hook takeover marker, skip stock restore`）；
  - 有 marker：恢复 stock 后等 **3s** 再起 daemon；若 AVM 已在前台则继续暂停；
  - `ensureOrUpgrade` 失败且无 AVM 时，再 `ensure()` 强制停 stock 让出 `avm`。

## 7. 故障模式

| 现象 | 常见根因 | 检查 |
|---|---|---|
| 首启无画面，先开一次 360 就好 | `restoreIfHooked()` 误启 stock 抢占 `avm`（v163） | `hook takeover marker found` / `stale hook takeover detected`；v164 已修待验证 |
| 启动失败/相机未连接 | 无 root、ADB key 未授权、`directSu=false` | `ps -A \| grep evs_camera_daemon`、`getprop init.svc.evsrenderengine`、`getprop init.svc.evsapp` |
| daemon 起来但 socket 连不上 | SELinux/域不同、二进制被 SELinux 拒绝 | `cat /data/local/tmp/evs_camera_daemon.log`、`/proc/net/unix` 查 `@evcam_evs` |
| 360 卡死/黑屏 | 自建 daemon 与原生抢 `avm`；hook 未退出 | `AvmForegroundMonitor` 命中原因、hook 日志、`ps` |
| 偶发断流 | daemon 内部无帧自愈未改二进制 | 看门狗是否 8s 内重启；daemon log |
| 内存持续涨 | `EvsRawClient` 线程泄漏（历史） | `ps -T \| grep EvsRawClient` 应只有 1 个 |

详细取证命令见 `11-troubleshooting.md`。