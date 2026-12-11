# v165 360 共存真机验证（2026-12-11 夜）

> 设备：VX11_A3 / Android 11 / userdebug / root ADB 172.20.10.2:5555
> 测试包：`1.7.3-test-12112144-plat`（versionCode 164，基于 `27a05c7` + 本目录修复）
> 证据：本目录；原始 logcat、PID 时间线、文件大小采样见同目录文件。

## 1. 环境前置（实车）

| 项 | 结果 |
|---|---|
| `adb shell su 0 id` | uid=0，root 可用 |
| App 的本地 ADB 密钥 | 原 **未授权**；已按 `DEPLOY_OTHER_HAOYUE.md` 追加到 `/data/misc/adb/adb_keys` 并重启 adbd |
| `persist.adb.tcp.port` | 5555 |
| 原厂服务 | `evsapp` / `evsrenderengine`，init 管理 |
| 原厂 360 | `com.ecarx.parking/.MainAvmActivity` |

> 注意：App 在本地 ADB 首次连接失败时会 `setprop ctl.restart adbd`（AdbLocalShell.kickAdbd），
> 这会短暂踢掉 PC 端 adb；重连后恢复正常。本次 21:47 左右出现过一次，属于既有设计。

## 2. 实车发现并修复的缺陷

### D-1 接管成功后仍被判 unhealthy，5 分钟后被误恢复（高）

`EvsHookShareController.isHealthyLocked()` 用
`grep -c '@evcam_evs_hook' /proc/net/unix` 必须等于 `"1"`。
实车 `/proc/net/unix` 会同时列出监听端和每个已连接客户端，有 1 个客户端时计数为 2。
结果：接管脚本已输出 `HOOK_STARTED`、引擎和 socket 都正常，仍打印
`hook start failed: HOOK_STARTED` 并挂起 deferred restore；10s 空闲后
`deferred stock restore executing` 把刚接管的引擎杀掉。

修复：
- socket 计数只要求 `> 0`，并打印实际 engine/app/socket 计数；
- 接管后增加 3s 有界健康等待，避免脚本收尾瞬间的假失败。

### D-2 两个 hook 客户端抢同一个 socket，2 秒一次重连（高）

服务启动探测（`startRecording` 里的 `newHookClient`）与 AVM 懒创建
（`ensureHookClient`）会各自创建一个 `EvsRawClient`。hook 引擎只接受一个客户端，
新连接会把旧连接顶掉，实车日志表现为：

```text
hook evs client connected -> socket closed by hook -> source hook -> none
（每 ~2s 一次，持续抖动）
```

修复：新增 `obtainHookClient()` 作为进程内唯一入口，启动探测、懒创建、旧路径
统一复用；服务生命周期赋值时接住并发懒创建的客户端，避免被 null 覆盖泄漏。

## 3. 自动循环（20 次 AVM 属性边沿）

- 每轮：`VIDEO_REQUEST_AVM` 0 → 1（hold 6s）→ 0（gap 5s）
- 采样：每 0.5s 记录 engine/app/daemon PID + 属性；每轮记录 `.tmp` 数量/总字节
- 结果见 `cycle20-summary.txt`、`cycle20-pidtrack.txt`、`cycle20-logcat.txt`

**实测结果（21:52:19–21:56:45）**：

| 断言 | 结果 |
|---|---|
| `evsrenderengine` PID | 10552，20 轮全程不变 |
| `evsapp` PID | 10607，20 轮全程不变 |
| `hook engine stopped for AVM` | 0 |
| `Text file busy` | 0 |
| `EVS recording stopped` | 0 |
| `stock restore` / deferred restore | 0 |
| `watchdog restart` | 0 |
| hook 客户端 2s 抖动 | 0（修复后单客户端） |
| 四路 `.tmp` | 每轮都是 4 个，字节同步增长 |

> 前 9 轮 hookFresh=false：这是脚本合成的 AVM 属性边沿，原厂 360 并未真正渲染，
> 所以没有 hook 帧、帧源为 none；不是录制器停掉。
> 从第 10 轮（21:54:19，人工转向灯/倒挡）开始 hookFresh=true，帧源稳定 hook，
> 每轮四路总字节增长约 8.6MB，daemon 不再需要（M2：引擎持续出帧）。

## 3.1 人工操作（真实 360）

用户在 21:54、21:56、21:59 多次挂倒挡/打转向灯。日志与文件证据：

| 时间 | 现象 |
|---|---|
| 21:54:19–21:54:26 | `source none -> hook (hook-fresh)`；`coexist: AVM ACTIVE ... hookFresh=true`；engine 10552 不变 |
| 21:56:39–21:56:44 | 同上，四路 `.tmp` 持续增长 |
| 21:59:15–21:59:22 | `source hook`，`recording kept`；daemon 让出 |
| 21:59:46–21:59:52 | `source daemon -> hook (hook-fresh)`；0 封段 |
| 22:00 | 截图 `screen-2159.png`：App 四路预览为实时车库画面，提示“360 全景影像使用中 原厂画面录制中” |

