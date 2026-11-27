
首次安装有 1 天试用；试用到期后需输入 9 位注册码激活。
# 用「应用管家」在车机上安装 EVCam（无电脑详细教程）

> 适用：其他豪越 L（VX11_A3），车机已 root。
> 工具：应用管家（能装 APK、能执行命令）+ U 盘。
> 目标：每台车一次性授权 App 的 ADB key，之后打开 App 就能录。
>
> **v113 保守模式：视频上限固定 10GB，daemon/编码 10fps，建议直接安装 v113。**
> 平台签名版不需要 ADB key 授权；普通版才需要下面的甲壳虫/应用管家命令。

---

## 一、准备

1. 把 APK 拷到 U 盘根目录：

```text
EVCam-evsrec-v1.7.3-20261125-v147-release.apk
```

2. U 盘插到车机 USB 口。
3. 确认车机上有：
   - 应用管家
   - EVCam（如果已经装过旧版，后面会处理）

---

## 二、用应用管家安装 APK

1. 打开车机上的 **应用管家**。
2. 找到 **U 盘 / 本地安装 / 安装包管理**（不同版本叫法可能不同）。
3. 找到：

```text
EVCam-evsrec-v1.7.3-20261125-v147-release.apk
```

4. 点击 **安装**。
5. 如果提示：

```text
应用已存在 / 签名冲突 / 安装失败
```

先做：

```text
应用管家 -> 已安装应用 -> EVCam -> 卸载
```

然后再安装新 APK。

> 卸载会清掉 EVCam 的旧数据，包括旧密钥；这是正常的，后面会重新激活并重新授权。

---

## 三、首次打开：1 天试用

1. 回到车机桌面，打开 **EVCam**。
2. 第一次打开直接进入主界面，自动开始 1 天试用，不需要立刻注册。
3. 试用期内可以正常录制。
4. 试用到期后会自动进入注册码页，提示：
   `1 天试用期限已届满。本软件开发投入大量时间精力，诚邀您赞助支持，输入注册码激活使用。`
5. 点 **复制安装码**，把 9 位安装码发给作者，例如：

```text
123456789
```

6. 作者返回 9 位注册码后，用数字键盘输入，再点 **激活**。
7. 显示“激活成功”后会自动进入主界面。

> 需要长授权码时，点 **使用长授权码（旧版）** 切换。

> 安装码与本次安装绑定：
> - 覆盖安装：继续有效；
> - 卸载 / 清除应用数据：安装码变化，需要重新发码。

激活成功后，再继续下面的权限和 ADB 授权步骤。

---

## 四、打开一次 EVCam，生成密钥

1. 回到车机桌面，打开 **EVCam**。
2. 第一次打开如果弹出权限：
   - 存储 / 文件：点 **允许**
   - 通知：点 **允许**
3. 等 **10~15 秒**。
4. 第一次通常会显示：

```text
EVS 启动失败：...
```

或：

```text
EVS 相机未连接
```

不用管，这是正常的。
5. 可以退出 EVCam。

这一步会生成：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pub
```

---

## 五、用应用管家执行授权命令

### 4.1 找到命令入口

打开 **应用管家**，找以下任一功能：

```text
终端
命令行
Shell
ADB 命令
执行命令
脚本执行
```

不同版本名字不一样，核心是能输入 shell 命令。

> 如果应用管家没有命令/终端功能，改用甲壳虫 ADB 助手，
> 命令完全一样。

### 4.2 先确认 root

在命令框输入：

```sh
su 0 id
```

点执行。

如果看到：

```text
uid=0(root) gid=0(root) ...
```

说明 root 可用。

如果看到：

```text
Permission denied
su: not found
```

说明这台车没有 root，或者应用管家没有拿到 root 权限，这套方案用不了。

### 4.3 执行授权命令（短命令）

新版 App 在授权失败时会自动生成：

```text
/sdcard/evcam_setup.sh
```

并在弹窗里显示一条短命令。打开应用管家/甲壳虫终端，执行：

```sh
su 0 sh /sdcard/evcam_setup.sh
```

如果提示符已经是 `#`（已经是 root），可以执行：

```sh
sh /sdcard/evcam_setup.sh
```

> 如果 App 没弹出授权窗口：先手动打开一次 EVCam，等 10 秒，
> 再去 `/sdcard/` 看是否有 `evcam_setup.sh`。没有的话用本节末尾的旧版长命令兜底。

### 4.4 成功输出

看到：

```text
INSTALL_OK
REBOOT_NOW
```

就成功了。

| 输出 | 含义 | 处理 |
| --- | --- | --- |
| `APP_NOT_INSTALLED` | APK 没装好 | 回第二步重新安装 |
| `NO_KEY` | App 还没生成 key | 手动打开 EVCam，等 10 秒，再执行一次 |
| `KEY_ALREADY_AUTHORIZED` | 之前授权过 | 直接重启车机 |
| `Permission denied` | 没有 root | 检查车机 root / 应用管家 root 权限 |
| `INSTALL_OK` 但 App 仍提示 authentication | adbd 还没读 key | 重启车机 |

<details>
<summary>旧版长命令（兜底，一般不需要）</summary>

