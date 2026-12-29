# 豆芽当前状态

当前交接为 [0.1.59 模型渠道与 API 网关](handoffs/20261229-1439-magpie-gateway.md)。起点为合并 0.1.58 的 58e06dbccb29c56d41b971ec3277868df5d3407c。Android ARM64 开发签名预发布版 com.tanuki.modern.workspacecheck，版本码 64。见[取包说明](ARTIFACTS.md)、[测试记录](TEST-REPORT.md)和[模型网关](MODEL-GATEWAY.md)。

当前 Android ARM64 实现、配置和限制见[工作台架构](WORKBENCH.md)、[启动](RUNTIME-LAUNCH.md)、[远程连接](REMOTE-CONNECT.md)、[终端和手机协助](WORKBENCH-TOOLS.md)。本机发布服务目录在这台开发机上不存在，发布前仍需检查实际远程 tag、附件和其他执行器占用。新执行器需要独立安装并固定 Flutter SDK。

## 最近5条交接

| 日期 | 记录 | 接手重点 |
|---|---|---|
| 2026-12-29 | [模型渠道与 API 网关](handoffs/20261229-1439-magpie-gateway.md) | 本机密钥请求走宿主和 Magpie，按模型验证。Claude 和 Gemini 不接入订阅，继续跨设备任务和审批。 |
| 2026-12-26 | [电脑端与跨设备对话](handoffs/20261226-1605-host-service.md) | 手机直连独立电脑服务，保留任务与审批，按设备授权传输文件。 |
| 2026-12-26 | [多台设备与会话](handoffs/20261226-1532-multi-host.md) | 独立的本机和 SSH 连接、侧栏会话切换与并发任务。跨网断线后的任务续接另行测试。 |
| 2026-12-26 | [基础环境和安装进度](handoffs/20261226-1349-installed-base.md) | 后端工作区、组件损坏、独立重装和系统工具进度。继续核对真实设备授权、网络和模型计费。 |
| 2026-12-26 | [模型选择、终端和设置](handoffs/20261226-1305-model-choice.md) | 账号与助手分配、模型下架和范围、终端解析、运行方式与 MCP。继续验收真实渠道、特权设备和跨网连接。 |

## 全局未验证与暂停项

- **仍需完整设备回归**：全新环境弱网中断与重试、完整 Android 仪器、首启/权限/进度失败恢复、SAF、阅读分页/配置恢复、会话同步、深浅色/大字号/窄屏/TalkBack/RTL/系统栏/输入法与真实Compose帧行为。保留两份独立QA原SHA/APK，不把旧结果当本版通过。
- **能力与遗留**：VQ-01 的原生显示、在线回答及继续回答已接入。普通单题已经在模拟器上完成真实模型交互，超时后恢复还需真实服务覆盖；视觉P2已实现、尚未新包复验；C批的菜单键盘和文件进度问题已在 0.1.55 修改并补设备回归，外接键盘与读屏组合仍待实测。真实目录缺失时工作区兜底，缺真实用量不编造数据。
- **真实链路未验**：真实用户环境与账号、ChatGPT 方案授权与实际额度、真实主机审批结束后的超时提示、公网超时提问和附件、公网中继与弱网、真机/低 API、带真实语音服务的双向收发和声学打断。
- **凭据和实测**：用户本轮恢复 API Key 需求。使用隔离环境、合成密钥和获准的本地模型，未登录用户账号。实际覆盖见[测试记录](TEST-REPORT.md)。

## 交接清理与长期入口

此前已归档的结论见[历史事实](DEVELOPMENT-HISTORY.md)。保留旧设备 QA、视觉和首启记录里的未验事项。历史构建包不能替代新版设备验证。

- [交接机制](HANDOFFS.md) / [上手指南](AGENT-QUICKSTART.md) / [测试现状](TEST-REPORT.md)
- [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md) / [UX审计](UX-AUDIT.md) / [第一波计划](UX-WAVE1-PLAN.md) / [动效审计](MOTION-AUDIT.md) / [文案审计](COPY-AUDIT.md)
- [发布](RELEASE.md) / [取包](ARTIFACTS.md) / [应用内更新](APP-UPDATES.md) / [上传检查](PUBLICATION.md)
