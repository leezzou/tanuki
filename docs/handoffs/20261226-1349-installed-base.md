# 交接：20261226-1349-installed-base

- Agent/会话标识：豆芽受管工作区与基础环境
- 时间：2026-12-26 13:49 中国标准时间
- 状态：集成验证完成，候选待核对发布和合并状态
- 前一记录：[0.1.55 模型与渠道选择](20261226-1305-model-choice.md)

## 用户目标与范围

- 继续以 RuntimeBackend 管理 Android 上的 Linux 环境。区分后端标识、实际工作区视图和授权，不让切换前的写入请求修改另一个运行中的工作区。
- 首次安装只准备基础工具。已有目录缺失、标记不匹配、组件未完整落盘时保留用户数据并给出正确操作，账号和助手独立管理。
- 结合实际安装和运行计时改进体验。验证进度、启动与恢复的真实效果，保留文件、浏览器、聊天、终端、电脑连接和多助手操作。

## 当前状态

- 从 0.1.55 隔离候选开始。正式集成分支 feat/installed-base，0.1.55 合并后远端 main 为 5ba83e16afc32767fd072e4e09715eb89c8e89eb。仅使用专用 Android 模拟器、独立 Linux ARM64 测试虚拟机、合成账号和获准的测试服务。
- Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck 0.1.56，版本码 61。

## 本次改动

- [运行环境文件视图](../../app/src/main/kotlin/com/tanuki/runtime/RuntimeWorkspace.kt)处理项目列表和系统目录，校验原工作区、占用和授权。不能让切换前的确认写到不同的环境。
- [基础清单](../../app/src/main/kotlin/com/tanuki/runtime/InstalledBase.kt)分开检查 Ubuntu、Node、npm。可选助手安装失败不会自动触发基础环境重装，Ubuntu 需要单独修复时保留确认入口。
- [启动与恢复](../../app/src/main/kotlin/com/tanuki/runtime/RuntimeManager.kt)执行前复核可选 DSH 锁，避免无效启动和旧版本误显示。
- [停机确认](../../app/src/main/kotlin/com/tanuki/chat/RuntimeStopPlan.kt)保留实际在用方式、原偏好和排空后的预计方式，防止免 Root 自动回退后误判。缺 npm 的客户端仅通过原后端自检后恢复，完整环境仍待修复。
- [进度](../../app/src/main/kotlin/com/tanuki/runtime/AptProgress.kt)按命令、包管理阶段与可观察的实际计数更新，保留不定阶段与最终自检。

- 跨网连接新建 SSH 时先填电脑用户名，保留配对码和主机指纹两次核对。检查工具时在锁内更新 npm 入口状态，保留已安装客户端在停机前后的可用性。

## 验证记录

| 执行 | 结果 | 范围 |
| --- | --- | --- |
| Gradle :app:assembleModernDebug、:app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest --rerun、:app:lintModernDebug | JVM 2,600 项，无跳过，lint 0 错误、125 条警告、2 条提示 | 含 11 项电脑网关 |
| python3 scripts/check-rpc-contract.py、node --test、scripts/test-guest-pty.py、dart format、flutter analyze、flutter test | RPC 通过，Node 两组 145 和 91，Python 18，Flutter 758 项 | 检查 Dart 文件 89 个，无需格式变动 |
| python3 scripts/test-chat-follow-device.py、adb shell am instrument | 阅读行最大偏移 0 px，容差 3 px，重回底部通过，另测 Claude Code 浏览器 12 项与共享渠道 | 合成消息和受控服务，不使用个人凭据 |
| SshRelayWizardDeviceTest | 新连接、替换链接、过期与服务选择等 5 项 | 合成地址和状态，不调用真机相机 |
| InstallRecoveryDeviceTest、FreshCliDeviceTest、ComponentReinstallTest | 恢复 2 项，单独安装 Codex 758.725 秒、Claude Code 507.426 秒，组件 10 项，另测生命周期 4 项 | 独立目录和本地包缓存，未清空真实安装 |
| adb shell am instrument、scripts/test-ssh-device.py、test-ssh-terminal-device.py、test-ssh-team-device.py | 电脑连接 27 项及 1 个真实 SSH 表单，直连和自建 TLS 中继各三窗口、三轮协作，应用安装页 5 项，浏览器工作区 13 项、悬浮窗 8 项 | SSH 使用本机服务与合成登录 |
| TerminalDisplayDeviceTest、RuntimeBackendDeviceTest、scripts/test-root-runtime.py、独立 ARM64 虚拟机 | AOT 和 APK 核对 23 项文件，9 轮 1 MiB 终端输出、60 次按键，三种免 Root 方式，userdebug chroot，虚拟机核对 180 次写入 | [实测](../RUNTIME-BENCHMARK.md)与[验收矩阵](../TEST-REPORT.md) |
| DshUpdateGuardDeviceTest、RuntimeFoundationToolsTest、ComponentControlsDeviceTest 及启动恢复 | 分别 8、1、4 和 6 项 | 临时文件与模拟器运行环境 |

