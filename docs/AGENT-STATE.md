# 豆芽当前状态

当前交接为 [0.1.54 开始对话与运行环境维护](handoffs/20261226-1233-runtime-components.md)。起点为合并 0.1.53 的 7d7fcbed02d7838e7dc24c815fd8e4f5eb9c55c2。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，版本码 59。见[取包说明](ARTIFACTS.md)、[测试记录](TEST-REPORT.md)和[运行基准](RUNTIME-BENCHMARK.md)。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-26 | [开始对话与运行环境维护](handoffs/20261226-1233-runtime-components.md) | 确认唯一助手和已分配模型、运行方式装载、组件维护及更新恢复。继续核对 Root 真机、真实渠道和跨网连接。 |
| 2026-12-26 | [对话、工具结果与安装恢复](handoffs/20261226-1215-chat-recovery.md) | 上翻时定位、查看已浏览网页、模型拒绝、断点续传和单独安装助手。继续核对安装完成页、跨网连接、真实授权及 Root 手机。 |
| 2026-12-26 | [连接电脑与运行后端登记](handoffs/20261226-1110-connection-registry.md) | 登录纠错、切换前保留可用连接、后端登记与占用、独立系统安装页。继续验证覆盖后打开、真机特权、计费与跨网。 |
| 2026-12-26 | [电脑终端、共享授权与运行自检](handoffs/20261226-1019-runtime-access.md) | 首个终端的确认、同账号多助手、浏览器按需启动、真实装载与 PTY 堵塞。继续验证真实 Root 授权、实际计费和跨网连接。 |
| 2026-12-26 | [电脑连接与模型选择](handoffs/20261226-0606-computer-console.md) | 分享模型、电脑终端、环境复核、浏览器和终端性能。真机 Root、真实计费和跨公网仍需验证。 |

## 全局未验证与暂停项

- **仍需完整设备回归**：全新环境弱网中断与重试、完整 Android 仪器、首启/权限/进度失败恢复、SAF、阅读分页/配置恢复、会话同步、深浅色/大字号/窄屏/TalkBack/RTL/系统栏/输入法与真实Compose帧行为。保留两份独立QA原SHA/APK，不把旧结果当本版通过。
- **能力与遗留**：VQ-01 的原生显示、在线回答及继续回答已接入。普通单题已经在模拟器上完成真实模型交互，超时后恢复还需真实服务覆盖；视觉P2已实现、尚未新包复验；C批记录中的键盘焦点/操作回调及文件页外层宿主两项P2仍保留，不冒称本发布修复。真实目录缺失时工作区兜底，缺真实用量不编造数据。
- **真实链路未验**：真实用户环境与账号、ChatGPT 方案授权与实际额度、真实主机审批结束后的超时提示、公网超时提问和附件、公网中继与弱网、真机/低 API、带真实语音服务的双向收发和声学打断。
- **凭据和实测**：用户本轮恢复 API Key 需求。使用隔离环境、合成密钥和获准的本地模型，未登录用户账号。实际覆盖见[测试记录](TEST-REPORT.md)。

## 交接清理与长期入口

此前已归档的结论见[历史事实](DEVELOPMENT-HISTORY.md)。保留旧设备 QA、视觉和首启记录里的未验事项。历史构建包不能替代新版设备验证。

- [交接机制](HANDOFFS.md) / [上手指南](AGENT-QUICKSTART.md) / [测试现状](TEST-REPORT.md)
- [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md) / [UX审计](UX-AUDIT.md) / [第一波计划](UX-WAVE1-PLAN.md) / [动效审计](MOTION-AUDIT.md) / [文案审计](COPY-AUDIT.md)
- [发布](RELEASE.md) / [取包](ARTIFACTS.md) / [应用内更新](APP-UPDATES.md) / [上传检查](PUBLICATION.md)
