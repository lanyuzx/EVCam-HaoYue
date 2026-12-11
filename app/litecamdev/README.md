# 23 款豪越 L：实机数据提取

23 款的后续改动只依据车机实际数据，不靠推测。车连上后跑一次脚本，把需要的文件一次拉全。

## 一条命令拿全

```bash
# 1. 脚本推到车机
adb push tools/pull_23_model_facts.sh /data/local/tmp/

# 2. 车机上执行（需要 root）
adb shell "su -c 'sh /data/local/tmp/pull_23_model_facts.sh'"

# 3. 拉回本地
adb pull /sdcard/evcam_dump evcam_dump
```

脚本是**只读**的：只拷贝文件、读属性、抓日志，不改车机任何东西。

## 采集内容

| 文件 | 内容 | 用来判断 |
|---|---|---|
| `device.txt` | `id`、`uname`、全部 `getprop` | 设备身份 |
| `car_model.txt` | 产品型号相关属性 | 23 款 vs 24 款分流 |
| `liblitecamdev.so` | hook 的目标库 | 符号是否支持 |
| `lib_location.txt` | 库的实际路径 | 确认它装在哪 |
| `vendor_listing.txt` | `/vendor/lib64`、`/vendor/bin` 清单 | 走哪条采集路径 |
| `module.txt` | 模块目录、`module.prop`、wrapper、hook so、Magisk 版本 | 模块有没有正确安装 |
| `runtime.txt` | 相关进程、pidof、abstract socket | 谁是采集端 |
| `avm_process.txt` | AVM 进程 cmdline、加载的库、`LD_PRELOAD` | hook 有没有注入成功 |
| `symbols.txt` | hook 需要的符号是否存在 | **兼容性的客观结论** |
| `logcat_avm.txt` | AVM / LiteCamera 相关日志 | 运行时错误 |
| `ecam_logs.txt` | EVCam 自己的模块日志 | 安装/启动过程 |

## symbols.txt 怎么读

```
PRESENT _ZTVN3Mtk15LiteCameraFrameE
PRESENT _ZN3Mtk15LiteCameraFrame12getImgBufferEv
MISSING _ZN3Mtk15LiteCameraMgr10openCameraEi
```

- 前两个都 `PRESENT` → hook 原理可用
- 任一 `MISSING` → 这批车的采集实现变了，需要重新适配
- `library not found on this unit` → 这台车根本没有 LiteCamera 架构

## 同时请附上

新版 APK 导出的 `capture_probe_*.txt`。里面有一行 `通道=AVM` 或 `通道=EVS`，能确认分流判断是否正确。

## 注意

- 厂商库是固件的一部分，**不随 APK 分发，也不推回 `/vendor`**。
- `app/litecamdev/*.so` 已在 `.gitignore` 里排除。
- 没有库也能正常构建，`probeLiteCamDevSymbols` 任务会跳过。
