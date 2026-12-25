# 豆芽当前状态

当前交接为 [0.1.41 运行环境与本机终端](handoffs/20261225-1640-runtime-backend.md)。基线为合并 0.1.40 的 e5aa1fa3e1b55c6bdeefb572c937f56796195e34。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，versionCode 46，targetSdk 28。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-25 | [运行环境与本机终端](handoffs/20261225-1640-runtime-backend.md) | 统一进程与操作接口，非 Root 三种运行方式实测选择，终端不依赖 DSH。剩余 Root、协议与扩展见[架构](RUNTIME-ARCHITECTURE.md) |
| 2026-12-25 | [独立账号与基础环境](handoffs/20261225-1511-app-update.md) | 安装 DSH 自选，DeepSeek 可单独授权给 Codex，前台及后台共用更新提示。下一步见[架构差异](RUNTIME-ARCHITECTURE.md) |
| 2026-12-25 | [暂停渠道与草稿恢复](handoffs/20261225-1210-agent-channel-drafts.md) | 已开会话刷新渠道状态，暂存未确认输入，避免 CLI 续聊时夹带被拒问题 |
| 2026-12-25 | [找回和关闭 Agent](handoffs/20261225-1120-resume-agents.md) | DSH 启动时恢复归档，空闲的已开会话、草稿首行和中断标记 |
| 2026-12-25 | [更新和关闭 Agent](handoffs/20261225-1016-agent-lifecycle.md) | 已打开的 CLI 按轮次升级、关闭与继续，应用更新和本机引擎可管理占用进程 |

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
