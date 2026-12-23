# 交接：20261223-1615-duplex-runtime

- Agent/会话标识：Codex / 豆芽本机加速与语音
- 时间：2026-12-23 16:15 起，上海时区
- 状态：已完成开发与候选验证，发布见 GitHub
- 前一记录：[0.1.22](20261223-1437-douya-workbench.md)

## 用户目标与范围

对照 DSH Go 完善 tawcroot 与 Direct，支持语音通话中双向同时收发和口头插话。后续明确改为 targetSdk 28，保留包名、证书和数据。修复临时网页返回和旧版默认页问题，增加其他 Agent 的安装，减少终端卡顿、聊天与多个窗口的跳动。API Key 存储问题继续暂停。

## 当前状态

基线 origin/main 和本机均为 fde52260008edccd94fbfa30a701fefc6d8d93fe，0.1.22 已在 GitHub 发布。分支 feature/duplex-runtime。参照 DSH Go 3ceb5a92500a3d6f7888b100c023e9b7eacccabf 的 Android 实现。

## 本次改动

| 范围 | 改动与目的 |
|---|---|
| app/build.gradle.kts、MainActivity、scripts 下发布及设备预检、.github/workflows/verify.yml | 侧载 target 28，通知权限按目标版本分流。识别旧包与新包，新增 Direct 资源和安装器校验 |
| runtime/EngineLaunch、DirectEngine、TawcDevices、Launcher、assets/direct.cjs | tawcroot 设备目录、共享内存及只读绑定，Direct 独立 glibc、客体路径、子进程和 PTY，保留自检与一次回退 |
| runtime/build-direct.py、build-tawcroot.py、licenses/direct、THIRD_PARTY_NOTICES、scripts/package-native-sources.sh | 固定归档与文件散列，补齐许可与原生对应源码 |
| chat/Speech*、VoiceReplies、ChatActions、ui/DshNativeController、flutter_ui/lib/call.dart | 并行听说、插话、回声筛选、软硬件兼容回退、旧会话与停止回执隔离 |
| assets/acp/setup.cjs、runtime/Agent*、LocalAgentLeases、Remote*、SshTransport、RuntimeManager、chat/Agent*、ChatSurface、agents/AcpSession、flutter_ui/lib/agents.dart | 四个适配器的显式安装、检测、每主机互斥、按程序搜索路径、固定错误与耗时，保留自装 ACP |
| ui/TanukiUi、TanukiPageTransitions、tools/TerminalConnection、Flutter 对话、输入与终端 | 临时官网预览只保存在内存。导航和键盘取最大避让量，转场只更新图层。稳定聊天布局、批量交付终端输出并合并尺寸变更 |
| app/src/test、app/src/androidTest、flutter_ui/test、scripts/test-*、README 与 docs | 集成、兼容性、负面用例、用户入口和发布边界 |

## 验证记录

