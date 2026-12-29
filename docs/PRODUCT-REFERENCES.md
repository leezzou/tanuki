# 豆芽交互与实现对照

2026-12-29 核对。各批差异与目标见[长期清单](PRODUCT-ROADMAP.md)，实际通过哪些验证见[测试报告](TEST-REPORT.md)。

## 实际走过的路径

在 Android 14 ARM64 测试模拟器中单独安装 DSH Go 2.3.3。关闭匿名统计，查看远程引导和 SSH 选项，选择手机，设置精简项、主题和权限。完成 Linux 安装，打开登录页但不提交个人信息。检查引擎启停、模型、助手、会话、Hive 和房间创建页。这份环境与豆芽的基础环境完全独立。

在 DSH 中通过自定义 OpenAI 入口获取本地测试服务模型，选择两个指定模型。首轮使用默认 Flash 时仍被提示需要官方密钥。重新选择标明渠道的 Flash 后正常问答。第二轮让它执行 pwd，批准这一次，查看过程和结果。模型配置成功、当前选择正确、助手能调工具需要分别确认。

又在参考应用安装官方 Codex 0.177.4。其渠道页仍需单独配置。为 Codex 添加自定义 OpenAI 渠道，选中测试服务返回的 Flash，未登录 ChatGPT。第一轮问它会如何处理文件审批。回复上方出现缺少模型元数据的提示。进入权限面板改为每次审批。第二轮让它在隔离的测试目录创建文件，依次确认检查、写入和读取。最终出现工具汇总和单文件改动，进入详情能看到新增的一行。豆芽自己的验证独立列出。

另在同一模拟器安装本机 DeepChat 1.0.58。未登录个人账号。检查输入区选模型、会话设置、侧栏、用量空态、模型上下文、主题、设置及手动更新。更新页显示当前版本及已是最新版。没有从这个画面推断出现新版本时的红点或断点恢复。

在已授权的本机 Magpie 服务上实测模型和工具回传。另在隔离的 Chromium 中运行上游前端和它的合成接口，没有连接真实个人账户。对照网关源码和请求结果，不通过 HTTP 成功推断整个助手可用。未向个人订阅账号发送测试，也未切换到未指定的计费渠道。

### Magpie 的渠道、账号与可见范围

