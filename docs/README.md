# EVCam 文档索引

> Android 工程：[`../README.md`](../README.md)
> 当前版本：v1.7.3 / versionCode 157（2026-11-29）

文档按“当前有效 → 历史记录”排序。标注 **历史** 的文档保留当时结论，
其中的版本号、路径和 APK 名称不一定适用于现在的 v157。

---

## 🚀 先看这些（当前有效）

| 文档 | 内容 | 对应版本 |
|---|---|---|
| [`更新文案_v157.md`](更新文案_v157.md) | v157：时间角标改用帧采集时间，消除编码队列延迟 | v157 |
| [`更新文案_v156.md`](更新文案_v156.md) | v156：四路录像右上角时间角标（历史） | v156 |
| [`更新文案_v155.md`](更新文案_v155.md) | v155：清晰档 4→3 Mbps，3 分钟分段，单路约 67.5MB（历史） | v155 |
| [`更新文案_v154.md`](更新文案_v154.md) | v154：3 分钟分段、9 位注册码、扫码看日志/回放、到期加微页（历史） | v154 |
| [`更新文案_v153.md`](更新文案_v153.md) | v153：24 小时试用、移除通用码、新应用图标（历史） | v153 |
| [`更新文案_v152.md`](更新文案_v152.md) | v152：26 款 H.265 压缩与倒挡 360 优化（H.265 已在 v154 回退 AVC） | v152 |
| [`VX11A5_CAMERA_SUBSYSTEM.md`](VX11A5_CAMERA_SUBSYSTEM.md) | **26 款主文档**：VX11-A5 摄像头子系统全景（硬件 → evsengine → hook） | 26 款 |
| [`EVS_VX11A5_ANDROID9_NOTES.md`](EVS_VX11A5_ANDROID9_NOTES.md) | 26 款 Android 9 EVS 适配排查：HAL 单客户端、无 buffer、hook 结论 | 26 款 |
| [`EVS_VX11A5_ENGINE_PROBE.md`](EVS_VX11A5_ENGINE_PROBE.md) | 26 款 `bdstar.render.engine` 探测、`setPreviewParam`、hook 机制 | 26 款 |
| [`更新文案_v142.md`](更新文案_v142.md) | v142 重新打包：v141 性能优化同步 | v142 |
| [`更新文案_v141.md`](更新文案_v141.md) | v141 共享帧池、AVM 反射缓存、线程优先级、MediaCodec 实时参数 | v141 |
| [`更新文案_v139.md`](更新文案_v139.md) | v139 实时预览 C+B：单客户端 + Native RGB565 + 10fps | v139 |
| [`实时预览卡顿分析与优化方案.md`](实时预览卡顿分析与优化方案.md) | 实时预览 3fps 限频、双 EVS 客户端、Java 转换与 Native/单客户端方案 | v139 |
| [`更新文案_v136.md`](更新文案_v136.md) | v136 远程查看模块彻底停用 | v136 |
| [`更新文案_v134.md`](更新文案_v134.md) | v134 新增固定通用短码 687465（历史，v153 已移除） | v134 |
| [`更新文案_v133.md`](更新文案_v133.md) | v133 授权页返回按钮改为 `=` | v133 |
| [`更新文案_v132.md`](更新文案_v132.md) | v132 授权管理页增加返回按钮 | v132 |
| [`更新文案_v131.md`](更新文案_v131.md) | v131 “系统”分组图标全部替换 | v131 |
| [`更新文案_v130.md`](更新文案_v130.md) | v130 移除左侧菜单“远程查看”分组 | v130 |
| [`更新文案_v129.md`](更新文案_v129.md) | v129 安装码改为 9 位数字、兼容旧授权 | v129 |
| [`更新文案_v128.md`](更新文案_v128.md) | v128 新增 6 位数字短码、失败限制、长码兼容 | v128 |
| [`更新文案_v127.md`](更新文案_v127.md) | v127 彻底移除抖音文字、二维码和图片资源 | v127 |
| [`更新文案_v126.md`](更新文案_v126.md) | v126 移除安全警告弹窗中的抖音图片、APK 哈希 | v126 |
| [`更新文案_v125.md`](更新文案_v125.md) | v125 App 名称改为“豪越L四眼卫士”、APK 哈希 | v125 |
| [`更新文案_v124.md`](更新文案_v124.md) | v124 作者联系方式改为“蓝雨（@909434933）”、APK 哈希 | v124 |
| [`更新文案_v123.md`](更新文案_v123.md) | v123 App 名称改为“豪越四眼卫士”、APK 哈希 | v123 |
| [`更新文案_v122.md`](更新文案_v122.md) | v122 作者信息改为“蓝雨（@909434933）”、APK 哈希 | v122 |
| [`更新文案_v121.md`](更新文案_v121.md) | v121 离线授权激活、授权管理入口、APK 哈希、模拟器验证结果 | v121 |
| [`离线授权使用说明.md`](离线授权使用说明.md) | 安装码/9 位注册码流程、1 天试用、作者发码工具、常见问题 | v155 |
| [`EVS_HAL_CLIENT_PROBE.md`](EVS_HAL_CLIENT_PROBE.md) | 24/25 款 EVS HAL 探针、daemon、后台录制、看门狗、360 避让、平台签名、v100→v113 演进 | 24/25 历史 |
| [`问题清单_已修复.md`](问题清单_已修复.md) | 截至 v113 的已修复问题（录制失败、360 卡死、回放、低光/运动画质） | v113 |
| [`更新文案_v113.md`](更新文案_v113.md) | v113 保守模式：视频上限 10GB、daemon/编码 10fps | v113 |
| [`更新文案_v112.md`](更新文案_v112.md) | v112 运动/低光画质再提升：6/10Mbps、High Profile、50GB | v112 |
| [`更新文案_v111.md`](更新文案_v111.md) | v111 文案统一为 24/25 款，功能与 v110 一致 | v111 |
| [`更新文案_v110.md`](更新文案_v110.md) | v110 固定豪越 L，移除车型选择，隐藏 Camera2 设置 | v110 |
| [`更新文案_v109.md`](更新文案_v109.md) | v109 低光回放清晰度：画质档位、CBR、5fps、20GB 上限 | v109 |
| [`更新文案_v108.md`](更新文案_v108.md) | v108 倒挡 360 卡死修复：属性边沿、无障碍窗口、启动避让、退出静默期 | v108 |
| [`更新文案_v107.md`](更新文案_v107.md) | v107 性能优化说明、APK 哈希、测试结果 | v107 |
| [`更新文案_v106.md`](更新文案_v106.md) | v106 及 v101–v106 的详细更新日志 | v106 |
| [`ON_CAR_INSTALL_APP_MANAGER.md`](ON_CAR_INSTALL_APP_MANAGER.md) | 用车机「应用管家」安装 + 一次性授权（无电脑） | v113（步骤通用） |
| [`ON_CAR_INSTALL_NO_PC.md`](ON_CAR_INSTALL_NO_PC.md) | 用甲壳虫 ADB 助手安装 + 授权（无电脑） | v113（示例，步骤通用） |
| [`DEPLOY_OTHER_HAOYUE.md`](DEPLOY_OTHER_HAOYUE.md) | 另一台豪越 L 的完整部署步骤（ADB 命令） | v113（示例，24/25 款） |
| [`LOCAL_ADB_AUTOSTART.md`](LOCAL_ADB_AUTOSTART.md) | 普通版通过本地 ADB 自动拉起 EVS：原理、授权、排错 | v95+ |

