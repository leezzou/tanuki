# 豆芽当前状态

当前交接：[0.1.37 在对话中更新和关闭 Agent](handoffs/20261225-1016-agent-lifecycle.md)。基线为合并 0.1.36 的 46a8da16997665b121ddafb64f15e71754fcf3a6。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，versionCode 42，targetSdk 28。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-25 | [更新和关闭 Agent](handoffs/20261225-1016-agent-lifecycle.md) | 已打开的 CLI 按轮次升级、关闭与继续，应用更新和本机引擎可管理占用进程 |
| 2026-12-25 | [发送首帧与启动状态](handoffs/20261225-0652-first-frame.md) | 气泡首帧可读，冷启动和切换会话时等待模型与草稿就绪 |
| 2026-12-25 | [渠道恢复入口与发送前选模](handoffs/20261225-0617-channel-entry.md) | 暂停、不可见或未选时保留草稿，原位进选模和账号页，核对自动启动与三种引擎 |
| 2026-12-25 | [提问卡片与启动验收](handoffs/20261225-0540-answer-transition.md) | 提交首帧、连续切题、减少动效、全新安装并自动应用预选模型 |
| 2026-12-24 | [渠道恢复与对话动效](handoffs/20261224-2000-channel-resume.md) | 记住预选模型、离线暂停、自动重连、当前渠道、答题和首段回复的过渡 |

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
