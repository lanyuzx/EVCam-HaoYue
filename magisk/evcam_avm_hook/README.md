# EVCam AVM Hook Magisk module (23 款 VF11-A2 / IHU518G)

开机自动把 EVCam 的帧捕获 hook 加载进 `ecarx_avm`，通过抽象 socket
`@evcam_avm` 输出四路 1280×800 YUYV，原生 360 不受影响。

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
原厂二进制。因此 `service.sh` 会在 `sys.boot_completed` 后执行一次：

```sh
stop ecarx_avm
sleep 2
start ecarx_avm
```

第二次启动由 init 执行到模块 wrapper：

```sh
export LD_PRELOAD=/vendor/lib64/evcam_avm_hook.so
exec /vendor/bin/ecarx_avm.real "$@"
```

hook 监听 `@evcam_avm`，原生 360 正常。原生 360 会因此中断约 3–5 秒。

## 安装

v144 起模块已内置在 APK 中，首次启动 EVCam 时点「安装 / 修复」即可，
不需要再单独推送 zip。

> 维护提醒：`app/src/main/assets/avm_hook/evcam_avm_hook.zip` 是本模块的
> 内置副本。修改模块后必须重新打包并覆盖该文件，否则 App 内置安装的仍是旧版本。

手动安装（旧版本或内置安装失败时）：

```bash
adb push evcam_avm_hook.zip /data/local/tmp/
adb shell 'su -c "magisk --install-module /data/local/tmp/evcam_avm_hook.zip"'
adb reboot
```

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
- 模块日志：`/data/local/tmp/evcam_avm_module.log`。
- 进入 Magisk 安全模式时 wrapper 不生效，原生 AVM 正常，但 EVCam 会等待 hook。
- 手动 `killall ecarx_avm` 可能导致 MTK ISP pipe 卡住（需重启车机）；
  安全重启用 `avm_probe/restart_avm_safe.sh`。
- 详细原理、探测数据与 EVCam 改动见
  [`docs/23款VF11-A2_AVM_HOOK.md`](../../docs/23款VF11-A2_AVM_HOOK.md)。
