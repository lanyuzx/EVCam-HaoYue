# 原厂 360 帧旁路（实验）

> 分支 `feature/avm-hook-share`。只在平台版 / 有 root 的车机上使用。
> 目标：原车 360 正常显示时，把 `evsrenderengine` 收到的四路横幅旁路给 EVCam。
> 这不是正式功能，默认不要集成到发布包。

## 原理

`libevs_hook.so` 通过 `LD_PRELOAD` 注入 `evsrenderengine`，拦截 `StreamHandler::deliverFrame` 里的 `hidl_handle::operator=`，读取 EVS 的 5120×800 横幅，按 40 字节头 + YUYV 四路发送到抽象 socket。

- 不打开、不占用 EVS camera；
- 原生 360 仍由厂商引擎渲染；
- 默认 socket `evcam_evs`，实验脚本使用 `evcam_evs_hook`；
- 默认 100 ms 间隔、不限帧数。

## 构建

```bash
cd avm_probe
./build_evs_hook.sh      # 生成 libevs_hook.so
./build_hook_reader.sh   # 生成 hook_reader（测试客户端）
```

## 启动 / 停止

```bash
cd avm_probe
ADB_SERIAL=172.20.10.2:5555 ./start_hook_share.sh
# 触发 360 后测试：
adb -s 172.20.10.2:5555 shell '/data/local/tmp/hook_reader 20 evcam_evs_hook'
ADB_SERIAL=172.20.10.2:5555 ./stop_hook_share.sh
```

可调环境变量：

- `EVCAM_HOOK_SOCKET`：socket 名，默认 `evcam_evs_hook`；
- `EVCAM_HOOK_INTERVAL_MS`：发送间隔，20–1000，默认 100；
- `EVCAM_HOOK_MAX_FRAMES`：每机位帧数上限，0 为不限。

启动脚本会先 `stop evsapp; stop evsrenderengine`，再启动 hooked 引擎和 stock `evsapp`；任一步失败会自动调用停止脚本恢复 stock。

## 已验证（2026-12-05，VX11_A3）

- 原生 360 正常显示；
- `evcam_evs_hook` 连续 25 秒收到四路帧，约 11–15 fps/路，1280×800；
- 停止后 stock `evsrenderengine` / `evsapp` 恢复，360 重新出流；
- stock 引擎无 `LD_PRELOAD`。

## 风险

- 接管原厂引擎期间，hook 失效可能影响 360/倒车影像；必须保留 stock 回退。
- 厂商 OTA 可能改变 GOT 布局；升级后需重新验证。
- 开机自启、单实例守护、与 daemon 的帧源切换尚未实现。
- 不要把此脚本和正式录像逻辑混在一起发布。
