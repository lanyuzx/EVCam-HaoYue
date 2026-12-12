# 台架 AVM 循环结果（2026-12-11 22:09）

> 环境：AVD `EVCam_Bench_API34`（userdebug）
> App：standard debug v165 + bench mock asset
> 帧源：`/data/local/tmp/capture`（21 帧真实 EVS 连续帧，10fps 循环）
> 场景：`VIDEO_REQUEST_AVM` 3 次进出（hold 4s，gap 16s）

## 结果

```text
cycles=3
pause=3
avm_left=3
resume=6
hook_engine_stopped=0
text_file_busy=0
fatal=0
```

## 判定

- 3/3 次 AVM 进入都触发暂停；
- 3/3 次 AVM 退出都触发恢复；
- 0 次杀原厂引擎（`hook engine stopped for AVM`）；
- 0 次 `Text file busy`；
- 0 次崩溃；
- 每次恢复后 mock 重新加载 21 帧并继续录制。

## 说明

- 这是台架属性模拟，不是真实原厂 360；
- 不能据此证明实车 360 不黑屏；
- 证据：`docs/evidence/20261211_sim_avm2/logcat.txt`。
