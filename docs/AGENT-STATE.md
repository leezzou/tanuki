# 豆芽当前状态

当前交接：[0.1.23 启动方式、双工语音、Agent 安装与窗口稳定性](handoffs/20261223-1615-duplex-runtime.md)。基线为 v0.1.22（`fde52260008edccd94fbfa30a701fefc6d8d93fe`），0.1.23 / code 28 沿用 `com.tanuki.modern.workspacecheck` 和开发证书，目标 SDK 调整为 28。以 [GitHub Releases](https://github.com/leezzou/tanuki/releases) 的 Pre-release 和六附件为准。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-23 | [本机启动与窗口稳定性](handoffs/20261223-1615-duplex-runtime.md) | target 28、语音、Agent 安装、终端与键盘 |
| 2026-12-23 | [豆芽对话工作台](handoffs/20261223-1437-douya-workbench.md) | 新版开发、测试与发布依据 |
| 2026-12-23 | [DSH Go 对比](handoffs/20261223-1420-dsh-go-comparison.md) | 对照版本与改造前基线 |
| 2026-11-12 | [首次准备](handoffs/20261112-1050-onboarding-journey.md) | 首启与安装进度的历史回归 |
| 2026-11-12 | [自动发布](handoffs/20261112-0341-merge-release-automation.md) | 队列、版本保留与源码证明 |

## 全局未验证与暂停项

- **仍需完整设备回归**：已有完整环境覆盖升级、完整 Android 仪器、首启/权限/进度失败恢复、SAF、阅读分页/配置恢复、会话同步、深浅色/大字号/窄屏/TalkBack/RTL/系统栏/输入法与真实Compose帧行为。保留两份独立QA原SHA/APK，不把旧结果当本版通过。
- **能力与遗留**：VQ-01提问真实入口/回答RPC仍不在本轮范围；视觉P2已实现、尚未新包复验；C批记录中的键盘焦点/操作回调及文件页外层宿主两项P2仍保留，不冒称本发布修复。真实目录缺失时工作区兜底，缺真实用量不编造数据。
- **真实链路未验**：真实用户的完整环境与模型发送/停止/流式、审批/提问/附件、sshd/中继/弱网、真机/低API。
- **用户暂停**：API Key 保存问题保持暂停。本次只使用独立的模拟器测试数据、临时本机服务和合成消息，不接入真实模型或真机。

## 交接清理与长期入口

此前已归档的结论见[历史事实](DEVELOPMENT-HISTORY.md)。保留旧设备 QA、视觉和首启记录里的未验事项。历史构建包不能替代新版设备验证。

- [交接机制](HANDOFFS.md) / [上手指南](AGENT-QUICKSTART.md) / [测试现状](TEST-REPORT.md)
- [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md) / [UX审计](UX-AUDIT.md) / [第一波计划](UX-WAVE1-PLAN.md) / [动效审计](MOTION-AUDIT.md) / [文案审计](COPY-AUDIT.md)
- [发布](RELEASE.md) / [取包](ARTIFACTS.md) / [应用内更新](APP-UPDATES.md) / [上传检查](PUBLICATION.md)