```sh
su 0 sh -c '/system/bin/pm path com.kooo.evcam >/dev/null 2>&1 || { echo APP_NOT_INSTALLED; exit 1; }; /system/bin/pm grant com.kooo.evcam android.permission.READ_EXTERNAL_STORAGE 2>/dev/null; /system/bin/pm grant com.kooo.evcam android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null; /system/bin/am start -n com.kooo.evcam/.MainActivity >/dev/null 2>&1; /system/bin/sleep 12; K=/data/data/com.kooo.evcam/files/adb/adbkey.pub; [ -s "$K" ] || { echo NO_KEY; exit 1; }; echo >> /data/misc/adb/adb_keys; cat "$K" >> /data/misc/adb/adb_keys; echo >> /data/misc/adb/adb_keys; /system/bin/setprop persist.adb.tcp.port 5555; /system/bin/setprop service.adb.tcp.port 5555; echo INSTALL_OK; echo REBOOT_NOW'
```

</details>

---

## 六、重启车机

1. 长按车机电源键，或进设置重启。
2. 重启后 **不需要** 再打开应用管家或执行命令。

---

## 七、打开 EVCam 验证

1. 打开 **EVCam**。
2. 等 10~20 秒。
3. 顶部应该显示：

```text
EVS 出流中  帧=...
```

4. 文件开始写到：

```text
/sdcard/DCIM/EVCam_Video/
```

5. 按 Home 退到后台：
   - 通知栏出现：

```text
EVCam EVS 录制中
```

   - 文件继续增长。

---

## 八、以后怎么用

这台车以后只需要：

```text
打开 EVCam
```

不需要再执行命令。
推到后台也会继续录。

---

## 九、每台新车都要做一次

因为每台车安装后生成的 App 密钥不同，所以：

```text
装 APK
-> 打开一次 EVCam
-> 应用管家执行一次授权命令
-> 重启
-> 打开 EVCam
```

之后就不用再操作。

---

## 十、常见问题

### 1. 应用管家找不到“终端/命令”

换用 **甲壳虫 ADB 助手**，执行同一条命令。

### 2. `su 0 id` 不是 root

这台车没有 root，方案用不了。  
这套方案依赖 root 启动 EVS daemon。

### 3. 安装失败 / 签名冲突

应用管家卸载旧 EVCam，再装新 APK，然后重新做第三、四步。

### 4. App 显示“EVS 已连接，相机未出流”

可能这台车的 EVS camera id 不是 `avm`，或 HAL 不支持直接客户端。  
需要单独适配，不是安装问题。

### 5. 重启后 Wi-Fi ADB 没了

重新执行命令里的：

```sh
su 0 setprop persist.adb.tcp.port 5555
```

然后重启车机。

### 6. 想停止录制

通知栏点 **停止录制**；或：

```sh
su 0 am force-stop com.kooo.evcam
su 0 killall evs_camera_daemon
```

---

## 十一、安全提醒

App 的私钥在：

```text
/data/data/com.kooo.evcam/files/adb/adbkey.pk8
```

公钥已加入：

```text
/data/misc/adb/adb_keys
```

这相当于给 App 一个本地 root shell 通道。  
车辆转手或不用时，建议卸载 App，并从 `adb_keys` 删除对应公钥。

---

## 十二、零命令安装（可选，平台签名版）

上面的流程仍然需要每台车跑一次 `su 0 sh /sdcard/evcam_setup.sh`。
如果想让车主**只装 APK，什么命令都不用跑**，可以用平台签名变体。

前提：车机是 test-keys（本车 `ro.build.tags=test-keys`），
平台签名证书为 `c8a2e9bc...`（AOSP platform 公共测试签名）。

1. 准备 AOSP 公共平台密钥（电脑上）：

   ```text
   platform.pk8
   platform.x509.pem
   ```

   来源：AOSP `build/target/product/security/`（android11-release 分支）。

2. 生成 keystore：

   ```bash
   ./tools/make_platform_keystore.sh /path/to/platform-keys
   ```

3. 构建平台签名 APK：

   ```bash
   cd EVCam
   JAVA_HOME=... ./gradlew :app:assemblePlatformRelease
   ```

   输出：

   ```text
   app/build/outputs/apk/platform/release/app-platform-release.apk
   ```

   已经构建好的平台版（2026-11-22）：

   ```text
   EVCam-evsrec-v1.7.3-platform-20261125-v147-release.apk
   versionCode 147
   SHA-256: 5126965fd30682785955ef9db9b45503c33ab2103a3668b506866e67d2a49183
   签名证书 SHA-256: c8a2e9bc...（与车机平台签名一致）
   ```

4. 如果原来装的是普通版：先卸载旧 EVCam（签名和 uid 都变了；/sdcard 录像不受影响）。
   如果原来已经是平台版：直接覆盖安装 v113 即可，不用卸载。

5. 用应用管家安装 `app-platform-release.apk`，打开即可。
   这个包声明 `sharedUserId=android.uid.shell`，App 进程属于 shell 组，
   可以直接执行 `su`，**不需要 adb key、不需要 5555、不需要终端命令**。

验证：

```bash
adb shell dumpsys package com.kooo.evcam | grep userId
# 期望 userId=2000（shell）
adb logcat -s EvsCaptureStarter | grep "direct su"
# 期望 direct su available=true
```

注意：

- 平台签名 APK 不能和普通 APK 互相覆盖安装，切换时必须先卸载。
- 如果车机不是 test-keys，或平台签名不是 AOSP 公共 platform 证书，
  这个包会安装失败（签名/共享 uid 不匹配），继续用普通 APK + 短命令即可。
