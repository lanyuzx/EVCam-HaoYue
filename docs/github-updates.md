# GitHub 在线更新

从 v156 开始，车机从公开仓库 `lanyuzx/EVCam-HaoYue-Releases` 的 GitHub Releases 读取 `update-platform.json` 或
`update-standard.json`。用户先覆盖安装一次带更新器的版本。在设置中检查并下载更新，
停车停止录像后，由系统安装器确认覆盖安装。正式版不应指向草稿或预发布版本。

## 本地密钥

默认从 `~/.evcam-private` 读取本地材料，可用 `EVCAM_PRIVATE_DIR` 改路径。

- `platform.jks`、`release.jks`：继续使用与用户已安装版本兼容的 APK 签名。
- `build.properties`：配置 `platform.storePassword`、`platform.keyAlias`、`platform.keyPassword`，
  普通版用 `standard.` 前缀；`license.secret` 为兼容现有 9 位注册码的旧密钥。
- `update-signing.pem`：加密的 P-256 清单签名私钥。签名脚本从 macOS 钥匙串的
  `EVCam Update Signing` 读取密码，也可通过环境变量 `EVCAM_KEY_PASS` 提供。

这些文件和密码不上传。无旧授权密钥的构建无法使用 9 位注册码，不能作为车主更新包分发。
旧授权密钥仍需进入兼容旧注册码的 APK，不能靠迁出 Git 防止从 APK 反编译。公开前应另行
审查完整历史和已发布产物；真正移除客户端发码能力需要迁移到公钥验证的授权方案。

## 发布

1. 增加 `versionCode`，构建同签名的 release APK。测试包不标记为 Latest。
2. 对每个要支持的包型运行 `tools/make_update_manifest.py`。准备正式 Release 时使用实际
   GitHub tag，`apkanalyzer` 可通过 `--apkanalyzer` 指定 Android SDK 的工具路径。

```bash
python3 tools/make_update_manifest.py \
  app/build/outputs/apk/platform/release/app-platform-release.apk \
  --flavor platform --tag v156 --out build/update-assets
```

3. 在同一个 Release 上传 `EVCam-platform.apk` 和 `update-platform.json`；如同时分发普通版，
   同时上传 `EVCam-standard.apk` 和 `update-standard.json`。文件齐全后再设为 Latest。
4. 在关闭 USB 调试的豪越 L 上验证下载、覆盖安装、授权和设置保留，以及四路录制恢复。