### 随文档附带的离线版本

| 文件 | 说明 |
|---|---|
| [`车机安装步骤_应用管家.txt`](车机安装步骤_应用管家.txt) / [`.pdf`](车机安装步骤_应用管家.pdf) / [`.docx`](车机安装步骤_应用管家.docx) | 应用管家安装教程的三种格式 |
| [`零命令安装_平台签名版.txt`](零命令安装_平台签名版.txt) / [`.pdf`](零命令安装_平台签名版.pdf) / [`.docx`](零命令安装_平台签名版.docx) | 平台签名版安装说明 |

---

## 🧠 EVS 技术记录

| 文档 | 内容 | 状态 |
|---|---|---|
| [`VX11A5_CAMERA_SUBSYSTEM.md`](VX11A5_CAMERA_SUBSYSTEM.md) | **26 款当前主文档**：VX11-A5 摄像头从硬件、ISP、evsengine 到 hook 的完整链路 | ✅ 当前 |
| [`EVS_VX11A5_ANDROID9_NOTES.md`](EVS_VX11A5_ANDROID9_NOTES.md) | 26 款 Android 9 EVS 直连失败原因、hook 兼容性适配 | ✅ 当前 |
| [`EVS_VX11A5_ENGINE_PROBE.md`](EVS_VX11A5_ENGINE_PROBE.md) | 26 款厂商引擎 `bdstar.render.engine` 探测、事务码、hook 方案 | ✅ 当前 |
| [`EVS_HAL_CLIENT_PROBE.md`](EVS_HAL_CLIENT_PROBE.md) | 24/25 款 EVS 1.0 直连、`avm` camera、5120×800 横幅、四路 daemon、v97–v113 变更 | 🕘 24/25 历史 |
| [`EVS_ISSUES.md`](EVS_ISSUES.md) | hook 时期的问题清单：出流不能长期保持、映射未确认、重连抖动等 | 🕘 历史（v93–v94） |
| [`EVS_MONITOR_NOTES.md`](EVS_MONITOR_NOTES.md) | hook 接入 EVCam 的项目记忆：帧布局、撕裂、stride、引擎 abort、原生 360 黑屏 | 🕘 历史（2026-11-08） |
| [`EVS_RESEARCH_PLAN_AND_RESULTS.md`](EVS_RESEARCH_PLAN_AND_RESULTS.md) | 四路环视取流调研：Q1–Q10 问题、验证方法、结论与复现步骤 | 🕘 历史（2026-11-08） |
| [`SESSION_MEMORY_20261114.md`](SESSION_MEMORY_20261114.md) | 2026-11-14 会话记忆：机位映射、实测 MP4、车机状态 | 🕘 历史 |
| [`NEXT_SESSION_PLAN.md`](NEXT_SESSION_PLAN.md) | 2026-11-14 制定的“直接 EVS HAL 客户端”方案 | 🕘 24/25 历史 |

