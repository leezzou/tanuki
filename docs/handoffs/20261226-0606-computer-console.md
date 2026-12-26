# 交接：20261226-0606-computer-console

- Agent/会话标识：豆芽环境与连接集成
- 时间：2026-12-26 06:06 中国标准时间
- 状态：已完成
- 前一记录：[0.1.49 对话渠道与独立安装](20261226-0434-channel-feedback.md)

## 用户目标与范围

- 让手机直连电脑时可以找到终端、切换助手并看清账号在哪台设备上使用。完善手机渠道的模型获取、多助手登录隔离、撤权与会话恢复。继续解决终端启动性能、运行环境可见状态和冷启动响应。
- 保留原生聊天、文件、浏览器、工作台和协作，DSH 可选，不添加底栏。对项目数据、真实凭据和签名保持隔离。只用授权的 ARM64 开发模拟器、合成账号、受控网络和本机回环模型。

## 当前状态

- 从 0.1.49 第 6 个候选准备独立改动，工作镜像与上一版发布源码分开。合入 #140 后的 main 为 3bcf18eb862a1af1369cdebab6ba5a3329b5a4cd，已核对远端及合并后源码树。
- 分支 feat/computer-console，Android ARM64 开发签名预发布候选 0.1.50，版本码 55。主线核对使用远端 SHA。分别核对界面、电脑连接、运行状态和模型请求去向。未使用个人账单或真机。
- 第六个候选修正了电脑指纹取消后的检查、用户名校验、扫码引导、主机标注和快速退出的命令读取。与第五个候选都已包含 Codex 已知元数据提示的窄范围兼容。第八个候选在引导中要求显式选择账号，返回后丢弃迟到的继续请求。第九个候选尝试修复小窗键盘，重试仍失败。第十个候选跟随原生编辑器焦点，加入首次输入、收起、展开和撤权的检查。最终设备、各轮范围和 18 个场景见[测试记录](../TEST-REPORT.md)，计时方法和实测值见[运行基准](../RUNTIME-BENCHMARK.md)。

## 本次改动

| 文件 | 目的 |
| --- | --- |
| flutter_ui/lib 中的 setup、composer、account、agents、bindings、channels、desktop 及 hub | 聊天区同时显示登录和模型，整理电脑入口、默认分配、刷新范围和终端选择。暂停的渠道先重读本机 |
| Kotlin chat 下的 AgentArchive、AgentPool、ChatSurface、CliModelSwitch、ModelCatalog、ModelChannel 与 WorkspaceHub | 记录完整纯文字对话凭证，恢复和确认时复查授权。模型目录分页与取消不改写当前默认项 |
| relay/ComputerScanner、PairingPage、ui/ComputerConnection、RemoteHostSettings、runtime/ComputerTarget | 支持从连接入口粘贴配对信息或 SSH 登录命令，旧连接和草稿分别复核，阻止跨主机复用 |
| runtime 下的 Launcher、RuntimeBackend、RuntimeCoordinator、RuntimeManager、RuntimeControl、RuntimeComponents、BaseVerification、RootBaseReview 等 | 复查短命令输出，主动复核基础工具，不自行提升权限。替换系统或 Node 时丢弃过期检测，停止状态与安装缺失分别显示 |
| assets/cli/bridge.cjs、guest_pty.py、tools/LocalTerminals、flutter_ui/lib/tools | 按程序隔离终端登录配置，减小本机待显示输出的积压。保留 SSH 独立队列 |
| MainActivity、TanukiApp、BrowserStartup、BrowserLibrary、AgentBrowserController、AgentBrowserPage、BrowserOverlayWindow | 主界面启动时异步准备浏览器。已保存权限在启动时生效，文件有可靠索引后才显示完成。小窗等待输入法连接网址栏 |
| app/src/test、app/src/androidTest、flutter_ui/test、scripts/test-cli-setup.mjs、test-guest-pty.py 和 test-ssh-device.py | 账号、安装、浏览器、触摸、终端、项目与模型边界的回归用例 |
| README、docs 和 app/build.gradle.kts | 更新版本、架构、权限、手机连接电脑、验证结果及使用入口 |

## 验证记录

