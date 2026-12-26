# 交接：20261226-1233-runtime-components

- Agent/会话标识：豆芽后端安装能力、启动参数和新对话入口
- 时间：2026-12-26 12:33 中国标准时间
- 状态：集成验证完成，候选待核对发布和合并状态
- 前一记录：[0.1.53 对话、工具结果与安装恢复](20261226-1215-chat-recovery.md)

## 用户目标与范围

- 解决手机连接电脑时同网和跨网入口容易混淆、普通 SSH 中继默认依赖 DSH、配对链接失效后难换新的问题，明确区分专用网络与 DSH Remote 对话。
- 继续以 RuntimeBackend 为切入点，按后端声明的能力准备和管理 Ubuntu、Node 以及可选的 DSH。基础环境、命令行助手、授权、模型保持独立。
- 核对本机启动参数、项目路径、终端与诊断的实际装载器。不同运行方式不得同时写入冲突目录，也不能因为已授权管理操作就提升助手的宿主权限。
- 当本机只有一个明确可用的助手和用户指定的共享模型时，简化开始对话的操作。保留用户直接选择助手、渠道和模型的入口。任何歧义都不能自动选择收费身份。

## 当前状态

- 基于 0.1.53 隔离候选开始。正式集成分支 feat/runtime-components，0.1.53 合并后远端 main 为 7d7fcbed02d7838e7dc24c815fd8e4f5eb9c55c2。仅使用现有 Android 14 ARM64 测试模拟器和独立 Linux ARM64 虚拟机做运行验证。
- 目标为开发签名 Android ARM64 预发布版 com.tanuki.modern.workspacecheck 0.1.54 / 59。

## 本次改动

