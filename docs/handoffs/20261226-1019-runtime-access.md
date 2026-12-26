# 交接：20261226-1019-runtime-access

- Agent/会话标识：豆芽运行环境、连接与账号集成
- 时间：2026-12-26 10:19 中国标准时间
- 状态：集成验证完成，候选待按提交核验发布和合入状态
- 前一记录：[0.1.50 电脑连接与模型选择](20261226-0606-computer-console.md)

## 用户目标与范围

- 让手机连接电脑和打开终端更直接，保留每一台电脑的选择和授权边界。先配置登录和模型，再决定安装和运行哪些助手。
- 统一运行后端的启动检查和普通用户进程管理。解决大量输出下终端迟钝，区分浏览器操作与模型回复失败，按实际需要启动浏览器。
- 保留原生聊天、浏览器、文件和多助手，DSH 可选。不恢复网页入口或底栏。只用隔离测试盘、合成账号、获准的回环服务和本机 Linux 虚拟机。

## 当前状态

- 从 0.1.50 开展独立改动，分别验证后再集成。上一版发布提交为 9a85edb1eb48185c087f73c46c6b20b65e88c778，PR #141，合并后远端 main 为 f1820459ebf7ef9f59495ca35d761643aac27518。
- 新分支 feat/runtime-access。Android ARM64 开发签名预发布目标为 com.tanuki.modern.workspacecheck 0.1.51 / 56。

## 本次改动

| 文件 | 改动与目的 |
| --- | --- |
| app/src/main/kotlin/com/tanuki/ui、flutter_ui/lib/hub_chrome.dart、tools/terminal.dart | 电脑准备指引附同版脚本入口，普通 SSH 首次显示当前电脑和确认。创建结果未知先查窗口，过期回调不得把命令发给新电脑 |
| flutter_ui/lib/account.dart、bindings.dart、channels.dart、plan.dart | 账号单独刷新，保留失败前的目录。区分可见模型、默认模型和当前会话的渠道 |
| agents/CliSession.kt、chat/AgentPool.kt、DeepSeekBroker.kt | 模型拒绝与浏览器执行分开处理，按实际发起请求的账号和版本同步过期状态 |
| MainActivity.kt、TanukiApp.kt、browser/BrowserStartup.kt、tools/ToolsBridge.kt | 普通聊天按需准备浏览器，用户手动打开和工具使用共享控制器，登录页继续隔离 |
| runtime/RuntimeBackend.kt、Launcher.kt、RuntimeManager.kt、GuestDiagnostics.kt、DshStartup.kt、PrivilegedBackend.kt、RuntimePolicy.kt | 把会话专属启动参数和通用后端分开，按本次选中环境运行自检，核对退出与报告 |
| app/src/main/assets/cli/guest_pty.py、scripts/test-guest-pty.py | 写满时暂停发送剩余帧，继续接收键盘、尺寸及退出事件，保留数据顺序 |
| app/src/test、app/src/androidTest、flutter_ui/test、app/build.gradle.kts、README.md、docs | 回归用例、版本、使用说明、接口、基准、上传和交接记录 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
| --- | --- | --- |
| Gradle :app:assembleModernDebug、:app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest --rerun、:app:lintModernDebug | 构建成功，JVM 2,471 项，无失败或跳过。lint 0 错误，125 警告，2 提示 | 真实桌面网关互操作 11 项计入 JVM |
| scripts/check-rpc-contract.py、node --test、scripts/test-guest-pty.py、dart format、flutter analyze、flutter test | RPC 通过，Node 144 和 91 项，Python 18 项，Dart 85 文件格式无变动，Flutter 685 项 | WebView、音频以及供应商真实授权的能力分开验证 |
| adb shell am instrument、scripts/test-ssh-device.py、test-ssh-terminal-device.py、test-ssh-team-device.py | 两个已存在的 Android 14 测试实例，合成 Ed25519 登录、三个终端、合成双助手。无 DSH 环境实跑 Codex 与 Claude Code，受控 403 保留登录 | 详细过程、失败与限制见[18 个场景及版本验收](../TEST-REPORT.md) |
| 预发布及探针构建、TerminalDisplayDeviceTest、RuntimeBackendDeviceTest、scripts/test-root-runtime.py | 比对 23 项 AOT 与运行文件，三种免 Root 方式及 userdebug chroot，另用 ARM64 Linux 虚拟机验证三条特权路径 | [逐轮测试](../RUNTIME-BENCHMARK.md)。真实 Root 手机未测 |

## 未完成与暂停项

- 真实手机 Root 管理器与厂商内核、实际跨公网 SSH 或配对、真实用户登录和原始 403 的来源、外网额度、实体机持续耗电与声学打断未验收。没有恢复 DSH 网页或底部导航。
- 用户已明确恢复账号和 Key 管理。没有新增暂停项。独立准备的下版电脑记录编辑、后端登记和安装重试不在此包内。

## 下一步

1. 在推送后按候选提交独立复核、核对七份附件和标签。使用旧版的更新入口在同签名测试盘覆盖验证，检查已有项目、配置和历史。以实际发布页和主线状态为准。
2. 集成新的后端登记和电脑登录变更，优先复测切换电脑期间登录失败、应用退出与凭据缺失，验证 Root 独占时安装或登录保持已有配置。
3. 具备专用真实设备时，继续[特权模式验收](../ROOT-RUNTIME.md)。重现个人渠道 403 时只保留脱敏状态及发生阶段。

## 约束与风险

- 只使用 Pixel_7_API_34_arm64 的 emulator-5582、emulator-5584，未清空数据或卸载用户应用。仅在独立测试目录移除与重装运行组件。临时网络关闭及回环转发均已还原。
- 早期候选的测试程序遇到终端排空系统调用被 Android 拒绝。记录拒绝并逐字节验证全部输出，浏览器设备脚本的点击曾触发文字长按，按实际指针事件复核。另有默认页面模式重载与授权交还的读数竞争，补充主文档序号和主线程快照检查。测试恢复浏览器授权和停服竞态导致第 5 个候选的悬浮窗组中止，第 6 个候选增加前台注册确认并复测。六个候选的调试应用摘要一致。装载检查曾在连接测试进程前失败，核对状态后重跑，不计入通过数。审查补充 SSH 回执中断、诊断中止时旧结果、启动工具超时的处理和回归。
- PRoot 与普通 chroot 不承诺隔离恶意代码。手机账号不发送给 SSH 电脑。私有目录、开发凭据、原始日志和模拟器映像不上传。

## 产物与校验

- ARM64 开发签名 com.tanuki.modern.workspacecheck，0.1.51 / 56，minSdk 26，targetSdk 28。APK 共 32,092,864 字节，SHA-256 为 61eea66691f4f3ed9d68527cf9c0e6cee9727fe202493bf417a1c189874aee38。签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。目标目录为 artifacts/releases/0.1.51/。
- 0.1.46 的独立事项已由后续版本跟进，原始验证边界保留在[测试记录](../TEST-REPORT.md)和[历史事实](../DEVELOPMENT-HISTORY.md)。本次移除已到期的单条 0.1.46 交接，修复后继记录引用，保留 0.1.47 至本版及长期未验事项。开发签名 APK、更新清单、SSH 脚本及源码和摘要见[取包说明](../ARTIFACTS.md)。
