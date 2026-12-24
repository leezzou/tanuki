# 交接：20261224-1227-navigation-and-agents

- Agent/会话标识：豆芽 Android 发布集成
- 时间：2026-12-24 12:27 +08:00 起
- 状态：候选验证完成，远程状态以实际 PR 和 Release 为准
- 前一记录：[原生对话与远程协作](../DEVELOPMENT-HISTORY.md#2026-12-24-原生对话与远程协作)

## 用户目标与范围

用户要求先发布后继续测试，修正问题后再发一版。持续优化账号、模型、Agent、原生界面和交互，保留文件和浏览器。根据 0.1.27 发布包回测，处理工作台与设置中的返回路径、账号及安装状态、权限审批和 UI 稳定性。仅在授权的隔离模拟器使用合成配置和本机网关，不使用个人账号。

## 当前状态

开始时已发布 0.1.27，标签对应 7ea494a40237aae3eee40b050a72c658e281efc0，远端 main 为 c32b110df2301c9f4a2a351b164f925997fb56ef。六个附件与本地摘要一致。下载 APK 后在 emulator-5582 的 com.tanuki.modern.workspacecheck 从 0.1.26 覆盖至 0.1.27，保留模拟的 Magpie 多协议网关和 Codex、Qwen Code 独立选模。调试身份复测三种引擎下的 DSH 会话创建、分支、切换引擎与读回，以及四种 CLI 的 12 个本机请求。发现从原生子页返回误入另一套设置，安装状态冷启动后未检测，聊天页在等待审批后仍提示回复没有更新等问题。

## 本次改动

实际开发基线已更新到 0.1.27 合入后的远端 main c02b90c717d57c5d593dbf9dcb51a34c1ce1a251。前一版 PR #118 合并，版本附件及 CI 已核对。

| 文件或模块 | 目的 |
|---|---|
| app/src/main/kotlin/com/tanuki 下的 MainActivity、chat/WorkbenchEngine、ChatSurface、ui/TanukiUi | 切到宿主页后保留同一主机的 Flutter 导航栈，卸下旧视图与回调。按实际路径逐级返回，冷启动按键使用实时就绪状态 |
| ui/AppearanceSettingsPage、TanukiMotion、RemoteHostSettings、OperationProgress、SourceSpeedControls、relay 与 lan | 统一页面分组、原生配对页、返回键和主机操作。进度动画只更新绘制层，下载源的选择按钮读出具体名称 |
| ui/DshApproval、DshComposer、web/DshApprovalProtocol、chat/ChatProjection | 审批首屏显示命令、风险和操作。高风险二次确认与实际请求绑定。等待时暂停回复超时提示，拒绝后标出命令未执行 |
| assets/cli/bridge.cjs、setup.cjs、runtime/AgentSetupRequest、RuntimeManager、agents/CliSession、chat/AgentPool、AgentSetup、ChatActions | 一次只读检测所有安装状态。真实下载进度、校验失败和有限重试。Gemini 只允许明确确认本机连接当前请求后重试 |
| flutter_ui/lib/account、agents、bindings、routes、conversation、hub、parallel、chat | 直接给指定程序配渠道、统一标识、按选择人数标明范围，整理授权、并行汇总与键盘焦点 |
| app/build.gradle.kts、app/src/test、app/src/androidTest、scripts/test-cli-setup.mjs、flutter_ui/test | 对齐 0.1.28 / 33，新增回归与隔离设备用例，区分程序安装、握手、版本查询、实际收发 |
| README、docs/WORKBENCH、FEATURE-STATUS、SECURITY、TEST-REPORT、ARTIFACTS、DEVELOPMENT-HISTORY | 入口、限制、已测范围和交付路径 |

## 验证记录

| 命令或操作 | 实际结果与边界 |
|---|---|
| bash scripts/verify-flutter.sh | 3.50.4，格式和静态分析通过，158 项通过。含首次从 Gemini 进入共享 Magpie、审批取消和键盘焦点 |
| node --test scripts/test-cli-setup.mjs scripts/test-managed-remote.mjs | 48 项通过，覆盖完整性、错误重试和临时工作区确认 |
| node --test scripts/test-{browser-client,direct,dsh-path-cache,phone-client,phone-control,session-publish}.mjs | 37 项通过，另运行 check-rpc-contract.py 与 check-native-parity.py，以及 11 个离线 Python 测试脚本。186 项与锁文件独立校验通过 |
| ./gradlew --offline --max-workers=2 -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.28 -PtanukiVersionCode=33 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug | 1,683 项通过，无跳过。lint 0 错误，124 警告，2 提示。最后一次调整只涉及仪器代码，另重建测试 APK 和重跑 lint |
| Android 14 ARM64 隔离设备 Pixel_7_API_34_arm64 / emulator-5582 | 基础 21 项通过，另跑 SetupPresentationTest 全部 22 项通过，覆盖安装进度、返回路径、深浅主题、大字号、审批和失败恢复 |
| LocalEnginesTest、OfficialCliTest、ModelChannelDeviceTest | 8 程序 × 3 引擎握手通过，7 程序 × 3 引擎实测同一网关收发通过。Antigravity 三种引擎版本查询均与安装版本相符。DSH 3 组收发、建分支、跨引擎重启读回通过。Qwen Direct 曾出现长延迟，另加 5 组分段实测，见测试记录。 |
| 实际界面 | Magpie 分给 Gemini CLI、Claude Code、Goose，确认工作区后没有重复提问。三位成员返回 TEAM_OK、指定 Claude Code 汇总，3/3。另在只读会话中拒绝 pwd 提权，待确认提示清除 |
| ./gradlew --offline -I scripts/workspace-verification.init.gradle -PdevelopmentReleaseSigning=true -PtanukiVersionName=0.1.28 -PtanukiVersionCode=33 :app:assembleModernRelease | 候选构建和签名核对通过，见后文 |

完整失败与重试见[测试记录](../TEST-REPORT.md)。其中一次界面回归在连续动画期间等待主线程空闲。核实是测试线程停在进度入口断言前，终止本次隔离 instrumentation，改为有界等待跨过一个绘制帧后按实际控件断言。没有关闭动画或放宽边界检查。

## 未完成与暂停项

- 没有使用用户账号、付费语音、真机、真实公网中继与相机配对。Antigravity 未授权官方账号，未测模型回复。
- 本机系统不具备 DSH 只读 shell 所需的隔离后端，拒绝提权后不可将模型答复当作实际工具执行。不会自动开启完全权限。
- Flutter 承载工作台主路径，仍有部分 Android 宿主页。设备回归结果只代表本次设备和场景。全新弱网安装、其他厂商系统与长时帧率仍需验证。

## 下一步

1. 核对 [v0.1.28](https://github.com/leezzou/tanuki/releases/tag/v0.1.28) 标签、六个附件与摘要。从 GitHub 下载后在同一测试身份覆盖上一版，确认渠道与模型、账号入口、原生页面返回路径。
2. 持续收拢外观与高级页面，保留文件、浏览器和官方登录的安全边界。下一次切换引擎或官方 DSH 更新后重跑隔离的读写及分支恢复。

## 约束与风险

首次安装按 npm latest 解析官方 DSH，不修改官方 npm 包。工作区信任不适用于 SSH，不替用户修改永久配置。仅使用隔离安装身份与获准的本机网关，合成记录、临时授权文件、原始日志、安装环境、截图不随源码打包。没有删除所用依赖的许可声明。

## 产物与校验

调试包 com.tanuki.modern.rewrite.workspacecheck，SHA-256 为 e21d883f8ce7c7a1fb73c869b4b8b9b77ab0fc97d329c17ee6e004e3fd4ef7c6。开发签名候选 com.tanuki.modern.workspacecheck，0.1.28 / code 33，ARM64，minSdk 26、targetSdk 28，24,752,985 字节，SHA-256 为 075ea703197596b42b39f29727157c4b34599d8bf928cdf1a3eef5b70145c34d。正式交付目录 artifacts/releases/0.1.28/，对外标记为预发布，线上状态以实际 GitHub 记录为准。

清理 20261223-1437-douya-workbench.md。工作台初版已被当前 Flutter 导航、账号和协作取代，沿革迁入 DEVELOPMENT-HISTORY，修复 1615 记录与测试记录的引用。保留当前指针和包含独立证据或未完成事项的其他记录。集成维护方执行 check-handoff.py 的 --pr、--integrate、--release，随后打包并校验源码、暂存范围和发布文件。