- [电脑准备](../../app/src/main/kotlin/com/tanuki/ui/ComputerPreparation.kt)纳入跨网入口，支持从检查超时页返回引导。只在用户操作后打开扫码或粘贴。新建 SSH 中继默认独立于 DSH。链接失效后可更换，保留用户明确指定的服务，重新确认电脑。
- 安装引导、设置和重试按 [RuntimeBackend](../../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 自己提供的组件能力工作。停止期间不消费恢复记录，组件写入前复核实际后端、版本、基础依赖和可用操作。
- 运行环境选择与本机助手、诊断、命令和开发工具的实际装载保持一致。启动 DSH 的代次和本次启动回执一起检查。更新等待只针对已受理的启动，最终服务记录写入失败时不提前发布就绪状态。
- 唯一助手已指定可用账号与模型时，手机空白页可以点按开始对话。再次检查渠道和主机。保留选择助手、账号管理、电脑连接、浏览器、文件管理、终端和协作。

## 验证记录

| 执行 | 结果 | 范围 |
| --- | --- | --- |
| Gradle :app:assembleModernDebug、:app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest --rerun、:app:lintModernDebug | JVM 2,550 项，无跳过，lint 0 错误、125 条警告、2 条提示 | 含 11 项电脑网关 |
| python3 scripts/check-rpc-contract.py、node --test、scripts/test-guest-pty.py、dart format、flutter analyze、flutter test | RPC 通过，Node 两组 145 和 91，Python 18，Flutter 724 项 | 检查 Dart 文件 88 个，无需格式变动 |
| python3 scripts/test-chat-follow-device.py、adb shell am instrument | 阅读行最大偏移 0 px，容差 3 px，重回底部通过，另测 Claude Code 浏览器 12 项与共享渠道 | 合成消息和受控服务，不使用个人凭据 |
| InstallRecoveryDeviceTest、FreshCliDeviceTest、ComponentReinstallTest | 恢复 2 项，单独安装 Codex 663.789 秒、Claude Code 470.954 秒，组件 8 项 | 独立目录和本地包缓存，未清空真实安装 |
| adb shell am instrument、scripts/test-ssh-device.py、test-ssh-terminal-device.py、test-ssh-team-device.py | 电脑连接 27 项及 1 个真实 SSH 表单，直连与两台测试盘的自建 TLS 中继各三窗口、三轮协作，应用安装页 5 项，浏览器工作区 13 项、悬浮窗 8 项 | SSH 使用本机服务与合成登录 |
| TerminalDisplayDeviceTest、RuntimeBackendDeviceTest、scripts/test-root-runtime.py、独立 ARM64 虚拟机 | AOT 和 APK 核对 23 项文件，9 轮 1 MiB 终端输出、60 次按键，三种免 Root 方式，userdebug chroot，虚拟机核对 180 次写入 | [实测](../RUNTIME-BENCHMARK.md)与[验收矩阵](../TEST-REPORT.md) |
| DshUpdateGuardDeviceTest、RuntimeFoundationToolsTest、ComponentControlsDeviceTest 及启动恢复 | 分别 8、1、4 和 6 项 | 临时文件与模拟器运行环境 |

## 未完成与暂停项

- 无新增暂停项。没有验收真实 Root 手机、真实个人登录和计费、公网中继、相机扫码、厂商后台、长期耗电与声学全双工。受控的网页已打开后拒绝回答只能验证响应处理，不能查明用户真实 403 的原因。
- 已确认前版应用覆盖更新过程见[更新记录](../APP-UPDATES.md)。本版发布后需要核对更高版本是否保持相同安装体验。

## 下一步

1. 对本次提交完整 SHA 做独立审查，核验发布标签、七份附件和合并树。使用签名一致的开发版做实际覆盖安装，核对启动、环境、账号默认值和历史。
2. 继续核对渠道目录变化、服务端可见范围和用户选模是否一致。复测中文终端负载、设置页滚动和启动条件。

## 约束与风险

- 首轮格式检查发现 conversation.dart 有一段条件未换行，暂停安装。格式化后重新构建。第一份装入模拟器的调试包在中继探测时失败。Android 默认回环 ::1 与 SSH 的 127.0.0.1 不匹配。运行 JVM 首选 IPv6 的中继回归，修复前 1 项连接被拒绝，统一手机回环地址后 22 项全部通过。旧包已开始的隔离安装允许收尾，后续旧包任务取消。重新构建并在两台测试盘覆盖安装后重新验收。中继夹具初测未传入房间管理器，已改为本次服务独有的处理器，并以两条独立回声通道复核。独立 K2 编译首次缺少 VisibleAccessibilityRule，加入设备测试辅助类后两个向导测试类 74 项通过。

- 模拟器为 Pixel_7_API_34_arm64 的 emulator-5582 和 emulator-5584。仅使用合成账号、受控工具和指定模型服务。恢复原网络和安装权限。未修改 SELinux、系统分区或真实手机。
- 用户的工程和授权保留。需要再次确认运行方式时，操作拒绝及恢复记录均应保留，不得在无确认时改用其他后端。维护过渡窗口和更新回滚不能仅凭进程响应判为成功。

## 产物与校验

- Android ARM64 开发签名预发布版共 32,165,380 字节，SHA-256 为 `e5ffd2a2f9d72c4c1c33f891618c41a153456f75040fe5a36d14837eb2a71cb4`。见[取包说明](../ARTIFACTS.md)。调试及性能探针不交付。
- 发布前执行 python3 scripts/check-handoff.py 的 --pr、--integrate 和 --release，运行 scripts/package-source.py 与 scripts/check-publication.py 校验候选。真实发布状态以 [GitHub Release](https://github.com/leezzou/tanuki/releases/tag/v0.1.53) 和工作流为准。
- 清理 20261226-0434-channel-feedback.md。0.1.49 的版本号与摘要、合入记录、测试范围和未覆盖事项已转入[开发历史](../DEVELOPMENT-HISTORY.md)、[更新记录](../APP-UPDATES.md)和[测试报告](../TEST-REPORT.md)。修改 0.1.50 的前项引用，保留仍在使用的交接与验证依据。
