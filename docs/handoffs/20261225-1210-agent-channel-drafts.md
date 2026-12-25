# 交接：20261225-1210-agent-channel-drafts

- Agent/会话标识：豆芽外部 Agent 暂停渠道与草稿
- 时间：2026-12-25 12:10 +08:00 起
- 状态：候选通过，发布与合入结果以预发布页及 GitHub 检查为准
- 前一记录：[找回和关闭已打开的 Agent](20261225-1120-resume-agents.md)

## 用户目标与范围

按用户要求支持按渠道暂停、更新和关闭已打开的 Agent，关闭后能安全找回对话。0.1.38 发布后验证发现，Qwen Code 已打开时临时暂停渠道并点击发送，未通过渠道检查的话同时出现在气泡、标题和草稿中，重开归档后仍在。本次处理发送前的渠道检查、草稿和历史记录，覆盖恢复、重试与关闭路径。沿用用户对修复和预发布的授权。

## 当前状态

本地和远端 main 均为 80f9dfaf8707d1e3cea140b3ecd3407baef0d7fe，#129 已合入。0.1.38 对应 2b810242bc0747f9f7b618ec1ebb02e6bd723994，六个发布附件已下载校验。工作分支 fix/agent-channel-drafts，计划 0.1.39 / 44，开发签名 com.tanuki.modern.workspacecheck。仅限合成环境。

## 本次改动

| 文件 | 用途 |
|---|---|
| app/build.gradle.kts | 0.1.39 / 44，保留安装身份与签名渠道。 |
| chat/AgentPool.kt、ChannelBinding.kt、ChatSurface.kt | 刷新已打开会话的渠道可用状态。预检、临时显示和成功确认分别处理。取消、拒绝及连接失败时保留草稿，不覆盖编辑中的新输入。 |
| agents/CliSession.kt、assets/cli/bridge.cjs | 首次授权回执不含密钥。未获授权就中断或失败后放弃可能夹带问题的恢复标识，保留限长的已确认文字。 |
| chat/AgentArchive.kt | 加密记录标注格式版本。旧记录只折叠末尾与草稿完全相同的未回答项，并放弃不确定的续聊标识。 |
| flutter_ui/lib/chat.dart、composer.dart | 明示渠道状态，输入文字后可选模型，不将被拦截输入当成已发送消息。 |
| AgentDeliveryTest.kt、CliSessionTest.kt、OfficialCliTest.kt、channel_scope_test.dart、scripts/test-cli-setup.mjs | 覆盖授权前后、编辑、切换、关闭、旧归档与续聊。 |
| docs/WORKBENCH.md、INTERFACES.md、FEATURE-STATUS.md、SECURITY.md、ARTIFACTS.md、TEST-REPORT.md | 记录入口、授权边界、兼容处理、验证结果与取包。 |
| docs/AGENT-STATE.md、DEVELOPMENT-HISTORY.md、handoffs | 核对 0.1.34 的公开标签和六件附件。将已完成的 20261225-0540-answer-transition.md 迁入开发历史，更新上一条引用，保留验证范围与未验证项。 |

## 验证记录

| 命令或操作 | 结果 |
|---|---|
| 同一模拟器的 0.1.38 调试包，旧桥与新桥各接两个官方 Qwen Code 0.31.1 进程和模拟上游 | 旧版在三个位置重复显示被拦输入，且首次授权拒绝后厂商 CLI 可在下一次提交时重放输入。候选桥在恢复后保留已确认一轮，不带被拒提问。关闭一个进程不影响另一个完成。 |
| 定向测试与 bash scripts/verify-flutter.sh | 先复现渠道提示和进程续聊两个问题。归档恢复加载状态初次有 1 项失败，修复后 JVM 专项 26 项通过。最终 Flutter 61 个文件格式与静态分析通过，253 项通过。 |
| 按 .github/workflows/verify.yml 运行主机脚本 | Node 9 组、Python 15 组通过，计数测试 117 和 235 项。scripts/test-dsh-lock.py 核对 737 项和 3 个反例。 |
| 0.1.38 → 0.1.39 调试包覆盖安装，手动操作 | 旧归档的重复提问折回草稿。暂停整条渠道和只隐藏 Qwen Code 分别出现对应提示，可从模型列表恢复权限，未自动发送。改写草稿后获测试模型回复 OK39。Qwen 联网检查提示已是最新。Claude Code 升级确认页显示影响一个对话，已取消。电源键关闭 Claude 后 Qwen 仍在，侧栏关闭和重开 Qwen 后只见新问答。 |
| ./gradlew :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue | 构建通过。JVM 1,775 项通过，0 跳过。lint 0 错误、115 警告、2 提示。 |
| :app:assembleModernRelease、aapt、apksigner、APK 归档检查 | 通过，检查启动 Activity、ARM64 运行组件、脚本、许可与包名。 |
| adb shell am instrument，Android 14 ARM64，emulator-5582 | 13 项通过。三种引擎跑 DSH 方案与交互题共 6 项，7 个官方 CLI 连接模拟方案各 1 项。另测 Agent 生命周期、应用升级提示与加密归档往返共 3 项通过。 |

## 未完成与暂停项

- 没有新增的用户暂停项。用户要求优先交付 APK，上传后再做公开包升级与其余设备验证。最终记录见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.39)和对应修订的 GitHub 检查。
- 未用真实个人账号、厂商授权或 ChatGPT 实际额度。真机输入法、低版本系统、弱网、公网远程、实际听筒与麦克风仍须独立验证。

## 下一步

1. 核对公开标签、六个附件、PR 头与 CI。下载已上传包，以同一签名覆盖 0.1.38，不卸载或清空数据。先检查预发布页及主分支实际状态，避免重复发布。
2. 在相同的 0.1.38 实例验证安装更新、恢复会话和模型选择。后续调整渠道和归档时复测授权前取消、暂停后续聊与恢复未发出的草稿。

## 约束与风险

- 只使用测试 AVD 的合成数据、临时隔离实例与用户许可的测试网关。严禁上传账号、截图、录屏、原始日志、密钥和机器配置。模拟授权不代表真实用户登录。
- 只更新经本应用安装的官方 CLI。自带 PATH 程序沿用其原有安装方式。更新 DSH 时须先停止本机服务。保留 Magpie 与 PiPilot 等依赖许可。没有复制 DSH Go 受 AGPL 约束的实现。

## 产物与校验

- 开发签名预发布包 com.tanuki.modern.workspacecheck / 0.1.39 / 44，minSdk 26、targetSdk 28，SHA-256 为 7166ce1115717bfacb9ffbbe6a7fe4342909515bf952ba75062267e9a96502f7。完整附件放在 artifacts/releases/0.1.39/。提交前校验交接、源码包和公开内容，上传前后分别核对构建身份和 GitHub 附件。
- 本轮清理仅涉及已归档的提问卡片与启动验收记录。结论已保留在[开发历史](../DEVELOPMENT-HISTORY.md)、[工作台](../WORKBENCH.md)和[测试报告](../TEST-REPORT.md)。最近五条交接、独立 QA 证据、未解决事项和模板继续保留。
