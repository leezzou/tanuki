# 交接：20261223-1437-douya-workbench

- Agent/会话标识：Codex / 豆芽工作台
- 时间：2026-12-23 14:37 起，上海时区
- 状态：已完成候选开发与本地验证，等待发布流程
- 前一记录：[DSH Go 对比](20261223-1420-dsh-go-comparison.md)

## 用户目标与范围

用户要求重写原生聊天、远程连接与托管、终端、语音和团队界面，加入 DSH 以外的 Agent，并将产品改名为豆芽。用户明确取消过时的角色和界面限制，授权直接实现和测试。随后明确要求发布下一版本。沿用既有工作区验证渠道和开发签名，保留 Android 数据目录、安装身份与升级协议。不上传账号资料，不使用真实模型凭据。

## 当前状态

基线为 `daff295f285f468043abb5d4f083714f335b39bb`，分支 `feature/flutter-workbench-1223`。上版 0.1.21/code 26。发布候选 0.1.22/code 27 使用 `com.tanuki.modern.workspacecheck`，调试使用 `com.tanuki.modern.rewrite.workspacecheck`。核对远程版本、各附件及公开标签，未发现更高版本。标准本机队列目录不存在，保留原有无版本草稿。产品入口、部署条件、验收限制见 [工作台](../WORKBENCH.md)、[运行方式](../RUNTIME-LAUNCH.md)、[远程连接](../REMOTE-CONNECT.md)和[工具](../WORKBENCH-TOOLS.md)。

## 本次改动

| 文件 | 改动与目的 |
|---|---|
| `flutter_ui/`、`app/build.gradle.kts`、`settings.gradle.kts`、`MainActivity.kt`、`ui/TanukiUi.kt` | Flutter Android 嵌入、流式聊天、Markdown、输入、历史、审批、导航与官方页切换 |
| `chat/`、`agents/`、`tools/`、`device/`、`app/src/main/assets/`、清单与资源 | 宿主通道、ACP v1、语音轮次、终端、团队、无障碍和 ADB / rish 受限入口、豆芽名称和图标 |
| `runtime/`、`Launcher.kt`、`RuntimeManager.kt`、`UpdateManager.kt`、`ui/RemoteHostSettings.kt` | 启动模式、自检、进程租约、SSH 三种用途、托管服务和 DSH Remote 网页 |
| `app/src/test/`、`app/src/androidTest/`、`scripts/`、`.github/workflows/verify.yml` | 宿主回归、模拟器合成检查、Flutter 校验、构建及源码分发 |
| `README.md`、`AGENTS.md`、`docs/`、`licenses/`、`THIRD_PARTY_NOTICES` | 更新使用说明、旧限制、实现边界和依赖清单 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
|---|---|---|
| `bash scripts/verify-flutter.sh` | Flutter 3.50.4 / Dart 3.14.4，格式、分析及 15 项测试通过 | 含三种布局宽度、纯 SSH、授权、超长输入、终端和团队、挂断和并行协作 |
| `node scripts/test-{browser-client,phone-client,phone-control,managed-remote}.mjs` 分别运行 | 7、18、9、3 项通过 | 使用合成服务和临时目录 |
| 以 `python3 -B` 分别运行 `scripts/` 下的 `test-tawcroot-build.py`、`test-native-cache.py`、`test-publication.py`、`test-app-release.py`、`test-agent-workflow.py`、`test-release-source.py`、`test-check-handoff.py`、`test-merge-release.py`、`test-development-gates.py` | 分别通过 3、9、21、27、20、14、11、46、28 项 | 校验构建脚本、缓存、源码过滤、工作流、打包和交接 |
| `./gradlew -PtestBuildType=debug :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest` | JDK 17、SDK 36、NDK 27.2，独立测试后缀，初轮 1566 项通过 | 使用与中央仓库校验值一致的本地 Kotlin 编译器镜像。APK 已检查 Flutter 资源和 ARM64 运行库 |
| `python3 -B scripts/check-rpc-contract.py`、`check-native-parity.py`、以 Python 运行 `scripts/remote-relay/` 下 `test_remote_relay.py`、`test_quickstart.py`、`test_mdns.py`，以 Node 运行 `scripts/test-dsh-path-cache.mjs`、`test-chat-session-open.mjs` | 全部通过 | RPC 与功能清单结构、9 + 20 + 20 项中继回归、路径缓存与打开会话 |
| 本机 DSH 0.2.2-rc.5，临时 HOME 与回环网络 | 托管脚本启动、复用、停止通过。独立协议测试真实 PTY 的创建、双向附加、缩放、回显、关闭均通过 | 无模型，见[终端验证](../WORKBENCH-TOOLS.md) |
| 在 Android 14 模拟器以「仅 SSH」连接本机回环测试服务 | 核对指纹并建立两条 ACP 管道，单次发送和多选并行发送均收到预期回复 | 调试构建的合成 Codex、OpenCode 适配器，未调用实际供应商 |
| [首轮集成命令和设备记录](../TEST-REPORT.md) | 0.1.22 debug、AndroidTest、release 构建成功，1568 项 JVM 全过，lint 0 错误 / 128 警告 / 2 提示，模拟器 3 项仪器通过 | 0.1.21 同渠道覆盖升级，验证身份和引导偏好不变。真实 APK 连接回环测试 SSH 和真实 DSH，托管复用、PTY 输入回显、团队入口和停止服务通过 |
| `python3 scripts/check-handoff.py` 的 PR、集成与发布检查，`package-source.py`、`check-publication.py` | 候选源码清单与 ZIP 校验通过，APK 扫描的两处格式标记与许可邮箱已对照旧包核实 | 仅第三方原始 POM 和许可存在上游空白行，项目代码空白检查通过 |

