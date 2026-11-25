# 不用电脑：车机上用甲壳虫 + 应用管家安装

> 适用：其他豪越 L（VX11_A3），车机有 root，车机上能运行甲壳虫 ADB 助手。
> 目标：每台车一次性授权 App 的 ADB key，之后打开 App 就能录。
>
> **v113 保守模式：视频上限固定 10GB，daemon/编码 10fps，建议直接安装 v113。**

## 准备

> 如果使用平台签名版 APK（文件名含 `-platform-`），只需要安装、打开一次，
> 不需要甲壳虫命令授权；读完第一步即可跳到“打开 EVCam 验证”。

1. 把 APK 拷到 U 盘：
   ```text
   EVCam-evsrec-v1.7.3-20261123-v113-release.apk
   ```
2. U 盘插到车机。
3. 车机上确认有：
   - 应用管家（装 APK 用）
   - 甲壳虫 ADB 助手（执行 shell 命令用）

## 第一步：安装 APK

1. 打开 **应用管家**。
2. 找到 U 盘里的 `EVCam-evsrec-v1.7.3-20261123-v113-release.apk`。
3. 点击安装。
4. 如果提示“签名冲突 / 已存在”：
   - 先在应用管家里卸载旧的 `EVCam`；
   - 再安装新 APK。
   - 卸载会清数据，密钥会重新生成，后面照常授权即可。

## 第二步：打开一次 EVCam，生成密钥

1. 在车机桌面打开 **EVCam**。
2. 等 10 秒左右。
3. 不需要管它提示什么（第一次通常会提示“EVS 启动失败”或“相机未连接”）。
4. 退出 EVCam。

这一步会生成：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pub
```

## 第三步：用甲壳虫执行一条命令

1. 打开 **甲壳虫 ADB 助手**。
2. 连接本机车机（如果它要求无线调试/端口，按它提示打开）。
3. 找到 **终端 / Shell / ADB 命令** 入口。
4. 如果提示符是 `$`，先输入：
   ```sh
   su 0 id
   ```
   看到：
   ```text
   uid=0(root) ...
   ```
   说明 root 可用。
5. 然后**整行复制**下面这一条，粘贴到甲壳虫终端里执行：

```sh
su 0 sh -c 'echo >> /data/misc/adb/adb_keys; cat /data/data/com.kooo.evcam/files/adb/adbkey.pub >> /data/misc/adb/adb_keys; echo >> /data/misc/adb/adb_keys; setprop persist.adb.tcp.port 5555; setprop service.adb.tcp.port 5555; echo INSTALL_OK'
```

正常会输出：

```text
INSTALL_OK
```

如果提示符已经是 `#`（已经是 root），可以不加 `su 0 sh -c`，直接执行：

```sh
echo >> /data/misc/adb/adb_keys; cat /data/data/com.kooo.evcam/files/adb/adbkey.pub >> /data/misc/adb/adb_keys; echo >> /data/misc/adb/adb_keys; setprop persist.adb.tcp.port 5555; setprop service.adb.tcp.port 5555; echo INSTALL_OK
```

> 重复执行会追加重复 key，不影响使用。  
> 如果想让 key 不重复，可以用带 grep 的长版本（略）。

## 第四步：重启车机

1. 重启车机（长按电源/重启）。
2. 重启后不用再打开甲壳虫。
3. 直接打开 **EVCam**。
4. 等 10~20 秒，顶部应显示：

```text
EVS 出流中  帧=...
```

并且开始写文件：

```text
/sdcard/DCIM/EVCam_Video/
```

## 第五步：以后

这台车以后只需要：

```text
打开 EVCam
```

不需要再执行任何命令。

推到后台也会继续录，通知栏有“EVCam EVS 录制中”。

## 常见问题

### 甲壳虫里 `su 0 id` 不是 root

这台车没有 root，或者甲壳虫没有拿到 shell 权限。  
这套方案要求车机可以 root，否则不能用。

### 命令输出 `INSTALL_OK`，但打开 App 还是“EVS 启动失败：authentication”

- 重启车机；
- 或重新在甲壳虫里执行一次第三步；
- 确认 `/data/misc/adb/adb_keys` 里有 `unknown@unknown` 那一行。

### App 提示“EVS 已连接，相机未出流”

- 这台车的 EVS camera id 可能不是 `avm`；
- 或 EVS HAL 不接受直接客户端；
- 需要看日志，可能需要按车型重新适配 daemon。

### App 装不上 / 签名冲突

在应用管家里卸载旧 EVCam，再装新 APK。  
卸载后重新做第二步和第三步。

### 重启后 Wi-Fi ADB 没了

`persist.adb.tcp.port=5555` 没设置成功。  
用甲壳虫再执行一次：

```sh
su 0 setprop persist.adb.tcp.port 5555
```

然后重启。

## 安全提醒

App 的私钥在：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pk8
```

公钥已加入 `/data/misc/adb/adb_keys`。  
这相当于给 App 一个本地 root shell 通道。  
车辆转手或不用时，建议卸载 App，并从 `adb_keys` 删除对应公钥。