## 未完成与暂停项

- 无新增暂停项。没有验收真实 Root 手机、真实个人登录和计费、公网中继、相机扫码、厂商后台、长期耗电与声学全双工。受控的网页已打开后拒绝回答只能验证响应处理，不能查明用户真实 403 的原因。
- 已确认前版应用覆盖更新过程见[更新记录](../APP-UPDATES.md)。本版发布后需要核对更高版本是否保持相同安装体验。

## 下一步

1. 对本次提交完整 SHA 做独立审查，核验发布标签、七份附件和合并树。使用签名一致的开发版做实际覆盖安装，核对启动、环境、账号默认值和历史。
2. 在合适的专用设备上核对真实授权撤销、组件恢复、跨网与实际音频。继续观察弱网、安装耗时和切换后的项目访问。

## 约束与风险

- [引导测试](../../app/src/androidTest/kotlin/com/tanuki/ui/OnboardingStartEntryTest.kt) 原先以 synthetic 代替 Ubuntu 摘要，启用正式清单核验后走到修复工具分支。将测试版本和摘要改为当前安装清单的成对常量后，保留原启动与连接断言，复跑 3 项。两次测试代码修订均重新构建调试仪器、检查 lint 和 APK 摘要。探针沿用原来只跑终端性能的测试包。

- Android 文件组首次 17 项中的大目录场景在打开文件页的 12 秒等待内未看到返回入口和文件操作。当时侧栏已选择该页，尚未走到搜索断言。退出并发编译后以相同应用和时限重跑完整文件组。
- [容量保护回归](../../app/src/androidTest/kotlin/com/tanuki/WorkspaceStorageTest.kt) 首轮的隔离目录只标记了 DSH，新增的基础组件检查提前返回，未走到容量断言。补齐隔离目录的测试标记和入口后重新构建测试包，在 emulator-5582 仅替换仪器并复跑 6 项启动恢复、8 项版本保护和 4 项组件界面测试。保留原容量限制及断言，发布 APK、探针应用和调试应用字节未改动。

- 先行回归复现基础目录损坏和旧版号仍显示为可启动。旧界面在依赖锁失效后找不到「修复 DSH」，修正后该回归通过。前期 K2 组合复用旧的模块名时遇到方法不匹配，在同模块重新编译后恢复。未将隔离测试重复计入整套测试。

- 终端保留分片背压和回执顺序。在不同语言、控制符密度和设备上的表现各有差异。

- 模拟器为 Pixel_7_API_34_arm64 的 emulator-5582 和 emulator-5584。仅使用合成账号、受控工具和指定模型服务。恢复原网络和安装权限。未修改 SELinux、系统分区或真实手机。
- 用户的工程和授权保留。需要再次确认运行方式时，操作拒绝及恢复记录均应保留，不得在无确认时改用其他后端。维护过渡窗口和更新回滚不能仅凭进程响应判为成功。

## 产物与校验

- Android ARM64 开发签名预发布版共 32,211,716 字节，SHA-256 为 `6c0a702483cc108387ff7a0a03870555d18fd765a1816edd89a97b692876b7dd`。见[取包说明](../ARTIFACTS.md)。调试及性能探针不交付。
- 发布前执行 python3 scripts/check-handoff.py 的 --pr、--integrate 和 --release，运行 scripts/package-source.py 与 scripts/check-publication.py 校验候选。真实发布状态以 [GitHub Release](https://github.com/leezzou/tanuki/releases/tag/v0.1.56) 和工作流为准。
- 清理 20261226-1019-runtime-access.md。0.1.51 的版本、合并与发布记录、实测范围和未覆盖事项已转入[开发历史](../DEVELOPMENT-HISTORY.md)、[更新说明](../APP-UPDATES.md)和[测试报告](../TEST-REPORT.md)。修改 0.1.51 的前项引用，保留仍在使用的交接与设备依据。

本轮核对原始计时后也更正了 0.1.55 的 8 项组件测试用时。报告脚本此前只读到千分位逗号前的第一个数字，已按原完整仪器结果 1223.036 秒更新。0.1.56 的 10 项为 1507.493 秒。
