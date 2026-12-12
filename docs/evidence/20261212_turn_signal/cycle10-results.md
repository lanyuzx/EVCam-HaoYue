# 四眼 + 原厂 360 共存：10 次 AVM 进出（2026-12-12 12:54–12:57）

> App：`1.7.3-test-12121247-plat`（versionCode 165）
> Hook：`libevs_hook.so` 71320B / SHA-256 `df8f…0316`（含最后一帧重发）
> 条件：原厂 360 引擎已通过 `com.ecarx.parking/.MainAvmActivity` 拉起并持续出帧；
> 脚本每轮 `VIDEO_REQUEST_AVM 0 → 1 (6s) → 0 (5s)`，共 10 轮。

## 结果

| 断言 | 结果 |
|---|---|
| `evsrenderengine` PID | 14658，10 轮不变 |
| `evsapp` PID | 14713，10 轮不变 |
| AVM 属性采样 | prop=1：92 次，prop=0：116 次，边沿完整 |
| `source -> none` | 0（全程 hook，原厂引擎持续出帧） |
| source 切换 | 0（M2） |
| `hook engine stopped for AVM` | 0 |
| `Text file busy` | 0 |
| `EVS recording stopped` | 0 |
| `stock restore` / watchdog restart | 0 |
| 四路录像 | 4 个 `.tmp` 持续增长，约 **+8.2–8.8MB/轮** |
| 10 轮总增长 | 10.2MB → 80.2MB（约 70MB / 130s） |

逐轮文件字节：

```text
cycle 2  10.17 MB
cycle 3  18.78 MB
cycle 4  27.62 MB
cycle 5  36.38 MB
cycle 6  45.26 MB
cycle 7  54.01 MB
cycle 8  62.73 MB
cycle 9  71.53 MB
cycle 10 80.25 MB
```

## 说明

1. 本轮原厂 360 引擎一直保持渲染（hookFresh=true），所以没有触发
   `hook -> none`，也没有走到最后一帧重发；重发在之前真实转向灯关闭的测试中
   已验证（`assign stopped ... resend last banner`）。
2. 第 1 轮 `.tmp` 计数是 8：其中 4 个是 12:48 的旧孤儿段
   `20261212_124835_*`，不是这 10 轮产生；已移到 `Recovered/`，当前主目录恢复 4 个。
3. 这次 logcat 只保留了 12:54:48–12:55:35（引擎 verbose 日志占满 256KB 缓冲）；
   PID/属性/文件证据由 `cycle10-pidtrack.txt`、`cycle10-summary.txt` 覆盖完整 10 轮。
4. 结论：**10/10 通过**。原厂 360 与四眼录制同时存在时，引擎/evsapp PID 稳定，
   四路持续写盘，无杀引擎、无停录、无 source 空窗。
