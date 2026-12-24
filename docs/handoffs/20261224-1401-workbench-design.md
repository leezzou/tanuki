# 交接：20261224-1401-workbench-design

- Agent/会话标识：豆芽 Android 发布集成
- 时间：2026-12-24 14:01 +08:00 起
- 状态：候选验证完成，实际上传与合并以 GitHub 状态为准
- 前一记录：[返回导航和官方 Agent](../DEVELOPMENT-HISTORY.md#2026-12-24-返回导航与官方-cli)

## 用户目标与范围

用户要求整体学习 DSH Go 的界面、配置、引导和交互，保留豆芽自己的精简流程，统一账号与选模体验。本次从 0.1.28 覆盖安装实测出发，优先收拢工作台、设置与外观、首次使用、选模和无会话时的工具入口。只在授权的隔离测试设备验证，不读取个人数据。

## 当前状态

开始时 main 为 c02b90c717d57c5d593dbf9dcb51a34c1ce1a251，0.1.28 已发布，PR #119 头部 b1c59243d402865d0c0c230bc63b3ddba1ded213。六份附件经在线比对，下载 APK 覆盖安装成功。复查发现未安装文案重复，模型选择弹层空白过大，宿主外观页只有明暗单选，缺少可调整的颜色和文字比例。0.1.28 仍在运行 GitHub CI 时先在本机独立目录验证界面方案。

开发基线为 0.1.28 合入后的 main a3d9979b5f5aaafbbac89ad2ac706d06ad3b6753。

## 本次改动

| 文件 | 改动与目的 |
|---|---|
| flutter_ui/lib/appearance.dart、style.dart、studio.dart、hub.dart、hub_chrome.dart、setup.dart | 统一引导、设置与工作台的外观、搜索、工具前置条件与进度。 |
| flutter_ui/lib/account.dart、main.dart、chat.dart、conversation.dart | 登录、按渠道与按助手同级可见，区分同名模型，缩短键盘下的操作行，合并草稿回显。 |
| flutter_ui/lib/tools、extensions.dart、session_details.dart、parallel.dart、call.dart | 统一工具标题与页面，同名终端编号，确认后可切回上一个连接，显示真实共享任务板开关。 |
| app/src/main/kotlin/com/tanuki 下的 chat、ui、relay、tools、storage | 让连接和同一绘制表面分别管理生命周期，保存外观、序号与文本，核实主机的任务板状态，失效文件回到可操作目录。 |
| flutter_ui/test、app/src/test、app/src/androidTest | 针对搜索、账号、模型、终端、文字输入、任务板、帧行为、连接重建、文件恢复和浏览器交互增加回归。 |
| README、docs、app/build.gradle.kts | 更新入口、协议、验证、版本与使用限制，分离历史行为和当前实现。 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
|---|---|---|
| `bash scripts/verify-flutter.sh` | Flutter 3.50.4，175 项通过 | 包含 80 字输入及延迟回显测试。 |
| `./gradlew :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue` | 1,691 项通过，lint 116 个警告、2 个提示 | 完整参数和失败重测见[测试记录](../TEST-REPORT.md)。 |
| `node --test scripts/test-*.mjs`、Python、契约和锁校验 | Node 85 项、Python 186 项通过，锁检查覆盖 737 个条目和 3 个负例 | 旧版和本版的 CLI 矩阵分开记录。 |
| AndroidJUnitRunner 分组、真 DSH 和授权本地模型 | 隔离 ARM64 模拟器，97 项通过 | 手工输入、主题、帧测量使用多次中间构建。文件组与聊天动效组初测有失败，修复后在同一最终调试 APK 逐组通过。 |
| `:app:assembleModernRelease`、aapt、apksigner 与 ZIP 条目检查 | 开发签名工作区版，ARM64，24791493 字节，检查通过 | 安装身份与调试版不同。 |

## 未完成与暂停项

本次不含实时提问回答链路。旧的展示测试不代表主机收到用户回答。未登录真实账号，未验证真机性能、公网配对和付费语音链路，未覆盖 Android 全量仪器或全新弱网安装。用户已恢复密钥需求。

## 下一步

1. 公开前执行交接集成、严格发布检查、源码打包与上传检查。仅在已验证的代码树上创建预发布，核对六个附件与校验清单，再从 GitHub 下载覆盖安装。
2. 下一版将助手提问与权限确认分开，验证真实 DSH 能在同一会话收到单选、多选和自填结果，检查断线和改选会话不会误发送。

## 约束与风险

- 设备仅为 Pixel_7_API_34_arm64 的隔离测试实例 emulator-5582。原 WebView 不支持独立配置，本轮仅在该模拟器启用已安装的新版组件。合成数据、临时 HOME 和指定本地模型，不上传日志与截图。
- DSH Go 仅作为公开交互和协议参考。沿用 Magpie 的 MIT 声明和已有必要许可，未引入 DSH Go 的 AGPL 代码。
- 变更绘制表面曾使服务启动后页面变空白，改用稳定 FlutterView 并以 PixelCopy 回归。模拟器帧间隔不能外推手机帧率。测量摘要见[测试记录](../TEST-REPORT.md)。

## 产物与校验

- 0.1.29 / 34，开发签名，com.tanuki.modern.workspacecheck，minSdk 26、targetSdk 28。候选 APK 的 SHA-256 为 `630146e1de893b0f37737081e60dcfef206ecfac4860d8f6106ec0760a997d54`。完整交付目录为 artifacts/releases/0.1.29/。打包后核对外部清单和在线附件，源码 ZIP 的哈希不写回归档。
- 发布前清理过期的 `20261112-0053-settings-appearance.md`。早期设置导航与偏好行为、当时的验证和边界已迁入[开发历史](../DEVELOPMENT-HISTORY.md)，当前实现见[设置](../SETTINGS.md)和[设计规则](../DESIGN-TOKENS.md)。保留最近集成依据、未完成事项和独立 QA 记录。
