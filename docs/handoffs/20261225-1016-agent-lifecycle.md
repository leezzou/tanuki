# 交接：20261225-1016-agent-lifecycle

- Agent/会话标识：豆芽 Agent 更新与关闭
- 时间：2026-12-25 10:16 +08:00 起
- 状态：候选通过，发布与合入结果以预发布页及 GitHub 检查为准
- 前一记录：[发送首帧与启动状态](20261225-0652-first-frame.md)

## 用户目标与范围

用户反馈打开 Agent 后无法更新，也找不到关闭 Agent 的地方。检查运行中的 Agent、当前对话和安装管理入口，补足更新与关闭操作，验证会话、模型设置、已安装环境与其他任务的保留。沿用已有的 GitHub 预发布授权。

## 当前状态

远端 main 与本地起点均为 46a8da16997665b121ddafb64f15e71754fcf3a6，已合入 #127，GitHub 最近预发布 v0.1.36。分支 fix/agent-lifecycle，预发布候选 0.1.37 / 42，开发签名 com.tanuki.modern.workspacecheck。只操作合成测试环境。

## 本次改动

| 文件 | 用途 |
|---|---|
| app/build.gradle.kts、assets/cli/setup.cjs、bridge.cjs | 0.1.37 / 42。分开本地检测、官方更新查询和确认切换。内置 Claude Code 2.1.358、Qwen Code 0.31.1、Antigravity 1.6.4 的发布标识。受管命令每轮读取版本入口。 |
| runtime/AgentSetupRequest.kt、AgentAccess.kt、LocalAgentLeases.kt、RuntimeManager.kt | 只传枚举和两个有序的数字版本，按主机互斥维护通道，允许已打开的聊天使用旧目录，进程退出后刷新安装条件。 |
| chat/AgentPool.kt、AgentSetup.kt、ChatActions.kt、ChatSurface.kt、ParallelRounds.kt、WorkspaceHub.kt | 上报版本、进度和连接标识。单独及批量关闭前核对整组连接，保留草稿和部分回复，停止未完成的工具状态和等待中的汇总，只有归档才能彻底删除。 |
| MainActivity.kt、ui/ApplicationUpdateCard.kt、TanukiUi.kt、UpdateAgentControls.kt、update/UpdateManager.kt | 在应用更新和组件维护中管理本机进程，检查更新时固定操作按钮位置，显示 DSH 官方检查结果。 |
| flutter_ui/lib/agents.dart、agent_lifecycle.dart、main.dart、hub.dart、chat.dart、conversation.dart、dialogue.dart、reply.dart | 已打开的 Agent 列表、聊天页电源键、更新确认与结果、本机引擎入口、停止工具状态和冷启动首次选中对话。 |
| scripts/test-cli-setup.mjs、app/src/test/、app/src/androidTest/、flutter_ui/test/ | 覆盖当前版本比对、上游签名、更新失败、下轮采用新程序、过期确认、历史保留、安装条件、冷启动和窄屏。 |
| docs/WORKBENCH.md、SECURITY.md、APP-UPDATES.md、INTERFACES.md、FEATURE-STATUS.md、ARTIFACTS.md、TEST-REPORT.md | 入口、升级来源与校验、运行权限、验证范围及取包。 |
| docs/AGENT-STATE.md、DEVELOPMENT-HISTORY.md、handoffs | 核验 0.1.32 标签及六件附件。将已完成的 20261224-1906-plan-channels.md 归入开发历史，修复交接和测试报告引用。保留真实方案授权待验证事项。 |

## 验证记录

