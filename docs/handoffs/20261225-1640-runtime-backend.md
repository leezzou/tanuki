# 交接：20261225-1640-runtime-backend

- Agent/会话标识：Codex / 豆芽 0.1.41 集成
- 时间：2026-12-25 16:40 UTC+8
- 状态：分阶段交付。候选已验证，发布和合并以 GitHub 为准
- 前一记录：[0.1.40](20261225-1511-app-update.md)

## 用户目标与范围

- 用户本次实际要求：以 RuntimeBackend 解耦 Linux、Agent、账号和界面，保留现有工作，按阶段发布，清理模拟器过时项目。
- 本次包含 / 不包含：先实现免 Root 后端、管理入口、独立终端和性能验证。Root 与模型网关继续分阶段交付。
- 用户已允许分阶段发布。保留原生工作台、文件管理器和普通浏览器，不恢复 DSH 网页或底部导航。

## 当前状态

- 三种免 Root 运行方式、终端和管理页面经过模拟器与本地测试。签名包升级及公开附件在发布后复核。真机尚未验收。
- 当前目标包名、分支/无Git状态、是否有运行中任务：从 main e5aa1fa3e1b55c6bdeefb572c937f56796195e34 新建 feat/runtime-backend，com.tanuki.modern.workspacecheck / 46。
- 接口与占用规则见[运行环境](../RUNTIME-ARCHITECTURE.md)、[终端](../WORKBENCH-TOOLS.md)和[接口契约](../INTERFACES.md)。

## 本次改动

| 文件 | 用途 |
|---|---|
| app/build.gradle.kts、AndroidManifest.xml | 0.1.41 / 46，注册可选开机检查。 |
| runtime/RuntimeBackend、RuntimeCoordinator、RuntimeControl、RuntimePolicy、RuntimeMetrics | 运行后端契约及三种免 Root 实现，选择与占用互斥、启动检查、项目映射、生命周期、采样与容量。 |
| runtime/Launcher、EngineLaunch*、RuntimeManager、RuntimeComponents、RuntimeService | 由当前后端解释固定命令和宿主绑定，兼容辅助进程与同一目录租约关联，升级和退出保护。 |
| tools/LocalTerminals、ToolsBridge、assets/cli/guest_pty.py | 本机独立 PTY、限流、连接票据、重连、输入与尺寸同步，保留既有主机会话终端。 |
| chat 与 flutter_ui/lib 下的 hub、runtime、tools、聊天入口 | 运行环境面板、后台与开机选项、兼容性检查和无需 DSH 的终端入口。 |
| update/AppUpdateFiles、ApplicationUpdateManager | 仅回收确认与已安装 APK 相同的下载缓存，保留未完成或不同包。 |
| 单元、设备和 Flutter 测试，README 与专题文档 | 后端切换互斥、文件统计、更新缓存、工作台访问、窄屏、重连、无 DSH 和基准测试，见[测试报告](../TEST-REPORT.md)。 |

## 验证记录

| 方法 | 实际结果 | 范围与限制 |
|---|---|---|
| flutter analyze、flutter test | 264 项测试全部通过 | 物理键盘、TalkBack 与真机未验证。 |
| node、python3、test-guest-pty、test-dsh-lock | Node 120、Python 235、客体 PTY 4 项通过，锁定数据 737 条与 3 反例通过 | 未读用户登录信息。 |
| emulator-5584 上的 IndependentAccountDeviceTest 与 RuntimeBackendDeviceTest | clean-base 4 项和 isolated 3 项通过。实测挂载、占用保护、重连与三个后端同一基准。 | 合成账号、实际 Codex 和 Claude，未安装 DSH。预览包另测过连续输出 15 万行。 |
| assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug、assembleModernRelease | JVM 1,801 项通过，lint 0 错误、124 警告、2 提示。aapt 和 apksigner 核对包名、SDK、ARM64、签名和依赖。 | 早期测试与应用类编译时点不同导致失败，已在同一版本重新构建。 |
| emulator-5582 上的生命周期、更新和模型测试 | 启停与更新 2 项、DSH 三种模式各 2 项、7 种 CLI 各 1 项通过。 | 使用合成凭据和授权的本机模型，真实用户计费未验。 |

## 未完成与暂停项

- 按用户要求先交付可用 APK。此版本不包含管理特权的 DroidSpaces 或 chroot 后端。文件管理仍有宿主直读路径，扩展、MCP 和技能还要拆分。协议差异、Codex 原生命令隔离限制、长时稳定性继续处理。
- 真机、Root 机型、真实账号及付费、开机自启、断点续传、真实通话与耗电尚未验收。环境推荐受负载影响，后续增加交错探测。单次高输出展示间隔较长，不能宣称已消除卡顿。

## 下一步

1. 对照[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.41)，验证六项附件、同签名升级、回收下载缓存、CI 和合入后的 SHA。
2. 接入受控特权组件，在支持与缺少 PID 命名空间的两个内核实测，复核目录权限和退出清理。继续执行[架构计划](../RUNTIME-ARCHITECTURE.md)。

## 约束与风险

- 使用隔离合成数据。保留绑定、审批、SELinux、完整性验证和用户可选权限。普通 chroot 与 PRoot 不能作为恶意代码沙箱。安装前检查占用，未卸载或清空应用数据。
- 实机模拟时发现活动 PRoot 会创建 000 的硬链接映射临时目录，容量统计已排除此精确路径。核对宿主真实存储仍计入，并在回归测试和界面上确认。

## 产物与校验

- 开发签名 ARM64 预发布 com.tanuki.modern.workspacecheck，0.1.41 / 46，minSdk 26、targetSdk 28。APK 28812844 字节，SHA-256 为 1cb8359daadfebd2b403fd68ce3b5e344ef8dac47df8b3394b204b6e8fb7677e。完整交付位于 artifacts/releases/0.1.41/，不打包原始日志、个人配置、截图或测试盘。
- 已核对 0.1.36 的发布后证据。移除已被取代且无独有任务的发送首帧记录，结论归入[研发历史](../DEVELOPMENT-HISTORY.md)和[测试报告](../TEST-REPORT.md)，修复后续交接与当前索引。保留长期未验项、其余交接、模板与既有 QA。
