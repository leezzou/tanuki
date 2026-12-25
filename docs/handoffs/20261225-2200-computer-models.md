# 交接：20261225-2200-computer-models

- Agent/会话标识：Codex / 豆芽 0.1.46 集成
- 时间：2026-12-25 22:00 UTC+8
- 状态：候选验证完成，待核验 GitHub 预发布和合入
- 前一记录：[0.1.45 助手与工作区](20261225-2016-agent-workspace.md)

## 用户目标与范围

- 简化从手机连接电脑的操作。普通 SSH 无须本机 Linux、电脑 DSH 或任何助手，保留主机指纹核对。兼容 DSH Go 电脑版局域网配对、DSH Remote 及已支持的 SSH 中继。
- 排查豆芽登录的 DeepSeek 在 Claude 打开网页后回复 403 和重复错误提示的原因，区分工具执行、模型回复与登录状态。继续统一运行环境、账号、原生 UI 及工作区，发布 GitHub 预发布 APK。
- 使用同模型并行任务，限测试模拟器、合成数据和允许的回环模型。不读取已登录账号、真实会话或授权数据，不代用户接受主机身份或改变计费渠道。

## 当前状态

- 从 main 2661a58c05f001c288daf04b4c45686d023253e5 建立 feat/computer-models。0.1.45 已从 6344cf945d1c94630f46c6b1ca7224bd37ea8d70 发布并合入 #136，三项工作流通过，附件复核一致。两台测试模拟器升级过 0.1.45，浏览器输入接管用例一次失败后连续三轮该组 6/6 通过，保留间歇问题。
- 0.1.45 上远程连接需要两种扫码和多步表单。新一轮在隔离目录复现真实 Claude CLI 与合成模型的浏览器工具后续错误，发现部分供应商错误被错误映射为 403。尚未复现用户真实账号的上游状态。


## 本次改动

- app/src/main 的 runtime、relay、lan、ui、tools 和 flutter_ui 串起「连接电脑」。普通 SSH 可直接打开独立电脑终端，主机、认证与连接尝试按代次核对，修改登录信息清除旧凭据。DSH Go 电脑版使用独立的配对记录。参考实现与 Bouncy Castle 依赖清单、许可证和入口见 THIRD_PARTY_NOTICES、docs/REMOTE-HOST.md。
- chat、agents、assets/cli 与相关测试分离模型状态和浏览器动作，修正混合内容、多协议图片和未完成工具调用。工作区批准确认为一次，写入、恢复及监督器改动见 docs/RUNTIME-ARCHITECTURE.md、docs/MODEL-GATEWAY-IMAGES.md 和 docs/SECURITY.md。
- 复核发现本地拒绝的 Codex 提问被再次提交、MCP 握手过早拦截、共享 IPC、向导错误回执与进程锁代次问题，已处理并复测。移除已完成的 20261225-1640-runtime-backend.md，运行接口、原理和基准保留在 docs/RUNTIME-ARCHITECTURE.md、docs/TEST-REPORT.md。修正 0.1.42 及相关索引的旧引用。发布扫描标出 SSH 主机示例与合成私钥模板，改用主机名及测试构造，重建验证包和开发签名包。其余四份交接仍有本版外的验收项，继续保留。

## 验证记录

- 运行 Flutter 分析和 flutter test、Gradle :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:assembleModernRelease :app:lintModernDebug。Flutter 376 项、JVM 2054 项通过。Android Lint 0 错误、125 警告。Node 183 项、Python 236 项。RPC、原生对应和文件发布、恢复、进程监督用例通过。
- 两台已有 Android 14 模拟器 emulator-5582、emulator-5584，无清数据和卸载。scripts/test-{ssh,ssh-terminal,desktop}-device.py 各使用指定模拟器与 --confirm-test-data，电脑端为隔离夹具。浏览器、模型、项目、SSH 和更新测试的失败、修正、重测、命令性能见[验证报告](../TEST-REPORT.md)。
- 交付检查使用 scripts/check-handoff.py --pr、--integrate、--release，scripts/package-source.py、SOURCE-SHA256SUMS 及 scripts/check-publication.py --git --archive。共享印章和发布附件以本次候选检查与远端实际结果为准。

## 未完成与暂停项

- Claude 工具引用、部分文本流终止原因、DSH 恢复态隔离和指定后端失效时的提示已发现复现路径，下一版独立处理。未验证真实个人账号产生上游 403 的原因。不能宣称消除了所有供应商拒绝。公网配对和中继、真实桌面系统与设备、Root 真机和长期耗电未验收。
- 本版 DSH Go 电脑版扫码入口当前仅提供原生 DSH 聊天，其他官方 CLI 可经普通 SSH 使用。桌面原生 Codex 和 Claude Code 及普通 SSH 码留待下一版验证。

## 下一步

- 核对发布页面和实际提交。用同签名旧版测试覆盖，核对应用内更新、既有配置和使用入口。实测非 DSH 桌面助手对话、允许一次、取消与断开，单独检查普通 SSH 二维码。
- 继续使用合成数据覆盖弱网、后台和授权撤销。在可用的真实设备上另行验收 Root 容器与 Android 内核能力。

## 约束与风险

- 仅授权测试模拟器和本机指定模型。拒绝更改设备系统安全设置，不读取或上传个人凭据。中继、桌面授权和 SSH 指纹均须由用户核对，电脑上的命令拥有所选远程账号的权限。
- 不把项目文件、密钥、连接码、会话原文、内部调试产物和原始日志打入公开包。保留许可证、来源和必要变更说明。

## 产物与校验

- ARM64 开发签名 com.tanuki.modern.workspacecheck，0.1.46 / 51，minSdk 26，targetSdk 28，31660864 字节，SHA-256 为 e65407b8b2e205a6cff3ab9198ffb0908195360353b378af6f8ab150368f6589。签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。
- artifacts/releases/0.1.46/ 包含 APK、app-update.json、公开源码 ZIP、原生对应源码归档和两份校验清单。提交前候选包只供检查，交付物和校验清单从对应提交生成。GitHub 使用 Pre-release，见[取包说明](../ARTIFACTS.md)。
