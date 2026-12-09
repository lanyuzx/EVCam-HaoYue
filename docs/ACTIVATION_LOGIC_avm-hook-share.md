# EVCam 激活逻辑说明（`origin/feature/avm-hook-share`）

> 本文档描述 `feature/avm-hook-share` 分支上的离线授权机制。
> 阅读对象：维护者。不包含密钥本身。
>
> 分支提交：`6381d01`（`[规范] 更新排障流程：先方案、ADB取证、经验判定`）

---

## 1. 总体设计

**离线、设备绑定、无服务器。**

```
用户首次打开 App
      │
      ▼
生成「安装码」（9 位数字，设备相关）
      │
      ▼
车主把安装码发给作者
      │
      ▼
作者用 keygen.py 生成「注册码」（9 位数字）
      │
      ▼
车主在 App 输入注册码 → 校验通过 → 永久授权
```

两条数字串：

| 名称 | 长度 | 用途 | 是否需要保密 |
|---|---|---|---|
| 安装码 | 9 位数字 | 标识这台车机的这次安装 | 否，可公开给作者 |
| 注册码 | 9 位数字 | 激活凭据，由安装码推导 | 是，等同授权本身 |

两者都是纯数字，便于车主复制、口述、发微信。

**没有万能码。** 代码注释明确写着：固定万能码、旧 6 位码、ECDSA 长授权码均已移除。

---

## 2. 安装码怎么生成

文件：`LicenseManager.getInstallCode()`

```java
安装码 = SHA-256("evcam-install-v2|" + installId + deviceHash)[0..8] % 1e9
```

两个输入：

**① `installId`（8 字节随机数）**

- 首次调用时 `SecureRandom` 生成，存 `SharedPreferences("license").install_id`（Base64 URL-safe 无填充）；
- 作用：同一台车机重装 App 后，若 installId 丢失，安装码会变——这是为了避免破解者伪造安装码。

**② `deviceHash`（4 字节）**

```java
SHA-256(ANDROID_ID + "|" + Build.SERIAL + "|" + Build.MODEL + "|" + Build.MANUFACTURER)[0..3]
```

- 绑定硬件信息，换了车机安装码就不同；
- 任何异常都退化为 `{0,0,0,0}`，不会崩溃。

**结果格式化**：`String.format("%09d", value)`，不足 9 位左补零。

**缓存**：生成后写入 `install_code_v2`，之后直接读取。若读到的不是 9 位数字，会先尝试从重装凭据恢复（见第 5 节）。

---

## 3. 注册码怎么生成和校验

### 生成（作者端，`tools/license/keygen.py`）

```python
mac   = HMAC-SHA256(secret, "evcam-short-v1|" + 安装码)
value = int.from_bytes(mac[:4], 'big') % 1_000_000_000
注册码 = f"{value:09d}"
```

用法：

```bash
python3 keygen.py 123456789                    # 生成
python3 keygen.py 123456789 --verify 987654321 # 校验
python3 keygen.py --clipboard --copy           # macOS 剪贴板
```

### 校验（App 端，`LicenseManager.matchesShortCode()`）

```java
byte[] input   = 用户输入.getBytes(ASCII)
String current = computeShortCode(安装码)     // 与 keygen.py 完全相同的算法
return MessageDigest.isEqual(input, current.getBytes(ASCII));
```

注意三点：

1. **常量时间比较**（`MessageDigest.isEqual`），防时序攻击；
2. **只接受 9 位纯数字**，其它格式一律返回「请输入 9 位数字注册码」；
3. 输入会先做归一化：去掉 `\r`、`\n`、空格。

### 密钥来源

```
app/build.gradle.kts
  ├─ privateConfig = 读取 build.properties
  ├─ legacySecret  = license.secret（必须 64 位十六进制，否则构建失败）
  └─ buildConfigField("String", "LEGACY_LICENSE_SECRET", "\"$legacySecret\"")

LicenseManager.SHORT_SECRET_HEX = BuildConfig.LEGACY_LICENSE_SECRET
keygen.py.load_secret()         = $EVCAM_PRIVATE_DIR/build.properties 的 license.secret
```

- 密钥**不写在源码里**，来自本地私有配置（`build.properties` 不在仓库中）；
- Secret 为空时 `matchesShortCode()` 直接返回 false——**即使校验逻辑被绕过，也不会意外放行**；
- 构建时强校验：`require(legacySecret.isEmpty() || matches("[0-9a-fA-F]{64}"))`。

---

## 4. 激活状态怎么判断

### `isActivated()`

```java
// 每次启动都重新计算，不信任 prefs 里的"已激活"标志
String shortCode   = prefs.getString(KEY_SHORT, null);       // 用户输入的注册码
String installCode = prefs.getString(KEY_INSTALL_CODE_V2, null);

if (matchesShortCode(installCode, shortCode)) {
    backupLicense(...);   // 顺带更新重装凭据
    return true;
}
return restoreLicense(context, prefs);   // 本机凭据恢复
```

