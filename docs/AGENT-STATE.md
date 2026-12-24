# 豆芽当前状态

当前交接：[0.1.28 返回导航与官方 CLI](handoffs/20261224-1227-navigation-and-agents.md)。基线为合并 0.1.27 的 c02b90c717d57c5d593dbf9dcb51a34c1ce1a251。0.1.28 / code 33 使用 com.tanuki.modern.workspacecheck、开发证书和 targetSdk 28。默认 tawcroot，初次安装按 npm latest 确定 DSH。功能与差距见[交付对照](FEATURE-STATUS.md)，发布状态以 [GitHub Releases](https://github.com/leezzou/tanuki/releases) 为准。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-24 | [返回导航与官方 CLI](handoffs/20261224-1227-navigation-and-agents.md) | 首次按 Agent 填 Key、保留返回位置、审批、自动检测与 Gemini 信任 |
| 2026-12-24 | [原生对话与远程协作](handoffs/20261224-1020-native-workflows.md) | 会话详情、原生配对、SSH 托管、双向音频、终端、CLI 与并行协作 |
| 2026-12-23 | [首次选模与导航](handoffs/20261223-2011-first-model.md) | 引导、工作台、账号、选模、语音朗读、重连和授权 |
| 2026-12-23 | [官方 CLI 和统一模型渠道](handoffs/20261223-1919-official-cli.md) | 本机登录、密钥、按 Agent 选模、历史、MCP 和技能 |
| 2026-12-23 | [原生导航与手机登录](handoffs/20261223-1708-native-only.md) | 移除 DSH 网页和底栏、两步引导、Codex 手机登录 |

## 全局未验证与暂停项

- **仍需完整设备回归**：全新环境在线安装、完整 Android 仪器、首启/权限/进度失败恢复、SAF、阅读分页/配置恢复、会话同步、深浅色/大字号/窄屏/TalkBack/RTL/系统栏/输入法与真实Compose帧行为。保留两份独立QA原SHA/APK，不把旧结果当本版通过。
- **能力与遗留**：VQ-01提问真实入口/回答RPC仍不在本轮范围；视觉P2已实现、尚未新包复验；C批记录中的键盘焦点/操作回调及文件页外层宿主两项P2仍保留，不冒称本发布修复。真实目录缺失时工作区兜底，缺真实用量不编造数据。
- **真实链路未验**：真实用户环境与账号、审批/提问/附件、公网中继与弱网、真机/低 API、带真实语音服务的双向收发和声学打断。
- **凭据和实测**：用户本轮恢复 API Key 需求。使用隔离环境、合成密钥和获准的本地模型，未登录用户账号。实际覆盖见[测试记录](TEST-REPORT.md)。

## 交接清理与长期入口

此前已归档的结论见[历史事实](DEVELOPMENT-HISTORY.md)。保留旧设备 QA、视觉和首启记录里的未验事项。历史构建包不能替代新版设备验证。

- [交接机制](HANDOFFS.md) / [上手指南](AGENT-QUICKSTART.md) / [测试现状](TEST-REPORT.md)
- [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md) / [UX审计](UX-AUDIT.md) / [第一波计划](UX-WAVE1-PLAN.md) / [动效审计](MOTION-AUDIT.md) / [文案审计](COPY-AUDIT.md)
- [发布](RELEASE.md) / [取包](ARTIFACTS.md) / [应用内更新](APP-UPDATES.md) / [上传检查](PUBLICATION.md)
