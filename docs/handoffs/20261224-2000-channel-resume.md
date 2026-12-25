# 交接：20261224-2000-channel-resume

- Agent/会话标识：豆芽渠道恢复和启动验证
- 时间：2026-12-24 20:00 +08:00 起，跨至 2026-12-25
- 状态：候选验证完成，公开状态以 GitHub 标签与检查为准
- 前一记录：[账号渠道与对话](../DEVELOPMENT-HISTORY.md#2026-12-24-账号渠道与会话回执)

## 用户目标与范围

用户希望每条账号或 Key 渠道能临时停用，限制各助手可见的模型，应用启动自动连接本机 DSH，输入框附近不报连接错误。用户已要求发现问题时补发。0.1.32 公开包全新安装时复现暂停、恢复后预选模型未应用，同名默认项让来源不清楚。

## 当前状态

基线为远端 main 234d270c1fc7f32f5bcba5f88fd78cb912640d00，#123 已合并。0.1.32 预发布和六个附件校验通过。分支 fix/channel-resume，候选 0.1.33，versionCode 38，包名 com.tanuki.modern.workspacecheck。先用合成数据补回归，禁止将凭据、实际账号或私人内容放入交接。


## 本次改动

| 文件或模块 | 目的 |
|---|---|
| chat/WaitingDshModel、WorkspaceHub、ChatSurface | 本机加密预选渠道、具体模型和首次目标会话。恢复时按 ID 与权限核验，等连接就绪再同步。暂停时保留选择，移除或改选时清除。历史单 ID 导入不能覆盖更新的选择 |
| chat/AccountProfiles、ChannelAccess、ModelChannel | 已关联的 API Key 离线修改范围时先保存新状态和修订标识，连上后只确认已写入 DSH 的那次修订。暂停时撤下相应 DSH 供应商，不改其他对话 |
| chat/AgentPool、flutter_ui/lib/account.dart、bindings.dart、setup.dart | 当前渠道按实际 ID 和模型精确匹配。隐藏已暂停、未授权和已不存在的模型名称。区分「待同步 DSH」与登录、请求错误 |
| flutter_ui/lib/conversation.dart、dialogue.dart | 提问卡固定在列表尾部，回执与卡片同步收放。首次收到回复时，让显示高度与文字一起变化。减少动效设置仍生效 |
| WaitingDshModelTest、ModelChannelTest、WorkbenchTest、channel_scope_test.dart、questions_test.dart | 覆盖暂停、断线、可见范围、重复模型、迟到的工具行、启动与位移回归 |
| app/build.gradle.kts、工作台、设置、接口、安全、功能、启动、测试和产物文档 | 0.1.33 / 38。记录当前选择、自动启动、上线顺序和未验证范围 |

本次清理已由后续版本替代的 2026-12-24 12:27 导航交接，标签和六个附件已逐项核对。持久事实、权限、设备与未测限制迁至 [DEVELOPMENT-HISTORY](../DEVELOPMENT-HISTORY.md#2026-12-24-返回导航与官方-cli)，原设备结果留在测试报告，更新 14:01 交接及其余引用。仍在使用的历史 QA、首启、语音、远程与其他未完记录保留。

## 验证记录

- Flutter 3.50.4 使用 bash scripts/verify-flutter.sh，格式、分析与 227 个测试通过。先复现 244 / 109 逻辑像素的首帧突变和选中项重置，回归确认高度随动画变化、工具行晚到时保留答案。
- Gradle 使用 scripts/douya-preview.init.gradle 执行 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug。1,752 个单测通过，无跳过。lint 0 错误、115 警告、2 提示。开发签名 :app:assembleModernRelease 使用 scripts/workspace-verification.init.gradle，包名、签名、版本和原生组件检查通过。
- Node 9 组命令计数器 112 项，Python 15 组命令 unittest 235 项，另有依赖、RPC 与功能覆盖检查。完整结果及原版失败见[测试记录](../TEST-REPORT.md)。
- Android 14，Pixel_7_API_34_arm64。首个候选在 emulator-5582 完成 98 项设备用例，emulator-5590 临时数据盘覆盖 0.1.32 后已验证自动启动、草稿、实际对话和离线暂停。账号页重连后仍残留待同步文字，补上回执触发的列表刷新并单独重测。
- 最终候选在 5582 完成 48 项设备复测。签名包以 adb install --no-streaming -r 覆盖同机的 0.1.32，系统返回 Success，安装后 APK 摘要一致。打开「账号与模型 → 按 Agent」确认上一版的 Codex Flash、Qwen Code Pro 及开关保留。
- 在另一台临时模拟器 5590 由首个候选更新至同版本最终候选时，窗口管理服务阻塞 68 秒，Android 系统看门狗终止 system_server，安装命令报 Broken pipe。文件已写入不能当作这次安装成功。该实例的重连提示、最终包全新安装与回答录屏留作发布后回测。

## 未完成与暂停项

- 没有使用个人账号或订阅额度。ChatGPT 方案登录和用量只使用合成身份、上游和事件。未在本轮登录真实 DeepSeek 账号、Antigravity 或其他厂商账号。CLI 独立账号不能当作共享 API Key。
- Android 14 ARM64 模拟器不覆盖真机、低 API、厂商后台策略、TalkBack、完整弱网升级、公网中继和真实声学打断。没有用未执行的测试填充结果。
- 用户恢复了此前暂停的 API Key 需求。没有额外暂停项。仍保留显式授权、禁止读取个人数据及远端隔离约束。

## 下一步

1. 上传后复核 [v0.1.33](https://github.com/leezzou/tanuki/releases/tag/v0.1.33) 的标签、附件、签名和下载摘要。以安装包实际复验覆盖升级、模型选择、冷启动与答题回执。以远端实际合并 SHA 和检查状态为准。
2. 后续版本升级 DSH、切换引擎或改动账号目录时，重测首次安装、暂停和重新启用、两条渠道同名模型、首会话权限及离线重连。涉及真实账号的用量授权需另行实测。

## 约束与风险

只在测试模拟器使用合成配置和获准的本机网关。渠道暂停限制之后的调用，已经发送的请求和已交付外部进程的凭据不能追回。DSH 侧配置要等启动成功后同步。手动停止后留在前台不会立刻重启，远程主机不接收本机预选和未同步的数据。操作效果以工具实际执行和运行结果为准。没有自动提升权限、修改官方 npm 包或向源码加入私有记录。

## 产物与校验

com.tanuki.modern.workspacecheck 0.1.33 / versionCode 38，开发签名 ARM64，minSdk 26、targetSdk 28，28,652,795 字节。APK SHA-256 为 cfffe2adb441501c0365dbe079434e0c7b26b5bc63876023d9b52bea1f1b092a，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

同签名覆盖安装。集成维护使用 scripts/check-handoff.py --pr、--integrate、--release，scripts/package-source.py 与 scripts/check-publication.py 核验候选源包、暂存内容和外部摘要。在推送后统一生成 artifacts/releases/0.1.33/ 中的 APK、app-update.json、对应源码及校验清单。GitHub 预发布、PR、CI 和合并须以远端实际结果为准。开发签名不能作为生产签名。旧候选与本机临时记录不进入附件。
