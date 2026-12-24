# 交接：20261224-1619-interactive-questions

- Agent/会话标识：豆芽 Android 预发布集成
- 时间：2026-12-24 16:19 +08:00 起
- 状态：候选验证完成，发布、合并与后续 CI 以 GitHub 状态为准
- 前一记录：[工作台与外观](../DEVELOPMENT-HISTORY.md#2026-12-24-工作台外观与连接体验)

## 用户目标与范围

- 用户要求实际体验 DSH Go，观察助手如何回答、提问、执行命令和展示结果，修正对话体验。用户明确恢复账号和 Key 需求，要求一个渠道多模型、总开关、按 Agent 选择可见范围、账号登录和模型同步。随后要求点开软件就启动本机 DSH，底部不报错。
- 仅在隔离模拟器的测试会话开启完全权限并自查，完成后恢复工作区权限。继续保留独立浏览器、文件和工具入口，不恢复 DSH 网页入口。未复制 DSH Go 受 AGPL 约束的代码。
- 用户授权直接开发、测试、发布 GitHub 预览。真实账号凭据和生产签名不属于本次交付。

## 当前状态

- 基线 main bb7dab3f9efa66440be8fe02e217f7a40da5d9d5，分支 feat/interactive-questions，目标 com.tanuki.modern.workspacecheck 0.1.30 / 35。调试验证包另有 .rewrite，签名均为开发证书。前版 0.1.29 已用 GitHub 下载包覆盖验证。
- 本机 DSH 支持前台自动启动与草稿恢复，提问与流式回复由原生界面呈现。账号与模型入口在输入区。登录状态与可用模型分开，渠道授权会校验本次会话和模型。实际覆盖和未验范围见[测试记录](../TEST-REPORT.md)。
- 本机 DeepSeek 账号借助 DSH 自身授权调用，不向其他 CLI 复制登录文件。独立 CLI 自己的登录只在该 CLI 使用。对其他供应商需要单独接入官方允许的授权接口。

## 本次改动

| 文件 | 改动与目的 |
|---|---|
| app/build.gradle.kts、MainActivity.kt、runtime/EarlyRuntimeStart.kt、RuntimeManager.kt、ui/OperationProgress.kt、TanukiUi.kt | 设置版本，等恢复完成再启动，防止并发和停止后抢启，隐藏底部失败入口 |
| DshQuestionInbox.kt、DshUserQuestions.kt、DshApprovalController.kt、DshChatProtocol.kt、RelayGateway.kt 和相关连接 | 解析多题、单选和自选，区分在线响应与继续作答，按会话和连接限制提交 |
| chat/AccountProfiles.kt、ChannelAccess.kt、ChannelBinding.kt、ChannelHost.kt、ModelChannel.kt、WorkspaceHub.kt | 多模型及范围、独立默认值、登录后模型同步、按发送时状态校验、按次授权 |
| assets/cli、assets/dsh-startup、运行准备与 CLI 宿主 | 跨协议翻译、单次票据、官方 CLI 临时配置、受控浏览器及手机工具入口 |
| flutter_ui/lib 下 chat、dialogue、questions、account、channels、bindings 及关联组件 | 开机草稿、顶部反馈、增量 Markdown、代码、交互卡片、按助手和渠道管理 |
| Android、Flutter、Node 测试、README 与相关专题文档 | 补充边界回归、交互说明、接口、凭据流向、安装与验证方法 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
|---|---|---|
| bash scripts/verify-flutter.sh | 203 通过，分析与格式通过 | 含输入区高度、草稿、消息、提问和选模 |
| Gradle assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug | 1,714 通过，无跳过，lint 0 错误、117 警告和 2 提示 | JDK 17、Android SDK 36 |
| node --test scripts/test-*.mjs、Python 验证集 | Node 103、Python 235 通过，RPC 与原生表通过，737 条目及 3 负例通过 | 未重新下载所有构件 |
| adb install -r -t、AndroidJUnitRunner | 21 项基础和 3 种模式提问均通过，设置与浏览器等另 50 项通过 | 仅 Pixel_7_API_34_arm64、emulator-5582 用户 0，详见测试记录 |
| 本机授权网关、全权限测试会话、DSH Go 与豆芽同题验证 | 7 个 CLI 分两组协议完成调用，茶或咖啡卡片与命令收发通过 | 实际模型和隔离的测试渠道，非真实账号授权 |
| Gradle assembleModernRelease、aapt、apksigner、SHA-256 | 开发签名构建通过 | 见下方身份与校验 |

- 上一轮的真机缺口、文件和阅读器回归不能计为本轮通过。本次 0.1.29 的行为只作为对照。最终构建及早期候选分列在测试记录中。
- 暂未测试实际付费登录、超时后公网恢复、真实语音服务或全套 Android 仪器用例。首次 PRoot 运行遇到账号桥连接慢，已调整并实测。Gemini 多余版本段、极小高度抖动和授权变更误影响 DSH 均有对应修复。

## 未完成与暂停项

- 用户未暂停上述需求。下一阶段接入经明确授权的方案用量，不直接复用外部 CLI 令牌。保留[当前状态](../AGENT-STATE.md)的真机、语音、网络和系统兼容性缺口。
- 账号与具体工作区的实际授权需要账号所有人操作。没有访问用户账号来假定登录成功。

## 下一步

1. 核对 GitHub v0.1.30 的六项资产、PR 头、分支测试和合并结果。下载发布 APK 与本机校验比对，覆盖旧开发签名版后检查草稿和选模。
2. 以新基线接入 ChatGPT 单独的本机授权、多账号切换和撤销，保持每一条授权的模型与助手范围分离。优先使用模拟回调与合成服务验证，再由账号持有人选择是否登录。

## 约束与风险

- 仅在隔离测试对话里临时设置完全权限。用户指定的本机模型用于合成问题，未查看用户登录、密钥或真实对话。对照用的临时模拟器 5590 已关闭。未清除数据、卸载或使用真机。
- 前台启动不会抢占远程、维护、安装或已经运行的任务。实时回答只呈现状态、工具和对外内容。启动时先写的草稿不会自动发送。
- 空间不足时先等安装会话回收。本次提前归档校验后移走测试包旧 Node 24.22.2 编译缓存，保留运行环境。原始诊断、测试视频和缓存不入库。

## 产物与校验

- 本轮候选 APK 28,553,088 字节，SHA-256 `d6d6d28452dcd4c3461d21fe229609b4adbee3214c3c991a2891bd61d620f412`，开发签名 SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。minSdk 26、targetSdk 28、arm64-v8a。可覆盖同签名 0.1.29，非生产包。
- 发布取包位置为 artifacts/releases/0.1.30/。提交前以 check-handoff.py 的 --pr、--integrate、--release 模式核对，重建候选源码包与外部校验。仅在推送后生成版本附件并校验。仓库中不写回包自身的哈希。
- 清理已由官方 CLI 相关专题取代的 20261223-1919-official-cli.md，保留关键结论于[开发记录](../DEVELOPMENT-HISTORY.md)和测试记录，修复后续交接引用。保留当前五条、未闭环证据与模板，集成维护方本轮刷新状态和印章。