- 成片校验：`20261211_215406_back.mp4` 时长 **179.9s**（3 分钟分段完整）。
- 真实 AVM 窗口内 `hookFresh=true` 共 77 次，`hookFresh=false` 27 次（其中 21:47 有一次
  20 秒窗口无 hook 帧，需人工确认当时 360 是否真的在显示）。
- hook 帧耗时（实车）：p50 ~17ms、p99 ~88ms、max ~97ms，高于方案 G2 的
  p99<3ms/max<10ms 目标；若主观看到 360 卡顿，需要做零阻塞投递改造。

## 3.2 第二轮 20 次（22:03:50–22:08:16，hook 已持续出帧）

这一轮专门跑“原厂 360 + 四眼录制共存”，20/20 轮全部 `hookFresh=true`、`source=hook`：

| 断言 | 结果 |
|---|---|
| `evsrenderengine` PID | 10552，20 轮不变 |
| `evsapp` PID | 10607，20 轮不变 |
| `coexist: AVM ACTIVE` | 65 次，全部 `hookFresh=true` |
| `source -> none` | **0** |
| `source` 切换 | **0**（全程 hook，M2） |
| `hook engine stopped for AVM` | 0 |
| `Text file busy` | 0 |
| `EVS recording stopped` | 0 |
| `stock restore` / `defer stock restore` | 0 |
| `watchdog restart` | 0 |
| `socket closed by hook` | 0 |
| 四路 `.tmp` | 20/20 轮都是 4 个 |
| 每轮增长 | **+8.0–8.5MB / 13s**，20 轮连续 |
| 分段轮转 | 22:06:07 keyframe 正常切四路，新段继续增长 |

> 22:01:53–22:02:30 的 37 秒 `source=none` 在本轮 20 次中 **没有复现**（0 次）。
> 当时 hook 引擎侧 `sent` 仍在增长，初步判断是原厂渲染短暂停更（360 画面静止/切换），
> 不是客户端断链；后续长稳继续观察。
>
> hook 帧耗时：p50 ~13–15ms，p99 ~20–32ms，max ~32ms；仍高于方案 G2 的 p99<3ms，
> 但已从早前的 p99 ~88ms 明显下降，未观察到 `queue_overwrite` 激增（37/13100）。

## 3.3 结论

- 原厂 360 活跃期间：不再杀/停原厂引擎，`evsapp`/`evsrenderengine` PID 稳定；
- 四眼录制在 20 次 AVM 进出的完整周期内持续写入，无封段、无 0 字节、无缺口；
- hook 客户端不再 2s 抖动，接管成功后不再被误判 unhealthy 并误恢复；
- 仍需人工确认原厂 360 画面本身（黑屏/卡顿属于视觉验收，日志不能替代）。


## 4. 待人工确认

- [x] 真挂 R 挡 / 打转向灯时原厂 360 画面正常：用户多次倒挡、转向灯，**未再出现黑屏**（2026-12-11 22:1x 口头确认）。
- 静止挂 R 挡较长时间时，画面是否保持（本轮 20 次未复现 source=none，但 22:01 有过一次）。

## 5. 结论

- [x] C02/C03 单次 AVM：通过（真实操作窗口 hookFresh=true、source=hook、recording kept）
- [x] C04 20 次：通过（PID 不变、0 杀引擎、0 Text file busy、0 停录、0 误恢复）
- [x] 倒车期间四路连续：通过（20 轮每轮 +8.0–8.5MB，四路同步）
- [x] 真车画面：通过（多次倒挡/转向灯无黑屏）
- 单测：`EvsHookHealthTest` 新增 3 条；全量 JVM 168 项、0 失败。

> 原始 logcat 体积较大（128MB），仅保留在本地 worktree，不随提交入库；
> 入库证据为 README、summary、pidtrack、截图、APK 哈希和构建日志。


## 6. UI 提示收敛（2026-12-11 22:20）

实车反馈：触发原厂 360 时会看到 "EVS 已连接 / 未出流 / 自动重试" 之类的提示，像报错。

已修改：

- 360/倒车/hook/恢复窗口内隐藏 EVS 状态文字、错误页、暂停角标；
- 连接/重连阶段不再显示 "EVS 已连接 / 相机未出流 / 自动重试"，出流后只保留正常帧计数；
- 通知栏不再显示断流/重启/暂停/恢复；统一稳定状态，`setSilent(true)` + `PRIORITY_LOW`，避免弹窗；
- 证据：`screen-live-avm.png`（原厂 360 全屏，无 EVS 提示覆盖）。

版本：`1.7.3-test-12112217-plat`。
