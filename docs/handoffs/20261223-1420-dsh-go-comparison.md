# 交接：20261223-1420-dsh-go-comparison

- Agent/会话标识：Codex · 项目对照审阅
- 时间：2026-12-23 14:20 起，Asia/Shanghai
- 状态：已完成（发布信息和源码对照）
- 前一记录：[共享状态所指的历史构建](20261111-2313-rebuild-0.1.14.md) · [首启变更](20261112-1050-onboarding-journey.md)

## 用户目标与范围

比较 DSH Go 和当前工作区 Tanuki，侧重 Android 本机和远程体验、环境管理、文件及浏览器等权限。仅核对公开发布信息、说明和源码，不改产品，不操作设备，不涉及已暂停事项。

## 当前状态

接手时工作区干净，main 和远端均为 `daff295f285f468043abb5d4f083714f335b39bb`，对应 [Tanuki 0.1.21](https://github.com/leezzou/tanuki/releases/tag/v0.1.21)。[DSH Go 2.3.2](https://github.com/ccch1mneyyy/dsh-Go/releases/tag/v2.3.2) 与其 main 均为 `af72dd41cdfb04cf171a6bfc27803df6d30419fc`。各自以实际标签和附件为准。

两边 Android 均支持本机 Ubuntu、Node、DSH 和远程连接，模型请求仍由配置的提供方处理。Tanuki 目标为 com.tanuki.modern.workspacecheck，版本 0.1.21/code26，开发验证签名 Pre-release。README 的 0.1.14 早于 GitHub 发布。未启动安装、构建或设备任务，也未检查任何用户任务。

## 本次改动

| 文件 | 改动与目的 |
|---|---|
| 本记录 | 保存两份发布基线、差异、可复核证据和比较限制。未改产品、README、历史交接或共享状态。 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
|---|---|---|
| `git status --short --branch`、`git rev-parse HEAD`、`git ls-remote origin refs/heads/main`、`git ls-remote origin 'refs/tags/v0.1.21*'` | 本地和两个远端引用一致 | 首次 DNS 失败，重试成功。用 `git log --oneline v0.1.14..HEAD` 辨别 7 次合入。 |
| Python urllib 与 GitHub API 查询两仓库 commits/main、commits/对应标签、releases 和 releases/tags/对应标签，浏览发布说明 | 两个发布标签各自匹配当时 main。Android ARM64 完整 APK 分别为 13,129,010 和 292,917,089 字节，DSH Go 约为 Tanuki 的 22.3 倍 | 仅查附件元数据，未下载或运行二进制。DSH Go 2.3.2 仅 Android，其他平台见 [2.3.0](https://github.com/ccch1mneyyy/dsh-Go/releases/tag/v2.3.0)。 |
| 查阅锁定提交的原始文件、`rg` 对照 Android 源码及说明 | Tanuki 首次本机使用按需下载并校验，支持组件选版与匹配快照。DSH Go 在 APK 内附运行环境，提供会话终端、远程托管、插件市场和授权跨应用操作 | [首次启动](../ONBOARDING.md)、[组件](../COMPONENTS.md)、[远程](../REMOTE-CONNECT.md)、[DSH Go 构建配置](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/app/android/app/build.gradle.kts)、[运行时](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/runtime/build-runtime.sh)、[终端](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/docs/guide/zh/16-terminal.md)、[主机](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/docs/guide/zh/03-engine-hosts.md)。 |
| 对照手机文件、浏览器及原生聊天交互 | Tanuki 普通网页可分别查看、操作和人工接管，敏感 OAuth 页排除。手机文件工具默认只读，写权限独立；DSH Go 授权并开启后将手机存储挂到 /sdcard。两者有排队和插话，Tanuki 原生提问提交尚未接通 | [浏览器](../BROWSER-WORKSPACE.md)、[安全](../SECURITY.md)、[原生界面](../NATIVE-UI.md)、[DSH Go 权限](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/docs/guide/zh/10-settings.md)、[DSH Go 对话](https://github.com/ccch1mneyyy/dsh-Go/blob/v2.3.2/docs/guide/zh/01-chat.md)。 |

本次只核对发布元数据、文档与静态实现。[测试报告](../TEST-REPORT.md) 是历史证据，未重跑构建、JVM、lint、Android 仪器、设备、账号、模型、远程或性能验证。

## 未完成与暂停项

对比范围内无阻塞。未测试相同设备的首次下载总量、最终磁盘占用、耗时、功耗、后台稳定性与任务成功率。继续保留 API Key 保存、真实模型及账号、真机验收暂停项。

## 下一步

本次只交付比较，等待新的明确任务。如需后续实测，可在同一授权测试条件下分别记录从开始下载至首次可用的耗时、安装后空间、弱网重试和中断恢复。涉及真实账号或真机须另获授权。

## 约束与风险

API 元数据比旧文档更能确定发布身份。APK 大小不等于运行时总占用，权限模型仅说明授权方式，不能推断恶意代码隔离或整体安全性。未访问凭据、会话、备份或设备。

## 产物与校验

仅新增本次交接。`python3 scripts/check-handoff.py --pr --record docs/handoffs/20261223-1420-dsh-go-comparison.md` 通过，`python3 scripts/check-publication.py --git` 检查 900 个公开文件、899 项索引，0 项发现。最终在临时副本执行 `python3 scripts/package-source.py` 和 `cd artifacts && shasum -a 256 -c SOURCE-SHA256SUMS` 作归档自检，避免覆盖工作区历史源码包。无用户交付源码、APK、签名或发布附件变更，不提交、不推送、不安装。无本次范围内可清理的旧交接，保留已有验证和未完成项，不改共享指针或印章。