关键设计：**没有布尔型的 `activated` 字段**。每次判断都重算 HMAC，
所以直接改 SharedPreferences 写入 `activated=true` 是无效的。

### 失败次数限制

| 连续失败次数 | 锁定时间 |
|---|---|
| < 5 | 不锁 |
| ≥ 5 | 30 秒 |
| ≥ 10 | 5 分钟 |

- 状态存在 `short_fail_count` / `short_lock_until`；
- 激活成功时清零；
- 目的：降低暴力枚举 10 亿种组合的可行性。

---

## 5. 重装后怎么恢复（`LicenseRecoveryStore`）

这是这套机制里比较巧妙的一环：**卸载重装后不用重新找作者要码**。

### 存什么

```
记录 = "evcam-recovery-v1|安装码|注册码|MAC 签名"
签名 = Base64URL(HMAC-SHA256(secret, 记录明文 + "|" + deviceId))
```

### deviceId 是什么

```java
deviceId = packageName + "|" + ANDROID_ID.toLowerCase() + "|" + 排序后的 APK 签名 SHA-256 列表
```

- 绑定**包名 + 设备 + APK 签名**；
- 换了签名版本（platform ↔ standard）、换了车机，记录都无效；
- 这就是 `LicenseActivity` 提示「重装同签名版本可恢复」的原因。

### 存在哪

`LicenseRecoveryStore.candidates()` 给出多个位置，逐个尝试：

| 位置 | 条件 |
|---|---|
| `/data/local/tmp/.evcam-license-v1` | 仅 `platform` 版（`uid==2000`） |
| `Environment.getExternalStorageDirectory()/.evcam-license-v1` | 外部存储已挂载且不可移除 |

- 文件名以 `.` 开头，文件管理器默认不显示；
- 写入用「临时文件 + `ATOMIC_MOVE`」，避免写一半断电导致记录损坏；
- 写入后立即读回比对，确认落地；
- 不进 `/sdcard/DCIM`，**用户删录像不会误删授权**。

### 恢复时机

1. `isActivated()` 校验失败时；
2. `getInstallCode()` 发现安装码不是 9 位时（说明 prefs 被清）。

恢复成功后把安装码和注册码写回 prefs，`isActivated()` 继续成立。

### 文件不能被浏览器下载

`LicenseRecoveryStore.isRecoveryFile()` 会给文件服务器用，把恢复凭据从
二维码浏览/下载列表里排除，避免用户误点下载把凭据导出。

---

## 6. 试用期（`TrialManager`）

**未激活也能先用 1 天**，到期后拦住。

### 常量

```java
TRIAL_MS = 24 * 60 * 60 * 1000   // 1 天
TRIAL_LABEL = "1 天"
CHECK_INTERVAL_MS = 30_000       // 前台每 30 秒复查
```

### 防篡改：多位置 + 高水位

试用开始时间同时写入多处，读取时取**最早**的那个：

1. `SharedPreferences("trial").trial_start`
2. 外部媒体目录 `.evcam_trial`（`getExternalMediaDirs()`）
3. 外部存储根 `.evcam_trial`
4. `/data/local/tmp/evcam_trial`（platform 版可写）

**高水位（`KEY_LAST_SEEN`）**：

```java
if (now > bestLast) {
    bestLast = now;
    persistHighWater(...);   // 最多 60 秒落盘一次
}
```

作用：把系统时间调回试用期内也不管用——因为「最后见到的时间」会前进，
一旦 `last_seen - trial_start > TRIAL_MS` 就判为过期。

### 拦截点

| 位置 | 逻辑 |
|---|---|
| `MainActivity` | 未激活且试用过期 → 跳转 `LicenseActivity` |
| `MainActivity` | 每 30 秒 `postDelayed` 复查一次 |
| `EvsRecordingService` | `!isActivated && !TrialManager.isActive()` → 拒绝启动录制 |
| `LicenseActivity` | 已激活且非管理模式 → 直接进主界面 |

**注意**：录制服务是独立拦截的。即使 Activity 被绕过，
服务启动时也会再查一次授权，不会出现「未激活仍在后台录制」。

---

## 7. 激活页交互（`LicenseActivity`）

三种进入方式：

| 模式 | 触发 | 行为 |
|---|---|---|
| 首次启动 | 未激活 | 显示安装码 + 输入框，激活后进主界面 |
| 试用到期 | `EXTRA_TRIAL_EXPIRED` | 标题变「试用期已届满」，显示联系面板 |
| 授权管理 | `EXTRA_MANAGE` | 只展示状态，可重新输入（按钮变「重新激活」） |

输入框限制：

