# 实施与模拟验证记录

## 执行顺序

1. 先写 test-plan.md（R01–R15）及 EvsCommandResultTest、EvsFrameRecoveryPolicyTest。
2. 首轮执行因待实现类不存在而编译失败，证实测试先于实现。
3. 实现控制命令结果协议、root 预检、恢复确认、控制锁、无帧恢复策略。
4. 补真实 shell 场景及源级接线检查，运行全量 JVM 单测、Android 构建与模拟器故障注入。

## 代码行为

- 新增 EvsCommandResult：随机请求尾标记 + 退出状态；没有完整尾标记即失败。
  修复嵌套 shell 单引号；诊断字符串接口保留，控制器改走严格接口。
- hook 接管前检查实际 root 身份，失败不接管；已有未完成恢复先处理，未成功不开始新接管。
- marker 在首次破坏性操作前写入，失败阻止接管。所有 controller 实例使用同一进程级控制锁；
  推迟恢复也经过此锁，避免旧任务与新接管交错。
- 恢复脚本检查 init 服务状态与进程后再报 HOOK_STOPPED；执行失败、非零退出、后置检查失败均保留 marker/恢复状态。
- restoreIfHooked 仅确认恢复成功才返回 true；救场失败保留恢复任务，AVM 活跃时推迟。
- adbd 启动记录退出码/错误，端口有界重连；不再将尝试开启端口等同于 root 已就绪。
- 空闲时持续无帧会经过宽限期和原有冷却触发 daemon 恢复，即使 socket 仍存在；AVM BUSY 不重启。
- debug 专用 debug.evcam.control_fail 模拟 ECONNREFUSED，release 由既有 DEBUG 门控禁用。

## 已执行结果

全量 JVM：53 项，51 通过、2 原有 LicenseRecoveryTest 跳过、0 失败。
新增/扩展：命令结果 8、真实主机 shell 5、帧恢复策略 5、控制路径源级接线 2，共 20 项。
不能将 53 项写成“53/53 全通过”，也不能把源级断言当多线程行为验证。

真实 shell 场景使用 Git Bash stdin 输入双层 sh -c，测试管道/单引号、非零退出、失败输出、成功/失败后置检查。
首轮 -c 参数在 Windows CreateProcess 上被二次解释而失败；改用 stdin 后通过，未放宽生产协议判据。

模拟器 Pixel_API34：tools/evcam_recovery_bench/run.ps1 调用当前 APK 中的真实 controller。
以 debug control_fail 注入返回失败，R08 无新 marker；R01 恢复返回 false 且 marker 保留；真实重试线程两次失败后超时，marker 仍保留。
见 android-recovery-log.txt 末尾对应 ECONNREFUSED / retry / timeout 记录。
早期 app_process harness 因 Looper/Context 不完整失败，不算 App 崩溃或用例通过；已修正测试上下文。
仅 app_process 模拟执行，不等同于普通 App zygote 域或真实 root/EVS 能力验证。

构建：standardDebug、platformRelease 通过（最终构建输出 build-and-tests.txt）。
assets 保持原厂 daemon 85,024 B、hook 69,544 B，本次未替换 mock daemon 或修改 hook 二进制。

## 覆盖边界与待实车

- R01–R07：协议/真实 shell；R08：controller 模拟器注入；R09：marker 前置源级检查，进程中途被杀未实测；
  R10：锁与恢复阻止接管的源级检查，尚无完整并发压力；R11–R13：纯策略模拟，未覆盖真实 HAL；
  R14：实现端口重试，实际 ROM 自启 adbd、认证状态与跨重启仍需实车；R15：实车 BLOCKED。
- 无帧恢复目前按客户端最近帧状态判断，尚未实现逐机位录像写入进展的完整验收，不能声称四路连续录像已修好。
- 没有新增 root helper，没有修改 init/系统分区，没有保证 App 能在该 ROM 获得原本不存在的权限。
- hook 性能/消费者冻结、切源 ≤200ms、50 次倒车、实际四路文件连续性需实车采集验证。
- 本轮不提交、不推送，测试包仅用于上机验证。
