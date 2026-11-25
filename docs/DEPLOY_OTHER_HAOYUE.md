# 其他豪越 L（VX11_A3）安装说明

> 适用：同型号 VX11_A3 / 豪越 L，Android 11，arm64，有 root ADB。
> 当前 APK 示例：`EVCam-evsrec-v1.7.3-20261123-v113-release.apk`（v113，普通版）
>
> v113 保守模式：视频上限固定 10GB，daemon/编码 10fps，建议直接使用 v113。
> 如果使用平台签名版（`...-platform-...-v113-release.apk`），可直接覆盖安装并打开一次，
> 跳过下文 2.2 / 2.3 的 ADB key 授权。

## 1. 前提

每台车需要满足：

- 车型 VX11_A3 / 豪越 L，Android 11；
- 车机可以 `adb root`（userdebug / test-keys）；
- EVS HAL 是 `android.hardware.automotive.evs@1.0`；
- 摄像头 ID 包含 `avm`（或至少一个可用 EVS camera）；
- `persist.adb.tcp.port=5555`，让 App 能通过 `127.0.0.1:5555` 启动 daemon。

如果车机没有 root，或者不是同一个 EVS HAL，这套 APK 不能直接用。

## 2. 每台车一次性步骤

### 2.1 安装

```bash
adb install -r -d EVCam-evsrec-v1.7.3-20261123-v113-release.apk
```

如果提示签名冲突（车上已有其他签名的 EVCam）：

```bash
adb uninstall com.kooo.evcam
adb install -d EVCam-evsrec-v1.7.3-20261123-v113-release.apk
```

卸载会清掉 App 数据，密钥会重新生成，后面要重新授权。

### 2.2 首次打开，生成 App 的 ADB 密钥

```bash
adb shell am start -n com.kooo.evcam/.MainActivity
```

等 5~10 秒。App 会尝试启动 daemon，此时通常会失败（key 未授权），
但会生成：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pub
```

### 2.3 授权密钥

```bash
adb root
adb shell 'cat /data/data/com.kooo.evcam/files/adb/adbkey.pub'
```

把输出（一行，结尾是 `unknown@unknown`）追加到：

```text
/data/misc/adb/adb_keys
```

命令：

```bash
KEY=$(adb shell 'cat /data/data/com.kooo.evcam/files/adb/adbkey.pub' | tr -d '\r')
adb shell "grep -qF '$KEY' /data/misc/adb/adb_keys 2>/dev/null || echo '$KEY' >> /data/misc/adb/adb_keys"
```

同时确保 TCP 5555 持久化：

```bash
adb shell 'setprop persist.adb.tcp.port 5555'
adb shell 'getprop persist.adb.tcp.port'
# 期望输出 5555
```

### 2.4 让 adbd 重新读取密钥

两种方式：

**方式 A：USB 连接（推荐）**

```bash
adb shell 'stop adbd; start adbd'
adb wait-for-device
```

USB 会自动重连；然后可以拔掉 USB。

**方式 B：重启车机（Wi-Fi 连接时推荐）**

```bash
adb reboot
```

重启后 `persist.adb.tcp.port=5555` 会让 adbd 恢复 Wi-Fi ADB，密钥也会加载。
如果重启后 Wi-Fi ADB 没回来，用 USB 跑一次：

```bash
adb tcpip 5555
```

### 2.5 再次打开 App

```bash
adb shell am force-stop com.kooo.evcam
adb shell am start -n com.kooo.evcam/.MainActivity
```

正常会看到：

```text
EVS 出流中  帧=...
```

并开始四路录制。

## 3. 验证命令

```bash
# daemon 是否在跑
adb shell 'pidof evs_camera_daemon'

# socket 是否监听
adb shell 'ss -xlnp 2>/dev/null | grep evcam'

# 录制服务是否前台
adb shell 'dumpsys activity services com.kooo.evcam | grep -A3 EvsRecordingService'

# 状态
adb shell 'uiautomator dump /sdcard/window.xml >/dev/null 2>&1; cat /sdcard/window.xml | grep -oE "text=\"[^\"]+\"" | grep EVS'

# 录像文件
adb shell 'ls -lh /sdcard/DCIM/EVCam_Video | tail'
```

## 4. 常见问题

### `EVS 启动失败：authentication...`

App 的 key 没被 adbd 接受：

- 重新执行 2.3；
- 确认 `adb_keys` 里有 `unknown@unknown` 那一行；
- 重启 adbd 或车机。

### `EVS 启动失败：Permission denied`

- 车机没有 root，或 `su` 不可用；
- 确认 `adb root` 成功、`adb shell id` 是 uid=0。

### `EVS 已连接，相机未出流`

- 这台车的 EVS camera id 不是 `avm`，或 HAL 不接受直接客户端；
- 看 `adb logcat -s EvsCameraDaemon`；
- 可能需要按该车型的 camera id / banner 布局重新适配 daemon。

### App 装不上 / 签名冲突

```bash
adb uninstall com.kooo.evcam
adb install -d EVCam-evsrec-v1.7.3-20261123-v113-release.apk
```

卸载后要重新授权 key。

### 重启车机后不录

打开一次 App。daemon 和录制服务需要 App 启动一次才会拉起；
目前还没有做开机自启。

## 5. 安全说明

App 的私钥在：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pk8
```

公钥在 `/data/misc/adb/adb_keys`。  
任何能读取该私钥的进程都可以通过本地 ADB 获得 root shell。
这是个人车机开发用途；车辆转手或不用时，建议删除 `adb_keys` 里对应公钥并卸载 App。

## 6. 批量部署脚本

项目里提供了 `tools/deploy_haoyue.sh`，可以自动完成安装、生成 key、追加 key。
`stop adbd` / 重启需要人工确认，脚本会提示。
