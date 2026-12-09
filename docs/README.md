# EVCam 文档索引

> Android 工程：[`../README.md`](../README.md)
> 当前版本：v1.7.3 / versionCode 149（2026-11-29）

文档按“当前有效 → 历史记录”排序。标注 **历史** 的文档保留当时结论，
其中的版本号、路径和 APK 名称不一定适用于现在的 v149。

---

## 🚀 先看这些（当前有效）

| 文档 | 内容 | 对应版本 |
|---|---|---|
| [`更新文案_v149.md`](更新文案_v149.md) | v149：23 款采集探测日志、失败取证、扫码导出诊断包、车型识别兜底 | v149 |
| [`更新文案_v148.md`](更新文案_v148.md) | v148：授权收紧、免责声明、扫码看日志/回放、3 分钟分段、时间角标 | v148 |
| [`更新文案_v147.md`](更新文案_v147.md) | v147：更新车机应用图标、桌面图标与启动 Logo | v147 |
| [`更新文案_v146.md`](更新文案_v146.md) | v146：授权/试用加固，release 移除万能码、防冻结时钟、root 持久化 | v146 |
| [`更新文案_v145.md`](更新文案_v145.md) | v145：23 款补 1 天试用、9 位注册码、防时钟回拨 | v145 |
| [`更新文案_v144.md`](更新文案_v144.md) | v144：23 款 APK 内置采集模块，首次启动一键安装 | v144 |
| [`更新文案_v142.md`](更新文案_v142.md) | v142 重新打包：v141 性能优化同步 | v142 |
| [`更新文案_v141.md`](更新文案_v141.md) | v141 共享帧池、AVM 反射缓存、线程优先级、MediaCodec 实时参数 | v141 |
| [`更新文案_v139.md`](更新文案_v139.md) | v139 实时预览 C+B：单客户端 + Native RGB565 + 10fps | v139 |
| [`实时预览卡顿分析与优化方案.md`](实时预览卡顿分析与优化方案.md) | 实时预览 3fps 限频、双 EVS 客户端、Java 转换与 Native/单客户端方案 | v139 |
| [`更新文案_v136.md`](更新文案_v136.md) | v136 远程查看模块彻底停用 | v136 |
| [`更新文案_v134.md`](更新文案_v134.md) | v134 新增固定通用短码 687465 | v134 |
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
| [`离线授权使用说明.md`](离线授权使用说明.md) | 安装码/授权码流程、作者发码工具、有效期、常见问题 | v121 |
| [`EVS_HAL_CLIENT_PROBE.md`](EVS_HAL_CLIENT_PROBE.md) | EVS HAL 探针结果、daemon 设计、后台录制、看门狗、360 避让、平台签名、v100→v113 演进 | v97–v113 |
| [`问题清单_已修复.md`](问题清单_已修复.md) | 截至 v113 的已修复问题（录制失败、360 卡死、回放、低光/运动画质） | v113 |
| [`更新文案_v113.md`](更新文案_v113.md) | v113 保守模式：视频上限 10GB、daemon/编码 10fps | v113 |
| [`更新文案_v112.md`](更新文案_v112.md) | v112 运动/低光画质再提升：6/10Mbps、High Profile、50GB | v112 |
| [`更新文案_v111.md`](更新文案_v111.md) | v111 文案统一为 24/25 款，功能与 v110 一致 | v111 |
| [`更新文案_v110.md`](更新文案_v110.md) | v110 固定豪越 L，移除车型选择，隐藏 Camera2 设置 | v110 |
| [`更新文案_v109.md`](更新文案_v109.md) | v109 低光回放清晰度：画质档位、CBR、5fps、20GB 上限 | v109 |
| [`更新文案_v108.md`](更新文案_v108.md) | v108 倒挡 360 卡死修复：属性边沿、无障碍窗口、启动避让、退出静默期 | v108 |
| [`更新文案_v107.md`](更新文案_v107.md) | v107 性能优化说明、APK 哈希、测试结果 | v107 |
| [`更新文案_v106.md`](更新文案_v106.md) | v106 及 v101–v106 的详细更新日志 | v106 |
| [`ON_CAR_INSTALL_APP_MANAGER.md`](ON_CAR_INSTALL_APP_MANAGER.md) | 用车机「应用管家」安装 + 一次性授权（无电脑） | v113 |
| [`ON_CAR_INSTALL_NO_PC.md`](ON_CAR_INSTALL_NO_PC.md) | 用甲壳虫 ADB 助手安装 + 授权（无电脑） | v113（示例） |
| [`DEPLOY_OTHER_HAOYUE.md`](DEPLOY_OTHER_HAOYUE.md) | 另一台豪越 L 的完整部署步骤（ADB 命令） | v113（示例） |
| [`LOCAL_ADB_AUTOSTART.md`](LOCAL_ADB_AUTOSTART.md) | 普通版通过本地 ADB 自动拉起 EVS：原理、授权、排错 | v95+ |

### 随文档附带的离线版本

| 文件 | 说明 |
|---|---|
| [`车机安装步骤_应用管家.txt`](车机安装步骤_应用管家.txt) / [`.pdf`](车机安装步骤_应用管家.pdf) / [`.docx`](车机安装步骤_应用管家.docx) | 应用管家安装教程的三种格式 |
| [`零命令安装_平台签名版.txt`](零命令安装_平台签名版.txt) / [`.pdf`](零命令安装_平台签名版.pdf) / [`.docx`](零命令安装_平台签名版.docx) | 平台签名版安装说明 |