```java
setSingleLine(true)
setInputType(TYPE_CLASS_NUMBER)     // 只弹数字键盘
setFilters(new InputFilter.LengthFilter(9))   // 最多 9 位
```

辅助按钮：**复制安装码**、**粘贴注册码**（从剪贴板读）。

状态显示三态：

```
已激活   绿色  + 「本机重装凭据已保存 / 未保存」
试用中   橙色  + 剩余时间
已届满   红色  + 引导联系
```

「本机重装凭据未保存」时会显示**授权存储权限**按钮，
跳转 `MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`，回来后自动重试备份。

---

## 8. 安全评估

### 做得好的地方

| 措施 | 作用 |
|---|---|
| 密钥不落源码 | 密钥从私有配置注入，仓库里没有 |
| 密钥为空即拒绝 | 配置缺失时不会退化成「全部通过」 |
| 每次重算 HMAC | 改 SharedPreferences 绕过无效 |
| 常量时间比较 | 防时序侧信道 |
| 失败锁定 | 暴力枚举 1e9 组合不现实 |
| 记录绑定 APK 签名 | 换签名版本不能用旧凭据 |
| 试用期高水位 | 调系统时间延长不了试用 |
| 录制服务独立拦截 | 绕过 UI 也录不了 |
| 恢复凭据排除下载 | 防止用户导出自己的授权文件 |

### 已知权衡

1. **注册码空间 1e9**——对离线场景够用，但不算大。若有人拿到 secret，
   可以用某个安装码反推；反过来，拿到 app 也拿不到 secret。
2. **`/data/local/tmp` 恢复文件**需要 platform 版（`uid==2000`）；
   standard 版只能靠外部存储那个位置，若没给存储权限则「凭据未保存」。
3. **安装码含随机 installId**——同一台车重装但 installId 丢失时，
   安装码会变。这是有意的（防止伪造安装码），代价是需要靠恢复凭据兜底。
4. **`Build.SERIAL`** 在新系统上可能返回 `unknown`，此时 deviceHash 实际只靠
   `ANDROID_ID + MODEL + MANUFACTURER`，仍然够用。

---

## 9. 代码位置索引

| 文件 | 职责 |
|---|---|
| `LicenseManager.java` | 安装码生成、注册码校验、激活、失败锁定、凭据备份/恢复 |
| `LicenseActivity.java` | 激活页 UI 与交互 |
| `LicenseRecoveryStore.java` | 设备绑定的重装凭据读写 |
| `TrialManager.java` | 1 天试用期、多位置存储、高水位防回拨 |
| `tools/license/keygen.py` | 作者端注册码生成器（勿随 APK 分发） |
| `app/build.gradle.kts` | `license.secret` 注入 `LEGACY_LICENSE_SECRET` |
| `EvsRecordingService.java` | 录制前的授权拦截 |
| `MainActivity.java` | 启动拦截 + 30 秒定时复查 |

---

## 10. 与当前工作分支的实际差异

已逐字节核对 `feature/haoyue-l-2023`（合并后）与 `feature/avm-hook-share`：

| 文件 | Git blob | 结果 |
|---|---|---|
| `LicenseManager.java` | `8522d694` | **完全相同** |
| `LicenseActivity.java` | `33dd7acb` | **完全相同** |
| `LicenseRecoveryStore.java` | `729c4095` | **完全相同** |
| `tools/license/keygen.py` | `cd7ea9db` | **完全相同** |
| `app/build.gradle.kts` 的密钥注入 | — | **一致** |
| `TrialManager.java` | — | **不同**（+190 / -28 行） |

**结论：激活逻辑两边完全一致，不需要同步。**

已用 `LicenseCodeContractTest` 把这一点固化下来（纯 JVM，5 个用例）：

- App 端与 keygen.py 的算法对 8 个安装码输出逐字相同
- 注册码恒为 9 位纯数字
- 前导零不丢失
- 分隔符归一化一致

### 关于 6 位码

`6 位` 只存在于历史：

| 提交 | 事件 |
|---|---|
| `de33cb0` | 引入 6 位注册码 |
| `780d4d7` | 改成 9 位，**移除 6 位** |
| `286b924` | 进一步收紧授权 |

当前两个分支都只有 9 位实现，没有残留的 6 位分支。

### `TrialManager` 的差异

核心常量两边一致：

```java
TRIAL_MS          = 24 * 60 * 60 * 1000   // 1 天
TRIAL_LABEL       = "1 天"
CHECK_INTERVAL_MS = 30_000                // 30 秒复查
```

差异仅在**防篡改的具体实现**（多位置存储策略、高水位落盘细节）。
不影响授权本身，暂不同步。

> 若日后要统一 `TrialManager`，应单独做一次 diff 评审——
> 改试用期逻辑会影响已有用户的剩余试用时长。