对照 [Magpie 350975b 的原版前端](https://github.com/yetone/magpie/tree/350975bb6f449cb5fd44acb6f8ee1273b15bdcd0/internal/gui) 和 [按助手授权的实现](https://github.com/yetone/magpie/blob/350975bb6f449cb5fd44acb6f8ee1273b15bdcd0/internal/provider/agent_accounts.go)。离线走过供应商添加、搜索账号、逐个模型启用、可见范围、没有可用账号的提示、渠道用量和请求详情。未启动原生 Wails 窗口，不访问用户已运行的服务或改写其助手设置。

- 在豆芽的渠道旁展示已选的助手和默认模型。登录和密钥独立，按助手授权与选默认值是两个动作。账号失效时停在原渠道让用户确认。
- 可见范围按助手列出可选模型和已选总数。搜索可叠加「只看已选」，重置筛选不改授权。未命中搜索的其他模型不会跟着批量操作变动。
- 参考用量页对请求、实际模型和协议的区分，豆芽继续显示有依据的统计项。未报告的值不补零，个人订阅和自动切换计费池不在接入范围。

## 交互清单

下列 DSH Go 文件相对 [Flutter 界面目录](https://github.com/ccch1mneyyy/dsh-Go/tree/8d197d8a9f0f77bdcaf953cc5c05e514425a1032/app/lib/ui)。这一轮从实际体验和数据流提取设计约束，未搬用对方电脑端或界面资源。

| 场景 | 参考实现与现象 | 豆芽决策、差距和验收 |
|---|---|---|
| 引导、安装和恢复 | onboarding 的 onboarding_flow、runtime_choice、setup_progress。手机环境准备和后续偏好设置可并行 | 设备能力先行。登录、配置密钥可以提前。首次安装只准备基础环境，助手可跳过。验证重启恢复、断网和重试 |
| 设备和连接 | remote 的 devices_page、host_switcher、pairing_page、link_progress、ssh_host_form。连接方式加载时按钮位置可能发生变化 | 保持扫码入口稳定。手机确认电脑身份，再授权工作区。手工地址、SSH 与高级配置收起。不同电脑的运行状态和会话独立 |
| 登录、渠道和按助手选择 | onboarding/api_key_page、remote/channels 下的 channel_overview、channel_form_models、channel_switch_flow。DSH 与外部助手的配置入口分开，易误认已经共享 | 同一账号目录。已登录和已授权分别展示。账号旁选择助手和具体模型，核对计费来源，旧对话不改。没有任何助手也要能完成配置和测试 |
| 助手安装与管理 | remote/agents_page、agent_settings_page。在列表直接安装，详情汇集账号、模型、权限、工具、版本及路径。安装期间只看到等待图标 | 复用直接入口。保持安装进度、阶段和耗时，失败可看定位信息。更新和停止不隐藏在对话错误中 |
| 新对话和输入 | chat/agent_chat_screen、agent/agent_empty_state、agent/agent_model_sheet。设备、助手、渠道和目录都与对话关联，空态可以立即行动 | 首屏进入对话、登录或连电脑。减少仅写「默认模型」的场景。输入区支持明确切换、排队和停止，运行中不能把请求发到刚选的另一台设备 |
| 思考、流和动作 | chat/widgets 下的 thinking_pill、tool_row、turn_process、turn_footnote。用户消息先出现，发送阶段与实际执行分开。动作独占一行，活动提示靠近输入框。结束后过程缩成一行 | 0.1.64 优先减少重复构建，首帧显示正文，正文与思考分开。上滑立即停止跟随，历史和折叠项稳住视口。重复帧不重播入场 |
| 终止、失败、审批 | chat/widgets/approval_card、turn_failure_text、chat/trajectory_sheet。审批同时改变顶栏、动作行与输入区域，完成后给出摘要 | 审批固定主机与会话，展示目标和影响。保留单次授权和拒绝。区分网页和模型错误，发生写入后不自动重发。后台仅在必要时提醒 |
| 文件和结果 | chat/diff_page、output_page。结束后文件独立成组，单行变更能直接打开 | 保留逐项预览和真实写入边界。结果优先、日志展开。验证文件变化时拒绝旧确认、长代码复制、图片、表格和公式 |
| 抽屉、切换和协作 | chat/agent_chat_list、hive 的 hive_compose、hive_how、hive_doing。按活跃、待确认和未读筛选，可选择分工或各自回答 | 保留原生会话抽屉、任务中心和异机协作。补房间持久化、成员独立取消、结果汇总及受控委派。只体验到房间创建，未在参考应用组建真实跨机小组 |
| 动效、键盘和主题 | theme/motion.dart 区分按下 90、快速 160、常规 240、收展 280、强调 340、浮层进入 380 和退出 260 毫秒。chat_list_follow 独立处理滚动跟随。源码值不代表实测帧率 | 统一使用现有主题和动效入口。收展保持锚点，键盘变化不重复放大或触发入场。复核减少动态、深色、高字号和小屏，真机帧耗时单列 |
| 设置及更新 | update/update_launch_check、update_sheet。另看本机 DeepChat 的 src/services/updateWatcher.ts、updateSafety.ts。手动打开先展示当前版本，后台维护更新状态 | 启动不等待网络，控制前台刷新频率，红点来自已核实的版本缓存。继续验证网络抖动、断点续传、剩余量、签名和保留数据升级 |

## 工具回包与客户端对照

在同一台独立 Android 14 测试模拟器上，用 DSH Go 的 Codex 走过检查文件、申请写入、再次读取、展开差异和停止。豆芽把已返回的实际差异放在步骤旁。单份差异点文件名即可核对，多份保留顺序。CLI 修改提议仍按已有工作区权限单独审批。输入区点助手或设备看当前执行位置，点模型名直接看来源。没有把现有进程移动到另一台机器或另一个目录。

对照 [OpenCode 1.19.6 的执行循环](https://github.com/anomalyco/opencode/blob/v1.19.6/packages/opencode/src/session/prompt.ts)、[命令行入口](https://github.com/anomalyco/opencode/blob/v1.19.6/packages/opencode/src/cli/cmd/run.ts)及本机该版本官方 CLI。收到同一次请求的普通 JSON 和 SSE 时，旧网关的结果不同。Mac 和 Android 两组对照指向相同的响应格式问题。另对照模拟器中 Gemini CLI 0.74.1 的 transformTextBlock、wrapUntrusted 和 convertToFunctionResponse。它给 MCP 文本标注不可信边界。豆芽仅在受控验收中识别该边界，正式会话原样保留。未复制两个 CLI 的实现或素材。

## 账号、协议和跨设备

| 比对来源 | 重点代码 | 对豆芽的影响 |
|---|---|---|
| [Magpie 上游](https://github.com/yetone/magpie/tree/bfc29931a974875929df6b7b0f6709266fcff5a5/internal) | gateway 下 key_routing、key_models、key_levels、session_route、usage_ingest、usage_stream、anthropic、gemini、reasoning_recall_messages，及 gwmw、usageapi | 账号持有授权，助手只拿限次调用许可，网关选定协议与模型。工具调用 ID、原始模型和推理状态贯穿回传。拒绝、断流、取消和零用量不能合并。渠道改变不隐式换账。当前使用[固定版本](../runtime/magpie)的 MIT 组件，上游阅读版本不等于打包版本 |
| 本机 DeepChat 1.0.58 | 会话渠道、模型上下文、模型用量与更新提醒 | 使用量区分已申报和未申报，注明统计来自本机请求。服务商余额独立。模型声明和手动限制分别保存。未将本机项目源码打包 |
| [DeepChat 公开桌面项目](https://github.com/ThinkInAIXYZ/deepchat/tree/f0906bc7519cd3e4466be89083832ccd5a68a14d/src/renderer) | settings/components/ModelProviderSettingsDetail.vue、src/stores/modelConfigStore.ts、agentModelStore.ts | 区分供应商配置和助手选择。与上述本机 Android 应用分别记录，不混用版本和运行结论 |
| [Harness Remote](https://github.com/giuliastro/harness-remote/tree/e327933cdad1cccf9604646b3f0c60ac131c443a/bridge/src) | pairing-server、session-link-store、session-operation-ledger、managed-event-fanout、live-session-status、codex-session-history | 明确主机和原生会话身份，写请求通过操作 ID 去重。断线优先补齐真实事件和状态，重连不复投。豆芽使用自研电脑服务，另验原生历史、审批和文件范围 |
| [DroidSpaces、Trierarch 和 DSH Go 运行时](RUNTIME-REFERENCES.md) | 生命周期、实际执行路径、普通用户和命名空间 | 现有 RuntimeBackend 持续扩展。Root 真机、持久容器和长期后台恢复未验收，不把 PRoot 或普通 chroot 当成恶意代码安全沙箱 |
