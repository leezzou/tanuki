# 交接：20261225-1922-local-extensions

- Agent/会话标识：Codex / 豆芽 0.1.44 集成
- 时间：2026-12-25 19:22 UTC+8
- 状态：候选已验证，待发布与合入核验
- 前一记录：[0.1.43 助手工具](20261225-1831-agent-tools.md)

## 用户目标与范围

- 用户要求 Linux、Agent、账号、模型、浏览器、项目、MCP 和技能能够独立使用。进一步扩大本机设备工具的官方 CLI 接入范围，增加按助手分配、逐次确认和受控项目能力。保留原有 DSH 扩展，不恢复聊天网页和底栏。
- 并行同模型工作由主维护方集成，验证只使用测试模拟器和合成资料，不读取已有账号。授权阶段交付 GitHub 开发签名预发布。

## 当前状态

- 自 main 86337dff3010e211d5573a725c0594301c06ee58 建立 feat/local-extensions。0.1.43 已发布及合入 #134。已从 GitHub 回下载全部附件并核对，对应公开源码 1232 个文件及两份原生附件。模拟器内下载哈希一致，覆盖到 0.1.43 后红点消失。系统来源授权与授权后最后一步未测试。Root 真实设备仍未验收。
- 本轮从独立目录汇集新功能，复现检查进程刚返回时下个安装误报繁忙，先补回归再改管理层。

## 本次改动

- 通过 LocalCatalog、LocalExtensions、LocalApprovals、McpLink 和 cli/mcp-session.cjs 实现独立的本机 MCP、技能和逐项审批。ProjectBroker、ProjectTools、ProjectRules 及 project_files.c 用受限目录句柄访问选定项目。文件管理器能新建项目并在空目录创建文件。见[工具说明](../WORKBENCH-TOOLS.md)和[安全说明](../SECURITY.md)。
- local-tools.cjs 按官方 CLI 的加载能力提供工具。bridge.cjs 和 model-gateway.cjs 支持工具结果、思考状态、取消与模型限制。改进渠道刷新、会话授权、进度、工具步骤持久化和分组显示，区分未授权、运行错误和中断。更新 Agent 准入逻辑及安装状态交接。
- RuntimeBackend、RuntimeCoordinator 和 RuntimeHealthCheck 改善后端探测、独立会话与健康检查。增强特权子进程降权、回收、受限进程目录和私有 proc 兼容路径。详细说明见 [Root 运行环境](../ROOT-RUNTIME.md)。补充构建、原生对应源码、CI、设备及宿主回归。

## 验证记录

- `flutter analyze --no-pub`、`flutter test --no-pub --reporter expanded --concurrency=1` 和 `node --test scripts/test-douya-mcp.mjs scripts/test-mcp-session.mjs scripts/test-model-gateway.mjs scripts/test-plan.mjs`，另含 CLI 安装等宿主回归。Flutter 320、Node 158、Python 235、客体 PTY 4 项通过。用 workspace-verification 构建配置执行 assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug、assembleModernRelease。JVM 1860 项，Lint 0 错误、123 警告、2 提示。
- AVD Pixel_7_API_34_arm64，emulator-5584 无 DSH。通过 `am instrument -w` 指定 ProjectToolsDeviceTest、WorkspaceFileManagerTest、FilesBrowserPresentationTest、IndependentAccountDeviceTest 和 RuntimeBackendDeviceTest。七款 CLI 浏览器、Codex 和 Claude 的 MCP、技能、项目及独立账号通过。手工通过对话同意创建和读取，拒绝第二个文件，关闭后恢复步骤。初版临时文件硬链接被 Android 拒绝，改用私有临时文件与禁止替换的原子提交后复测。
- emulator-5582 保留旧环境，2 项生命周期、13 项协议、21 项核心、14 项本地网关对话通过。模拟器用 `python3 -B scripts/test-root-runtime.py --serial emulator-5584 --compiler <NDK工具链> --confirm-test-data --benchmark` 独立测试降权、回收与兼容 chroot。ARM64 Linux 断网测试完整容器。测试条件、计时和差距见[测试记录](../TEST-REPORT.md)。

## 未完成与暂停项

- Root 真机、Android 完整容器和长期稳定性未验收。Android 上的普通 chroot 可能缺少 Claude 依赖的进程目录。未测试真实账户与实际第三方授权或计费、低版本系统、跨公网连接与听筒回声。
- 本机工具尚未接入 Antigravity。自定义 CLI 和远程不开放本机设备工具。CLI 专用登录不改变已有模型渠道。通用 API Key 需用户核对 DSH 同步开关。失效的 DeepSeek 再登录会新建账号。待补显式选择和同一账号核验。
- Android 文档和共享存储仍有宿主直接访问路径，不把普通 chroot、PRoot 或 CLI 自带命令当作可靠安全隔离。

## 下一步

1. 核对本次公开附件、修订、CI、覆盖升级和归档保留。按测试报告比对本机命令、终端与工具回传。
2. 在独立工作区继续集成 Antigravity 显式授权、运行环境服务和文件访问契约、分组对话菜单、账户绑定确认。单独验证后再发布，不对旧账号默许可见。

## 约束与风险

- 仅使用合成内容和用户指定的本地模型。测试目录、原始日志、账号、临时授权和私有主机信息不得上传。署名保留。没有改动系统分区、SELinux、Root 模块和其他应用数据。
- 清理已结束的 0.1.39 暂停渠道与草稿交接。依据、后续回归和未测项已归入[开发历史](../DEVELOPMENT-HISTORY.md)及测试报告，修复受影响的记录引用。其他未完成记录保留。

## 产物与校验

- Android ARM64 开发签名 com.tanuki.modern.workspacecheck 0.1.44 / 49，minSdk 26，targetSdk 28，29113788 字节，SHA-256 为 dbc83cd2080f93328da2ea2109552e6a895c0966dd026c82f7839ef0b055f9ed。Debug 哈希另见[测试报告](../TEST-REPORT.md)。目录 artifacts/releases/0.1.44/ 包含 APK、更新清单、公开源码、原生对应源码和校验文件。
- 提交前运行交接 --pr、--integrate、--release，执行源码打包、校验和上传检查。实际发布及合入状态以 [GitHub 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.44) 和 CI 为准。
