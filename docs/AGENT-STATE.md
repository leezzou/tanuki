# 豆芽当前状态

当前交接：[0.1.32 账号渠道与对话](handoffs/20261224-1906-plan-channels.md)。基线为合并 0.1.31 的 c6a065077a88ae92bab38e641602c851c431443b。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，versionCode 37，targetSdk 28。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-24 | [账号渠道与对话](handoffs/20261224-1906-plan-channels.md) | 独立 ChatGPT 方案授权、可见模型、消息就地确认、答题回执和离线解包进度 |
| 2026-12-24 | [首次启动修复](handoffs/20261224-1823-first-launch.md) | 首次安装时的界面切换、引擎生命周期、选模焦点和首个会话 |
| 2026-12-24 | [自动启动与对话](handoffs/20261224-1619-interactive-questions.md) | 本机自动启动、启动草稿、原生提问、流式显示、多模型渠道和授权 |
| 2026-12-24 | [工作台与外观](handoffs/20261224-1401-workbench-design.md) | 外观、登录、选模、跨页搜索、连接、草稿、终端与团队任务板 |
| 2026-12-24 | [返回导航与官方 CLI](handoffs/20261224-1227-navigation-and-agents.md) | 首次按 Agent 填 Key、保留返回位置、审批、自动检测与 Gemini 信任 |

## 全局未验证与暂停项

- **仍需完整设备回归**：全新环境在线安装、完整 Android 仪器、首启/权限/进度失败恢复、SAF、阅读分页/配置恢复、会话同步、深浅色/大字号/窄屏/TalkBack/RTL/系统栏/输入法与真实Compose帧行为。保留两份独立QA原SHA/APK，不把旧结果当本版通过。
- **能力与遗留**：VQ-01 的原生显示、在线回答及继续回答已接入。普通单题已经在模拟器上完成真实模型交互，超时后恢复还需真实服务覆盖；视觉P2已实现、尚未新包复验；C批记录中的键盘焦点/操作回调及文件页外层宿主两项P2仍保留，不冒称本发布修复。真实目录缺失时工作区兜底，缺真实用量不编造数据。
- **真实链路未验**：真实用户环境与账号、ChatGPT 方案授权与实际额度、真实主机审批结束后的超时提示、公网超时提问和附件、公网中继与弱网、真机/低 API、带真实语音服务的双向收发和声学打断。
- **凭据和实测**：用户本轮恢复 API Key 需求。使用隔离环境、合成密钥和获准的本地模型，未登录用户账号。实际覆盖见[测试记录](TEST-REPORT.md)。

## 交接清理与长期入口

此前已归档的结论见[历史事实](DEVELOPMENT-HISTORY.md)。保留旧设备 QA、视觉和首启记录里的未验事项。历史构建包不能替代新版设备验证。

- [交接机制](HANDOFFS.md) / [上手指南](AGENT-QUICKSTART.md) / [测试现状](TEST-REPORT.md)
- [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md) / [UX审计](UX-AUDIT.md) / [第一波计划](UX-WAVE1-PLAN.md) / [动效审计](MOTION-AUDIT.md) / [文案审计](COPY-AUDIT.md)
- [发布](RELEASE.md) / [取包](ARTIFACTS.md) / [应用内更新](APP-UPDATES.md) / [上传检查](PUBLICATION.md)
