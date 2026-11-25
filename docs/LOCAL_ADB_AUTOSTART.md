# App 启动时自动拉起 EVS 采集（本地 ADB 方案）

> 2026-11-20 实车验证通过
> 对应 APK：`1.7.3-test-11202105`（versionCode 95）

## 1. 背景

EVCam 是普通 App（uid `u0_a140`），不能执行 `/system/xbin/su`：

```text
-rwsr-x--- 1 root shell /system/xbin/su
```

App 不在 `shell` 组，所以无法自己启动：

```bash
stop evsapp; stop evsrenderengine
LD_PRELOAD=/data/local/tmp/libevs_hook.so /system/bin/evsrenderengine
```

但车机的 adbd 监听 `5555`，且 shell 用户属于 `shell` 组，可以执行 `su 0`。
于是 App 通过**本地 ADB** 连接 `127.0.0.1:5555`，用 `shell:su 0 sh ...`
执行 root 脚本。

## 2. 工作流程

打开 App：

```text
EvsRawClient 先尝试连接 @evcam_evs
  -> 2.5 秒内没连上
  -> EvsCaptureStarter:
       1. 把 assets/evs_hook/libevs_hook.so 复制到
          /sdcard/Android/data/com.kooo.evcam/files/evs_hook/
       2. 写 start_evs_capture.sh
       3. AdbLocalShell 连接 127.0.0.1:5555
       4. 执行 shell:su 0 sh <脚本>
       5. 脚本 stop/start 带 LD_PRELOAD 的 evsrenderengine / evsapp
  -> EvsRawClient 下一次重连成功
  -> EvsRecordingManager 收到第一帧后自动开始四路录制
  -> requestNativeAvm() 触发出流
```

## 3. 一次性授权（关键）

App 首次启动会生成自己的 ADB 密钥：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pk8      （私钥，PKCS8）
/data/data/com.kooo.evcam/files/adb/adbkey.pub.der  （公钥，X509）
/data/data/com.kooo.evcam/files/adb/adbkey.pub      （ADB 格式，给 adb_keys 用）
```

需要把 `adbkey.pub` 的内容追加到车机：

```text
/data/misc/adb/adb_keys
```

2026-11-20 已执行过一次，内容已持久化在 `/data`，重启不丢。

### 重新安装 App 后

卸载/清除数据会重新生成密钥，需要再次授权：

```bash
adb root
adb shell 'cat /data/data/com.kooo.evcam/files/adb/adbkey.pub' \
  >> /data/misc/adb/adb_keys
adb shell 'stop adbd; start adbd'
```

注意：`stop adbd; start adbd` 会让 Wi-Fi ADB 的 5555 端口暂时关闭，
可能需要 USB 重新 `adb tcpip 5555`，或者重启车机。
更稳的做法是**先 USB 连接再改**，避免把自己关在外面。

## 4. 实车验证结果（2026-11-20 21:06）

打开 App 后，未手动运行任何脚本：

```text
状态条：EVS 出流中  帧=79/70/45/95
socket：@evcam_evs 监听，evsrenderengine 带 hook
录像：/sdcard/DCIM/EVCam_Video/20261120_210615_*.mp4
车机 UI：返回桌面、打开设置均正常
```

说明：

- App 自己成功启动了 hooked 引擎；
- 四路帧持续进入；
- 自动录制已开始；
- 车机原生 UI 没有被这次启动破坏（重启后 stock 服务正常）。

## 5. 安全说明

App 的私钥在 App 私有目录，公钥在 `/data/misc/adb/adb_keys`。
任何能读取该私钥的进程都可以通过本地 ADB 获得 root shell。
这是为了绕过“App 不能执行 su”的限制，属于个人车机开发用途；
如果在意安全，应在不用时移除 `adb_keys` 中对应的公钥，或卸载 App。

## 6. 故障排查

### 状态条显示“EVS 启动失败：…authentication…”

App 的 key 没被 adbd 接受：

```bash
adb root
adb shell 'grep -c "unknown@unknown" /data/misc/adb/adb_keys'
# 没有就重新追加 App 的 adbkey.pub
adb shell 'stop adbd; start adbd'
```

### 状态条显示“EVS 相机未连接”

- 本地 ADB 没通：`adb shell 'nc -z 127.0.0.1 5555'`
- hook 没起来：`adb shell 'pidof evsrenderengine'`、`ss -xlnp | grep evcam`
- 看日志：`adb logcat -d | grep -E "AdbLocalShell|EvsCaptureStarter"`

### 车机 UI 异常

hook 会重启 `evsapp` / `evsrenderengine`，短时间内 360/桌面可能闪烁。
如果出现异常，恢复原生：

```bash
cd /Users/lanlan/Desktop/吉利汽车/EVCam/EVCam
./avm_probe/stop_evs_capture.sh
```

或直接重启车机。