| 命令或操作 | 结果 |
|---|---|
| node --test scripts/test-cli-setup.mjs | 改动前三项新增回归均失败。旧安装被报成缺失，同一连接继续用旧版，不能查上游。改动后 45 项通过。 |
| 隔离 HOME 下执行 node - INSTALL QWEN、UPDATES QWEN、UPDATE QWEN 0.31.0 0.31.1 | 先用旧脚本安装官方 0.31.0，再用本次脚本和上一版的 Qwen 固定条目模拟上游发布。真实检查签名和归档后完成升级，校验两个目录和 current。八项内置程序在开发主机核对官方版本和摘要。 |
| 模拟器覆盖 0.1.36 调试环境，人工检查对话、Agent 列表和应用更新 | Qwen Code 在会话打开时升级，升级前后均获模型回复。单独关后台和同时关两个 Agent，再从侧栏恢复 Qwen 历史与 Codex 草稿。发现启动早期列表失效与检查时按钮换位，随后修正。 |
| bash scripts/verify-flutter.sh | Flutter 3.50.4 / Dart 3.14.4，61 个文件格式不变，静态分析无问题，248 项通过。含启动切换回归，改动前可重现。 |
| 按 .github/workflows/verify.yml 运行主机脚本 | Node 9 组、Python 15 组通过，计数测试 116 和 235 项。python3 -B scripts/test-dsh-lock.py 核对 737 项和 3 个负例。 |
| ./gradlew :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue | 构建通过。JVM 1,758 项通过，0 跳过。lint 0 错误、115 警告、2 提示。 |
| :app:assembleModernRelease、aapt、apksigner、APK 归档检查 | 通过，检查启动 Activity、ARM64 运行组件、脚本、许可与包名。 |
| adb shell am instrument，Android 14 ARM64，emulator-5582 | 13 项通过。三种引擎跑 DSH 方案与交互题共 6 项，7 个官方 CLI 连接模拟方案各 1 项。测试模拟器首次覆盖调试包时连续两次提示空间不足。清理可重建的 Node 编译缓存，将不用的测试版 Node 目录校验后移出设备，随后覆盖成功。保留当前 Node 环境与应用数据。另有 AgentLifecycleDeviceTest、ApplicationUpdatePresentationTest 共 2 项通过。两条管道同时打开时安装被拦截，进程依次退出后安装恢复，320dp 大字号下检查按钮可触及。 |

## 未完成与暂停项

- 没有新增的用户暂停项。用户要求优先交付 APK，上传后再做公开包升级与其余设备验证。最终记录见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.37)和对应修订的 GitHub 检查。
- 未用真实个人账号、厂商授权或 ChatGPT 实际额度。真机输入法、低版本系统、弱网、公网远程、实际听筒与麦克风仍须独立验证。

## 下一步

1. 核对公开标签、六个附件、PR 头与 CI。下载已上传包，以同一签名覆盖 0.1.36，不卸载或清空数据。先检查预发布页及主分支实际状态，避免重复发布。
2. 模拟器继续核对冷启动打开列表、版本刷新、单独关闭、恢复与应用更新。

## 约束与风险

- 只使用测试 AVD 的合成数据、临时隔离实例与用户许可的测试网关。严禁上传账号、截图、录屏、原始日志、密钥和机器配置。模拟授权不代表真实用户登录。
- 只更新经本应用安装的官方 CLI。自带 PATH 程序沿用其原有安装方式。更新 DSH 时须先停止本机服务。保留 Magpie 与 PiPilot 等依赖许可。没有复制 DSH Go 受 AGPL 约束的实现。

## 产物与校验

- 开发签名预发布包 com.tanuki.modern.workspacecheck / 0.1.37 / 42，minSdk 26、targetSdk 28，SHA-256 为 f2fca3b3975c2700a3f1302f49d9dd5e6cffda185a773916f2b3aad85e31be77。完整附件放在 artifacts/releases/0.1.37/。提交前校验交接、源码包和公开内容，上传前后分别核对构建身份和 GitHub 附件。
- 本轮清理仅涉及已归档的账号渠道与会话回执记录。结论已保留在[开发历史](../DEVELOPMENT-HISTORY.md)、[工作台](../WORKBENCH.md)和[测试报告](../TEST-REPORT.md)。最近五条交接、独立 QA 证据、未解决事项和模板继续保留。
