# 交接：20261226-0434-channel-feedback

- Agent/会话标识：豆芽 Android 集成 0.1.49
- 时间：2026-12-26 04:34 UTC+8
- 状态：已完成（候选验证，公开发布和合入后复核另记）
- 前一记录：[0.1.48 运行环境和电脑连接](20261226-0252-runtime-workspace.md)

## 用户目标与范围

- 让豆芽在不安装、启动 DSH 时独立运行 Codex 和 Claude Code。渠道选择和自动启动均由用户决定。排查网页已打开而助手回复报 403 的反馈和终端卡顿、抖动。简化手机连接电脑，在提交密码前支持只填主机地址检查连接。验证升级、无 DSH 快照和全新环境。
- 开发签名增量发布。保留原生聊天、文件、浏览器和协作。只读公共资料和合成账号，不调用私人凭据，不清理用户数据。

## 当前状态

- 从 0.1.48 候选 d61f7ab96e021148b5cfa78e3368feeae617ccd5 开始准备，先在隔离镜像修改，集成起点为合并 #139 后的 6f1382b703c1900e036ca14c6a31fae3e976141c，与已签名候选的源码树一致。

- Android ARM64 开发签名候选 0.1.49，版本码 54。已验证非 Root 模拟器、调试 shell 的兼容路径和受控模型。真机、用户的外部账号、电脑和实际网络均未验收。

## 本次改动

| 文件 | 改动与目的 |
| --- | --- |
| app/src/main/kotlin/com/tanuki/chat 内的 CliStartReview、AgentPool、ChannelBinding、ChatActions、ChatSurface、WorkspaceHub、WaitingDshModel | 新对话复核默认项和本机 DSH 的单次启动授权。履行授权范围，离线、停用和历史回放保留原对话 |
| DshModelAck、ToolsApi、ToolsBridge、ActiveModelRequests、RealtimeCall、RealtimeRunner、RealtimeEndpoint | 团队发送复核主对话和成员的渠道与模型。实时语音换密钥、停用和删除时取消对应通话 |
| ComputerConnection、ComputerConnectionCheck、ComputerPreparation、ComputerScanner、PairingPage、RemoteHostSettings、scripts/test-ssh-device.py | 电脑准备步骤、只检查当前端点、取消和编辑、主机指纹核对与重新连接 |
| PlanPort、DshNativeApi、MainActivity、assets/cli/model-gateway.cjs、assets/dsh-startup/douya-plan.mjs | 用一次性本机会话标记区分供应商拒绝和本机失败，避免把服务端数据交给聊天 |
| RuntimeManager、RuntimeInitialization、RuntimeStartAdmission、DataSnapshots、SnapshotFormat、FirstDshSwitch、UpdateManager、TanukiUi | 无 DSH 的基础环境可创建和恢复主目录快照。等待项目清理完毕后开放操作。恢复期间单独修复旧程序，不能覆盖已恢复的用户数据 |
| flutter_ui/lib 内的 account、agents、main 及 tools/terminal 系列 | 独立登录和默认渠道确认，优化大段文本的处理、键盘交互、重排和光标 |
| app/build.gradle.kts、app/src/main/AndroidManifest.xml、AppBrandingTest | 更新到版本码 54，使用系统能直接读取的应用名称 |
| app/src/test、app/src/androidTest、flutter_ui/test、scripts/test-plan.mjs、scripts/test-ssh-team-device.py | 新增或扩充恢复、授权、独立安装、协议错误、终端与真实 SSH 验证 |
| README.md、docs 下运行、接口、更新、测试、取包、开发历史与交接文档 | 记录用户入口、精确版本、证据、实际限制和后续工作 |

## 验证记录

