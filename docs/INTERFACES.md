# 豆芽接口契约

## 0.1.62 电脑终端

[终端协议](../host-service/TERMINAL.md)复用电脑端配对、TLS 与版本化消息。申请、附加和输入分别使用终端标识、附加代数和递增输入序号。[DesktopPtyPage](../app/src/main/kotlin/com/tanuki/tools/DesktopPtyPage.kt)核验所在主机、页面和当前附加。读取使用独立的输出游标。后台、换主机、离页会清掉输入并停止读写。撤回待批申请时若已获批，旧的撤回不会替用户结束新进程。

## 0.1.61 逐会话协作

- team 授权绑定当前 HostView。openPanel 和 closePanel 只控制详情订阅。preview、followup、confirm、discard 以修订号和单次预览令牌控制发送，模型或连接变化时重新核验。未知目录关系需要逐对确认。不能代替操作系统级的隔离。
- [派发器](../app/src/main/kotlin/com/tanuki/chat/TeamControl.kt)使用各会话的原执行器。回合号、设备、连接、Agent 和会话共同标识结果。结果读取不会切换当前设备、更新其他会话的草稿或清除未读。release 只接受原连接已移除或原会话核对过同一回合未送达、且用户明确核实的请求。它不能替代取消。

协作的 read 仅接受对应成员、本轮任务和界面版本，必须仍绑定原主机和会话且任务已完成。补读只拉取 session.events，重连时核对原任务号与事件序号。missing 表示未取得完整历史，empty 表示完成且无文字。未确认的退出只能向原任务重发取消。

## 0.1.60 任务和授权

- tasks 只接受当前设备和会话的宿主票据。定位和通知导航重验设备、连接、助手、会话、任务号和审批状态。审批操作沿用原会话处理。Android 消息记录使用有界摘要，消息正文、项目路径和密钥不进入任务账本。
- 电脑端的安装申请由设备授权、工作区、程序范围和电脑逐次确认共同约束。历史分页、归档回执和申请查询见[会话接口](../host-service/SESSIONS.md)与[安装协议](../host-service/MAINTENANCE.md)。

## 0.1.58 电脑通信

手机与电脑建立固定证书的 HTTPS 连接，使用 [v1 信封](../host-service/protocol.cjs)。[桌面会话](../host-service/SESSIONS.md)按设备与工作区保存任务身份、事件序号和确认回执。未知操作拒绝。切换页面沿用原有 HostManager，电脑会话的任务、文件、草稿和授权独立于本机和 SSH。

## 0.1.57 主机选择

[HostManager](../app/src/main/kotlin/com/tanuki/chat/HostManager.kt)为页面输出设备清单、前台状态与设备上的助手和会话。切换或断开时 Flutter 回传宿主生成的选择标识。选择操作只在原页面与连接仍有效时提交。断开还要复核任务。变更后使用宿主的下一帧更新焦点。标识不携带登录凭据，不跨 Activity 或重新连接复用。

SSH 身份包含持久范围与主机密钥。本次连接有单独编号，每次前台选择有单独页面对象。路由只能从宿主登记表查找。后台结果保留在原连接，操作被拒绝后重新选择目标。[主机说明](HOSTS.md)列出各层与使用边界。

## 0.1.56 运行方式与项目目录

每个 RuntimeBackend 提供 [RuntimeWorkspace](../app/src/main/kotlin/com/tanuki/runtime/RuntimeWorkspace.kt) 文件视图。项目列表、受管主目录、系统文件、可见映射和工具文件范围由该后端返回。对预览、编辑、导入、导出、工具读取与创建分别检查占用。授权过的操作绑定原工作区，在排队、批准和提交阶段复核。导入提交前还要核对根目录身份。切换环境、替换目录或撤销授权后，过期请求不能在另一个工作区继续。

系统文件选择器与 Android 共享卷保留原授权流程。工具不能通过文件视图借用特权组件读写 Android 宿主机。

## 0.1.55 最小授权与选模状态

[文件页](../app/src/main/kotlin/com/tanuki/ui/WorkspaceFilesPage.kt)保留运行任务进度容器，并用同一入口展示文件传输。阅读页和列表都能打开用户点选的那次结果。菜单在退出时不再接收键盘操作，触发浏览器、主机和进度操作前要确认弹窗仍为同一份内容。查看和操作授权仍分别判断。

打开 DSH 版本页时按本次访问记录查询状态。其他操作会延后首次请求，正在进行的查询也算一次。取消和失败后由用户决定重试。版本查询和更新在提交前取走本批次登记。取消先到就阻止提交，提交先到就不再中断。

[任务取消](../app/src/main/kotlin/com/tanuki/runtime/OperationBatches.kt)只匹配当前进程中登记的作业。Flutter 的 hubCancel 传入界面显示的 cancelBatch 作为 batch 参数。批次不匹配或处于切换、还原等不可取消阶段时，宿主拒绝操作。文件页单独比较用户看到的传输编号集合，进度字节数变化不会中断点击。

[ChannelAccess](../app/src/main/kotlin/com/tanuki/chat/ChannelAccess.kt) 分别投影当前可见渠道、目录、可用模型、独立选择和需要重选的助手。返回的 needsChoice 只包含待用户确认的助手标识，不能通过这一字段推测已移除模型。已绑定模型不再获准使用时，新会话的宿主校验也拒绝自动替换。手动 Key 在首次绑定就只让某个助手看到一部分模型时，仍允许按这个范围建立首个默认项。

[可见范围](../flutter_ui/lib/channels.dart) 的 modelAccess 是当前目录上的列表。托管账号只在用户实际改变某个助手的模型选择后传 editedLimits。保存另一个助手或仅确认现有列表时，保留目录暂时缺失的授权项，不能把一个明确的限制解释成「全部」。账号被禁用、撤销登录或模型不可用时仍在每次实际调用前检查。旧表单不得覆盖新授权。

[终端输出](../flutter_ui/lib/tools/terminal_input.dart) 在正常屏幕的连续文本段批量写入。遇到控制序列时先由终端解析器处理。只有解析器状态确认已恢复才重新批量写入。分片、备用屏、字符集与插入模式保留原有语义。背压与按键回执继续走同一协议。

## 0.1.54 新对话、维护与启动

[SSH 中继桥](../app/src/main/kotlin/com/tanuki/runtime/RelayTransport.kt)统一手机端监听与 SSH 拨号使用的回环地址。仅监听 127.0.0.1，不按设备默认回环地址切换到 ::1。配对端点可以使用域名、IPv4 或 IPv6。TLS 验证和 SSH 电脑身份确认仍然分别进行。