> 26 款当前主链路是 `avm_probe/evs9_hook.cpp` 编译出的 `evs9_hook.so`，
> 通过 `LD_PRELOAD` 注入 `evsengine` 镜像帧；24/25 款的 `evs_camera_daemon`
> 仍保留在资产目录，仅作兜底/参考。

---

## 🧰 工程内文档

| 文档 | 内容 | 状态 |
|---|---|---|
| [`../README.md`](../README.md) | 项目主 README：功能、车型、构建、安装、架构、调试、FAQ | ✅ 当前 |
| [`../AGENTS.md`](../AGENTS.md) | 编码代理约定：模块化、versionName、Windows 编码 | ✅ 当前 |
| [`../DIAGNOSTIC_README.md`](../DIAGNOSTIC_README.md) | v1.6.6 摄像头诊断版 APK 使用说明 | 🕘 历史 |
| [`../FALLBACK_TEST.md`](../FALLBACK_TEST.md) | 360 录屏兜底 + 24 小时监控方案 | ❌ 已移除（v91 删除） |
| [`../免责声明.md`](../免责声明.md) | 免责声明 | ✅ 当前 |

---

## 📦 归档与原始资料

> 以下归档文件仍在本地工作区，不在本 git 仓库内；链接仅用于本机查阅。

| 路径 | 内容 |
|---|---|
| [`../../EVS-Archive-20261108/README.md`](../../EVS-Archive-20261108/README.md) | 2026-11-08 便携归档：hook、v91 APK、截图、样本、git bundle |
| [`../avm_probe/`](../avm_probe/) | EVS daemon/探针源码、编译脚本、二进制 |
| [`../tools/`](../tools/) | `deploy_haoyue.sh`、`on_car_install.sh`、`make_platform_keystore.sh` |
| [`../../replica/`](../../replica/) | 早期“灵视记录仪”净室复刻 recon 地图（不参与构建） |
| `../adb_avm/`、`../avm_car_dump/`、`../avm_frames/` | 车机 vendor 库、AVM 数据包、抓帧样本 |

---

## 🗂️ 命名与版本约定

- APK 命名：`EVCam-evsrec-v<versionName>-<platform|standard>-<日期>-v<versionCode>-release.apk`
- `versionName` 开发期带 `-test-MMddHHmm`，正式发布时去掉后缀
- `versionCode` 每次发版递增；当前 26 款分支为 **152**
- 26 款分支：`feature/haoyue-l-2026`（VX11-A5 / Android 9 / hook）
- 24/25 款分支：`master`（VX11_A3 / Android 11 / EVS daemon）
- 文档中的 `/Users/lanlan/Desktop/GREEY_HAOYUE` 是迁移前的旧工作区路径，
  等价于当前的 `/Users/lanlan/Desktop/吉利汽车/EVCam/EVCam`
