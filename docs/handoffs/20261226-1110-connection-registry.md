# 交接：20261226-1110-connection-registry

- Agent/会话标识：豆芽运行注册与电脑登录集成
- 时间：2026-12-26 11:10 中国标准时间
- 状态：集成验证完成，候选待核对发布和合并状态
- 前一记录：[0.1.51 电脑终端、共享授权与运行自检](20261226-1019-runtime-access.md)

## 用户目标与范围

- 让首次连接自己的电脑时有明确的准备步骤。已经连接过的电脑可直接改登录信息，未成功前保留正在使用的会话和原有配置。
- 把运行后端登记、特权维护约束与 Agent 管理分开。用户操作发生冲突时保留安装情况，并给出可执行的处理办法。保留免 Root、独立账号、普通 SSH 和原生聊天。
- 在隔离的工作区先做编译、合成存储中断验证和 Linux 虚拟机运行。只在两台已有的测试模拟器做集成回归与更新验证。

- 0.1.50 升级时发现 Android 14 系统安装页点「打开」会关窗回桌面。在本版分离安装器任务，保留原有校验、授权与取消行为。

## 当前状态

- 隔离阶段以 0.1.51 现有改动为基线，正式集成分支 feat/connection-registry。0.1.51 合并后远端 main 为 545d8bec36d42a8f5e3305193bea66c6f9abbd63。交接中记录的测试按实际执行范围划分。
- 目标为 Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck 0.1.52 / 57。

## 本次改动

- 新增 [后端登记与选择](../../app/src/main/kotlin/com/tanuki/runtime/BackendSelection.kt)。后端声明监管方式、优先级和写入身份，核对权限、标识、锁位和当前装载器。运行时、命令行维护、登录与 Flutter 页面区分临时占用和程序缺失。
- [连接电脑](../REMOTE-HOST.md)加入首次使用准备入口以及按已存电脑修改登录。表单提示位置适应小屏和大字。旧密码与私钥不带入草稿。选定记录和当前连接在认证通过后一起发布，防止旧请求覆盖新选择。
- 将校验后的更新交给独立安装任务。保留安装前条件、应用校验和限时只读授权。用真实安装器核对自有包名，测试对照豆芽当前标签，不再假定早期英文名称。
- 保持原生聊天、终端、文件、浏览器、无 DSH 使用和独立授权。没有改应用包名和最低版本。接口说明见 [INTERFACES](../INTERFACES.md) 与 [RUNTIME-ARCHITECTURE](../RUNTIME-ARCHITECTURE.md)。

## 验证记录

| 执行 | 结果 | 范围 |
| --- | --- | --- |
| Gradle :app:assembleModernDebug、:app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest --rerun、:app:lintModernDebug | JVM 2,494 项，无失败或跳过，lint 0 错误、125 条警告、2 条提示 | 包含 11 项桌面网关互操作 |
| python3 scripts/check-rpc-contract.py、node --test、scripts/test-guest-pty.py、dart format、flutter analyze、flutter test | RPC 通过，Node 144、91 项，Python 18 项，Flutter 691 项通过 | Dart 检查 85 个文件，格式未变 |
| adb shell am instrument、scripts/test-ssh-device.py、test-ssh-terminal-device.py、test-ssh-team-device.py | 单独的连接页面 21 项，SSH 表单另 1 项，三个真实终端、三轮协作、安装权限 5 项、组件 5 项 | 电脑用受控 SSH 和合成登录，未读取真实凭据 |
| TerminalDisplayDeviceTest、TerminalInputTimes、TerminalBackpressureTest、RuntimeBackendDeviceTest、scripts/test-root-runtime.py | 检查 AOT 探针与预发布包中 23 项文件，9 轮 1 MiB、60 次 Tab、3 种免 Root 配置和 userdebug chroot | [实测表格](../RUNTIME-BENCHMARK.md) |
| 独立 Linux 虚拟机与模型回环 | 三种特权配置共核对 180 次写入。Android 用用户指定的模型服务实跑 CLI，另做无 DSH 和合成模型拒绝验证 | [验收矩阵](../TEST-REPORT.md) |

## 未完成与暂停项

- 没有新增暂停项。未验证真实 Root 设备、真实个人授权或计费、公网中继、相机实扫、各厂商后台、长期耗电和声学全双工。
- 浏览器输入 6 项初测有 1 项失败。真实 WebView 的按键被阻止，返回时未观察到操作暂停提示（BrowserInputThreadTest.kt 第 162 行）。同一 APK 连续两次单独复测该项，再跑全组 6 项均通过。主线程忙时超过 500 毫秒会拒绝输入并取消排队的权限判断。初测未单独测量该时长，不能将超时认定为确定原因。没有放宽输入授权或修改测试门槛。
- 账号客户端的真实 403 未确认原因。受控拒绝只验证网页与模型结果分开处理。没有改用其他计费渠道。
- 下一版的消息定位、工具回传和安装恢复改动未纳入本次包。本版发起安装后点「打开」仍须用后续更高版本验证。

## 下一步

1. 对最终完整提交独立审查与远端校验，核对七份发布附件、标签和合并树。参照 [APP-UPDATES](../APP-UPDATES.md) 做同签名覆盖升级，保留用户数据。
2. 继续在隔离测试环境验证阅读旧消息时的定位、工具回传和空目录安装单个助手。遇到真实账号拒绝时只核对经过脱敏的操作阶段和状态。

## 约束与风险

- 使用 Pixel_7_API_34_arm64 的 emulator-5582 与 emulator-5584，保留各自数据。仅在隔离测试盘临时切换网络和安装权限，完成后恢复。没有为 Android 应用自动申请 Root、改变 SELinux 或修改系统分区。
- 0.1.50 发起更新后，完成页曾停在桌面。核对系统任务及退出原因后，将安装应用和安装器的任务分开。已核对确认页，不把它计作安装后打开的验证。
- 测试仅操作合成账号、受控工具、公开依赖和指定模型服务。未把原始日志、私有项目或设备状态装入公开包。

## 产物与校验

- 预发布包 SHA-256 为 `b50df7f1357ede3fe11442abbad04bd68d6286b2037401d56e6299d57d71d87e`，共 32,112,564 字节。调试包和 AOT 测试包不交付给用户。见 [取包说明](../ARTIFACTS.md)。
- 发布前执行 python3 scripts/check-handoff.py 的 --pr、--integrate 和 --release，运行 scripts/package-source.py 和 scripts/check-publication.py 校验公开候选。附件只从一致的提交和已验证 APK 打包。远端状态按实际 [GitHub Release](https://github.com/leezzou/tanuki/releases/tag/v0.1.52) 和工作流核实。
- 已将 0.1.47 的版本身份、标签与合入差异、功能和未验证项归入[开发历史](../DEVELOPMENT-HISTORY.md)及[测试记录](../TEST-REPORT.md)，移除已无独有待办的 20261226-0045-desktop-agents.md，并更新下一份记录的前项引用。保留其余仍用于交接、验证或有未完成事项的记录。
