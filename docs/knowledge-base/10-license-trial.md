# 10 · 授权与试用

> 快照：2026-12-09｜主实现：`LicenseManager`、`TrialManager`、`LicenseActivity`、`LicenseRecoveryStore`、`tools/license/keygen.py`

## 1. 授权模型（v154 起）

只有一种有效凭证：**按安装码生成的 9 位数字注册码**。

```text
安装码 installCode：9 位数字（按 install_id + 设备信息生成，随 App 数据保存）
注册码 licenseCode：HMAC-SHA256(secret, "evcam-short-v1|" + installCode) % 1_000_000_000
                    补前导 0 到 9 位
```

- 密钥 `license.secret`（64 位 hex）经 `BuildConfig.LEGACY_LICENSE_SECRET` 注入。
- 生成工具：`tools/license/keygen.py`（输入安装码 → 输出 9 位码）。
- **无万能码、无旧 6 位码、无 ECDSA 长码**；历史 6 位码升级后不再认可。

## 2. 状态存储

| 位置 | 内容 |
|---|---|
| `app_config` prefs | `install_id`、`install_code_v2`、失败计数 `short_fail_count`、锁定 `short_lock_until` |
| `LicenseRecoveryStore` | 授权备份（防清数据丢失） |
| `LicenseActivity` | 展示安装码、输入注册码、管理态 |

安装码 9 位数字，便于车主口述/复制；激活页直接展示机哥微信二维码。

## 3. 防爆破

| 连续失败 | 锁定 |
|---:|---|
| 5 次 | 30 秒 |
| 10 次 | 5 分钟 |

- 输入规范化：去空格/换行；只接受 9 位数字。
- 失败返回明确原因（格式/不匹配/锁定剩余秒数）。

## 4. 试用

`TrialManager`：

- 时长：**24 小时**（`TRIAL_MS = 24h`）。
- 首次启动写 `start_at`，之后只推进 `last_seen` 高水位（防回拨）。
- 落盘 4 处（互为兜底）：
  1. `app_config` prefs；
  2. 公共存储根目录 `.evcam_trial`（有 `MANAGE_EXTERNAL_STORAGE` 时）；
  3. 其他公共路径；
  4. `/data/local/tmp/evcam_trial`（shell/system 身份可写）。
- 每次 `isActive()` 都会推进 `last_seen`（带落盘节流）；`EvsRecordingService` 每 60s 巡检。
- 未激活且试用到期：`EvsRecordingService.start()` 直接忽略并记日志。

## 5. 售后流程

1. 用户打开“授权激活”，报 9 位安装码。
2. 机哥用 `keygen.py` 生成 9 位注册码。
3. 用户输入 → 永久授权。
4. 换车机/清数据后安装码会变，需重新生成。
5. 授权丢失可尝试 `LicenseRecoveryStore` 恢复；仍失败则重新激活。

## 6. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| 提示“请输入 9 位数字注册码” | 格式不符 | 只输 9 位数字 |
| 注册码无效 | 安装码变了/密钥不一致 | 核对安装码；确认 `license.secret` 与 keygen 一致 |
| 锁定 | 连续输错 | 等 30s / 5min |
| 试用到期无法录制 | 正常限制 | 激活 |
| 升级后旧 6 位码失效 | v154 起移除 | 用 9 位码重新激活 |
| 清数据后要重新激活 | 安装码随数据变化 | 重新走售后 |

## 7. 安全注意

- `license.secret` 只存在于私有构建配置和 `keygen.py`，**不要提交仓库、不要写进文档/日志**。
- 注册码与安装码绑定，泄露单个码不影响其他设备。
- 扫码互传可下载 `LicenseRecoveryStore` 文件，注意分享范围。