- [phone_start.dart](../flutter_ui/lib/phone_start.dart) 核对主机、本机运行方式、会话、安装清单、账号清单和明确可见的默认模型。新对话沿用已绑定的渠道标识、连接版本、助手和模型。点按时重新获取并核对目标和编辑版本。两次读取之间离开页面、切换主机或运行方式、暂停账号或修改配置，都不能以旧选择创建会话。
- [RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 的 maintenance 暴露 [BackendMaintenance](../app/src/main/kotlin/com/tanuki/runtime/BackendMaintenance.kt)。默认空实现不提供任何安装、修复、卸载、基础工具补全或 DSH 维护入口。ComponentControls 只提供显示能力。ComponentChange 包含组件、操作、清单版本和后端，重试仍使用原确认的操作。延迟服务转发时保留后端标识。
- [RuntimeStartAdmission](../app/src/main/kotlin/com/tanuki/runtime/RuntimeStartAdmission.kt) 规定本机 DSH 的启动代次、停机保护与最终就绪回执。后台请求不可以代替用户恢复已停止的环境。检查结果以同一代、同一子进程与就绪状态为准。

## 0.1.53 对话结果与阅读位置

- 本地 CLI 会话只在收到可信的浏览器工具结果后提供 `errorBrowser`。对受支持的拒绝与授权错误提供 `errorAccounts`。助手发来的同名字段、任意链接或错误正文无法直接创建入口。清空会话错误时同步清除两个入口。点按前复核正在显示的错误和入口，分别调用已有的 `openBrowser` 或 `accounts` 操作。
- 深度求索账号的请求在通过模型、角色、历史和工具字段校验后封装为 `DeepSeekMessages`。本机按实际工具追加决定是否附上固定的兼容标记，不转发外部助手指定的标头。普通工具声明和工具结果回传不会因此变成追加工具。该标记与服务如何判断额度或许可无关。
- 对话界面保留倒序列表与按需加载。上翻时按布局变化修正阅读位置，跟随最新、用户拖动和阅读历史分别处理。模拟器使用 [真实窗口验证脚本](../scripts/test-chat-follow-device.py)核对阅读行的像素位置和返回最新消息。

## 0.1.52 运行登记、助手维护与远程登录

- 本机后端用 `BackendRegistration` 声明标识、监管类型和优先级。标识与特权锁位均不得重复。探测结果要通过对应登记项的身份与权限校验。默认选项、建议和已验证状态分开传递。只有实际执行成功的计时探测才算通过验证。
- `RuntimeWriter` 描述逻辑环境和实际装载方式。同一免 Root 环境可使用兼容装载器。特权挂载和使用普通锁的维护任务互斥。特权监护者单独声明锁位，应用监护者保留第 0 位。
- `agentMaintenanceBlocked` 在本机有维护冲突时给出相应程序。登录流程的 `maintenanceBusy` 表示登录未能开始。二者都不会抹去安装记录、撤销账号、自动换用其他模型或影响远程主机上的同名程序。
- 修改 SSH 登录时绑定原配置、选中的电脑记录及本次连接。错误、取消与过期回调不能替换旧登录。验证通过后，`RemoteHostProfileStore.replaceAndAccept` 将活动连接与选中记录一起提交。主机指纹仍按地址和端口核对。

## 0.1.51 会话和运行能力

- RuntimeBackend 负责启动前探测和后台检查。基础工具探测、后台文件写入、普通终端和助手安装均可在没有 DSH 时运行。只有调用方显式提供 GuestSessionTools 的会话才能附加自己的启动目录、参数与环境。安装写权限由 RuntimePolicy 按明确事务匹配。
- 共享 DeepSeek 授权以账号及授权版本匹配。收到拒绝后由宿主向账号层复核，桥返回的账号名或标记不能独自触发退出。旧请求的错误不得影响退出后重新登录的账号。没有跨渠道回退。
- 普通 SSH 的列表和创建响应属于当前电脑和当前页面。首次读列表为空才显示创建确认。创建回执未知时只能先核对，不自动创建、连接或发送输入。离开和换主机都会使原确认失效。
- 主界面启动时不预热普通浏览器。用户打开、合法工具首次访问以及明确启动本机 DSH 的会话可准备浏览器。工具仍须逐次校验查看或操作权限，临时授权页不对工具开放。

## 0.1.50 电脑、模型列表与历史

- `hubModels` 接收当前编辑值 `profile` 和独立查询号 `lookup`。仅本次查询可用 `hubCancelModels` 取消，取消返回 `cancelled`。页面失效或编辑值变化时丢弃迟到结果。`hubSavedModels` 以主机、渠道、版本和助手复核已保存的可见范围。有明确许可列表时直接过滤。其余情形在跨页和交付前再核对。
- 完整列表仍为字符串数组。部分结果返回 `models` 和 `complete=false`，不得拿它覆盖完整授权范围。只沿原端点的已知游标和偏移翻页。单页上限 2 MiB，总量 6 MiB，最多 20 页、4000 行、1000 个不同模型。编辑查询超时设为 25 秒。没有模型的首个请求出错时不报告空目录成功。
- `plainHistory` 只写入本机 CLI 已加密的归档，标记行数、文本长度、助手和原始授权修订。CLI 桥只接受受管回合的明确回执。Codex 0.180.0 可在回合和推理开始前提示当前外部模型不在内置目录，此时只接受该条精确匹配的元数据警告。工具调用、未知事件、不止一次模型请求或缺少结束标记时不证明历史完整。重开时复核完整性，换模确认及首次使用时再次核对授权。旧归档、残缺记录、渠道切换、授权变化和工具历史均不得按完整纯文字对话重放。界面使用 `carryIssue` 说明需要另开对话的原因。
- 电脑连接中的助手、账号、终端与浏览器命令绑定当前主机和访问代次。手动粘贴可识别一行受支持的 SSH 命令，扫码仅接受已知配对格式。登录草稿和识别内容不进入聊天协议。
- 本机终端显示队列容量改为 2，SSH 仍为 32。输入和输出按各自通路处理，关闭或重连以后不重放旧输入。终端内启动受管 CLI 时按助手提供独立的交互式 HOME 和 XDG 配置，保留工作目录。详情见[运行环境](RUNTIME-ARCHITECTURE.md)。

当前会话的历史携带许可绑定原渠道的授权修订。调用 `hubBindAgent`、账号或渠道编辑、重新读取模型列表时，宿主重新检查连接和授权。即使只完成了本机写入，远端目录更新失败，原许可也要复核。过期申请只影响发起时的连接和确认。用户已经明确选择另开对话时，迟到的复查不能覆盖新选择。

## 0.1.49 账号启动和错误反馈

- `hubLaunchOptions` 返回当前本机启动代次 `dshStartId`。旧式本机账号经过用户确认时，`agent` 或 `parallelAdd` 才回传 `startBoundDsh`。继续使用在线服务不附加启动权限。普通渠道和电脑连接不接收本机启动授权。
- `create` 需要变更渠道、模型或唤起旧账号服务时，宿主以 `confirm_cli_channel` 返回渠道名、模型、是否启动和一次性 `review`。确认后仅回传原会话编号及 `review`。宿主按当前选择和代次重新判断。确认不会保存到归档，也不会写回账号设置。
- 本机独立账号桥可与 DSH 协商错误回传。已核验连接按会话记录固定状态，最多保留 64 项、15 秒，读取一次即删除。重连更换作用域。错误提示不记录上游正文、请求授权、页面内容或私有路径。账号拒绝、供应商拒绝、格式、限流、超时等分别处理，不自动重放已执行的工具。
- 旧式本机 DSH 渠道的账号列表可含 `reviewDsh`，值为需要重新确认的助手名数组。恢复更换主目录后，旧的授权版本失效，保留分配占位以防回退到个人登录。逐个重新选择后方可用于新对话。历史连接遇到此状态时，`cliReselect` 只在当前错误帧提示打开助手选择器。普通网络错误、SSH 和登录失败保留各自的重试入口。
- 终端的输出回执仍按原有顺序发送。主屏纯文本在已有回执窗口内按可用帧时间分批处理。输入法、拖动、选区和备用屏幕保持保守路径。
- 本机 `ToolsApi.prompt` 在真实投递前使用 `WorkspaceHub.submitTeam`。查询主会话及目标子会话的有序投影，验证 `next`、会话归属、模型可见范围和计费渠道。不同渠道的旧成员不会自动使用主对话的新选择。同渠道可以用不同的已授权模型。未确认的选模、未分配的预选或不可验证的子会话均阻止发送。此入口不消费主会话的首发回执。远端由对应主机核验。
- `call.realtime` 回传 `revision` 和 `editRevision`。连接前与账号写入串行复核两者及目标，随后登记只属于该语音会话的授权。更换凭据、关闭渠道、失效或删除时取消对应任务，并主动关闭语音连接。实时语音独立于当前 Agent，修改助手列表不影响已接通的独立通话。
- `ComputerConnectionCheck` 接受一个已解析的 `ComputerTarget`。每次点击只把主机与端口交给 `probeHostKey`。不提供账号或认证材料，结果为固定的连接阶段提示。成功不代表同意信任主机，正式登录仍由 `RemoteHostController` 完成。修改端点、关闭表单、取消或改连电脑使旧回调失效。

## 0.1.48 增量约定

- RuntimeBackend 对每条执行路径提供实际能力。RuntimeWriter 保存逻辑运行方式、RuntimeSupervisor 和实际兼容装载器。应用监护者占锁位 0，各特权监护者的正整数锁位必须唯一。独占操作检查同一文件的全部锁位。进程追踪检查不能用是否找到 su 或文件存在代替。
- `hubAccess`、`hubSave`、`hubRemoveDsh` 和 `hubDelete` 以手机渠道的编辑版本判定陈旧提交。已有渠道的编辑版本优先取 `editRevision`，旧数据缺失时回退到 `revision`。应用到 DSH 和实际发送固定授权版本，不能用编辑版本代替。删除和解除同步还要核对主机范围。
- `hubLaunchOptions` 对旧式 `deepseek-account` 只投影已明确绑定且仍有授权的助手和所选模型。保留不可用绑定，避免误走 CLI 自带登录。`deepseek-login` 属于独立的手机渠道，启动无需 DSH。对话发起前按记录版本、主机、助手和模型复核。
- `session/selectModel` 成功后检查返回的会话、`selected` 和 `session/projections` 的 `values.modelSelection.next`，要求 `kind=sequenced`，序号不得倒退。首次发送重新核对当前连接、会话代次、权限和实际模型。切换时不重发旧问题。
- `plan cli2` 沿用 `403R`。新增 `422L` 仅用于手机在发给 DeepSeek 前拒绝的格式，内部传递 `localFormat`。服务端 422 仍为数字。超过 4096 块的嵌套回执在提交草稿和调用账号端口前按本机超限处理。未核验、未协商和 DSH 端口不接收新标记。
- `hubCustomCli` 在本机管理受信脚本。导入前预览，确认时核对一次性票据和原文件。运行副本只交给本机脚本入口。脚本可离线回答，选择共享渠道时的每次模型请求仍受网关约束。
- 首次桌面配对和地址更新的取消与本机文件替换互斥。更新地址不使用一次性配对口令。SSH 地址码只提供连接线索，首次信任主机公钥必须由用户逐字核对。

启动请求在读取安装器、登录器或桥之前保存工作区代次，真正取得本机租约后再次核对。自动选择暂时跟随现有会话、助手和交互式终端持有的免 Root 运行方式。单独探测不改变选项。锁冲突仍然拒绝写入。运行方式保存失败回滚偏好和自动选择位，无法确认恢复时要求用户重新选择。

`ptyChecked` 取 true、false 或 null，分别表示当前装载路径的临时 PTY 通过、未通过或未知。`requiredNamespaces` 表示启动必需的集合。`rootNamespaces` 是内核实测支持的集合。

## 0.1.47 增量约定

- `hubRuntime` 的完整快照新增 `repairable`。修复前和进入环境事务后都检查用户数据恢复状态。运行方式的选择和工作区代次由宿主核验。手动指定或已授权的特权后端失效时，禁止按自动选择的规则静默重放任务。
- 本机授权范围 `hubAccess` 使用 `profileId`、`access`、`scope` 和 `revision`。宿主只对当前手机和对应凭据版本提交变更。渠道暂停、允许助手、可见模型、每个助手的默认模型分别保存。展示时过滤隐藏的模型，执行时再查授权。
- `hubSelectCli` 在确认前后核对会话、助手、渠道和授权版本。队列只记目标选择，`hubCancelCliModel` 撤销切换，不中断本轮回复。归档仅保存选择标识和中断标记。恢复不重发输入，不自动换计费渠道。完整白名单见 [CliModelSwitch](../app/src/main/kotlin/com/tanuki/chat/CliModelSwitch.kt)。
- PlanPort 在声明 `statusOrigin` 的 CLI 连接上协商 `plan cli2`。仅已核验的上游 403 返回内部标记 `403R`。本机授权拒绝或来源不明时报告 `localChannel`，禁止伪造远端提供方状态。旧版 `plan cli` 与 DSH 请求保留原协议。
- 一次终止要封闭整轮的模型访问，避免官方程序再次请求时消耗额度。SSE 断流、模型拒绝和不完整的工具参数不产生新的工具调用。Claude 工具搜索仅能补入本轮已声明、已授权的工具。
- `ssh://用户名@内网IPv4:端口` 扫码只填表，不发送网络请求、不携带口令、不预置信任。电脑连接保留 SSH 主机公钥校验。
- DSH Go 局域网配对与单次会话分别授权。核对电脑身份、配对代次、助手、实例、项目、授权模式与回合，再接受提交、单次审批、取消或结束。脚本和上游互操作验收见 [手机连接电脑](REMOTE-HOST.md)。

- 桌面会话的正式回复若带有 interrupted=true，快照仅在对应消息上增加布尔字段 interrupted。纯流式片段不进入历史。关闭连接时先释放专属隧道，网络阻塞不会持有手机端的退出操作。

## 0.1.46 增量约定

- 手机连接电脑使用独立的尝试编号和已连接电脑编号。SSH 终端同时核验电脑、SSH 会话、页面和终端窗口。切换、取消或断开后不转发旧的输入、确认或尺寸变化。DesktopTunnel 仅尝试配对码内的数字内网地址，开始握手后不重发一次性配对信息。
- 受管本机 CLI 把授权后的模型失败作为 modelRequest 上报。宿主仅使用允许的 HTTP 状态，不接收模型错误正文。首次请求在访问渠道前超限时使用 requestTooLarge。工具结果单独结算，已完成导航的请求遇错后不能自动重试或切换渠道。
- 本机受管 Codex 在首个模型请求前使用 `channel` 索取授权，可携带 `pendingModel` 标志。宿主根据本机程序和管理状态独立判断，单次 `modelStarted` 回执之前不能提交待发提问、展示正文、沿用线程或执行工具。MCP 的初始化和可用工具列表不执行工具。网关放行首个请求后仍需逐次核对后续渠道授权。
- 账号网关把完整工具调用作为一批核验。跨协议转换保留调用 ID 和工具结果，拒绝、截断、上下文或参数冲突均不能交付动作。详见[图片与工具回传](MODEL-GATEWAY-IMAGES.md)。
- 已有文件的受控编辑绑定本轮读取、授权目录及原件身份。持有环境独占锁后才可交换。异常回执无法证明提交状态时按不确定处理，用新文件恢复，禁止直接重试。

## 0.1.45 增量约定

- RuntimeBackend.workspace 返回 RuntimeWorkspace。WorkspaceUse 为 PREVIEW、EDIT、IMPORT、EXPORT、TOOL_READ、TOOL_CREATE。跨协程操作保留票据并在提交时再次核对。Android 外部存储通过系统授权处理。
- 新建渠道传 visible 和 modelAccess，已有渠道编辑带 revision，可见范围另行更新。未选为默认不影响已授予的可见范围。Antigravity 需要显式 antigravity 标志以及 visible 中的程序名，旧记录缺字段不授权。
- 本机账号通道的在途请求绑定渠道、授权版本、助手和模型。撤回任一项后主动中断。关联 DSH 的密钥或免鉴权状态变化生成新的 scopeRevision，只有当前版本被服务确认后才清除等待标记。该标记不传给 Flutter。
- 本机终端按连接与输出序列确认，Flutter 完成对应批次解析才回复。旧连接的确认、输入、尺寸更新不能作用于新连接。显示端超时断连后终端仍可重连。DSH 和 SSH 终端保留原有协议。

## 0.1.44 本机扩展接口

- Flutter 通过 hubExtLocalList 和本机增删、分配接口访问 LocalCatalog。版本或主机变化时，旧选择不可覆盖新配置。Agent 的可用模型也要在提交时重新核对主机、账号修订和可见范围。失效时停止，不改投其他计费渠道。
- 当轮清单由 LocalExtensions 构造。skill_list 和 skill_read 对应可见指令，mcp_catalog 和 mcp_call 负责列出服务、连接、枚举和调用。McpLink 在本机后端启动 cli/mcp-session.cjs。只允许 stdio 和 Streamable HTTP。更改策略后旧清单失效。LocalApprovals 以会话和请求标识区分授权，45 秒没有答复拒绝调用。被拒、失败和中断在历史与实时卡片中分开显示。
- workspace_read 允许 list 与 read，workspace_write 仅允许 create。项目由用户在 Android 上选定。相对路径最多 12 层，禁止符号链接和多重链接。审批后再验文件和授权。已存在的文件保持不变。具体实现见 [ProjectBroker](../app/src/main/kotlin/com/tanuki/agents/ProjectBroker.kt) 和 [项目文件读写](../app/src/main/cpp/project_files.c)。

## 0.1.43 本机助手工具

- 仅本机可调用 `hubExtDevices`。返回 `browserAvailable` 以及 `items` 数组，包含 `program, title, revision, browser, files, phone`。`hubExtAccess(program, kind, mode, revision)` 使用乐观锁并返回最新快照。浏览器模式为 control、view、off，共享文件为 view、off，手机为 confirm、off。拒绝未支持程序、旧版本和跨主机更改。
- `DeviceTools.names()` 只列出此助手可见的工具，`invoke(name, method, params, active)` 要求主机、调用、权限和参数仍有效。status、browser_view、browser_action、shared_files、android_screen 和 android_click 通过共享 MCP 服务调用。CLI 使用当轮连接。DSH 保留其受控连接。新模式不允许访问 DSH 控制接口。
- Responses 的工具命名空间通过运行时建立的映射适配其他协议，回传时按原名和作用域恢复。历史工具调用和结果保持各自的标识。连续单工具事件仅在外部助手的 Flutter 渲染层合并，保留原始历史与中断状态。

## 0.1.42 特权后端

- hubRuntime 增加 root 操作，enabled 为 true 时必须由本机用户确认。设置状态返回 canAskRoot、rootEnabled、rootStatus、rootNamespaces、rootContainer、rootNetwork。普通检测和采样不能发起或恢复授权。只返回已通过内核检查的特权选项，停止使用后立即移除。
- 运行标识 DROIDSPACES、CHROOT 不对应免 Root 的 EngineLaunchMode。新增 LinuxBackend 实现只需要提供后端标识、能力、兼容性及计划，然后在 RuntimeCoordinator 注册。对应枚举值与注册顺序见 [RootPolicy](../app/src/main/kotlin/com/tanuki/runtime/RootPolicy.kt)。
- 内部协议 DOUYA_ROOT_V1 仅在一次进程的私有通道上使用。native client 接受 capability 位图、启动、错误和退出帧。启动中的 PID 由内核 SCM_CREDENTIALS 提供，仅作统计。特权程序不解释用户脚本。客体仍以普通身份执行。

## 0.1.41 本机运行环境

- RuntimeBackend 约定 probe、install、initialize、start、stop、restart、execute、spawn、openPty、attach、healthCheck、mount、getCapabilities、getMetrics、repair、uninstall。安装进度与结果通过 RuntimeManager.state 传递。attach 返回须关闭的占用凭证，禁止换主机或切换后端时把旧进程当成新进程。GuestCommand 仅由 Kotlin 宿主创建。
- Flutter 仅能通过 hubRuntime 请求固定操作 read、sample、usage、inspect、select、start、stop、restart、projects、mount、repair、boot、background。选择和项目映射使用标识，开关为布尔值。返回状态、实测耗时、占用、权限能力或可恢复错误，无宿主 shell 入口。
- 本机终端通过工具页、标签和连接票据绑定到当前手机。先列出标签再连接，输入和尺寸变更需要当前票据。客体 PTY 仅接受约定的 open、write、resize 和关闭流程。挂起期间不会自动重放输入。切换主机后旧页面的控制请求失效。

## 0.1.40 环境、授权与更新

- RuntimeManager.initialize 只安装 Ubuntu、开发工具、Node.js 并校验 Bridge。基础健康与具体 CLI 的安装版本分开，CHOOSE_AGENT 为基础检查通过后的可选步骤。用户确认 DSH_INSTALL 才进入 installDsh。登录终端调用客体 Python PTY，逐行传 open、resize、write，输出只含 data 或 ok。
- hubLaunchOptions 必须匹配当前手机和 agentScope，只提供渠道、模型、版本和适用范围。agent 和 parallelAdd 可原子指定 profileId、revision、model、scope。启动和请求时均复核授权。引导传 finishGuide 时，宿主成功执行 agent 后收起引导，不让 Flutter 再用旧会话标识提交一次退出。
- 独立 DeepSeek 授权由 hubDeepSeek 系列方法发起，DeepSeekAccounts、DeepSeekBroker 和宿主一次性票据分别负责交互、凭据和分发。模型目录由 DeepSeek 官方接口返回，旧 DSH 账号不提取迁移。共享渠道不得隐式切换到其他付费账号。
- 前台、后台和手动检查使用同一 APK 仓库与 ApkRefresh。候选影响 appUpdateVersion 和更新入口。下载、复核及打开安装器由 ApplicationUpdateManager 单独处理。

## 0.1.39 渠道状态和发送确认

- 已打开的本机受管 CLI 固定使用建立对话时的渠道、版本和模型。修改账号、访问范围、模型或启用状态时，宿主重新检查打开的会话。界面字段 agentChannelBlocked 和 modelStatus 驱动选模提示，不提供授权。输入区暂停时不触发发送。
- 发送前按连接和轮次预检。通过后临时投影提问，保留原有草稿。CliSession 在该轮第一次成功授权时发出仅限宿主内部的 authorized 事件，事件中没有任何密钥。实际输出、正常结束或需要信任工作区也会确认提问。授权只说明允许本次访问，不能证明上游收到了请求或已扣费。
- 授权前发生检查失败、取消或连接中断时撤下临时行。只有确认提问且编辑版本一致时才清空原输入。后续输入、协作成员的私人草稿、其他会话和已确认的对话互不影响。首次授权后若渠道再被停用，保留已发生的消息。
- 新加密归档带 deliveryVersion 1。对缺少版本号的 managed 渠道，仅折叠末尾连续、没有回答、正文与非空草稿去除首尾空白后相同的提问。只剩这类记录且标题等于自动标题时恢复默认名。对这些归档或已经交给 CLI 但未确认的输入，放弃可能被写入的厂商会话标识，续聊只传限长的已确认文字。

## 0.1.38 启动与归档

- 只有本机聊天桥在本机服务处于 STARTING 时等待本轮启动。等待可取消，最长 120 秒。切换主机、启动代次变化或未成功运行不得据此启动进程。等候不持有环境锁或进程租约。启动前原有维护、恢复、空间及组件检查不变。
- sessions 对外部会话增加 hasDraft 和可空的 draftHint。仅无消息、标题仍为默认名的归档显示首行摘要，不超过 36 个 Unicode 码点。按是否归档、最近打开或关闭顺序显示，不改操作用的标识。运行中筛选包含 live、loading 或 running 的外部会话。
- CLI 文字消息的 interrupted 表示中断时已有未完成的正文，工具前的普通 partial 片段不带该标记。中断标记和 lastUsed 保存在原加密归档中，模型历史不含这两个新增字段。

## 0.1.37 运行中的 Agent

- agentInventory 只检查主机文件，agentUpdates 主动查询已安装受管 CLI 的官方发布。对话菜单带当前 program 时只查询该程序的上游，列表入口才批量联网。安装器 INVENTORY、UPDATES 均返回 START、每个枚举一次、DONE。受管程序可附三段数字的 version、targetVersion 和来源 LOCAL、ONLINE、OFFLINE。只有 ONLINE 表示已成功联网。自定义或外部命令无更新目标。
- updateAgent 限当前 agentScope、程序和已展示的两个版本。宿主只传 UPDATE、程序枚举、原版本和目标版本。目标端重新核对原版、来源和单调版本，沿用安装阶段及下载进度，失败时 updateError 不覆盖原版的 INSTALLED。聊天桥每次启动下一轮时重新解析受管程序。检查与分版本更新可同聊天共存，维护通道仍然互斥。首次安装与登录独占同名程序。
- archiveAgent 指定 target 和 connection。archiveAgents 提交全部活跃成员的 connections，批量先核对完整集合再执行。两者都保留历史。closeAgent 仅删除已归档项目。三者都要求当前主机的 agentScope、当前选中会话与目标连接代次有效。并行成员关闭时取消等待中的汇总。实际本机租约归零后重新计算应用和 DSH 安装条件。
- dshChecking、dshUpdate、updateAvailable 区分联网检查、可更新与检查失败。hubCheck、hubStop 仅在本机执行。

## 0.1.36 启动与会话切换

- 本机 DSH 在线并绑定会话时，宿主在开始读取模型前设置 checkingModel。读完前不显示旧会话的模型、供应商、阻断原因或权限。读取结束、失败或取消时只结束对应会话的等待，不能提前解锁新会话。
- 客户端等启动、历史加载、草稿绑定和模型检查完成后开放提交。检查期间允许编辑，不能由快捷键、重答或分支提前发送。检查后若 modelBlocked 仍为真，显示选模入口。独立 CLI 和远程主机不依赖本机模型检查。
- 清空输入框时用户气泡首帧即占完整高度。收到历史确认时沿用同一元素。助手内容继续单独展开。开启减少动效时直接显示最终布局。

## 0.1.35 发送前的模型状态

- 本机 DSH 的会话投影和默认模型均读取成功后，如果没有完整的供应商与模型，状态为 UNSELECTED。未选、暂停、隐藏、不可用时 `modelBlocked` 为真。初始读取期间和 SYNCING 为假，后者允许宿主在发送前重试同步。UI 依据布尔值判断，文案只作显示。
- 已连接的本机会话遇到阻断时，发送、重答、分支先打开选模页，保留草稿。选模与恢复渠道均不会自动发送。远程主机、独立 CLI 和分享不受本机状态控制。
- 实际发送时仍以宿主授权检查为准。对有效本机会话返回 `channel_unavailable` 时，宿主同时提供 `modelIssue`，页面只显示一条带操作入口的提示。未发布到历史的文字仍回到输入框。

## 0.1.33 当前渠道与离线选择

- DSH 帧的 `modelStatus` 为空时可正常显示选择。暂停、隐藏、失效或等待同步时清空 `currentModel` 和 `currentProvider`，提供简短状态。`modelIssue` 仍用于请求失败。发送前重新读取会话投影并核对授权。
- CLI 帧的 `currentChannelId` 来自当前会话实际绑定的渠道。缺省为空字符串。界面核对渠道 ID 和模型 ID 后才打勾。修改未来会话的默认选择不会改写正在运行的会话。
- `hubAccess` 持久保存范围。`hubProfiles` 公开 `awaitingDsh` 布尔值。本机每次成功核销范围后递增 `channelRevision`。已打开的账号页据此重新读列表，连接成功本身不清除标记。已关联 API Key 的本机 DSH 范围变更在 `refreshModel` 重连、`hubCatalog` 刷新或发送前重试，凭版本核销。只修改对应供应商配置，不改其他会话的选择。暂停或撤权时同步移除该 DSH 供应商的凭据。
- 本机预选记录保存渠道 ID、模型 ID 和首次接收它的会话 ID。应用成功、明确改选或删除该渠道时清除相应记录。暂时停用后重试必须匹配原渠道、模型和会话。授权检查失败时不替换为其他可用项。

## 0.1.32 共享 ChatGPT 账号

- ChatGPT 共享登录和官方 Codex 设备码分开。前者显式申请 ChatGPT 方案用量，后者仅切换该 CLI 自己的登录。授权限本机，浏览器打开系统授权标签页，OAuth 回调只绑定 127.0.0.1 的临时端口和本次请求。页面、地址、授权码和令牌不进入 Flutter、AI 工具或终端。
- 打开切换模型时，Flutter 通过 hubPlanCatalog 请求本机宿主刷新当前助手可见且已授权的 ChatGPT 账号。传 program，可选 profileId。宿主用当前助手身份校验，忽略暂停、隐藏及退出登录的渠道，返回只有展示字段的 profiles。加载期间其他渠道仍可选，旧目录不能代替本次刷新结果。
- 本机发送携带点击时的 edit 和 attachmentIds。授权检查期间若附件发生变化须重新发送，文字可以发送原快照，收到回执时只清除当前版本匹配的草稿。
- 宿主把当前账号的用量受限状态投影成 planLimited。流开始后收到官方结构化额度错误也会提示管理用量。仅保留当次进程内的状态，不记录回复内容、不切换到其他账号扣费。
- 普通问答回执仅从当前会话的 ask_user_question 工具结果或同一 callId 的已补答投影恢复。按工具序号 step 移交本次交互状态，历史只向 Flutter 增加题目与答案的展示字段，不增加提交能力。
- hubPlanState 返回本机流程阶段 stage、目标 id、提示 issue 和首次使用标记。hubPlanStart 可选已有 profileId，hubPlanCancel 只取消本次本机流程。hubPlanRefresh 和 hubPlanLogout 使用 profileId。登出尝试撤销续期授权，网络失败仍清除本机令牌并提示。保留客户端与账号的对应关系供下次登录。
- OAuth 凭据在 Android Keystore 保护的独立存储内。模型渠道只保存公开名称、可见模型 ID、默认选择、权限和可用性。模型来自当前账号的官方列表，不用 CLI 内置目录兜底。可独立暂停一条授权、限制某个助手的模型、选用不同账号。
- CLI 和本机 DSH 使用宿主内的方案请求服务。请求按固定供应商、账号、模型、来源及授权版本校验，限定官方 Responses 接口，启用流式返回且不保留服务端响应。仅将流式回复发送给本机助手，拒绝外部转发、透传自定义地址与自定义认证头。


本文件固定当前源码中的控制面、RPC 工具面与进程/挂载面契约，作为原生层、guest 客户端、Skill 文档和测试的共同依据。源码是最终事实；本文件与源码冲突时先查证并同时修正两者，不能只改客户端或只改 native。

**变更顺序：新增或修改方法、参数、错误码、大小/超时限制时，先改本文件，再改 native 服务与 guest 客户端，最后补测试并在 [TEST-REPORT](TEST-REPORT.md) 记录。不要发明协议、错误码或兼容别名。**

方法数量以源码为准（2026-11-06 核对）：

- Browser RPC：**17 个方法**，见 `app/src/main/kotlin/com/tanuki/browser/AgentBrowserController.kt`、`app/src/main/assets/browser/tanuki-browser.mjs`。
- Phone RPC：**11 个方法**，见 `app/src/main/kotlin/com/tanuki/storage/PhoneFileService.kt`、`PhoneFileAccess.kt`、`app/src/main/assets/phone/tanuki-phone.mjs`。

## 0.1.30 原生交互式提问

- 官方 DSH 的 $events 瀑布事件 'user-questions/request' 与 'approval/request' 分开处理。前者使用 eventId、agentId、request.questions 和可选 wait.callId。仅处理可完整呈现的一组问题，未识别的请求沿用 next，绝不代选或授予权限。单选补充文本替代选项，多选可附加文字。回传严格使用主机给出的 id 与选项 label。
- 当前 DSH 会话通过 tanuki/chat 的 questions 接收待答列表。每项含 key、items、sending、continued、timed、error。每题含 title、detail、header、type、intent 和 choices，选项附带 label、description、action。标识仅在当前连接和请求有效，不向 Flutter 公开 clientId。切换主机、断开连接或请求撤销后禁止旧页面答题。
- questionReply 只接受当前会话、key、decline、confirmed 和按题目原序的 answers 数组。每题为 {checked: 整数索引数组, custom: 字符串, skipped?: 布尔值}。skipped 只允许多题普通问答中的显式跳过，不能同时提交勾选或文本。必须明确提交，计划或授权类答复另需确认。拒答走 rejected，正常答复通过 $events/result 的 result.value.answers。调试日志和系统通知不包含问题正文或答案。
- 使用主机管理的前台等待时限。若主机在 session/projections 的 values.userQuestions.active 中返回 state=continued，提交前重新核对 agentId、callId 和完整题目，再调用 userQuestions/answer。其返回值为 true 才算送达。此入口只支持补答，不能假装撤销已经结束的工具调用。连接异常不重放答案。

## 0.1.30 本机启动与模型渠道

- 前台启动遵守 EarlyRuntimeStart.PREFERENCE（默认开启）。serviceStarting、serviceStopping、serviceFailed、autoStart 来自 Kotlin 快照。hubOption 设置 autoStart。只有本机已准备好、普通模式、无互斥维护和活动进程且未停止中才会尝试启动。
- 输入在等待本机引擎时仅由当前 Flutter 实例保留。服务连接后需有同一主机的会话 ID 且 draftReady 为真，才合并本次文字与原有草稿。只发 edit，不触发 send。更换主机或转入 CLI 取消交接。
- `hubGrantModel` 是手机前台本人对一个助手和一个模型的显式授权。只接受桥接调用 id、scope、program、profileId、revision、editRevision、model、previousId、previousEditRevision 和 confirmed=true。原默认缺失时最后两项版本引用都传空字符串。成功返回 null 并刷新渠道。Flutter 不传凭据、URL 或整份可见范围。
- 宿主串行校验本机、窗口、账号、模型、兼容性、授权范围和新旧版本。目标原来隐藏时仅为这个助手开放所选模型。已经可见时只允许从已授权范围内选择。合并渠道授权与新建会话默认项后一次写入，原会话及其他助手不变。取消、过期和失焦都不能借旧确认切换渠道。此调用不代替 `hubBindAgent`，也不安装、启动或测试任何助手。
- hubProfiles 返回 profiles、compatible、defaults 和 accessClients。每个渠道包含 models、默认 model、全局 enabled、可用性 available、可见助手 visible、按助手限制的 modelAccess 和默认分配 agents、choices。账号渠道只有标识、可用模型和状态等公开元数据。hubAccess 接收 profileId 和 access，后者可包含 enabled、visible、modelAccess。未设范围时开放全部模型，空列表禁止使用。
- hubCatalog 返回 models、failures 和 profiles。每个模型保留供应商名、ID、显示名和可选推理等级。hubAccountState 在登录后附加 modelCount 或 modelIssue。hubBindAgent 只改新建会话的默认选择，hubSelectCli 从当前助手另起对话。hubApplyDsh 校验可见性，只对本机执行。DSH 在发送前重读会话投影，已撤销的渠道无法用旧的选择继续提交。
- 官方 CLI 的内置桥在每个受管请求前向宿主核对渠道版本、助手、模型和权限。DSH 账号通过同 UID 的 Android 抽象套接字交换短期单次许可。豆芽的 DSH 扩展只允许该许可请求指定模型生成回复，不提供任意 RPC。MCP 扩展在普通本机服务中按需启动，工具继续经过各自的授权检查。

## 0.1.29 工作台界面与团队模式

- `tanuki/chat` 通过 `appearanceMode`、`accent`、`textPercent`、`accents`、`appearanceBusy` 与 `appearanceError` 传输宿主的显示偏好。`hubAppearance` 只接受 `mode`、`accent`、`text` 和 `reset`、`reload` 这五种操作。`reduceMotion` 体现用户选择，`effectiveReduceMotion` 同时计入系统状态。
- DSH 的 `edit` 和 `draft` 来自同一个输入快照。确认同一份文字时不改变选区或组合状态。换会话重置序号，宿主只恢复所属会话的草稿。
- `tanuki/tools` 的 `team` 先绑定 `page` 和 `session`，回传 `teamAvailable`、`teamEnabled`、`incomplete`、`members` 和 `tasks`。`teamMode` 只接受当前绑定页、会话及预期布尔值 `previous`。确认后重取 `session/projections`，检查 `kind=sequenced` 和 `values.agentTeam.enabled`。仅在没有投影错误且值仍等于 `previous` 时调用官方 `agentTeams/setEnabled`，使用 `agentId=session` 和 `enabled=!previous`。读回再展示，拒绝、过期和保存不确定时不自动重试写入，不代发任务。服务端仅允许活动的根会话修改团队模式。
- 浏览器和手机工具的 RPC 方法集不变。指定的协作操作仅供原生界面通过受限方法通道发起。

## 0.1.27 原生工作台

Android 通过 `tanuki/chat` 向 Flutter 推送增量。切换主机后重建桥，切换会话后发送完整帧。以下为当前控制面，后文的网页聊天、WebView 和页面脚本段落仅作历史记录，普通浏览器独立保留。

- 会话详情使用 `history` 的消息序号、角色、时间、用量、文本、工具列表和差异。空缺的时长、用量不补零。目标与待办为 `goal`、`goalStatus`、`goalDetail`、`tasks`，待确认以审批队列为准。侧栏列表仅含摘要。分享、重答和分支按会话 ID 与消息序号从当前投影回读，方法为 `shareReply`、`retryReply`、`forkReply`。
- `hubPermissions` 读取 `session/projections` 的 `values.permissions.currentValue` 和 `permissionPresets/catalog`。`hubSelectPermission` 核对会话、空闲状态、旧值与目录，调用 `permissionPresets/set`，请求仅有 `request.sessionId` 和 `request.preset`。完全权限要求明确二次确认。返回的 `currentValue` 一致才算完成。CLI 和 DSH Remote 不允许此快捷操作。
- `parallelAdd`、`parallel`、`parallelStop` 由当前主机的会话池处理。成员来自已连接的外部会话，启动前校验代次和空闲状态。分工或统一提问与可选的结果汇总保留独立成员状态，不自动跨主机重试。
- `voiceChannels` 只返回渠道 ID、名称、端点及免认证标识。`call` 无参数扩展时沿用当前助手，携带 `realtime` 时由宿主重新核对本机渠道与模型，凭据不返回界面。WSS 传输 24 kHz、PCM16 单声道音频，收到语音起点事件时清空待播缓冲，按已播放位置发送截断。测试边界见[测试记录](TEST-REPORT.md)。

## 1. 控制面：DSH 启动、就绪与历史 WebView

### 1.0 进程恢复屏障

产品 Application 使用 `RuntimeManager(backgroundRecovery=true)`：构造时先独占 `mutation`，在IO scope按原顺序恢复组件journal、已准备的数据恢复、安装元数据与工具状态。等待期间 `environment=CHECKING`、`operation=runtime-recovery`，没有可信百分比，也不提供取消。屏障只在释放环境锁后完成；失败保留 `REPAIR/RECOVERY_REQUIRED` 和错误，安装/启动/DSH更新不得越过。直接构造的测试fixture默认同步恢复，保持既有立即恢复语义。

环境操作、DSH版本检查/安装/备用/恢复共用 `awaitInitialized()`。提前/手动启动可等待恢复，但恢复后重新校验运行状态与停止代次；等待期间停止不会在恢复后拉起旧请求。磁盘恢复只刷新本地状态，不覆盖期间已建立的远程连接。该机制不重放模型或项目任务。

一键初始化在同一 `mutation` 内刚完成完整工具检查后，可向Node安装传入该检查结果；仅当Ubuntu标记匹配且无缺失项时复用。独立Node安装、缺标记、标记变化或失败检查仍执行原必要库/工具检查；Node候选实启、版本/引擎兼容性及提交校验保持必需。持久化工具记录不能单独作为免检凭据。

### 1.1 启动命令

DSH 只在已初始化的私有 Ubuntu 中启动。命令由 `RuntimeManager.start()` 组装，`Launcher.start()` 通过 `libsupervisor.so` 进入 PRoot，再执行官方 DSH CLI：

```text
libsupervisor.so
  libproot.so --link2symlink -0 -r <files/runtime/ubuntu>
  -b <browser-tools>:/opt/tanuki            # 实际 DSH 运行时的浏览器客户端
  -b <phone-tools>:/opt/tanuki-phone        # phoneFiles=true 时
  -b <dsh-startup-tools>:/opt/tanuki-startup # 仅启动期路径缓存，准备成功时
  ... 其他固定挂载，见第 3 节 ...
  -w /workspaces
  /usr/bin/env -i
  HOME=/home/tanuki DSH_HOME=/dsh-data ...
  /opt/node/bin/node
  --require /opt/tanuki-startup/path-cache.cjs # 仅启动期；就绪行/超时后卸载
  /opt/engines/<dsh-version>/node_modules/@deepseek-ai/dsh/lib/bin.js
  web --no-open --host 127.0.0.1 --port 0
```

关键语义：

- `--host 127.0.0.1 --port 0`：只绑定 loopback，由内核分配端口；不监听 `0.0.0.0`，不使用固定端口。
- 启动前要求环境 `EnvironmentState.READY`、无 `UpdateState.RECOVERY_REQUIRED`、工作区容量可启动；否则不启动。
- 每次运行都会启动新的 phone 文件连接代次（第 4 节），并在启动 DSH 前发布 `connection.json`。
- 失败、DSH 退出或用户停止时，先撤销 phone 写权限并关闭连接，再清理子进程和 `authenticatedUrl`/`origin`；自动重启只拉起服务，不重放任务。

#### 启动请求身份、运行中检查与旧引导入口

START/START_EARLY内部前台服务请求携带 `runtime-start-generation`，缺少标识不接纳；MainActivity与提前启动统一由RuntimeManager生成请求。恢复等待、自动重试和更新安装/恢复的异步回调保留入口期望代次，最终接纳与stop使用同一同步边界校验代次/stopping，再登记启动作业，不能在锁外检查后调用无身份start。

运行中HTTP未健康仍选HEALTH，但后端以 `service-http-check` 仅探测当时的存活child与本机endpoint，不执行pnpm准备、组件迁移、环境诊断或停止任务。探测在IO scope，开始与结果均校验实例/代次，结果发布与stop同锁，只更新当前webHealthy/连接说明，不把环境诊断改成成功。停止态HEALTH仍走原环境/可选公网诊断；原health入口的存活child保护保留。

旧OnboardingScreen的READY环境卡与DONE页均有现有onPrepare实际入口，未就绪不能空点FIRST_MESSAGE；现有model.cookieReady透传conversationReady，与HTTP及当前服务共同决定按钮是否可用。远程已连接只等待会话，不要求本机准备。宿主仍重新校验完整组件/工具与Cookie作用域；这只是PR109独立可达补口，105新引导按语义整合，不复制未提交页面实现。

#### 用户停止的成功收尾与失败

停止先递增运行代次，取消待重启/稳定计时，并等待不可取消的初始化恢复完成；确认本次进程与工具停止后，才发布 `STOPPED`。后续收尾仍核对停止代次，旧收尾不得覆盖后继运行。

成功用户停止只清停止前捕获且仍为同一事件的当前服务错误：来源为结构化 `FailureDomain.RUNTIME`（健康/后台诊断除外），同时核对 `failureRevision`、错误实例、原文、失败操作记录和操作身份。`FailedOperation.domain/operation` 由操作入口记录，默认UNKNOWN/null；未知来源不靠文案归类。明确runtime记录可证明相同原文归属，避免 `FailureCatalog.displayFailure()` 再从error重建旧卡。没有其他域的操作/问题且阶段未变化时，stage才收尾为“助手已停止”。

未确认停止以携带所属代次的RuntimeStopException跨外层传播；通用fail不能把它改归关联安装/更新操作，过期异常只入诊断，不改后继快照或当前错误镜像。结构化失败发布递增 `Snapshot.failureRevision`，保证同文案同时间的新事件也能通过StateFlow发布。停止期间的新失败、替换重试记录、新操作与新代次不被清理。安装/更新错误、健康/网络诊断、`recovery`、启动终态耗时与事件日志保留；启动终态是该次历史，不能替代当前service。

`last-error`仅为当前错误镜像，按本次已确认runtime原文匹配后清空，不删除历史或诊断。进程终止未确认时保留可停止状态并显示“停止助手未完成”；进程已停但停止状态/错误镜像保存失败时，保持STOPPED并显示新的“停止状态保存未完成”。两者的结构化runtime-stop重试走STOP，不改成启动或自动重放任务。新改动须单独验证，不能沿用旧head的Host结果。

#### 1.1.1 安全模式与失败恢复

正常运行仍使用 `web --no-open --host 127.0.0.1 --port 0` 与用户 `$HOME`/`DSH_HOME`。用户显式试用正常模式失败，或 normal 模式连续两次启动失败后，`RuntimeManager` 可进入安全模式：

```text
HOME=<files/runtime/safe-home> DSH_HOME=<files/runtime/safe-dsh>
/opt/node/bin/node /opt/engines/<dsh-version>/node_modules/@deepseek-ai/dsh/lib/bin.js
  rescue [--from-default-profile web] --no-open --host 127.0.0.1 --port 0
```

- `rescue` 使用独立的最小配置目录，不读取用户插件、用户 `cordis.patch.yml` 或用户会话；不挂载浏览器/phone 工具。项目工作区仍映射为 `/workspaces`，项目内容不改写。
- `--from-default-profile web` 只在 `safe-dsh/profiles/rescue` 不存在时使用，用于首次初始化官方 web 模板；之后直接 boot `rescue`，避免每次安全启动都替换上一次安全模式目录。
- 安全模式不删除用户数据、程序、配置、快照或项目；用户显式“尝试恢复正常模式”才切回 normal，并进入 probation。

失败类型由 `RuntimeFailurePolicy` 按证据分类：

| 类型 | 进入条件 |
|---|---|
| `LAUNCH_FAILED` | 进程未创建，或启动前的前置命令失败 |
| `STARTUP_FAILED` | 进程已创建，但官方就绪行出现前超时/出现致命错误 |
| `CRASHED_EARLY` | 官方就绪行后 2 分钟内出现致命错误 |
| `CRASHED_LATE` | 官方就绪行后运行满 2 分钟再出现致命错误 |
| `KILLED` | 无 DSH 致命错误的退出，或信号/低内存（如 137/OOM） |
| `NO_SPACE` | 输出或磁盘空间不足（ENOSPC、低磁盘检查） |

状态转换边界：

- normal 下只有连续两次 `STARTUP_FAILED`/`CRASHED_EARLY` 自动进入安全模式；`LAUNCH_FAILED`、`KILLED`、`NO_SPACE`、`CRASHED_LATE` 不累计该连续计数。
- 安全模式启动失败不再自动重启；`KILLED`/`NO_SPACE` 在 normal 下不自动重启，避免盲目循环。
- 自动重启最多 **3** 次，等待约 2s、4s、8s 指数退避（封顶 30s）；达到上限后保持失败/中断状态，由用户手动启动。
- 从安全模式显式试用 normal 时进入 `PROBATION`；试用窗口从官方就绪行开始计算 2 分钟。窗口内再次失败回到安全模式，稳定满 2 分钟后转为 normal。
- 状态写入 `state/failure-state.json`，进程重启后恢复安全模式/试用；试用运行中进程消失视为试用失败并回到安全模式。停止入口会取消待执行的自动重启。

前台通知继续由 `RuntimeService` 持有；自动重启等待期间不退出前台服务，`ServiceState`/`WebState` 的原语义不变。

失败展示同时兼容结构化错误与仅写入 `Snapshot.error` 的恢复路径，原始异常只能放入默认折叠的技术细节。用户重试组件操作时，恢复动作携带原命令及目标版本：`*_REINSTALL` 仍以 `force=true` 重装，卸载/切换不得转换为安装；组件安装命令的可选 `version` extra 指定本次选择的清单版本，执行前仍校验版本、空闲状态和既有确认。明确的当前操作优先于残留更新状态参与失败分类。

#### 1.1.1 启动期只读路径缓存

`RuntimeManager.start()` 在 `web` 启动前把 APK 资源 `dsh-startup/path-cache.cjs` 复制到应用私有目录，并以只读绑定挂到 `/opt/tanuki-startup`；只有准备和绑定都成功时才给 node 注入 `--require`。准备失败、脚本缺失或绑定异常时不注入，按原生方式启动，不阻塞 DSH。

- 缓存范围只包括 rootfs 内只读目录的绝对路径：`/opt/node`、`/opt/engines`、`/opt/pnpm`、`/opt/tanuki`、`/opt/tanuki-phone`、`/opt/tanuki-startup`。含 `.`、`..`、重复斜杠或尾部斜杠的路径直接交给原生实现，避免符号链接后的 `..` 被词法折叠后串项。
- 接管 `realpathSync`、`realpathSync.native`、`existsSync` 和这些目录内 `package.json` 的 `readFileSync`；不缓存缺失路径、非只读目录、非 `r` 标志读取或超过 256 KiB 的 package.json。
- 官方就绪行 `dsh web: http://127.0.0.1:<port>/...` 出现或默认 30 秒超时后卸载，之后全部直通 `node:fs`。`TANUKI_DSH_PATH_CACHE=0|false|off|no` 关闭；`TANUKI_DSH_PATH_CACHE_TIMEOUT_MS` 可调整超时（0 表示只靠地址行卸载，上限 180 秒）。
- 两个配置由 `DshStartupConfig` 从宿主环境读取并校验，仅在 shim 绑定成功时显式写入 guest 环境；不展开 `env -i` 白名单，不把其他宿主环境带入客体。
- 任何缓存逻辑异常都退回原生实现；不修改官方 npm 包，不改变 DSH UI/协议。该缓存只是启动加速，不是文件系统安全边界。

#### 1.1.2 首帧前提前启动

`MainActivity.onCreate()` 在 `setContent` 前调用 `RuntimeManager.requestEarlyStart()`，与首帧并行；只复用既有前台服务 `START` 链路和 `RuntimeManager.start()`，不另建进程或第二套密钥/用户数据流程。

- 仅当环境 `READY`、服务为干净的 `STOPPED`、无安装/下载等互斥操作、无存活子进程、未在停止且无 `RECOVERY_REQUIRED` 时才发起；`STARTING/RUNNING/STOPPING/FAILED/INTERRUPTED` 都不自动启动。`Snapshot.operationActive` 覆盖 STAGING/TESTING/BACKUP/SWITCHING/RESTORING 等状态；独立 `UpdateManager`/`ApplicationUpdateManager` job 通过注入的忙碌信号单独拦截。
- 仅 Launcher `ACTION_MAIN + CATEGORY_LAUNCHER` 冷启动触发；仪器测试、通知和内部显式 Component 启动不自动拉起，避免在已安装环境上干扰测试。
- 用户设置“启动应用时自动运行 DSH”默认开启，可在设置中关闭。每个应用进程最多自动发起一次；Activity 重建不会重复拉起。
- 前台服务收到独立的 `START_EARLY` 动作后会再次校验条件；条件已变化则静默返回，不把状态误置为 `FAILED`。自动发起失败时仍可手动启动。

### 1.2 官方就绪日志与精确 origin

原生只从 DSH 输出流中采信官方就绪行：

```text
dsh web: http://127.0.0.1:<port>/...
```

`RuntimeManager.captureUrl()` 的接受条件：

- 行必须包含字面量 `dsh web:`。
- 从行中提取 `http://127\.0\.0\.1:\d+/[^\s\u001B]*`。
- URI 的 host 必须是 `127.0.0.1`，端口在 `1..65535`，不能有 userInfo，query 不能为空。
- 只有满足条件才设置 `origin = "http://127.0.0.1:<port>"` 和 `authenticatedUrl = <原始带 token URL>`。

就绪等待上限为 **180 秒**，期间要求 DSH 进程存活；超时或提前退出都判失败。启动 token 只保留在进程内存，不写入日志、state 或元数据；日志过滤器会脱敏 `token`/`auth`/`key`/`code`、`Bearer`、`Set-Cookie` 等模式。

### 1.3 启动 token → 签名 Cookie

1. `authenticatedUrl` 含官方一次性启动 token。
2. 管理 WebView 加载该 URL；官方服务完成校验后设置签名 Cookie，并由官方重定向清理地址中的 token。
3. 页面主框架完成或收到 401/403 时，原生用 WebView 当前 Cookie 对 `origin/` 做校验请求：
   - `GET <origin>/`，带 `Cookie`，禁止跟随重定向，连接/读取超时各 5 秒。
   - **HTTP 200 → `WebState.CONNECTED`**。
   - 401/403 → `WebState.AUTH_EXPIRED`，每个启动 URL 最多自动重试一次。
   - 其他/异常 → `WebState.DISCONNECTED`。
4. Cookie 只由 WebView 与官方服务持有；原生不复制 Cookie 给独立浏览器，不把启动 token 暴露给 AI 工具。

管理 WebView 只允许当前精确 origin：`OriginPolicy.sameOrigin()` 要求 `http`、host `127.0.0.1`、端口相同、无 userInfo、`rawAuthority` 完全一致。管理页之外的资源请求返回 403；第三方 Cookie 关闭；TLS 错误直接取消；不启用 `file://` 或 JavaScript Bridge。

### 1.4 HTTP 健康检查

启动完成前的存活检查 `RuntimeManager.httpReady()`：

```text
GET <origin>/
连接超时 2s，读取超时 2s，不跟随重定向
HTTP 200..399 或 401 → 存活
```

注意区分两个阈值：

- **存活检查**允许 2xx/3xx/401（401 说明服务在运行但未认证）。
- **Cookie 认证检查**要求精确 **200**，401/403 视为认证失效。

启动成功后写 `.web-verified` 标记，状态置 `ServiceState.RUNNING`、`webHealthy=true`，并每 10 秒复查一次；复查失败只把 `webHealthy=false`、`web=DISCONNECTED`，不等同于 DSH 进程退出。DSH 真正退出时状态进入 `STOPPED` 或 `INTERRUPTED`，并关闭 phone 连接。

#### 本地环境检查与公网诊断

`RuntimeManager.diagnostics(checkNetwork=false)` 的返回值只表示私有 Ubuntu 内 Node/npm/pnpm、基础工具、进程/文件及沙箱能力检查。初始化默认不请求公网；手动 `healthCheck()` 额外请求官方 npm HTTPS HEAD（curl 最长30秒，外层命令40秒）。公网结果通过 `Snapshot.networkDiagnostic` 独立记录 `UNCHECKED/CHECKING/REACHABLE/FAILED`，失败保留脱敏原因并写事件；不能把本地已通过误报为环境损坏，也不能把未执行的公网检查标记通过。用户/父任务取消原样传播，不当成网络失败。

#### 启动阶段观测

`Snapshot.startup` 可空；每次实际接纳的启动都有独立 `attemptId`，记录 `StartupStage`、单调的操作与阶段起始时间、结束时间以及已完成阶段耗时。准备 pnpm、工作区、Node兼容性、启动工具、创建进程、等待官方行、发布端点与本地HTTP检查分别上报；成功/失败/取消会冻结计时。该观测不包含 URL、端口、token、Cookie、用户配置或输出内容，不代表百分比。180秒就绪等待仍从进程创建后开始；日志采集异常或结束必须立即退出等待，不继续空等期限。进程登记、就绪行发布、HTTP复查、稳定性计时器与退出处理均复核child身份和启动代次；停止失效后，旧回调不得发布端点/健康/失败或取消新运行的计时器。异常清理仅停止本次创建的child，不按全局引用误停后继进程。

引导准备按钮在点击时按当前完整组件、工具标记、环境元数据和运行状态选择初始化/补工具/检查/启动，已有完整环境不重新初始化。页面重建不触发这些动作；跳转聊天前再次校验本地运行+HTTP健康，或已连接且Cookie作用域就绪的远程环境。远程入口不要求本地组件。初始化沿用完整元数据选定的已安装非默认DSH及其已校验锁；所选非默认程序缺失时先拒绝并指引修复该版本，不回落默认程序或猜测官方SRI。损坏元数据仍拒绝，恢复确认仍生效。

### 1.5 远程主机、SSH 通道与 DSH Remote

SSH 直连和下节的自建中继共享同一套指纹、认证和模式选择。DSH Remote 原生配对入口独立，见[远程连接](REMOTE-CONNECT.md)。

| 项目 | 契约 |
|---|---|
| 配置 | `host`（IPv4/IPv6/域名）、`sshPort` 1..65535、`user`、密码或 OpenSSH/PEM 私钥（可带口令）、`remoteDshPort` 1..65535、可选 token |
| SSH 实现 | `com.github.mwiede:jsch:2.28.8`，使用公钥/密码认证、`direct-tcpip` 本地转发及限定的 `exec` 通道；本切片支持 RSA/ECDSA，Ed25519 需后续引入 BouncyCastle |
| 模式 | 旧配置默认为已有 DSH。`managed=true` 和 `sshOnly=true` 互斥，均不接收已有实例 token。托管模式固定命令经 stdin 载入 `assets/remote/managed-dsh.cjs`，回包为 `READY <32 位小写十六进制代次> <port> <token>` 或固定错误码。停止仅接受匹配的代次 |
| 仅 SSH | `RemotePhase.SSH_ONLY` 跳过端口转发和 HTTP 探测。此时 `sshConnected=true`，`connected=false`，`localPort`、`origin` 与 `authenticatedUrl` 为 null。断开后恢复本地端点 |
| 外部 Agent | SSH 每次分配独立 agentConnectionId，经 openAgentSetup 校验连接，程序和脚本由宿主内置，账号和密钥不通过远程通道传递。 |
| DSH Remote | 原生扫描或选图，独立活动与凭据库。先核对服务、主机身份和配对码，WSS 中继中的 Noise IK 通道完成握手后，使用 `harness.transport.describe` 协商 v1 或 v3。仅按允许列表转发 `harness.remote.call` 和事件，不创建本地 DSH 监听端口 |
| SSH 自动安装 | `installLatest=true` 只可与 `managed=true` 组合。测试连接仅预检，真实连接时从 npm 解析 `latest` 并校验，自有进程按代次复用和停止 |
| 监听 | 本地转发绑定 `127.0.0.1` 的系统分配端口；不绑定 `0.0.0.0`，不开放局域网 |
| 主机密钥 | 首次连接先读取主机公钥并展示 `SHA256:` 指纹，用户确认后才发送认证信息；之后按 `host:sshPort` 比对，不一致返回 `CHANGED` 并拒绝连接 |
| origin | 远程模式 origin 固定为 `http://127.0.0.1:<本地转发端口>`；管理 WebView、`OriginPolicy`、Cookie 校验和 Blob 导出继续只认这个精确 origin |
| 启动 URL | 有 token 时为 `http://127.0.0.1:<本地转发端口>/?token=<urlencode>`；token 只保存在内存/加密存储，只随隧道内请求发送，不写日志、不导出 |
| 就绪探测 | 隧道建立后 `GET http://127.0.0.1:<本地转发端口>/`，2xx/3xx/401 视为远程 DSH 可达；失败关闭隧道并回退本地 |
| 切换 | `RemoteHostMachine` 同时保存本地与远程端点，远程优先；远程断开/失败自动恢复本地端点，本地 DSH 停止不清除仍存活的远程端点 |
| Cookie 隔离 | 本地与每台远程 DSH 使用独立逻辑 Cookie 集合；切换前清空 CookieManager 并恢复目标集合，失败时页面不可用；Cookie 端口不参与作用域 |
| 连接向导 | 六步固定顺序 `METHOD → HOST_ACCOUNT → AUTHENTICATION → FINGERPRINT → TEST → DONE`；不可跳步，`FINGERPRINT` 只有在首次连接/信任缺失时出现，未勾选“已核对 SHA256”不能继续 |
| 测试接纳 | `RemoteHostController.test` 与 UI `testRemoteHost` 返回是否接收本次测试，非测试成功与否；已有尝试忙碌或等待指纹确认时返回 false 且不替换本次配置。新增入口/异步扫码返回/确认/重试均检查忙碌；向导只消费自己已接纳配置对应的阶段、指纹与结果，拒绝接纳时退出等待并允许稍后重试 |
| 阶段进度 | `TCP → SSH_HANDSHAKE → AUTHENTICATION → PORT_FORWARD → DSH_PROBE → COMPLETE`；只前进不后退；控制器通过可选 `StagedSshTransport` 报告，未实现阶段回调的测试假传输退化为粗粒度 |
| 错误契约 | `RemoteFailureInfo(stage, kind, reason, suggestion, retryable)`；中文原因 + 下一步建议；主机密钥变化 `retryable=false`；错误文案只使用固定中文或领域异常，不回显密码/私钥/token |
| 命名连接 | 最多 50 条，名称 1-64 字符；非敏感字段与应用私有配置分离，密码/私钥/口令/token 只经 Android Keystore AES-256-GCM 保存；删除一条不影响其他连接；同一时间仍只允许一个活动远程连接 |
| 活动副本归属 | 成功连接时在活动配置存储写入稳定的 `sourceProfileId`；公开“连接当前配置”/失败重试在配置匹配时恢复来源，新手工配置不继承旧来源；删除命名连接按来源 ID 清理对应活动副本（编辑目标后仍正确），同服务的其他 profile 不被误删；已建立隧道保持到用户断开 |
| 失败 | 认证、超时、主机密钥变化、端口不可达都返回中文阶段化错误并关闭隧道；不自动重试、不静默降级为明文 |
| 未实现 | DSH Remote WebRTC、多台 SSH 主机同时连接、Ed25519 私钥及主机密钥 |

### 1.6 无公网 IP 中继配对（反向注册切片）

当手机和远程主机都没有公网 IP 时，主机端 agent 主动向 TLS 中继注册房间，手机用一次性配对链接加入；中继只转发 SSH 密文字节，SSH 仍由手机 JSch 与远程 sshd 端到端协商。方案与资源边界见 [无公网 IP 远程连接](REMOTE-CONNECT.md)。

| 项目 | 契约 |
|---|---|
| 配对链接 | `tanuki-relay://v1?relay=<host:port>&room=<16B base64url>&token=<32B base64url>&host=<16B hex>&pin=sha256-<32B base64url>`；`pin` 可省略但仅当系统 CA + 主机名校验可用；自签名中继必须提供。手机进入链接步骤时自动读取剪贴板并解析该前缀的文本，失败或非该前缀时保留手动粘贴；自动填入与手动编辑都只影响本地草稿，不改变链接格式；即使剪贴板有该前缀但内容无效，也不得覆盖已扫码或手动编辑的链接、核对码与字段校验状态 |
| 6 位配对码 | `code = SHA-256(规范配对链接) 前 8 字节大端无符号整数 mod 1,000,000`，零填充 6 位；主机端显示/打印，手机端解析链接后自动计算并展示“电脑上应显示 XXXXXX”，不要求手输；可选手动校对的码与自动值不一致时提示并以链接值为准；它是人工核对码，不是新的传输秘密，单独输入不能恢复 relay/room/token |
| 传输 | TLS 1.2/1.3；有 pin 时只信任该证书 DER 的 SHA-256 并检查有效期；无 pin 时使用系统 CA + 主机名；不存在忽略证书/明文回退开关 |
| 帧 | `4 字节大端总长 | 1 字节类型 | 4 字节流号 | 负载`；总长 ≤64 KiB，控制帧负载 ≤1 KiB |
| 类型 | `CONTROL=1`、`OPEN=2`、`OPEN_OK=3`、`DATA=4`、`CLOSE=5`、`PING=6`、`PONG=7`、`ERROR=8` |
| 主机握手 | `HELLO 1 host <room> <hostId> <token> <hostNonce>` → `CHALLENGE <serverNonce>` → `AUTH <hostProof>` → `REGISTERED <expiresAt>` |
| 客户端握手 | `HELLO 1 client <room> - <clientNonce>` → `CHALLENGE` → `AUTH <clientProof>` → `QUEUED` → `OPEN(stream)` → `OPEN_OK(stream)` |
| 证明 | `hostProof=HMAC-SHA256(token,"tanuki-relay-v1|host|room|hostId|hostNonce|serverNonce")`；`clientProof=HMAC-SHA256(token,"tanuki-relay-v1|client|room|clientNonce|serverNonce")`；无 padding base64url，常量时间比较 |
| 数据 | `OPEN_OK` 后同一 TLS 流只承载 `DATA/CLOSE/PING/PONG/ERROR`；`DATA` 就是 SSH 密文，中继不解析 |
| 错误码 | `room_not_found`、`bad_token`、`room_busy`、`host_offline`、`host_timeout`、`expired`、`too_large`、`protocol`、`internal`；客户端映射中文，不回显原始载荷 |
| 身份与 Cookie | SSH 主机密钥仍按 `SHA256:` 首次确认/后续比对；中继模式 known_hosts 键为 `relay:<hostId>`；Cookie 作用域为 `relay:<hostId>:<user>:<remoteDshPort>`，room 不参与，同一服务换房间复用 Cookie，不同用户/DSH 端口必须隔离 |
| origin | 中继模式仍只暴露 `http://127.0.0.1:<本地转发端口>`；`OriginPolicy`、TLS/明文策略、Cookie 校验和 Blob 导出边界不变 |
| 重连 | `relayRetry` 在握手层只对网络/房间忙/主机离线按指数退避，最多 4 次尝试（首次 + 至多 3 次退避，可取消）；认证/钉扎/协议错误立即失败；已建立 SSH 会话不透明迁移，隧道断开回退本地 |
| 关闭与背压 | 关闭桥接/会话直接关闭底层 socket 解除可能阻塞的 TLS 写，不等待 `writerLock`，也不在关闭路径同步写 CLOSE；参考中继的 `Peer.send` 使用有界阻塞写把背压传回上游，不使用满队列即断开的丢弃策略 |
| 资源 | 中继需一个双方可达的 TLS 端口；无公网服务器时降级为局域网直连、全局 IPv6、用户已有 SSH 跳板/组网；双方均在 CGNAT 且无任何会合/中继时无法保证跨网直连 |
| 实现边界 | 参考中继/主机端见 `scripts/remote-relay/`；中继是字节转发，不是 SSH 代理，也不是恶意远程主机沙箱；参考实现未做高可用/限流/审计 |

### 1.7 局域网自动发现（mDNS）

主机端 agent 在启动中继注册的同时广播局域网服务，让手机在同一网络里直接看到电脑；发现只负责展示和选路，不是认证。

| 项目 | 契约 |
|---|---|
| 服务类型 | `_tanuki-remote._tcp.local`；实例名 `<显示名>._tanuki-remote._tcp.local`，显示名 UTF-8、≤63 字节 |
| SRV | 端口为 SSH 端口；target 为 `<主机标签>.local`，标签优先取 hostname 的 ASCII 首段，非 ASCII 时回退 `tanuki-<hostId 前 8 位>` |
| TXT | `name=<显示名>`、`ssh=<1..65535>`、`dsh=<1..65535>`、`host=<32 位小写 hex hostId>`、`ver=1`、`fp=<sha256(hostId) 前 16 位小写 hex>`；UTF-8；**不得包含 token、room 或 SSH 凭据** |
| A | 主机当前局域网 IPv4（可多条，过滤回环/链路本地） |
| 广播实现 | 优先 `avahi-publish-service --no-reverse <name> _tanuki-remote._tcp <sshPort> <txt...>`，其次 `dns-sd -R <name> _tanuki-remote._tcp local <sshPort> <txt...>`；都不可用或启动失败时用标准库 UDP 5353 最小应答，只答本服务的 PTR/SRV/TXT/A |
| 开关与失败 | `--no-mdns` 关闭；广播失败只记录日志，不阻塞、不影响中继注册；端口冲突或不需要发现时关闭 |
| 信任边界 | 同网段可伪造发现信息；手机仍必须使用配对链接 token（或用户主动配置）并完成 SSH 主机密钥确认；`fp` 只用于界面显示/人工对照，不是认证凭据 |
| 网络前提 | UDP 5353、组播 `224.0.0.251`；同一 Wi-Fi/热点，且路由器未启用 AP/客户端隔离或 mDNS 屏蔽 |

手机端消费约定：使用系统 `NsdManager` 发现 `_tanuki-remote._tcp` 并串行解析服务；只读取六个契约字段，拒绝非法 UTF-8、超长 TXT、非法端口/标识/摘要和不支持的协议版本。以 `host` 去重，在线优先、名称与主机标识稳定排序；列表最多 64 台。页面在前台可见时每 5 秒重扫，离开或进入后台停止发现、释放多播锁，迟到解析不能写入新一轮页面。最近 15 秒内解析成功标为在线，服务丢失立即标离线，30 秒未再出现清理。

Android 13+ 首次申请 `NEARBY_WIFI_DEVICES`（`neverForLocation`），请求前持久记录已询问；拒绝后不自动再申请，扫码/粘贴与已保存连接继续可用。系统设置主动授权后回到页面恢复发现。点选只预填局域网地址和端口，经用户确认后进入既有向导；`fp` 不作为 SSH 指纹或 known_hosts 信任值。现有广播没有平台、操作系统或 DSH 版本，列表明确显示“平台未提供 · 协议 v1”，不从名称猜测。

### 1.8 `WebState` 语义

`WebState` 描述管理网页连接，不表示 DSH 进程或环境状态。定义见 `runtime/State.kt`，中文标签见 `ui/Labels.kt`。

| 值 | 标签 | 语义与进入条件 |
|---|---|---|
| `DISCONNECTED` | 未连接 | 尚未启动、地址未就绪、主框架加载失败、健康检查失败或服务停止 |
| `CONNECTING` | 连接中 | 当前 origin 的主框架开始加载 |
| `AUTHENTICATING` | 认证中 | 页面完成或收到 401/403，正在用 Cookie 校验；自动重试期间也保持此状态 |
| `CONNECTED` | 认证已连接 | 带 Cookie 的 `GET /` 精确返回 200 |
| `AUTH_EXPIRED` | 认证失效 | 带 Cookie 的 `GET /` 返回 401/403；只对同一启动 URL 重试一次 |
| `INCOMPATIBLE` | WebView 需要更新 | WebView 能力探测失败或超时，缺少所需 CSS/JS 能力 |
| `RENDER_ERROR` | 渲染进程异常 | WebView 渲染进程退出或加载抛错；DSH 进程状态另行显示 |

`ServiceState`、`EnvironmentState`、`HealthState` 与 `WebState` 相互独立；不能把网页未连接写成 DSH 未运行，也不能把 401 写成进程失败。

### 1.9 DSH 页面事件旁路（聊天通知）

不新增 RPC。聊天通知只旁路 DSH 官方 `/api/remote.mux` WebSocket 的 `$events` 转发流，事件白名单来自官方 `dsh-api-remotes`：

- `api-session/status(sessionId, running)`：观察到 `true → false` 才算一次“回合完成”；首次/重复 `false` 不提醒。
- `api-session/error(sessionId, message)`：只取会话 id，通知不显示 `message`。
- `approval/request` / `user-questions/request`：取官方 `eventId`、`agentId`（即会话 id）；不读取 `request` 内的工具名、问题或参数。

实现边界：

- 注入：`WebViewCompat.addDocumentStartJavaScript` + `addWebMessageListener`，只允许当前精确 `origin` 和主框架；脚本包装 `WebSocket.prototype.addEventListener` 旁路现有 `$events` 消息，不替换 WebSocket 构造器、不读取 Cookie/token、不向页面暴露原生方法。
- 原生消息只含 `kind`、`sessionId`、`running`、`eventId`、`pageId`、`seq`、`visibleSession`；单条上限 4096 字节，所有 id 只允许可打印 ASCII 且 ≤128 字符。
- 去重键：`DSH 版本 + sessionId + 事件类型 + eventId`。`approval/question` 使用官方 `eventId`；`status/error` 没有官方事件 id，使用页面 `pageId + seq`，回合完成另由原生 `ChatTurnState` 保证同一回合只提醒一次。
- 抑制：Activity 在前台、DSH 标签可见，且页面 `[data-conversation-session]` 等于事件会话时，不投递通知；退到后台、切到其他标签或打开其他会话后恢复。
- 点击：通知携带会话 id；`MainActivity` 切到 DSH 页后调用 `window.__tanukiOpenSession(id)`。脚本先展开收起的侧栏（按官方展开按钮的 `aria-label`，内部 `_toggle` 仅作兜底），再清除非空搜索过滤（官方“清除搜索”按钮优先，搜索输入框原生 setter + `input` 事件兜底），展开折叠的工作区分组，点击 `[data-row-key="session:<id>"]`；只有下一次调用确认 `[data-conversation-session]` 等于目标才返回成功。`MainActivity` 最多重试 15 次，失败时 Toast 并停留在 DSH 页，不谎报成功。归档或搜索过滤导致目标行始终不存在时也无法定位。
- 通知身份与正文：通知使用会话 tag + 固定通知 id，跨进程更新同一会话而不覆盖其他会话；PendingIntent 的 action/data 绑定会话。每个通过策略去重的新事件都再次提醒，摘要静默。正文仅使用 `ChatNotificationCopy` 的四类固定最小文案；应用内总开关、系统权限/渠道设置可关闭或调整。
- 限制：需要 WebView 支持 `DOCUMENT_START_SCRIPT`/`WEB_MESSAGE_LISTENER`（当前最低 WebView 123 覆盖）；DSH 升级若调整转发事件表或侧栏 `data-*` 属性，必须先更新本节和回归；页面在回合已运行时才加载，靠会话行 `[data-state="ongoing"]` 补种一次 running；错误以官方 `api-session/error` 为准，若某类失败只写入 `turn/end` 而不触发该事件，只能按回合完成提示；WebView 后台节流和 ROM 后台限制可能延迟事件。

### 1.10 原生界面的官方 DSH 接口

设置 `ui/dsh-ui` 为 `native` 时，原生页通过官方 Typert Remote 读写会话、发送消息并处理审批，不另造聊天协议：

- 认证：同一启动 token 调 `GET /connect?token=...&interactions=...`，只取签名 API Cookie；不跟随 302。聊天/实时/输入共用 `interactions=answer` Peer；审批切片另用独立 `interactions=answer` Peer（`$events`/`$events/result` 要求），两者不共享 Cookie 内存对象。只读列表可显式用 `none`。
- 一元调用：`POST /api/<method>`，信封 `{"type":"client-request","rpcId":...,"method":...,"payload":{"args":...}}`；使用 `session/list`、`session/projections`、`session/page`、`session/prompt`（`mode=queue`）、`session/cancel`、`$events/result`，以及输入组件的 `commands/list`、`fileUploads/*`、`fileReferences/list`、`sessionReferenceResolver/*`。
- 历史分页：`session/page` 的 `throughSeq` 是事件上界。首屏用 `session/projections` 的 `asOfSeq` 作 `throughSeq`、`maxMessages=120`；原生列表滚到顶部时用当前窗口最早行的 `seq - 1` 作下一次 `throughSeq`、`maxMessages=50` 向前读取一页，`hasMore` 由官方返回，客户端不猜测。消息按官方 `seq` 去重并排序；`session/follow` 快照只对账自己的 seq 区间，不删除已加载的更早分页或更新的实时行；内存窗口超过 500 条消息或 200 张工具卡时只释放视口上方的行，再向上翻页时重新读取；工具合并阶段不按“最新 N 张”截断，否则向前分页返回的更早工具会被静默丢弃。
- 目标/待办投影：原生页只从真实 `session/page` 记录与 `session/follow` 事件读取 `goal/update`、`goal`、`goals/update`、`session/goal` 与 `todo/update`、`todos/update`，以及 `todo_write`/`write_todo`/`todowrite`/`update_todos` 工具调用参数。目标取 `summary/title/text/description` 与 `status/state`，待办取 `todos/items/tasks/steps` 数组。字段缺失、解析失败或未知目标状态保持已知内容（初始隐藏）；`completed/cleared` 目标（可无摘要）与显式空待办数组保留为清除投影并隐藏旧条。目标、待办分别记录最后应用的 seq，HTTP 页、follow 快照和增量只接受更大序号；清除后仍保留序号，防止旧页复活旧条，切换会话时重置。投影只保留 seq、单行摘要、状态码与短说明，不保留原始事件、参数或凭据；真实字段仍以设备返回为准。
- 实时流：`/api/remote.mux` WebSocket 逻辑流 `open/item/end/cancel`；聊天打开 `$events`（`{args:{}}`）与 `session/follow`（`request.address.kind=session`、`assistantStream=true`、`maxMessages=120`）。`session/follow` 的 `snapshot` 提供历史窗口、工具事件与 assistant 基线，`event` 提供增量消息/工具，`assistant-stream` 只聚合 `text-delta`，落盘消息替换临时流式气泡。
- 工具时间线：`session/page`/follow 的 `tool/call` 与 `tool/result` 由 `DshToolTimeline.parse` 合成；`meta.diffs[]` 读取 `FileDiff`；没有结果明确显示“进行中”，不伪造成功。实时工具事件通过 `DshLiveEvent.Timeline` 按 callId 合并。工具卡展示运行/成功/失败、真实起止耗时（`startedAt`/`finishedAt`/`durationMs`）、命令/cwd、文件变更、增删行配色 diff、折叠输出与复制；耗时未知时明确显示未知。实时 follow 分批事件须用 `DshToolMerge.merge` 合并，保留调用起点并补结束时间。
- 计划：`DshPlanParser.extract(records)` 从计划事件或计划工具调用合成 `DshPlan`，返回 `planCallIds`；接线方必须用该集合把计划调用从普通工具卡中剔除，并使用 `DshPlanCard` 展示步骤进度/审阅状态。计划不得作为普通消息正文渲染；展示只保留前 20 步，但进度统计使用完整步骤，超长/损坏时显示“进度未知”，不能误报完成；计划审阅回答的真实事件字段仍由集成方按官方协议接线，本切片不新增 RPC。
- 审批：`$events` 的 `waterfall(approval/request, eventId, agentId, request)`、`cancel(eventId)`、`error(code)`；唯一展示/回答入口为 `DshApprovalController`/`DshApprovalPanel` 所属审批 Peer，使用 `allowed-once|rejected`。聊天 Peer 继续收状态通知，收到 waterfall 则用该连接固定的 Cookie/clientId 回 `next`；HTTP/业务失败或缺少 ready 时关闭聊天 mux、清 Cookie 并显示转交失败提示，让 Host 释放该回答者。转交不在 401 后换 Peer 重试，协程取消同时中止 HTTP 并传播。审批 Peer 的非审批 waterfall 同样回 `next`。参数按 `request.sessionId + callId` 查询，不使用当前选中会话旧快照；未知工具只能拒绝；`记住本次运行` 仅内存、按会话+工具+风险复用，不写配置。原生入口为输入框上方“⚑ 待审批 N 项”窄条，点击进入底部抽屉逐条处理；卡片另显示请求来源、风险等级、参数摘要与完整参数折叠；批量请求逐条编号，高风险允许需二次确认；不提供一键全允许；记忆可逐条撤销或全部清除，撤销立即影响后续自动回答。断线/失败保留待审批项并显示可重试的中文原因；origin 变化使旧审批无法回答时用 notice 明确告知失效数量，不静默丢弃。
- 输入/附件：复用 `DshComposerBar`/`DshComposerController`；发送前捕获 `sessionId+generation` 的 `DshComposerSessionToken`，附件读取/粘贴/拖入结果返回时校验 token，切换会话后旧结果丢弃；发送成功只清理已提交快照，保留等待期间新编辑；批量读取按剩余数量/累计字节预算限流。
- 共享 transport：`DshTransport` 冻结 `connection: StateFlow<DshConnectionState>`、`suspend call(method,args): Any?`、`live(sessionId): Flow<DshLiveEvent>`、`reset()`；`DshNativeComposerRemote` 只转发 call/reset。聊天、输入、会话管理共用同一连接/认证，不各自建 HTTP/WS。
- 安全：token/Cookie 只在内存与精确 loopback origin 使用，不写日志/状态，不交给网页脚本；WebSocket 校验 `Sec-WebSocket-Accept`、客户端帧掩码、拒绝服务端掩码、单帧上限 1 MiB；WebView 同源与 Cookie 策略不变。
- **临时实现**：`DshWebSocketClient.kt` 是审批切片保留的最小 RFC6455 客户端，`DshApprovalController` 只依赖 `DshApprovalTransport`；后续可替换为 42 的 `DshWebSocket.kt`/transport，不需要改审批 UI。不要再扩展它。
- 旧 Compose 展示协议使用 DshQuestionParser 与 DshQuestionCard。当前原生工作台由 DshUserQuestions、DshQuestionInbox 与 Flutter 提问组件负责解析、渲染和回答，见上文 0.1.30 的接口。
- 旧实现的待办只适用于当时的 Compose 原型。当前能力与回归清单见 WORKBENCH 和 TEST-REPORT。

#### 用户提问官方生产证据（0.2.1-rc.5，历史实现依据）

当时的上游协议记录如下。0.1.30 的验证使用 0.3.0-rc.4。

- 官方 [问题与答案类型](https://unpkg.com/@deepseek-ai/dsh-user-questions@0.2.1-rc.5/lib/types/types.d.ts) 声明 `questions[]` 的 `id/question/detail?/header?/options?/multiSelect?/intent?`；选项只有 `label/description?`，答案是 `{answers:[{id,selected:[选项标签],custom?}]}`，不能把客户端合成选项 id 当成标签发送。每题一项，包括 `selected:[]` 的跳过项。
- 官方 [服务说明](https://unpkg.com/@deepseek-ai/dsh-user-questions@0.2.1-rc.5/README.md) 与 [生产实现](https://unpkg.com/@deepseek-ai/dsh-user-questions@0.2.1-rc.5/lib/index.js) 区分 `open` 和 `continued`：open 通过当前 waterfall 回答，沿用当前 Peer 的 `$events/result` 并以 `outcome.kind=result,value=<答案批次>` 回传；只有 continued 使用 `userQuestions/answer`，不得混用。单选 `custom` 覆盖选择，多选可同时带选择和补充文本。
- 官方 [生成的 Remote 声明](https://unpkg.com/@deepseek-ai/dsh-user-questions@0.2.1-rc.5/lib/typert.remote-client.d.ts) 固定 `userQuestions/answer` args 为 `{agentId,callId,answer}`，返回 boolean；true 表示回答已排入接纳队列，不能宣称原工具调用已恢复或完成。`BAD_ANSWER` 表示答案未逐一对应所有题目，`REPLY_QUEUED` 表示该题已有待接纳回答。
- `wait.timed=true` 的 open 请求需通过 `userQuestions/attachWait` 业务流（args `{agentId,callId}`）取得 Host `remainingMs`，不能本地猜倒计时。流关闭释放 claim，超时可转 continued；收起面板不发送取消或伪造答案。持久问题来自官方 `userQuestions.active/settled` projection，草稿不属于 Host 问题持久化。
- 官方网关[客户端事件实现](https://unpkg.com/@deepseek-ai/dsh-api-gateway@0.2.1-rc.5/lib/types/client/remote-events.js) 确认拒绝使用 `{kind:"rejected",error:<投影后的错误>}`，不是审批的 `value:"rejected"`。timed 本地等待结束时回传 `UserQuestionError/ASK_TIMED_OUT`，由服务端映射为 pending；ready/clientId 必须属于仍有效的同一回答 Peer，断线退休后不得复用旧回答身份。
- 生产界面从完整问题保存选项与意图。旧展示解析不参与回传，断线、切换和撤回后不再沿用事件 ID。

#### 1.9.1 原生输入与附件组件

输入/附件组件只调用官方已声明的 Typert Remote 方法，不新增端点、不改官方 npm 包；页面接线由 android_agent-42 负责，本组件 PR 不包含 `DshNativePage`/`MainActivity`：

| 方法 | args 形状 | 用途 |
|---|---|---|
| `session/prompt` | `{"request":{"requestId","sessionId","mode":"queue/steer","content":[text/image/file],"clientTimeZone"?}}` | 发送普通提示词；图片为 `{type:"image",mediaType,data(base64),name?}`，文件为 `{type:"file",receiptId}` |
| `session/cancel` | `{"request":{"sessionId"}}` | 停止当前活动回合；成功返回 `accepted=true`，输入栏据此显示“已停止”，失败显示“停止失败”并保留运行状态 |
| `fileUploads/upload` | `{"agentId":sessionId,"request":{"data":base64,"name"?}}` | 普通文件先上传，返回 `receiptId` 与 `file{attachmentId,name,bytes}`；图片随 prompt 发送 |
| `commands/list` | `{"agentId":sessionId}` | 读取斜杠命令、描述、输入提示与 `input.attachments` |
| `commands/execute` | `{"agentId":sessionId,"line":"/name ...","submittedAttachments":[image/file]}` | 执行已识别斜杠命令；附件是否允许由 `commands/list` 声明 |
| `fileReferences/list` | `{"agentId":sessionId,"query"}` | `@` 文件/目录补全；文件插入 `@path`，含空白用 `@"path"`，目录保留 `@"path/` |
| `sessionReferenceResolver/candidates` | `{"agentId":sessionId,"query"}` | `@` 会话补全；插入官方 `mention`（`@[label](dsh-session:...)`） |

组件边界：

- 图片只接受 PNG/JPEG/WebP/GIF，按实际字节嗅探；宽高、像素、单张字节与每条消息图片数优先采用 `session/projections` 的 `values.imageLimits`。
- 客户端内存硬上限：单张图片 20 MiB、图片总量 30 MiB、单文件 20 MiB、每条消息最多 5 个文件/10 个附件、附件总量 50 MiB；服务端更小限制仍单独生效。
- 草稿按会话保存在应用私有 `dsh-composer` 偏好中，只保存文本；附件不跨会话保留。异步选择器/剪贴板/拖入结果用 `DshComposerSessionToken(sessionId, generation)` 拒绝已切换会话。
- 批量读取在分配字节前执行 `DshAttachmentReadBudget` 的数量/总量/单文件预算；总附件名额与图片/文件类型名额分开，图片只扣总名额与共享字节，不占文件名额。拖入开始用 `mimeTypes()` 判定，`onDrop` 领取并在异步读取结束释放 `requestDragAndDropPermissions`；批次被预算阻断时返回中文提示，不静默丢弃。选择器结果缺少发起 token（含 Activity/进程恢复）直接丢弃并提示。
- 发送成功只移除本次实际提交的文本/附件（发送时快照比对），发送期间的新编辑保留；失败保留草稿与附件并显示“重发”，用户可直接再次发送。
- 输入区为胶囊：单行 48dp、圆角 28；1–6 行随文本布局平滑增高（`animateContentSize`），多行圆角收紧为 18 且左右 36dp 圆键贴底；超过 6 行在输入框内部滚动。输入框上方展示附件缩略/进度。组件自身 `imePadding()` 保证软键盘不遮挡，父级已消费的 IME inset 不重复叠加。
- 输入主键按真实草稿/运行态选择：有草稿时空闲为发送、运行中为排队发送；运行中有草稿时另保留独立停止键，不需等待静默兜底。无草稿时运行中为停止、空闲为系统语音输入（系统无处理器时提示不可用）。点击默认使用官方 `queue`；运行中“发送方式”菜单还可选择官方 `steer`，说明为下一步补充要求，不把它宣称为立即中断。触控区域保持 48dp，图标过渡不重建输入框。
- 发送回执只声明受理：运行中默认提示“已提交到队列，等待助手处理”，插话提示“已提交插话，等待助手下一步处理”；不把受理宣称为模型已执行。真正开始提交才递增会话内 `sendAttempt`；消息列表据此恢复跟随，快速回执不会丢掉主动贴底意图，普通输入/远端新消息不会触发。前置校验失败不递增，切会话重置。
- 输入栏受理通知 `onPromptAccepted(sessionId)` 只对仍选中的会话原位补读历史。follow未失效且live Job活跃/正在连接时复用；逻辑流已失效或任务已结束/取消时恢复follow，保留历史、工具和流式前缀。任一必需follow/events流的mux end/error结束收集、关闭Peer并发出terminal Failure；控制器立即标记失效，不能只检查Job.isActive。普通api-session/error仍为非terminal业务错误，不使健康follow失效。重连使用独立尝试序号，旧连接的迟到事件、异常与 finally 不得覆盖新连接；其他会话迟到受理不触发读取或重连。notice 发布在 onSent 前，调用方测试必须等待回调自身完成信号，不能从 notice 推断它已执行。
- `Ctrl/⌘+Enter` 发送，普通 Enter 换行；发送/重发后焦点回到输入框。
- `@`/斜杠候选支持上下键循环选择、Enter/Tab 插入、Esc 关闭；斜杠候选按命令名前缀、名称包含、描述/参数提示包含排序。插入只替换当前 `@` 查询或首行命令 token，保留后续参数与换行。
- 停止生成由 `requestStop()` 调 `session/cancel`。停止回执处理前必须校验 `sessionId` 与 `generation` 代次；切会话后旧回执（即使被 `runCatching` 包装成失败）直接丢弃，不覆盖新会话状态或定时器。accepted 只进入 `DshStopOutcome.REQUESTED` 并保持“正在停止”，保留 `generationRunning` 与停止入口；超时仍未收到官方 idle 时降级为“停止请求已发送，仍在收尾”并重新开放停止入口；只有页面把官方 `running=false` 同步到 `setGenerationRunning(false)` 才进入 `STOPPED`，失败进入 `FAILED`。停止不取消在途 prompt 的提交回执，也不强制清 `sending`；因此在途提交的回执仍会正常完成。
- 未接线兜底：只有页面调用过 `setGenerationRunning(...)` 后，提交回执才可能把 `generationRunning` 置真；未接 running 的产品里发送键保持可用，不会被永久替换成停止键。官方状态带版本号，提交回执在等待期间发现官方状态已变化时不再覆盖它，避免已确认 idle 被迟到的 prompt accepted 重新置为运行中。
- 运行态兜底：接入 running 后，每个 `setGenerationRunning(true)`/stream 事件都会重置 30 秒窗口；窗口内没有新事件时只置 `runStateStale=true` 并额外开放“继续发送”，不改变 `generationRunning`/停止入口；不能把静默误判成官方 idle。页面应把 live 开始/结束/失败都同步到 `setGenerationRunning`。
- 文件上传显示不定进度（官方 unary 上传无字节回调，不伪造百分比）；上传中可点“取消”，立即移除本地卡片并使晚到响应失效，不留下本地半成品。官方没有上传取消端点，服务端可能仍完成已发出的请求，界面不把它写成已发送附件。
- `DshComposerRemote` 是**临时抽象**：只覆盖输入/附件需要的 unary `call(method,args): Any?` 与 `reset()`，不代表第二套传输。42 的 `DshTransport` / `DshNativeComposerRemote(transport)` 定稿后，消费方应改为直接依赖该适配器并删除/收敛这个临时接口；早期 head 的临时 `HttpDshComposerRemote` 已删除，当前分支不自建 HTTP/WS。
- 本组件 PR 仍不含页面接线；集成方需在 `DshNativeState.running` 变化时调用 `setGenerationRunning(running)`，停止入口才会在官方确认 idle 后隐藏并显示“已停止”。

细节、端点缺口与验证见 [原生界面与官方界面切换](NATIVE-UI.md)。

## 2. 工具面：Browser RPC

### 2.1 传输与认证

实现：`AgentBrowserController` 内的 loopback `ServerSocket`；客户端：`assets/browser/tanuki-browser.mjs`。

| 项目 | 契约 |
|---|---|
| 监听 | `ServerSocket(0, 8, 127.0.0.1)`，只接受本机连接 |
| 端点 | `POST /rpc HTTP/1.1` 或 `POST /rpc HTTP/1.0`；其他路径/方法 404 `endpoint_not_found` |
| Bearer | `Authorization: Bearer <token>`；token 为 32 字节随机数的 base64url 无填充编码，恰好 43 字符；常量时间比较 |
| `Origin` | 请求中**存在** `Origin` 头即拒绝：HTTP 403 `origin_forbidden`；工具客户端不发送该头 |
| 请求头 | 逐字节累计上限 8192；重复头、非法头名、`Transfer-Encoding`、`Expect` 均拒绝 |
| 请求体 | 必须有 `Content-Length`，范围 `1..65536`；超出返回 413 `body_too_large` |
| JSON | 单个 JSON object；嵌套深度上限 32；尾部多余内容拒绝；否则 `invalid_request` |
| 响应 | HTTP JSON，`Content-Type: application/json; charset=utf-8`、`Content-Length`、`Cache-Control: no-store`、`Connection: close`；按 8192 字节分块写出 |
| 会话期限 | 每个 socket 12 秒硬截止；socket `soTimeout=5000`；主线程调度结果最多等待 5 秒，超时 `operation_timeout` |
| 并发 | 同时只允许一个文档操作；冲突返回 `operation_busy` |

客户端额外边界：

- 读取私有 `connection.json`：`{port, token, clientId}`；token 必须匹配 `^[A-Za-z0-9_-]{43}$`，端口 `1..65535`。
- 请求体超过 65536 字节：客户端直接 `request_too_large`。
- 响应累计超过 **3 MiB**：`response_too_large`。
- 客户端超时 **12000 ms**：`browser_timeout`。
- 响应体不是合法 JSON：客户端抛 `invalid_response`。客户端**不校验** `ok`、`result` 或 `error` 的类型/结构，合法 JSON 会原样返回；不要依赖客户端做错误结构校验。
- 客户端不打印 token、连接文件路径或原始 HTTP 异常。

### 2.2 请求与响应信封

请求：

```json
{"clientId":"<uuid>","method":"<name>","params":{}}
```

- `clientId` 必填，必须是 UUID（8-4-4-4-12 十六进制）；非法为 `invalid_client`。
- `method` 必填且必须在下表 17 个方法中；缺失 `invalid_method`，未知 `unknown_method`。
- `params` 可省略；存在时必须是 object，否则 `invalid_params`。
- `status` 只返回认证/连接元数据，不返回 URL、标题、文档或其他客户端 ID。

响应：

```json
{"ok":true,"result":{...}}
{"ok":false,"error":{"code":"<short_code>","message":"<short_code>"}}
```

错误信息只返回短错误码，不返回路径、凭据或底层异常文本。

### 2.3 授权与票据

- 合法连接默认可以查看普通页面；操作权由原生票据约束，**RPC 不能自行授权**。
- `status` 只读认证元数据。
- `tabs`、`snapshot`、`screenshot` 是查看方法；当前连接可直接查看普通页面，不需要操作票据。
- `request_control` 向用户请求当前连接的操作权。已授权时返回 `{pending:false, authorized:true}`；未授权时**立即**返回 `{pending:true}`，不阻塞等待用户。调用方应通过 `status` 的 `authorized`/`pending` 观察结果；120 秒只是待处理请求的有效期，到期仍未处理会撤销该请求。用户未授权前，操作方法返回 `permission_required`。
- 操作方法在执行前取得票据；用户收回、临时接管到期、页面重建或连接关闭都会使旧票据失效，后续返回 `permission_revoked`。
- 触碰网页会先暂停 AI 操作并使旧票据失效；临时接管连续 30 秒无交互后只恢复同一当前连接的票据。
- 登录保护页：`tabs` 仍可用，但活动标签 ID 返回空；其他方法返回 `private_page`。
- `tabId` 读取参数只能指向当前选中标签，否则 `tab_not_selected`，不会因查看请求切换页面。

### 2.4 方法表（17 个）

| # | 方法 | 参数与限制 | 行为 / 结果 |
|---|---|---|---|
| 1 | `status` | 无 | 返回 `visible`、`closed`、`authorized`、`pending`、`background`；不含文档数据 |
| 2 | `request_control` | 无 | 已授权返回 `{pending:false, authorized:true}`；未授权立即返回 `{pending:true}` 并由原生询问用户；120 秒为待处理请求有效期，不是 RPC 等待时间；结果通过 `status` 观察 |
| 3 | `tabs` | 可选 `tabId` 必须等于当前选中标签 | 返回普通标签 `id/url/title` 与 `activeTab`；敏感登录页 `activeTab=""` 且不列出该标签 |
| 4 | `snapshot` | `offset` 0..1000000（默认 0）、`elementOffset` 0..50000（默认 0）、可选 `tabId` | 读取整篇主文档；每页最多 20000 字符、100 个控件；扫描上限 50000 节点；序列化结果上限 160000 字符 |
| 5 | `screenshot` | 可选 `tabId` | 完整文档 PNG；最大边 2048 px；Base64 后超过 2 MiB 返回 `screenshot_too_large` |
| 6 | `navigate` | `url` UTF-8 不超过 8192 字节 | 导航当前页；不允许的地址 `navigation_blocked` |
| 7 | `click` | `documentId` ≤64 字节、`elementId` ≤80 字节、可选 `tabId` | 点击已快照元素；文档/元素失效分别 `stale_document`/`stale_element` |
| 8 | `type` | `documentId`、`elementId`、`text` ≤16384 字节、可选 `tabId` | 写入可编辑输入框并派发 `input`/`change`；不可编辑 `not_editable` |
| 9 | `scroll` | `dx`、`dy` 为有限数字，绝对值 ≤10000 | 滚动当前页 |
| 10 | `back` | 可选 `tabId` | 后退；无历史时仍返回 `accepted=true` |
| 11 | `forward` | 可选 `tabId` | 前进；无历史时仍返回 `accepted=true` |
| 12 | `reload` | 可选 `tabId` | 重载；当前 URL 不允许时 `navigation_blocked` |
| 13 | `new_tab` | 可选 `url` ≤8192 字节 | 新建标签；不允许的 URL `navigation_blocked`；失败 `tab_creation_failed` |
| 14 | `select_tab` | `tabId` ≤64 字节 | 切换标签；不存在 `tab_not_found`，敏感页 `private_page` |
| 15 | `close_tab` | `tabId` ≤64 字节 | 关闭标签；不存在 `tab_not_found`，敏感页 `private_page` |
| 16 | `find` | `query` ≤200 字节 | 页内查找 |
| 17 | `zoom` | `fit=true`，或 `percent` 在 50..300 | 适应宽度或设置缩放；返回 `zoomPercent`、`fitWidth` |

除 `status` 与 `request_control` 外，方法都受页面可用性约束：渲染进程已退出返回 `browser_unavailable`；敏感登录页返回 `private_page`（`tabs` 除外）。

### 2.5 错误码

协议/传输层：

| 错误码 | 触发 |
|---|---|
| `invalid_http` | 请求行/头格式错误、头过大、缺少 `Content-Length` |
| `body_too_large` | 请求体不在 1..65536 |
| `origin_forbidden` | 请求带 `Origin` 头 |
| `unauthorized` | Bearer 缺失或不匹配 |
| `endpoint_not_found` | 非 `POST /rpc` |
| `invalid_request` | JSON 非法、嵌套过深、尾部多余内容 |
| `request_failed` | 未归类的服务端异常（不回传原文） |
| `invalid_client` | `clientId` 缺失或不是 UUID |
| `invalid_method` | `method` 缺失 |
| `unknown_method` | 方法不在 17 个之内 |
| `invalid_params` | `params` 非 object 或参数类型/范围不合法 |
| `operation_busy` | 已有文档操作在执行 |
| `operation_timeout` | 5 秒内未完成 |
| `operation_failed` | 方法执行中的未归类异常 |

授权/页面层：

| 错误码 | 触发 |
|---|---|
| `permission_required` | 操作未获授权，或接管请求进行中 |
| `control_busy` | 已有授权或另一个客户端正在请求控制 |
| `permission_revoked` | 票据/代次在操作或响应期间失效 |
| `browser_unavailable` | 渲染进程退出或连接已关闭 |
| `private_page` | 当前为敏感登录页且方法不是 `tabs` |
| `tab_not_selected` | 读取方法指定的 `tabId` 不是当前选中标签 |
| `tab_not_found` | 目标标签不存在 |
| `tab_creation_failed` | 新建标签失败 |
| `navigation_blocked` | URL 未通过 `OriginPolicy`/浏览器地址策略 |
| `stale_document` | `documentId` 与当前文档不符 |
| `stale_element` | 快照元素已脱离文档 |
| `element_unavailable` | 元素禁用、隐藏、`file` 类型或不可见 |
| `not_editable` | `type` 目标不是受支持的输入框/文本域 |
| `result_too_large` | `snapshot` 序列化结果超过 160000 字符 |
| `screenshot_too_large` | 截图 Base64 超过 2 MiB |
| `page_unavailable` | 页面不可绘制或快照结果不可解析 |
| `capture_failed` | PNG 编码失败 |

客户端本地错误：`request_too_large`、`response_too_large`、`browser_timeout`，以及响应体 JSON 解析失败时的 `invalid_response`。`invalid_response` 仅表示 JSON 解析失败，不代表客户端校验了 `ok`/`result`/`error` 结构。

## 3. 工具面：Phone RPC

### 3.1 传输与认证

实现：`PhoneFileService` + `PhoneFileAccess`；客户端：`assets/phone/tanuki-phone.mjs`。

| 项目 | 契约 |
|---|---|
| 监听 | `ServerSocket(0, 8, 127.0.0.1)`，每次 DSH 运行期新建 |
| 端点 | 仅 `POST /rpc HTTP/1.1`；其他请求行/方法 `invalid_request` |
| Bearer | `Authorization: Bearer <token>`；32 字节随机数 base64url 无填充，43 字符；常量时间比较；失败 `permission_required` |
| 请求头 | 逐行上限：请求行 1024、单头 4096、累计 8192；重复头拒绝；禁止 `Origin` 与 `Transfer-Encoding` |
| 请求体 | 必须 `Content-Length`，范围 `1..300000`；否则 `request_too_large`/`invalid_request` |
| JSON | 单个 object；`method` 必填且属于 11 个方法；`params` 必须是 object |
| 响应 | HTTP **200**，JSON `Content-Length`，`Connection: close`，`Cache-Control: no-store`；响应体上限 1,048,576 字节 |
| 会话期限 | socket `soTimeout=10_000`；每个请求在代次不匹配时返回 `connection_expired` |
| 并发 | 2 个 worker，队列 8；每个连接代次独立 |

注意：Phone RPC **没有 `clientId` 字段**。它用运行代次（generation）区分连接，用文件 `expectedRevision` 做写前条件校验；Browser 的 `clientId` 语义不能套到 phone。

客户端额外边界：

- 读取 `connection.json`：`{port, token}`；token 匹配 `^[A-Za-z0-9_-]{43}$`，端口 `1..65535`；文件缺失/非法 `phone_unavailable`。
- 请求体超过 300000 字节：`request_too_large`。
- 响应累计超过 1 MiB：`response_too_large`。
- 客户端超时：短控制方法 **20 秒**；`stat`、`list`、`read`、`write_begin`、`write_commit`、`rename`、`delete` 等长 I/O 方法 **120 秒**，超时 `phone_timeout`。
- 响应中出现当前 token、非对象结果、非法错误结构：`invalid_response`。

### 3.2 请求与响应信封

请求：

```json
{"method":"<name>","params":{}}
```

响应：

```json
{"ok":true,"result":{...}}
{"ok":false,"error":"<short_code>"}
```

与 Browser 不同，Phone 的错误 `error` 是字符串，不是对象；服务端始终返回 HTTP 200。错误文本只允许 `[a-z_]{1,64}`，否则归为 `file_operation_failed`。

### 3.3 逻辑路径与授权

- 逻辑根固定为 `/phone`；主共享卷为 `/phone/primary`，其他卷为 `/phone/volume-<16位十六进制>`（由宿主路径 SHA-256 前 16 位派生）。
- `/phone/...` 是 RPC 逻辑路径，**不是** guest 内的真实挂载；真实手机卷不 bind 进 Ubuntu。
- 默认只读。`writeAllowed=false` 在每个 DSH 运行期开始时重置；用户在原生文件页明确授权后才可写，停止、重启、撤回或观察到系统写权限丢失都会恢复只读。
- 写入还要求系统共享存储写权限；缺少时分别返回 `write_permission_required` / `storage_write_permission_required`。
- 拒绝应用专属外部目录：`Android/data`、`Android/obb`、`Android/sandbox` → `private_directory_denied`。
- 拒绝符号链接和特殊文件：`symlink_not_allowed`、`unsupported_file_type`。
- 每个分块、提交、重命名、删除都复核代次、系统权限、路径和原版本；旧请求不能借用新运行期授权。

### 3.4 方法表（11 个）

| # | 方法 | 参数 | 结果 / 语义 |
|---|---|---|---|
| 1 | `status` | 无 | `readAllowed`、`writeAllowed`、`roots[{id,label,path}]` |
| 2 | `list` | `path`（默认 `/phone`）、`offset` ≥0、`limit` 1..200（默认 200） | `entries[]`、`totalEntries`、`nextOffset`；目录项含 `name/path/directory/size/modified` |
| 3 | `stat` | `path` 必填 | `path/directory/size/modified/revision` |
| 4 | `read` | `path`、`offset` ≥0、`length` 1..196608（默认 196608） | `dataBase64`、`offset`、`nextOffset`、`totalBytes`、`revision` |
| 5 | `write_begin` | `path`、`size` ≥0；目标已存在时 `expectedRevision` 必填 | `id`、`received=0`、`size`；不存在的目标若带 `expectedRevision` 则 `file_changed` |
| 6 | `write_chunk` | `id`、`offset` 必须等于已接收字节数、`dataBase64` 解码后 ≤196608 | `received`、`size` |
| 7 | `write_commit` | `id` | `path`、`size`、`written=true`；原子替换并复核原版本 |
| 8 | `write_cancel` | `id` | `cancelled=true`；删除暂存文件 |
| 9 | `mkdir` | `path`；不能是卷根，目标必须不存在 | `path`、`created=true` |
| 10 | `rename` | `path`、`to`；同卷；源目录必须为空；目标必须不存在；`expectedRevision` 必填 | `path`（新路径）、`renamed=true` |
| 11 | `delete` | `path`；目录必须为空；`expectedRevision` 必填 | `deleted=true` |

补充语义：

- `revision` 形如 `sha256:<hex>`；目录使用目录指纹，普通文件使用内容 SHA-256。实现内有 128 项哈希缓存，不限制可访问文件/目录数量。
- `expectedRevision` 是写前条件；原文件在 `write_begin` 后变化、提交时变化或源目录非空都返回 `file_changed`。
- 上传暂存位于应用 `cacheDir/phone-file-uploads`，分块 192 KiB，超过 1 小时未触碰会过期；`write_cancel` 或代次失效会清理。
- 手机卷可用空间低于工作区保留量时 `insufficient_space`。

### 3.5 错误码

服务端/文件语义：

| 错误码 | 触发 |
|---|---|
| `invalid_request` | 请求行/头/JSON/`Origin`/`Transfer-Encoding` 不合法 |
| `request_too_large` | 请求体不在 1..300000 |
| `permission_required` | Bearer 缺失或不匹配 |
| `invalid_method` | 服务端校验到方法不在 11 个之内；`PhoneFileAccess` 另有不可达的 `unknown_method` 兜底 |
| `connection_closed` | 服务已关闭 |
| `connection_expired` | 运行代次已变化 |
| `file_operation_failed` | 未归类异常（不回传原文） |
| `invalid_path` | 路径缺失、不以 `/phone/` 开头、含空段/`.`/`..`/反斜杠/NUL |
| `storage_permission_required` | 缺少共享存储读权限 |
| `storage_write_permission_required` | 缺少系统共享存储写权限 |
| `write_permission_required` | 当前运行期未获原生写授权 |
| `permission_revoked` | 写授权代次已变化 |
| `storage_volume_unavailable` | 卷不存在、不是目录或是符号链接 |
| `private_directory_denied` | 访问 `Android/data`、`Android/obb`、`Android/sandbox` |
| `symlink_not_allowed` | 路径中遇到符号链接 |
| `unsupported_file_type` | 不是普通文件/目录 |
| `file_not_found` | 目标不存在 |
| `not_a_file` / `not_a_directory` | 类型不符合方法要求 |
| `file_exists` | 创建/重命名目标已存在 |
| `file_changed` | `expectedRevision` 不匹配或文件在操作中变化 |
| `expected_revision_required` | 覆盖/重命名/删除已有目标时缺少 `expectedRevision` |
| `invalid_pagination` | `offset`/`limit`/`length` 越界 |
| `invalid_offset` | 读取偏移超过文件大小 |
| `invalid_size` | `write_begin` 的 `size` < 0 |
| `invalid_chunk` | Base64 非法、offset 不连续、块过大或超过声明大小 |
| `upload_not_found` | 上传 ID 不存在 |
| `upload_incomplete` | 提交时接收字节不等于声明大小 |
| `insufficient_space` | 目标/缓存可用空间不足 |
| `volume_root_protected` | 试图修改卷根 |
| `directory_not_empty` | 重命名/删除非空目录 |
| `cross_volume_move_not_supported` | 重命名跨卷 |
| `unsafe_staging_path` | 上传暂存目录被符号链接替换 |

客户端本地错误：`phone_unavailable`、`phone_timeout`、`response_too_large`、`invalid_response`、`local_destination_unavailable`、`local_write_failed`、`local_read_failed`、`local_source_unavailable`、`local_source_changed`。

## 4. Phone 连接生命周期

`PhoneFileService` 与 DSH 运行期绑定，不是常驻服务：

1. `RuntimeManager.start()` 在启动 DSH 前调用 `phoneFiles.start()`。
2. `start()` 生成新的 32 字节随机 token、绑定 loopback 端口、`generation++`，把客户端和 `connection.json` 发布到 `files/phone-tools`，并把受管 Skill 写入 `~/.agents/skills/tanuki-phone/SKILL.md`（带 `managed-by: Tanuki` 标记，不覆盖用户同名自定义 Skill）。
3. `Launcher` 只在真实 DSH 运行且路径未被重定向时把 `phone-tools` 挂到 `/opt/tanuki-phone`，并设置 `TANUKI_PHONE_FILES=/opt/tanuki-phone`；真实手机卷不挂载。
4. 写入默认关闭；用户授权通过原生界面进入，`setWriteAllowed(true)` 还要求系统写权限；`setWriteAllowed(false)` 先撤权再清理上传并递增 epoch。
5. DSH 退出、用户停止、启动失败或服务失联时调用 `phoneFiles.stop()`：先置只读、`generation++`、关闭 socket、停止 worker、删除 `connection.json`。
6. 旧代次的排队/进行中请求在读取前后和操作中检查代次，返回 `connection_expired`；旧连接不能把写事务提交到新运行期。重启后端口、token、代次全部更新，默认只读。

## 5. 进程与挂载面

### 5.1 supervisor 身份行

`app/src/main/cpp/supervisor.c` 在 `setsid()`、设置 `PR_SET_PDEATHSIG=SIGKILL` 后，向 stderr 输出唯一的身份行，然后 `execv(argv[1], &argv[1])`：

```text
TANUKI_IDENTITY pid=<pid> ppid=<parent> uid=<uid> euid=<euid> gid=<gid> pgid=<pgid>
```

`Launcher.Child.observe()` 只在该行满足以下全部条件时记录进程身份：

- `pid > 1`；
- `ppid` 等于本 App 进程 PID；
- `uid` 等于本 App UID；
- `pgid` 等于 `pid`。

随后读取 `/proc/<pid>/stat` 的 starttime 作为出生时间。停止时只有 Java `Process` 存活、PID/出生时间匹配才按记录的身份杀进程组；避免 PID 复用误杀。先 TERM，必要时 KILL，并清理本 App 记录的后代。子进程通过常驻 `tanuki-process-owner` 线程创建，避免创建线程退出触发 PDEATHSIG 误杀。

### 5.2 PRoot 与 loader

- 运行时库来自 `applicationInfo.nativeLibraryDir`：`libsupervisor.so`、`libproot.so`、`libproot-loader.so`。
- PRoot 参数：`--link2symlink -0 -r <root>`；`-0` 只模拟 root，不是 Android Root。
- 环境变量：`PROOT_LOADER=<lib>/libproot-loader.so`、`PROOT_TMP_DIR=<files/proot-tmp>`、`PROOT_L2S_DIR=<files/link-store>`。
- `--link2symlink` 写入的宿主绝对目标必须能解析到持久 `link-store`，因此同时 bind `link-store` 到同一路径；不能把 link-store 内容藏进会被删除的 staging。
- `/tmp` 使用私有 `guest-tmp`，`/dev/shm` 是磁盘目录映射，不具真正 tmpfs 语义。

### 5.3 关键挂载

由 `Launcher.start()` 固定，顺序和路径如下（宿主路径均在 App 私有 `filesDir` 下）：

| 宿主路径 | guest 路径 | 说明 |
|---|---|---|
| `<browser-tools>` | `/opt/tanuki` | 仅真实 DSH 运行且目录未重定向时挂载；浏览器客户端与 `connection.json` |
| `<phone-tools>` | `/opt/tanuki-phone` | 仅 `phoneFiles=true` 且真实 DSH 运行；受控手机文件客户端 |
| `/dev` | `/dev` | 设备节点 |
| `/proc` | `/proc` | 进程信息 |
| `/sys` | `/sys` | 系统信息 |
| `files/guest-tmp` | `/tmp` | 私有临时目录 |
| `files/link-store` | 同一宿主绝对路径 | link2symlink 内容持久化 |
| `files/shared-memory` | `/dev/shm` | 磁盘目录映射 |
| `files/userdata/home` | `/home/tanuki` | guest HOME |
| `files/userdata/dsh` | `/dsh-data` | `DSH_HOME` |
| `files/workspaces` | `/workspaces` | 工作目录 `-w /workspaces` |
| `files/downloads/npm` | `/opt/download-cache` | npm 缓存 |
| `files/engines` | `/opt/engines` | 官方 DSH/npm 引擎 |
| `files/runtime/node` | `/opt/node` | Node |
| `files/runtime/pnpm` | `/opt/pnpm` | pnpm |
| `files/runtime/node-cache` | `/opt/node-cache` | `NODE_COMPILE_CACHE` |

固定环境还包括 `HOME=/home/tanuki`、`DSH_HOME=/dsh-data`、`PATH`（pnpm/node + 系统路径）、`TMPDIR=/tmp`、`LANG=C.UTF-8`、`TERM=xterm-256color`、`DEBIAN_FRONTEND=noninteractive`、单线程下载/编译限制等；完整列表以 `Launcher.start()` 为准。

不挂载：真实手机共享卷、用户真实 HOME、其他 App 数据、`/data/data` 别名。手机文件只能通过第 3 节的受控 loopback RPC 访问。

### 5.4 进程退出与清理

- DSH 退出：关闭 phone 连接，`service` 置 `STOPPED`（用户停止）或 `INTERRUPTED`（非预期），`webHealthy=false`、`web=DISCONNECTED`；不自动重放任务。
- 用户停止：先标记 `stopping-user`，取消监控/服务任务，停止子进程组，关闭 phone 连接，清空 `origin`/`authenticatedUrl`。
- 进程无法确认停止时保留停止入口并报错，不把未确认的终止当作成功。
- 运行期诊断日志只保留脱敏后的最近输出；原始日志不进入公开源码或发布附件。

## 6. 契约变更检查清单

新增/修改方法或错误码时按顺序执行：

1. 更新本文件：方法数量、参数、结果、错误码、大小/超时、授权/Origin 规则。
2. 更新 native：Browser 改 `AgentBrowserController.kt`；Phone 改 `PhoneFileService.kt` + `PhoneFileAccess.kt`；控制面改 `RuntimeManager.kt`/`DshWebView.kt`/`Launcher.kt`。
3. 更新 guest 客户端与 Skill：`assets/browser/tanuki-browser.mjs`、`assets/phone/tanuki-phone.mjs` 及对应 `SKILL.md`。
4. 补回归：客户端宿主测试、JVM 测试、适用的 Android 仪器测试；明确哪些未运行。
5. 在 [TEST-REPORT](TEST-REPORT.md) 记录实际命令、结果和未测范围；不要把源码存在或历史结果当成已通过。

禁止事项：

- 不新增未在本文件声明的 RPC 方法、参数或错误码。
- 不让 RPC 自行授予浏览器操作权或手机写权限。
- 不把 `/phone/...` 宣传成 guest 真实挂载，不把 PRoot 宣传成恶意代码沙箱。
- 不通过关闭 Bearer、Origin 检查、超时、大小限制或签名校验来“兼容”。

## Flutter 与 Android 宿主

- `tanuki/chat` 是当前页面引擎私有的方法通道。Flutter 先发 `ready`，宿主推送 `state`。同一会话发送字段增量，切换 `id` 时发送完整快照。所有写请求带当前 `id`，外部审批另带该连接随机生成的 `request` 和原始 `option`。草稿使用 `edit` 序号拒绝迟到回声。
- `tanuki/tools` 和 `tanuki/tools/events` 按页面代号、端点和 DSH 会话绑定。终端只能显式创建或附加。窗口大小、输入与回执走原生连接。页面退出时解除附加。
- 外部 CLI 通过 AgentProgram、AgentSetupRequest 和 agents/CliSession.kt 启动。每个进程通过 UTF-8 逐行 JSON 交换 init、prompt、cancel 与 ready、chunk、tool、session、done、error。认证与安装另用独立管道。
- `VoiceBinding` 捕获会话与语音轮次，`SpeechCall` 只接收当前回复累计文本和最终结果，不将工具输出送入朗读服务。协议测试见 `WorkbenchTest`、`SpeechStreamTest` 和 `CliSessionTest`。

### 账号和模型通道

Flutter 的 hubProfiles 返回渠道、兼容列表和无密钥的状态投影。hubModels 使用编辑草稿，hubSavedModels 以当前主机的本地渠道 ID 提取模型。hubSave 的 useDsh 决定本次是否同步，未就绪时只保存待应用的渠道 ID。hubBindAgent 仅修改下一次启动的绑定，hubSelectCli 还会归档当前会话并新建。hubSelectModel 发送当前会话、供应商、模型和可选推理强度。hubAccountState、hubAccountStart 和 hubAccountCancel 只提供本机 DSH 的官方账号状态。


## 账号与选模通道（0.1.26）

Flutter 通过 ChatSurface 请求 WorkspaceHub。本机的 hubAccountState、hubAccountStart 和 hubAccountCancel 仅返回状态。pending 的 canCancel 为 true 时，当前窗口可以取消授权。宿主重新核对本机进程代次、授权尝试和阶段。授权地址、设备凭据和进程令牌不随这些响应发回。

已连接 DSH 时 hubCatalog 可在无会话时读取。选定模型后，Flutter 通过 create 请求首次对话，并等待宿主投影给出当前会话 ID，之后才发送 hubSelectModel、hubApplyDsh 或带同步标记的 hubSave。切换主机、进入 CLI、创建失败或等待超过 20 秒时放弃选模。未启动时仍可仅保存本机渠道。修改已同步渠道的协议或地址前需要先解除关联。

readAloud 接收当前会话 id 和历史消息 seq。宿主只从前台对应会话取回非用户回复，使用系统 TTS 分段朗读。Flutter 通过 readingSeq 跟踪正在朗读的消息，stopReading 立即结束。切页、切换对话和进入通话时，旧回调不能修改下一轮状态。

codexInUse 表示本机 Codex 会话正在启动或运行。此时登录面板提示先结束会话并保留历史。openCodexDevice 的 external 参数仅由明确的外部登录按钮使用。默认优先当前任务中的系统授权标签页。
