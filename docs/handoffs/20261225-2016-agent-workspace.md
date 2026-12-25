# 交接：20261225-2016-agent-workspace

- Agent/会话标识：Codex / 豆芽 0.1.45 集成
- 时间：2026-12-25 20:16 UTC+8
- 状态：候选已验证，待发布与合入核验
- 前一记录：[0.1.44 本机扩展和项目](20261225-1922-local-extensions.md)

## 用户目标与范围

- 解耦账号与助手、运行环境与文件操作、浏览器与扩展。补充官方 CLI 实测、首次授权、终端抖动与大输出、下载恢复和运行服务生命周期。保留 Flutter 原生操作、浏览器、文件管理和多助手。依用户要求并行使用同模型，按批次发布 GitHub 开发签名预发布。
- 仅使用测试模拟器与合成资料，不读取用户账号。特权操作限定测试环境，保留用户确认和供应商授权边界。

## 当前状态

- 从 main 5afe41a3246197fac48e1db04b4a10ad43c4c1af 建立 feat/agent-workspace。0.1.44 已发布并合入 #135，三项远端工作流成功，公共附件回下载校验通过，模拟器核验更新红点、下载缓存与覆盖。系统安装器最终授权与真机 Root 未验收。
- 0.1.44 在未装环境的干净验证包上，新增密钥时选择的默认助手与实际可见范围不一致。本轮先补回归，再从隔离目录集成。


## 本次改动

- AccountProfiles、ModelChannel、登录流程与 Flutter 账号页分开管理助手可见范围、可用模型和默认选择。新共享账号从空范围开始，重连核对身份。修改密钥或鉴权方式时，本机 DSH 需重新完成同步才能继续提交。渠道被停用或访问范围变化时取消相应授权请求。说明见[账号与模型](../WORKBENCH.md)。
- 官方 Antigravity 1.6.4 接入显式选择的本机模型和设备工具。其独立目录、版本、模型和工具范围分别检查。将功能清单中旧的七款 CLI 说明更新为八款，注明受管 Antigravity 的授权入口。改进分组对话、工具卡片和出错提示。保留原生终端、文件管理、浏览器与用户操作权。
- 每个 RuntimeBackend 持有 RuntimeWorkspace。WorkspaceTicket 和目录身份用于工作区、文件与导入导出。基础环境检查与 DSH 状态分开，空间不足时给出存储入口。安装中断恢复、下载续传、开机检查、后台运行及特权监控见[运行环境](../RUNTIME-ARCHITECTURE.md)。终端显示使用顺序分批和回执限制积压，不再截断未显示的输出。上传检查改用逐批读取 Git 对象。
- 在 Android 覆盖应用渠道的首次权限、模型与版本边界。开发、集成、测试与独立审查分开记录，同模型并行任务使用独立目录。

## 验证记录

- 执行 `flutter analyze --no-pub`、`flutter test --no-pub --reporter expanded --concurrency=1`、`node --test` 对应 CLI、模型网关与 MCP 测试，Python、客体 PTY、特权监控和依赖锁回归。Flutter 350、JVM 1917、Node 176、Python 236、客体 PTY 4 项通过。workspace-verification 配置执行 assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug、assembleModernRelease。Lint 0 错误、125 警告、2 提示。
- Android 14 ARM64 的 Pixel_7_API_34_arm64。用 `am instrument -w` 在 emulator-5584 的无 DSH 环境依次执行 ProjectToolsDeviceTest、工作区文件、传输、启动、中断恢复、IndependentAccountDeviceTest 和 RuntimeBackendDeviceTest。真实 8 款 CLI 的浏览器与扩展共 16 项。终端 AOT 单独测 3 种运行方式后恢复同一 Debug APK。旧实现模拟积压会丢输出，最终 3 种均收到完整 1 MiB 并能继续输入。
- emulator-5582 通过生命周期与更新 2 项、DSH 与方案协议 13 项、核心 21 项及独立本机模型请求 16 项。旧版 Antigravity 1.6.3 拒绝豆芽授权，从应用内升级到 1.6.4 后两类本机模型请求均通过。启动、配额、密钥更换、未安装 DSH 的差异和未测项见[测试记录](../TEST-REPORT.md)。
- 使用 `python3 -B scripts/test-root-runtime.py --serial emulator-5584 --compiler <NDK工具链> --confirm-test-data --benchmark` 独立验证受限 chroot 和回收。在断网 ARM64 Linux 夹具验证完整容器、私有 proc、Claude 工具调用和回收。

## 未完成与暂停项

- 真实 Root 设备、Android 完整容器与真实计费登录未验收。未测试厂商真实开机、长期耗电、跨公网与真实语音回声。模拟器系统调试权限不能证明用户可在 APK 内提权。
- 存量账号和密钥保留已设可见范围。新助手不会自动获得存量权限。远程与自定义命令不开放本机设备工具。普通 chroot 缺少私有进程目录时 Claude 可能无法运行。CLI 专用登录不能作为通用共享授权。
- 在本候选验证末尾收到网页打开后 Claude 与 DeepSeek 返回 403 的反馈，已确认 PlanPort 会误归类，待补状态区分与实际多轮请求回归。浏览器已验证查看、普通页面交互和撤销边界，不保证各协议的截图均送达模型。项目工具仍只允许逐次授权新建和读取。未完成的后台终端显示恢复和项目审阅留在下一批独立目录。

## 下一步

1. 复核发布附件、覆盖更新、应用内红点、CI 和当前 SHA 的独立审查。复核后才合入。
2. 按[测试记录](../TEST-REPORT.md)复跑浏览器截图、终端压力和项目权限。在后续版本处理运行中断、差异确认及不覆盖恢复，变更不能扩大模型或文件的授权。

## 约束与风险

- 仅允许合成账号、受控页面、测试文件和用户指定的本机网关。原始日志、测试临时目录、用户配置和凭据不进公开包。保留开源许可与必要署名。没有自动更改 SELinux、系统分区或 Root 模块。
- 0.1.40 应用更新交接已完成，后续状态和回归证据迁入[开发历史](../DEVELOPMENT-HISTORY.md)、应用更新说明及测试记录，修复引用后清理旧交接。保留其他仍承载验证和待办的交接。

## 产物与校验

- ARM64 开发签名 com.tanuki.modern.workspacecheck，0.1.45 / 50，minSdk 26，targetSdk 28，29173488 字节，SHA-256 为 f4b7764a6e59c479764b5bad7acfa17e432c7d436c697301c51a75478ed70e2a。交付目录 artifacts/releases/0.1.45/ 含 APK、应用内更新清单、公开源码、原生对应源码和校验文件。
- 提交前执行交接 --pr、--integrate、--release、公开源码打包、核对与上传检查。实际发布状态以 [GitHub 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.45) 为准。
