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
原厂二进制。`service.sh` 在 `sys.boot_completed` 后检查固件、覆盖文件、进程和停车/影像状态，满足条件才通过 init 重载一次。

第二次启动由 init 执行到模块 wrapper：

```sh
export LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
exec /vendor/bin/ecarx_avm.real "$@"
```

hook 监听 `@evcam_avm`。重载期间原厂影像可能短暂不可用，不能在行驶或使用原厂影像时测试。

## 安装

停车并确认不使用原厂影像后，通过 Magisk 安装 `build/avm-boot-test/evcam_avm_hook_boot_test.zip`，再按开机方案验收。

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