---

## 🚗 23 款 VF11-A2（无 EVS）

| 文档 | 内容 | 状态 |
|---|---|---|
| [`23款VF11-A2_AVM_HOOK.md`](23款VF11-A2_AVM_HOOK.md) | 23 款 IHU518G：Camera2/AVM 探测、LiteCamera hook、`@evcam_avm` 四路流、EVCam 接入、Magisk 开机自启 | ✅ 实车验证（hook 链路，H.264） |
| [`23款_车机信息与冲突分析.md`](23款_车机信息与冲突分析.md) | 23 款全量信息盘点：启动/服务/相机/VHAL 信号、360/倒挡冲突矩阵、Hook 点目录、排障恢复 | ✅ 信息盘点 + 冲突分析 |
| [`23款_使用与维护手册.md`](23款_使用与维护手册.md) | 本地速查手册：安装、机位、编码、ADB、防卡死、回退、常见问题 | ✅ 当前 |
| [`23款_AVM手动测试记录.md`](23款_AVM手动测试记录.md) | Root + Magisk 手动测试包、应用内 ADB 授权、hook 恢复、四路 U 盘录像与回退 | ✅ 2026-12-02 覆盖安装、已有授权与四路落盘验证 |
| [`23款_AVM开机方案.md`](23款_AVM开机方案.md) | 开机一次性 AVM 加载、停车保护、构建与回退 | 一次停车重启与四路 U 盘落盘通过；待原厂影像和断电冷启动验收 |
| [`../magisk/evcam_avm_hook/README.md`](../magisk/evcam_avm_hook/README.md) | Magisk 模块结构、安装、验证、回退 | ✅ 实车验证 |

> 23 款与 24/25 款（VX11_A3 / EVS）是两条不同的采集链路：
> 23 款没有 EVS，用 `ecarx_avm` 的 LiteCamera hook；24/25 款用 EVS HAL daemon。

---

## 🧠 EVS 技术记录

| 文档 | 内容 | 状态 |
|---|---|---|
| [`EVS_HAL_CLIENT_PROBE.md`](EVS_HAL_CLIENT_PROBE.md) | **当前主文档**：EVS 1.0 直连、`avm` camera、5120×800 横幅、四路 daemon、socket 协议、编译链路、v97–v113 变更 | ✅ 当前 |
| [`EVS_ISSUES.md`](EVS_ISSUES.md) | hook 时期的问题清单：出流不能长期保持、映射未确认、重连抖动等 | 🕘 历史（v93–v94） |
| [`EVS_MONITOR_NOTES.md`](EVS_MONITOR_NOTES.md) | hook 接入 EVCam 的项目记忆：帧布局、撕裂、stride、引擎 abort、原生 360 黑屏 | 🕘 历史（2026-11-08） |
| [`EVS_RESEARCH_PLAN_AND_RESULTS.md`](EVS_RESEARCH_PLAN_AND_RESULTS.md) | 四路环视取流调研：Q1–Q10 问题、验证方法、结论与复现步骤 | 🕘 历史（2026-11-08） |
| [`SESSION_MEMORY_20261114.md`](SESSION_MEMORY_20261114.md) | 2026-11-14 会话记忆：机位映射、实测 MP4、车机状态 | 🕘 历史 |
| [`NEXT_SESSION_PLAN.md`](NEXT_SESSION_PLAN.md) | 2026-11-14 制定的“直接 EVS HAL 客户端”方案 | ✅ 已落地（后被 v97+ 验证） |

> 早期 hook 方案仍保留在 [`../avm_probe/avm_evs_hook.cpp`](../avm_probe/avm_evs_hook.cpp)
> 和 `app/src/main/assets/evs_hook/libevs_hook.so`，作为兜底，不再是默认链路。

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
| [`../EVS-Archive-20261108/README.md`](../EVS-Archive-20261108/README.md) | 2026-11-08 便携归档：hook、v91 APK、截图、样本、git bundle |
| [`../avm_probe/`](../avm_probe/) | EVS daemon/探针源码、编译脚本、二进制 |
| [`../tools/`](../tools/) | `deploy_haoyue.sh`、`on_car_install.sh`、`make_platform_keystore.sh` |
| [`../replica/`](../replica/) | 早期“灵视记录仪”净室复刻 recon 地图（不参与构建） |
| `../adb_avm/`、`../avm_car_dump/`、`../avm_frames/` | 车机 vendor 库、AVM 数据包、抓帧样本 |

---

## 🗂️ 命名与版本约定

- APK 命名：`EVCam-evsrec-v<versionName>-<platform|standard>-<日期>-v<versionCode>-release.apk`
- `versionName` 开发期带 `-test-MMddHHmm`，正式发布时去掉后缀
- `versionCode` 每次发版递增；v105–v113 分别对应 105–113
- 文档中的 `/Users/lanlan/Desktop/GREEY_HAOYUE` 是迁移前的旧工作区路径，
  等价于当前的 `/Users/lanlan/Desktop/吉利汽车/EVCam/EVCam`
