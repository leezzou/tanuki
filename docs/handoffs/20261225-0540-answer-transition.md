# 交接：20261225-0540-answer-transition

- Agent/会话标识：豆芽原生对话与启动验收
- 时间：2026-12-25 05:40 +08:00 起
- 状态：上传候选完成，后续实测与合并以预发布和 GitHub 记录为准
- 前一记录：[渠道恢复与启动验证](../DEVELOPMENT-HISTORY.md#2026-12-24-渠道恢复与启动验证)

## 用户目标与范围

用户希望打开豆芽即启动 DSH，输入区域不提示连接错误，并要求对照 DSH Go 实际回答和提问卡片的过程、发现问题后补发。0.1.33 广泛验证中发现提交瞬间旧卡片提前消失，减少动效时存在布局断言，需修正并复查全新安装和升级。

## 当前状态

基线为远端 main 489cc56e810fd5be5b5687cf6a4e3a65a16df73f，#124 已合入。0.1.33 预发布的六个附件校验通过。分支 fix/answer-transition，候选 0.1.34，versionCode 39，包名 com.tanuki.modern.workspacecheck。只在测试 AVD 和合成数据上验收，禁止发布私有资料。

## 本次改动

| 文件 | 用途 |
|---|---|
| flutter_ui/lib/conversation.dart、dialogue.dart | 将问题和回执的绘制分开。选项退出时继续绘制，提交后立即停止触摸、焦点和读屏，连续题目保留展开位置，减少动效直接切换。 |
| flutter_ui/test/questions_test.dart | 增加实际绘制像素、点击、位置、减少动效与下一题的回归。 |
| app/build.gradle.kts | 默认版本 0.1.34 / 39。沿用原工作区身份和开发签名。 |
| docs/WORKBENCH.md、FEATURE-STATUS.md、ARTIFACTS.md、TEST-REPORT.md | 说明当前入口、已验证场景、实际对照范围和安装方式。 |
| docs/AGENT-STATE.md、DEVELOPMENT-HISTORY.md、handoffs | 滚动维护当前指针和发布记录。核对 0.1.29 标签与六个附件，旧任务均已归档，实时提问已由 0.1.30 接手。清理 20261224-1401-workbench-design.md，保留当时的 WebView 变更、验证与限制，并更新上游链接。 |

## 验证记录

完整测试范围、复现条件与实际版本见[测试记录](../TEST-REPORT.md)。以下命令由本机在已核对的产品代码树执行。

| 命令或操作 | 结果 |
|---|---|
| 0.1.33 GitHub APK 全新安装、覆盖、冷启与回到前台 | 预选模型、离线暂停、重连自动同步、草稿、真实测试模型回答正常。提交时录屏出现空白，已作为本次修复依据。 |
| bash scripts/verify-flutter.sh | 格式、分析及 230 项通过。含 17 项问题测试。 |
| Node 脚本、Python 脚本、test-dsh-lock.py | 9 组 Node，15 组 Python，依赖锁 737 项与 3 个负例通过。 |
| ./gradlew :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue | 构建成功。JVM 1,752 项通过，无跳过。lint 0 错误、115 警告、2 提示。 |
| :app:assembleModernRelease、aapt、apksigner、ZIP 内容校验 | 通过，保留原签名、包名、ARM64 引擎和依赖许可。 |
| adb shell am instrument，Android 14 ARM64 | 三种启动方式分别测试 DSH 方案与交互式问题共 6 项，7 个官方 CLI 连接模拟方案各 1 项通过。调试包首次安装空间不足，只清理该测试应用的 Node 编译缓存后成功。 |

## 未完成与暂停项

- 未公开前不计入下载验证、升级演示和其余设备测试。上传后继续检查，最终结果见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.34)和对应提交的 CI。
- 无用户暂停项。未登录真实用户账号，未验真机布局与麦克风、真实方案用量、厂商授权、公网配对和弱网恢复。

## 下一步

1. 对上传的 APK 和源码执行六项文件长度、摘要、标签比对，下载公开包，保留原配置覆盖安装。先看预发布页及主分支检查结果，避免重复发布。
2. 在测试实例通过桌面冷启动，比较启动中和接通后草稿、同题录屏的首帧和答案状态。继续核对本机打开与手动停止、助手的渠道范围及真实模型回复。

## 约束与风险

- 开发签名与生产签名分开。只用测试 AVD 的合成资料，不提交截图、录屏、用户凭证、原始日志、内部备份和机器配置。避免卸载、清空或恢复用户数据。
- DSH Go 的实测只用作交互对照。豆芽独立实现，保留 Magpie、PiPilot 及其他依赖的许可声明。主机测试或模拟器录屏不能证明真机帧率。

## 产物与校验

- 预发布 0.1.34 / 39，com.tanuki.modern.workspacecheck，minSdk 26、targetSdk 28，开发签名。APK SHA-256 为 e3591cfc3121a05e6d18e052cc2b04366ccaa3504f7798745b16d202f6992c68。完整产物放在 artifacts/releases/0.1.34/。打包、外部校验和发布守卫在源码和交接收尾后执行。
- 交接清理仅涉及已经归档到[开发历史](../DEVELOPMENT-HISTORY.md)的工作台与外观记录。最近五条交接、未完成事项和独立 QA 证据仍保留。
