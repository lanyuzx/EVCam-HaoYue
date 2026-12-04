# EVCam AVM Hook Magisk module (23 款 VF11-A2 / IHU518G)

通过 `@evcam_avm` 输出四路 1280×800 YUYV。开机加载为停车测试方案；构建、安装、验收及回退见 [开机方案](../../docs/23款_AVM开机方案.md)。仓库内旧 ZIP 不用于本次测试。

## 结构

```text
module.prop
customize.sh
service.sh
system/vendor/bin/ecarx_avm              # wrapper：设置 LD_PRELOAD 后 exec .real
system/vendor/bin/ecarx_avm.real         # 原厂 ecarx_avm 二进制
system/vendor/lib64/evcam_avm_hook.so    # hook（新增文件，不覆盖原库）
```

## 启动时序

这台车机的 `ecarx_avm` 启动早于 Magisk 挂载模块 overlay，第一次运行的是
原厂二进制。实车日志还显示 AVM 的启动时刻并不固定：一次是开机约 31 分钟，
另一次比相机 HAL 早上约 32 分钟。因此固定「开机完成后重载一次」都会漏掉。

`v4-follow-test` 的 `service.sh` 在开机完成后持续跟随原厂 AVM（每 5 秒检查一次），直到本次开机中 hook 接入为止：

- 只要 `@evcam_avm` 还没监听，就继续等待；原厂 AVM 在本次开机任意时刻启动都会被检查到。
- 只有当前进程的 `/proc/<pid>/exe` 指向模块 wrapper（说明它是覆盖生效后新启动的），
  且 `@evcam_avm` 尚未监听时，才通过 init `stop/start` 重载一次。
- 重载前用两次新鲜状态快照确认 P 挡、零车速、无倒车/软件 AVM、原厂影像未开启；
  任一项不满足或正在行驶都不动原厂进程。
- AVM 长时间缺席时，脚本记录一次状态并停止检查，避免空转。
- 开机就启动、启动早于 overlay 的原厂 AVM 不会被重载，保留原厂影像。

第二次启动由 init 执行到模块 wrapper：

```sh
export LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
exec /vendor/bin/ecarx_avm.real "$@"
```

hook 监听 `@evcam_avm`。重载期间原厂影像可能短暂不可用，不能在行驶或使用原厂影像时测试。

## 安装

停车并确认不使用原厂影像后，通过 Magisk 安装 `build/avm-follow-test/evcam_avm_hook_follow_test.zip`，再重启车机验收：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools/build_avm_manual_test.ps1 -NdkPath 'D:\GREEY\SDK\ndk\28.2.13676358' -Follow
```

安装后重启，启动阶段保持 P 挡、零车速，不打开原车 360 或倒车影像。

## 验证

```bash
adb shell 'su -c "ps -A | grep ecarx_avm"'
# 期望：ecarx_avm.real

adb logcat -d -s AvmHook | tail
# 期望：patched LiteCameraFrame vtable slot 9 -> ...
#       listening @evcam_avm

adb logcat -d -s EvsRawClient | tail
# 期望：connected to @evcam_avm，frames cam0/1/2/3 持续增长
```

## 回退

AVM 起不来或 360 异常时：

```bash
adb shell 'su -c "touch /data/adb/modules/evcam_avm_hook/disable"'
adb reboot
```

或删除模块目录：

```bash
adb shell 'su -c "rm -rf /data/adb/modules/evcam_avm_hook"'
adb reboot
```

## 注意

- hook 只拦截 `LiteCameraFrame::getImgBuffer()` 并复制帧，原返回值不变。
- 模块用 Magisk overlay 增加文件，不修改 /vendor 分区本身。
- `service.sh` 只通过 init `stop/start` 重启 AVM，绝不 `kill -9`；
  stop 超时/发现重复实例时拒绝再起第二个，避免相机争抢。
- 开机测试模块日志：`/data/adb/evcam_avm_boot.log`。
- 进入 Magisk 安全模式时 wrapper 不生效，原生 AVM 正常，但 EVCam 会等待 hook。
- 手动 `killall ecarx_avm` 可能导致 MTK ISP pipe 卡住（需重启车机）；
  安全重启用 `avm_probe/restart_avm_safe.sh`。
- 详细原理、探测数据与 EVCam 改动见
  [`docs/23款VF11-A2_AVM_HOOK.md`](../../docs/23款VF11-A2_AVM_HOOK.md)。