| 命令或操作 | 本轮实际验证 | 限制 |
|---|---|---|
| `bash scripts/verify-flutter.sh` | SDK、格式、分析和 33 项控件测试通过 | 终端小窗 700×180、按键及切换，五帧键盘动画只上报一次，2,000 条历史按需渲染 |
| `./gradlew -I scripts/douya-preview.init.gradle -PtestBuildType=debug :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug` | 离线依赖、指定 0.1.23 / 28，JVM 1,602 项通过，lint 0 错误、129 警告、2 提示 | Lint 将 Play 的 ExpiredTargetSdkVersion 单项降为警告。首次集成构建的 FlutterChatIntegrationTest 少传 agentReady 已修复 |
| `python3 -B scripts/test-*.py` 与 Node、协议检查 | 只运行[测试现状](../TEST-REPORT.md)列明的 10 组 Python、3 组 Node 和 2 组协议检查，186 + 20 项通过 | 依赖与安装回归含合成失败、乱序、符号链接和 SHA 校验，不代表真实上游永远可用 |
| `adb -s emulator-5582 shell am instrument -w -e douyaFixture isolated -e douyaAgents prepared -e class …` | 17 项通过。StableNavigationTest 验证逐帧导航避让，SetupPresentationTest 验证官网返回，FlutterChatIntegrationTest 验证真实 Flutter 纹理和合成聊天页、选择器、无服务终端页。LocalEnginesTest 验证 Direct 和 tawcroot 无回退启动、DSH HTTP 就绪、node-pty 输入和窗口大小、Direct 同步子命令、PRoot、自带安装器与四个适配器的真实初始化。SpeechCallTest 和 SpeechAudioPipeTest 通过 | Android 14，Pixel_7_API_34_arm64 临时数据。第一次选择 Flutter 测试方法误匹配 0 项，未计入。只在独立且已预置四个 Agent 的环境选择对应方法 |
| 本机回环 JSch 与 Paramiko、真实 npm 及独立 HOME | 自装 ACP 不依赖 Node、无 Node、缺少命令、安装 Codex、复查成功 | 仅测试身份，未使用用户的电脑或凭据 |
| `./gradlew -I scripts/workspace-verification.init.gradle -PdevelopmentReleaseSigning=true :app:assembleModernRelease` | 开发签名 APK 24,178,060 字节，SHA-256 `413e760007bf37938370256d8b54df40a6a21e4d08e32e7a7318bfbad89a7f9f`。核对 ARM64、不可调试、证书、八个 Direct 文件、预加载脚本及 ACP 安装器。用 adb install -r 从 0.1.22 / 27 原渠道覆盖升级到 0.1.23 / 28，包名、证书和首次安装时间一致，启动成功。旧版是干净的隔离安装，未验证真实老工作区 | 开发签名。未用真实账号及生产签名 |

PR #114 首轮托管启动用例在 Linux CI 超时。对 `assets/remote/managed-dsh.cjs` 补充子进程关闭后的请求处理，在 `scripts/test-managed-remote.mjs` 复现半条查询与退出交错。修复后四项测试连续十轮通过。重新构建 APK，运行 Android 构建、JVM 和 lint 任务，JVM 沿用未变输入的测试结果；再从 0.1.22 升级和冷启动。除托管脚本与构建时的版本控制元数据外分发内容相同。设备仪器和 Flutter 结果来自托管修复前的同轮验证，未重复执行。

## 未完成与暂停项

真机全双工收放、声学回声消除、弱网 SSH、真实账号登录、模型任务和旧用户完整工作区始终未测。语音通过 Android 识别和朗读实现双向收放，发送给模型的是识别后的文字。API Key 保存问题仍暂停。

## 下一步

1. 在获准使用的测试真机复测扬声器、耳机与厂商识别服务，确认插话、持续收音和兼容回退。
2. 在不同设备检查分屏、横屏键盘、高吞吐终端及复杂 DSH 插件。适配器登录应由用户在运行主机按厂商要求完成。

## 约束与风险

Direct 使用 Ubuntu 原版加载器在模拟器返回 159，换为仅供 Node 主进程的 Android 兼容 glibc，子命令由 PRoot 运行。已修复 execSync 双重包装。tawcroot 和 Direct 启动时仍检查设备条件，预发布端点前可回退一次。保持 TLS、签名、组件散列和用户审批。target 28 用于 GitHub 侧载，可能出现旧版兼容提示。没有修改系统策略。初次 Gemini 下载失败，重试后成功。

## 产物与校验

候选与隔离测试数据留在本机，不发布临时 HOME、测试截图和原始日志。发布使用 `artifacts/releases/0.1.23/` 的 APK、应用更新清单、完整源码、原生对应源码和两份校验清单，以 GitHub 的版本与附件为准。保留 0.1.22 和旧证书。检查存量交接，上一版保留真实升级与回环测试依据，DSH Go 对照保留版本来源，其他记录仍含独有测试、暂停项或未验范围，未发现本次可清理的过期记录。集成维护方更新指针并按 `--integrate`、`--release`、源码打包和公开扫描核对。
