# 倒车中断录像、退出后黑屏：日志分析

分析日期：2026-12-11。代码参照：feature/avm-hook-share，HEAD ce131a1。
原始证据：同目录 log.txt（463 行），SHA256 BC62838122BBCC46FF9565629309A0D0250A39AC2FD7BDCDDD3A0B4C21757A80。

## 证据范围

日志覆盖 17:19:41.330–17:20:26.674，约 45 秒。只有启动、daemon 首帧、四路编码器启动与诊断导出。
未出现 VIDEO_REQUEST_AVM=1、AVM gate 进入/退出、source daemon -> none、daemon restore after AVM 或倒车后的 watchdog 结果。
因此不能从本文件判定倒车结束后的黑屏根因，也不能认定发生了原厂引擎被杀。
当前 ADB 只有 c921e8a4（小米手机），车机不在线；未对手机执行任何车机命令。

车上诊断为 versionCode=165 / versionName=1.7.3-plat；仓库为 164 / 1.7.3-diag-12091815（platform 后缀 -plat）。
用户已明确确认：该 APK 是本份代码重新打的线上包。因此按同一份运行时代码分析，版本名/版本号调整不再作为代码不一致的疑点。

## 已确认的时间线

| 时间 | 原日志行号 | 事件与含义 |
|---|---|---|
| 17:19:55.136 | 68 | hookShareEnabled=true，仅代表配置打开 |
| 17:19:56.515 | 76 | App 内 su 失败：setgid failed: Operation not permitted |
| 17:19:57.306 | 78–80 | daemon 尝试直接以 shell uid 执行 |
| 17:20:02.622 | 89 | hook start failed，127.0.0.1:5555 ECONNREFUSED；未接管成功 |
| 17:20:04.148 | 90 | stock restore 输出仍是同一连接错误，并非恢复成功 |
| 17:20:04.149 | 91–92 | hook 不可用，服务明确退为 daemon only |
| 17:20:08.512–09.156 | 119–125 | daemon 有帧；仲裁切至 daemon；四路编码器启动 |
| 17:20:09.930–10.592 | 135–146 | 四路 .mp4.tmp 打开，目录 UsbPending，无存储权限错误 |
| 17:20:18.671 | 194 | 四路累计帧 36/35/35/35，启动后的录制有帧输入 |
| 17:20:25.002 | 426 | uid=2000，但 directSu=false；平台签名不等于 root 能力 |
| 17:20:25.003 | 438–445 | lshal 连接失败，ps 命令出错，daemon tail 不可读/空，诊断证据不完整 |

## 代码走查确认的缺陷

1. **恢复失败被当作成功（高置信）**：EvsCaptureStarter.runRootCommand/runRootCommandAdb 捕获异常并返回 `(failed: ...)`，不抛异常。
   EvsHookShareController.restoreStockLocked 无结果校验，打印输出后直接 needsRestore=false、clearTakeover()。
   因此真实断桥不会进入 catch 重试分支；先前仅用 debug 抛异常的故障注入未覆盖该返回值路径。
   本次日志证实发生了失败输出；是否原本存在 marker、是否真的停过引擎，本文件不能证明。

2. **命令引号错误（高置信）**：runRootCommand 将命令直接拼进 `su 0 sh -c '<command>'`。
   CameraDiagnostics 的 `grep -iE 'evs|avm'` 带单引号，嵌套后破坏命令边界。
   日志出现 `/system/bin/sh: avm: inaccessible or not found`，与该缺陷对应。

3. **本次共存的 hook 链路没有建立（日志确认）**：配置打开，但没有 hook socket/client/frame 的成功证据。
   onAvmActive 在共存模式下让 daemon 退出；EvsFrameSource 在 gate BUSY 且 hook 无帧时只能选 none。
   录制器对象继续运行不等于倒车期间仍有真实画面；现有链路状态下不能保证连续四路视频。
   本文件缺倒车事件，以上是由已记录的启动状态推导出的预期行为，不是倒车现场实测。

4. **恢复判据偏弱（代码风险，未证实为此次黑屏原因）**：ensureDaemonAfterAvm 看到 socketAvailable 即返回，
   既有 socket 不代表 HAL 出帧。checkHealth 对已连接无帧有重启检查，但 disconnected + socket 存在会直接返回，
   可能留下只重连、不恢复生产端的状态。需倒车后 connected/lastFrame/source/PID/daemon log 联合判定。

## 推荐方案与顺序

方案 A（推荐，高把握修复已发现的软件缺陷）：

- 特权执行传递明确的成功/失败、退出状态及输出，不能用诊断字符串冒充成功。
- 恢复只在脚本成功且原厂服务后置检查通过时清 marker；连接失败必须保留状态并按预算重试。
- 先只读核验真实 root 桥接能力，失败时明确上报“共存不可用”；不能把 uid=2000 或配置开关当成功。
- 修复 shell 单引号转义，恢复 ps/lshal 等取证能力。
- 对倒车后恢复增加实际帧进展判据及有界重试；避免仅凭 socket/编码器存在报告录像正常。

方案 B（临时退路，连续录像能力不满足）：关闭 hook，保留原厂优先让路，倒车后恢复 daemon。
这只能减少 hook 接管变量，不能实现用户要求的倒车期间连续四路录像；不得作为共存完成方案。

不建议在 uid=2000 上直接执行原厂引擎控制脚本作为 root 替代：本日志已证实 su 不可用，
daemon 能直接启动不代表 stop/start 原厂服务或引擎 EGL 权限足够。

## 用例与验收

修复前先补以下失败用例：返回 `(failed: ECONNREFUSED)`、空输出、非零退出、只有成功标记但后置检查失败、
执行中途失败、命令含单引号、socket 存在但持续无帧；既有 debug 抛异常用例继续保留。

实车采集须覆盖同一次：倒车前约 30 秒、R 挡停留、退出后至少 60 秒；同时保存 App 日志、系统 logcat、
hook_trace.log、daemon 日志、引擎/daemon PID、AVM 属性、实际录像文件时间与帧数。
后续测试包记录 versionCode/versionName 与 SHA256，便于关联每轮证据；本次代码来源已由用户确认。

验收：hook 已真实供帧；倒车进入/退出帧源切换有据可查；倒车期间四路文件持续有新帧；退出后四路预览和录制恢复；
root 桥断开时保留恢复状态、不报成功、不在 AVM 活跃期间换引擎。

后续用户已授权“先用例、再代码、再模拟测试”；实施结果见同目录 results.md。代码仍未提交。
