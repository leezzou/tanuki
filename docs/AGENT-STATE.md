# 豆芽当前状态

当前交接为 [0.1.49 对话渠道与独立安装](handoffs/20261226-0434-channel-feedback.md)。起点为合并 0.1.48 的 6f1382b703c1900e036ca14c6a31fae3e976141c。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，版本码 54。见[取包说明](ARTIFACTS.md)、[测试记录](TEST-REPORT.md)和[运行基准](RUNTIME-BENCHMARK.md)。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-26 | [对话渠道与独立安装](handoffs/20261226-0434-channel-feedback.md) | 新对话确认、模型错误、无 DSH 快照和终端。需继续验证真实授权、真机 Root 与公网。 |
| 2026-12-26 | [运行环境和电脑连接](handoffs/20261226-0252-runtime-workspace.md) | 运行监护、停止恢复、连接电脑、自定义脚本、模型回执和权限。真机 Root、真实账号及公网仍待验证。 |
| 2026-12-26 | [电脑助手与模型切换](handoffs/20261226-0045-desktop-agents.md) | 连接电脑、会话恢复、模型切换、Claude 浏览器回传与本机修复。真机 Root、真实 DeepSeek 授权和公网仍待验证。 |
| 2026-12-25 | [从手机连接电脑与模型回传](handoffs/20261225-2200-computer-models.md) | 普通 SSH、电脑端多窗口终端和桌面扫码。Claude 反馈区分模型错误和网页操作。继续验证真实授权、非 DSH 桌面会话与真机。 |
| 2026-12-25 | [账号、助手与工作区](handoffs/20261225-2016-agent-workspace.md) | 首次授权选助手，本机文件工作区、八款 CLI、分批终端和中断恢复。旧渠道保留可见范围，建议逐项核对。 |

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