| 实际命令或操作 | 环境与结果 | 证据与限制 |
| --- | --- | --- |
| dart format --output=none --set-exit-if-changed lib test、flutter analyze --no-pub、flutter test --no-pub --concurrency=1 | 分析无异常，576 项通过 | 包含终端、CLI 启动确认、账号、远程连接和更新入口 |
| ./gradlew :app:assembleModernDebug :app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest、:app:compileModernDebugAndroidTestKotlin、:app:lintModernDebug | ARM64 调试构建通过，2403 项 JVM 通过。Lint 0 错误 124 警告 2 提示 | 上游桌面网关夹具可用，未跳过 11 项相关 JVM 用例 |
| node --test --test-concurrency=1、python3 -B scripts/check-rpc-contract.py | 5 份 Node 测试共 144 项通过，RPC 契约通过 | 工具、网关、模型协议和本机账号，详见[测试报告](../TEST-REPORT.md) |
| adb shell am instrument -w -r，指定 FreshCliDeviceTest、douyaFixture isolated 与 douyaFreshCli CODEX 或 CLAUDE | 两轮独立空目录安装并完成主目录恢复、版本检查和回复。306.008 秒和 318.387 秒 | 5584 无 DSH，复用可信环境归档。Codex 在安装前完成合成授权，无真实登录 |
| FreshCliDeviceTest 的 douyaFreshDsh restore、DshUpdateGuardDeviceTest 和快照事务 | 第四个候选实装 npm latest，移除隔离程序入口后修复并启动。最终候选验证 19 项快照、恢复和版本保护 | 仅测试目录，未删除真实安装或用户数据 |
| python3 -B scripts/test-ssh-team-device.py、test-ssh-device.py、test-ssh-terminal-device.py 和指定 Android 仪器 | SSH 合成主机、两名合成电脑端助手、三个终端窗口、指纹和密码回归通过 | 没有访问真实私人主机、密钥或历史 |
| 5582 的 ModelChannelDeviceTest、OfficialCliTest，5584 的 SharedChannelDeviceTest、IndependentAccountDeviceTest 和 BrowserLoopbackDeviceTest | 15 项后端交互、23 项 CLI 对话、1 项跨装载器网关、1 项本机账号错误。独立 CLI 和浏览器情况见[测试报告](../TEST-REPORT.md) | 区分合成授权、模拟服务、真实命令和用户指定的回环模型 |
| FlutterChatIntegrationTest、SpeechCallTest、SpeechAudioPipeTest、AccountBrowserTest | 1 项绘制表面检查和 5 项合成登录、语音通过 | 截图中的旧夹具未提供账号宿主，且服务停止。账号失败时重复提示，终端错误与空状态并存。未计作正常读取 |
| :app:assembleModernRelease、:app:assembleModernProbe、:app:assembleModernProbeAndroidTest，终端探针与 APK 字节核对 | 构建通过，23 项运行库和资产相同。计时见[运行基准](../RUNTIME-BENCHMARK.md) | 不使用调试 JIT 数据替代 AOT，不推算真机帧率 |
| RuntimeTreeCleanupTest、RuntimePerformanceProtocolTest、RuntimeBackendDeviceTest 和 python3 -B scripts/test-root-runtime.py --benchmark | 5584 复测三种装载方式和调试 shell 的 chroot。另有 9 次终端显示及 60 次 Tab 回显 | 见[运行基准](../RUNTIME-BENCHMARK.md)，该内核不能启动完整 DroidSpaces |

## 未完成与暂停项

- 早期 IndependentAccountDeviceTest 的拒绝用例在启动空闲检查时失败。调整初始化和导入恢复的互斥时序后，在同一测试机连续三轮及整套复测通过。第六个候选新增的同渠道 JVM 测试漏掉了权限同步确认。补上等待与确认的断言后全套通过，应用和设备测试源码未改。
- Root 设备授权、厂商安装器、真实 DeepSeek 账号在 Claude Code 打开网页后的 403、语音、弱网和公网连接未验收。上一版应用内更新到 0.1.48 已实测，本版需发布后复核。
- 电脑账号导航、受管命令在本机 Bash 的入口、启动准备及浏览器冷启动优化另有独立候选，本次不计入交付。无新暂停项。

## 下一步

1. 检查实际发布资产、签名、应用内覆盖升级、CI 和目标提交。不要将尚在草稿时的附件地址交付用户。
2. 继续检查受管程序在终端中的登录范围、授权撤回、跨主机路由和旧版运行环境重新检测。修正集成夹具的账号与终端状态，补完整联网首装与计时。保留用户数据。真机测试须另行确认设备与测试数据。

## 约束与风险

- 只在 Pixel_7_API_34_arm64 的 emulator-5582、emulator-5584 上测合成数据，未删除应用或重置设备，网络状态恢复。没有读取用户登录信息。开放源代码保留声明和必要对应源码，不发布原始日志、二维码或模拟器资料。
- 手机账号仅在手机处理。电脑 SSH 使用自身授权，不把本机密钥发送到电脑。主目录快照可能包含 CLI 登录，禁止把用户快照用于公开验证。

## 产物与校验

- Android ARM64 开发签名预发布，com.tanuki.modern.workspacecheck，0.1.49 / 54，minSdk 26，targetSdk 28。APK 共 31,998,448 字节，SHA-256 为 fcf633a3f60f8b9766b9191a2c8cd223c8c56ff5ab25455321175cf8272254e7。调试包使用不同包名。见[取包说明](../ARTIFACTS.md)。
- 清理已由 #135 合入的 0.1.44 本机扩展和项目交接，先将版本、验证结论和未验事项归入[研发历史](../DEVELOPMENT-HISTORY.md)与[测试报告](../TEST-REPORT.md)。更新受影响的链接，保留 0.1.45–0.1.48 和仍有独立验证事项的旧记录。前几轮的测试工作区仅移除可再生 Flutter 构建缓存及核对相同的下载副本。
- 本批次由主维护方刷新共享状态。提交前分别运行 check-handoff.py 的 --pr、--integrate、--release，package-source.py、外部 SHA-256 复核与 check-publication.py。推送后按锁定的提交打包七份附件，实际发布与合入状态以 [GitHub](https://github.com/leezzou/tanuki/releases/tag/v0.1.49) 为准。
