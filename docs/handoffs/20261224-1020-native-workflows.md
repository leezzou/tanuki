# 交接：20261224-1020-native-workflows

- Agent/会话标识：豆芽 Android 发布集成
- 时间：2026-12-24 10:20 +08:00 起
- 状态：候选验证完成，远端进度以 PR 和 Release 为准
- 前一记录：[首次选模与导航](../DEVELOPMENT-HISTORY.md#2026-12-23-首次选模与导航)

## 用户目标与范围

用户要求对照 DSH Go 和 Magpie 完善整体交互、登录与模型配置、远程主机、实时通话和多 Agent，完成下一版后上传 GitHub。保留浏览器和文件管理器，不使用底栏或 DSH 网页。用户已经恢复 Key 管理需求，测试只使用合成数据。参考开源实现时保留实际依赖的许可声明，独立实现来自 DSH Go 的交互思路。

## 当前状态

前一版为 v0.1.26 的 d3dae1a23c2b3b4bd6e5372b417d60d3230cf360。开始时远程 main 为 a5b6130495879b1c038012f3b07e93dd7650e0ab。已用同一签名的发布 APK 在 emulator-5582 从 0.1.25 覆盖到 0.1.26，渠道和按 Agent 选模保留，发现并修正浅色状态栏问题。合并 PR 117 后，main 为 c32b110df2301c9f4a2a351b164f925997fb56ef，与 v0.1.26 同树。当前分支 feat/native-workflows，目标为 0.1.27 / code 32 的开发签名预发布版。

## 本次改动

| 文件 | 改动与目的 |
|---|---|
| flutter_ui/lib 下的 conversation、reply、session_details、permissions、chat、composer、setup、hub 等模块 | 简化会话操作，支持筛选、引用、重答、分享、查看步骤和改动、手动恢复提问、安装进度与权限确认 |
| app/src/main/kotlin/com/tanuki/chat 下的 Reply、SessionPermissions、WorkspaceHub、AgentPool 等模块 | 官方会话分支、子队列检查、权限预设回读、多账号路由和协作 |
| app/src/main/assets/cli、direct.cjs、dsh-startup 及 runtime、app/src/main/cpp/session_publish.c、app/build.gradle.kts | Pi 和 OpenCode 共享自定义渠道，CLI 跟随启动方式，Direct 限定查找内置预设，三种引擎排他提交 DSH 会话 |
| app/src/main/kotlin/com/tanuki/relay、app/src/main/java、app/src/main/assets/remote 及许可证文件 | DSH Remote 原生配对、加密通信和对话，SSH 托管按需安装官方最新版 |
| flutter_ui/lib 下的 tools、parallel、call 以及 Kotlin 语音层 | PTY 稳定尺寸与输入，独立任务分工和汇总，独立实时语音与打断 |
| app/src/test、app/src/androidTest、flutter_ui/test、scripts、.github/workflows/verify.yml | 补主机、组件、设备和协议回归，增加首次写入与切换引擎读取 |
| README.md、docs、THIRD_PARTY_NOTICES | 更新使用说明、边界、构建与验证记录 |

## 验证记录

| 实际命令 / 操作 | 环境与结果 | 证据与限制 |
|---|---|---|
| bash scripts/verify-flutter.sh | Flutter 3.50.4，格式和分析通过，147 项测试通过 | 覆盖导航、渠道、协作、终端、权限、消息恢复与全双工入口 |
| node --test scripts/test-cli-setup.mjs scripts/test-managed-remote.mjs | 44 项通过 | 另实测隔离的 Pi、OpenCode 三种协议和本机 SSH 的安装、复用、停止 |
| node --test scripts/test-direct.mjs scripts/test-session-publish.mjs scripts/test-dsh-path-cache.mjs | 11 项通过，其中缓存脚本覆盖 10 种情况 | 清单查找、目录边界、同名冲突和软链接，真实 ARM64 扩展在设备另测 |
| python3 -B scripts/test-native-cache.py、test-tawcroot-build.py、test-direct-build.py | 9、4、5 项通过 | 缓存与构建校验 |
| Kotlin 会话分支连接官方 0.3.0-rc.4，独立中继协议测试 | 2 种分支场景与 20 项协议测试通过 | 6 项使用官方协议和加密库合成对端 |
| DSH 本机网关与重启 | 三种引擎交叉写入、分支、读回通过 | 先经官方接口，再手动验证原生聊天与会话详情 |
| ./gradlew --offline --max-workers=2 -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.27 -PtanukiVersionCode=32 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue | 使用本地仓库镜像，Gradle 8.13、JDK 17，构建及 1,673 项 JVM 通过，未跳过。lint 0 错误、126 警告、2 提示 | 修正 DshNativeComposerBindingTest 中缺失的受理回调 |
| Android 仪器与手动操作 | 21 项设备回归、另 3 组已安装程序握手通过，仅限 Pixel_7_API_34_arm64 隔离副本 emulator-5582 | 见[测试记录](../TEST-REPORT.md)，仅使用合成账号和用户指定的网关 |

前一轮的 0.1.26 结果仅用于对照。早期本轮测试暴露了运行环境复用时错误的空间门槛、首条会话写入失败、Direct 解析不到预设，以及输入栏测试缺少受理回调的情况。对应回归均保留。

## 未完成与暂停项

尚未验证真机麦克风与回声消除、付费实时语音、公网中继、实拍配对码、厂商正式账号登录、全部设备型号与所有外部 CLI 组合。独立实时语音不会继承本地工作区和工具。中继只开放已实现的对话能力。厂商授权仍需用户本人操作。模拟器缺少官方 DSH 只读命令所需的隔离能力，已验证拒绝审批，不自动升级权限。需复核等待审批结束后的提示。不恢复已移除的 DSH 网页。

## 下一步

1. 核对 [v0.1.27](https://github.com/leezzou/tanuki/releases/tag/v0.1.27) 的提交和六个文件摘要。测试记录按真实设备、模拟器与合成服务分开。
2. 后续升级 DSH 时，先用隔离目录执行 ModelChannelDeviceTest 的网关用例，再停服并换引擎读回。真实设备与在线账号验收优先关注音频路由、网络切换、浏览器授权回调和输入法。

## 约束与风险

- 未接触真实账号凭据、个人会话或用户备份，不清除设备数据。原始日志、临时主机、单机夹具和安装数据不随源码发布。
- 本机启动自检不得触发付费请求。只有显式隔离仪器参数才会提交合成问题。不得在用户已发出请求后换引擎重放。
- 保持官方 npm 包原样。新版本若改变临时文件的命名规则，先验证存储协议。未识别的文件操作保留系统语义。

## 产物与校验

开发签名安装身份为 com.tanuki.modern.workspacecheck，调试验证身份为 com.tanuki.modern.rewrite.workspacecheck。对应交付目录为 artifacts/releases/0.1.27/。签名候选为 24,733,917 字节，SHA-256 为 24ddda67242c652116a8209bce59a53cc2972315a6f841eaa67af764d55510ef。已核对包名、证书、版本、ABI、原生扩展与许可证。源码包包含会话适配的 C 文件和构建脚本，哈希独立存放。交接不写入自身归档摘要，发布状态以远程标签、附件、PR 和 CI 为准。

发布前清理已被替代的 20261223-1420-dsh-go-comparison.md。历史对比背景归入 DEVELOPMENT-HISTORY，现状更新到 FEATURE-STATUS，修复 1437 记录中的旧引用。其余记录包含集成指针、未完设备验证或唯一的测试依据，保留。由本次集成维护方统一运行 check-handoff 的 --pr、--integrate、--release、package-source 与 check-publication。