独立审查发现聊天 Markdown 链接可能以普通标签打开 DSH 授权页面。补充普通标签、恢复入口、子请求和重定向拦截，官方登录继续走单独临时标签。修正已有 DSH 主机的登录令牌提示。原生归档的 tawcroot 重建条件已在测试记录更正。首轮推送后因安全问题单独追加修复，发布前重新绑定最终提交的独立审查与 CI。复用同一组 Gradle 任务重跑成功，1569 项 JVM 通过，lint 0 错误、128 警告、2 提示。完整测试命令与 APK 身份见[最终候选](../TEST-REPORT.md)。同一测试 AVD 的独立临时系统 WebView 113 缺多资料支持，新增浏览器用例无法创建控制器。改用该 AVD 的 WebView 159 只读副本（emulator-5584）重跑，品牌、密钥存储、Flutter 对话与普通标签授权页拦截共 4 项通过。在 emulator-5582 临时盘复验 0.1.21 到最终候选覆盖升级和已安装文件散列。

## 未完成与暂停项

未测试真实账号、付费模型任务、真实远程电脑、真机麦克风或无障碍授权实测。DSH Remote 通过独立网页，未实现原生票据配对。语音收发按轮次进行。启动加速模式受设备限制。API Key 保存问题保持暂停。

## 下一步

1. 在空闲、仅有测试数据的设备检查本机 Ubuntu 安装、运行方式回退、已安装环境迁移和主机切换。
2. 在获准的测试账号下检查真实 Agent、TTS 与识别引擎、远程登录和团队任务；敏感设备权限保持按需启用。

## 约束与风险

临时 AVD 仅用 `Pixel_7_API_34_arm64`、`emulator-5582`。已有镜像安装大调试包时返回存储不足，改为同一 AVD 的独立临时数据盘，未清空或卸载已有应用。首轮 Gradle 未触发 Flutter 资源任务，已显式绑定预构建依赖。首轮设备测试静止会话首帧缺失，改为在组合阶段订阅通道就绪状态。主题回归暴露的 Android 图标与启动窗口旧色已统一。第一轮 0.1.22 构建期间加入发送状态回归，旧编译产物缺少同时更新的方法，作废整轮结果。关闭语音的退场延时、跨会话发送状态残留、终端用户接管均已补对应回归。

## 产物与校验

发布目录为 `artifacts/releases/0.1.22/`，源码包、原生对应源码和校验文件与 APK 同发。GitHub 展示标题使用豆芽，仓库和附件保留原名兼容旧客户端。是否已完成发布以远端版本标签、六附件与校验清单为准。候选验证日志、临时模拟器数据和截图均不入库。作为本次集成维护方刷新共享指针与印章。核查现有交接后，旧设备、动效、首启、设置与自动发布等记录仍有独立未验事项或验证证据，保留原记录及版本对照，无本次范围内可删除的过期记录。