| 实际命令或操作 | 结果 | 证据与范围 |
| --- | --- | --- |
| flutter analyze --no-pub、flutter test --no-pub --concurrency=1、dart format --output=none --set-exit-if-changed lib test | 通过 | 643 项，85 个文件无格式变化 |
| python3 scripts/check-rpc-contract.py、node --test、python3 -I -B scripts/test-guest-pty.py | 通过 | 两组 Node 测试共 235 项，PTY 14 项 |
| :app:assembleModernDebug、:app:assembleModernDebugAndroidTest、:app:testModernDebugUnitTest、:app:lintModernDebug | 通过 | 第十个候选执行 JVM 2458 项，零失败、错误或跳过，含桌面网关互通 11 项。Lint 0 错误、125 警告 |
| adb install -r -t 及明确选择测试类的 am instrument、test-ssh-team-device.py、test-ssh-device.py、test-ssh-terminal-device.py | 通过，按候选区分 | Android 14 ARM64 调试应用与合成数据，见[验收记录](../TEST-REPORT.md) |
| :app:assembleModernRelease、:app:assembleModernProbe、:app:assembleModernProbeAndroidTest | 通过 | 运行组件逐文件对比及设备计时见[运行基准](../RUNTIME-BENCHMARK.md) |
| scripts/test-root-runtime.py 和独立 Linux ARM64 虚拟机 | 通过，限夹具 | ADB 特权夹具与独立内核，不代表 APK 有宿主 Root |

## 未完成与暂停项

- Root 真机首次安装与动态撤权、真正公网电脑配对及用户遇到的网络问题、实际 DeepSeek 登录后的原始 403、跨厂商电量管理、低 API 机型、实机回声与长期后台尚未完成验收。未使用真实个人账号或未授权设备。
- 用户已恢复账号与密钥需求。只用合成授权和用户指定的回环服务验证。没有新增暂停项。

## 下一步

1. 按本次提交核对标签、签名和七份附件，发布后从 0.1.49 做应用内覆盖升级，核对主机、模型、项目和历史保留。以实际发布与合入状态为准。
2. 若获得专用的 Root 真机验收条件，对照[特权后端](../ROOT-RUNTIME.md)验证拒绝授权、撤权、独占、容器退出和残留挂载。对原始 403 只记录请求阶段和脱敏状态码，不收集账号密钥。

## 约束与风险

- 仅用已有 Pixel_7_API_34_arm64 模拟器 emulator-5582 和 emulator-5584，未卸载应用或清除应用数据。5582 遇空间不足，仅清理该测试包内 3 处可以重建的 Node 编译缓存。第九个候选再次出现空间不足，移除了 0.1.25 前四组废弃的适配器依赖，保留锁文件及当前程序，随后两台覆盖成功。临时互联网、存储和显示测试只影响隔离测试环境。原始日志、私有目录、个人数据、模拟器映像与开发密钥不上传。
- 第一轮诊断发现登录入口过窄、浏览器判定未等待可见画面，以及 PRoot 在高负载下超时。修正后按相同条件复查。宿主休眠期间的计时未用作性能结论。独立审查指出换模权限和临时浏览索引两个问题，补回归后复核通过。
- PRoot 和普通 chroot 不保证隔离恶意代码。安装与终端使用管理器的显式能力，普通助手不能从宿主继承特权。手机密钥不传递给电脑。

## 产物与校验

- 开发签名 com.tanuki.modern.workspacecheck，0.1.50 / 55，minSdk 26，targetSdk 28。APK 共 32,066,824 字节，SHA-256 为 9999e23351fd5a8a05805eae41d175d4ecfe36ae3d455f819b380e026917d474。目标目录为 artifacts/releases/0.1.50/。调试包名不同，不能直接互相覆盖。
- 归档 0.1.45 的工作台交接，版本与验证要点已迁入[研发历史](../DEVELOPMENT-HISTORY.md)、[测试记录](../TEST-REPORT.md)和相关专题。清除过期记录、修复相邻链接，保留 0.1.46 至 0.1.49 和仍含独立验收事项的记录。
- 首次上传检查将同一合成 SSH 测试目标在工作区、索引和源码包中各标记一次。该用例换用保留的示例域名，保留单独的 .local 地址测试。此后重新运行 JVM 全套、交接检查与源码打包校验，未修改 APK 中的任何产品代码。
- 本批由主维护方刷新共享状态。提交前执行 check-handoff.py 的 --pr、--integrate、--release，package-source.py、外部校验和与 check-publication.py。推送后用同一提交生成交付附件。[GitHub 版本页](https://github.com/leezzou/tanuki/releases/tag/v0.1.50)和主线历史用于核对发布与合入结果。
