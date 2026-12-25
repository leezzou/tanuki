# 交互式终端、Agent 团队与手机协助

## 本机终端

装好基础环境，打开「工作台 → 交互式终端」或「设置 → 运行环境 → 终端」。不需要账号、Agent 或 DSH 会话。初始目录为 /workspaces，可用 Bash 操作项目、调用 Node.js、Python、Git。点加号新建，最多同时保留 6 个标签。返回工作台会分离当前连接，重新选择原标签可继续。点右上角菜单的「结束终端」确认退出。切换运行方式前请先停止活动任务。

本机标签的输出缓存在内存，重连可恢复最近一段，进程被系统回收后无法找回。长任务可在运行环境的高级选项打开后台运行。通知会在有活动任务时出现。系统可能因内存或电量限制回收进程。当前 DSH 会话的终端继续使用下方会话流程。

## 会话终端

在 Flutter 对话页选中一个 DSH 主会话，点「⋯ → 终端」。点选已有终端可以重新连接。点「新建终端」并确认后，DSH 在该会话的工作目录启动默认 Shell。工具栏显示的是初始目录，执行 `cd` 后请用 `pwd` 查看实际目录。

- 同名终端按列表顺序显示编号。长按标签可以改名。在当前页面用过几个终端时，关闭确认框会明确列出要重新连接的上一个可写终端。点「结束并返回」才重新申请它的输入权，取消不改变连接。未在本页使用过的终端需要手动点选。
- 键盘或分屏动画中保持行列数稳定，最后一次变化后等待 96 毫秒再同步主机。Android 侧连续输出按顺序合并，首段触发 12 毫秒计时，满 16 Ki 个 UTF-16 单元或遇到状态变化会提前提交。Flutter 在下一帧前合并输出，待解析量超过 32 Ki 个 UTF-16 单元前、输入和状态变化前先按序处理。键盘输入和授权流程不经过输出合并。
- 终端属于当前 DSH 主机和会话。命令按该执行环境的系统用户权限运行，不经过模型的命令审批。请先核对主机与项目。终端输出不会自动加入对话。
- 可以输入命令、按方向键、Tab、Esc、Ctrl C、Ctrl D 和 Ctrl L。也可点一次 Ctrl 或 Alt 再按目标键。长按选择后可复制。单次输入上限为 4096 个 UTF-8 字节。粘贴含控制字符或换行的内容前会再次确认。
- 最新连接取得输入权。连接由 Agent 控制的新版 DSH 终端时，首次按键或粘贴会把控制权移交给用户。终端自动回包和窗口尺寸变化不会触发这一移交。切走、退回对话或网络断开会分离终端，Host 可能继续运行进程。要真正结束进程，在终端菜单选择「结束终端」并确认。DSH 退出或回收终端后，旧进程无法恢复。
- 再次点选当前已连通的终端不会重连。回看较早输出时保持阅读位置，可点右下角回到底部。重连采用 Host 保存的有限屏幕快照，客户端不重放未确认输入。断线后先查看实际执行结果，尤其不要直接重试会改文件的命令。若显示只读，可先确认其他窗口是否正在使用该终端。
- 当前主机必须提供 DSH 的 `terminal/list`、`terminal/create`、`terminal/attach` 等接口及可用的 PTY。客户端不自动改用其他执行方式。切换主机、服务重启后请退出旧页面重新进入。

实现见 [Flutter 终端](../flutter_ui/lib/tools/terminal.dart)、[Android 桥](../app/src/main/kotlin/com/tanuki/tools/ToolsBridge.kt)和[双向连接](../app/src/main/kotlin/com/tanuki/tools/TerminalConnection.kt)。输入和窗口大小变更共享一条递增序列，每条命令收到 Host 确认后才发送下一条。终端只订阅自己的双向流，不订阅审批。

## Agent 团队

在「工作台 → DSH 团队」或主对话的更多菜单打开团队页。主机提供团队能力时，可在「共享任务板」开启或关闭当前对话的任务板。确认时会重新读取状态，操作后按主机实际返回的结果显示。请求中断或被其他窗口修改时，请先刷新。切换任务板不会自动发送消息或启动新任务。

点「委派任务」后，先编辑会发给主助手的完整消息，再点「发送」。主助手根据模型、可用工具和审批决定如何执行。这会发起真实模型任务，可能产生费用。消息被接收只说明进入了收件箱。只有引擎实际发布成员或任务，列表才会显示。

- 本页读取主会话的直接子代理目录 `subagentCatalog` 与可选的 `agentTeam` 开启状态和任务投影。页面可下拉刷新，前台可见时每 8 秒检查一次。插件未启用时仍可查看已发布的子代理。
- 点击成员可查看最近一页可显示的文字消息，最多 30 条。可续聊成员支持排队、下一步插话和请求中断当前回合。操作前核对父会话目录中的子代理 ID 和模式，再发送 `subagents/prompt` 或 `subagents/interruptByUser`。单次任务只读，外部执行没有本机子会话入口。历史缺失时不会尝试将子代理冒充为普通主会话。
- 任务板显示 Host 返回的任务、状态、负责人、依赖数量和说明。需要改变分工时，可通过「委派任务」向主助手说明。成员创建和任务修改由官方工具完成。独立 CLI 连接不自动变为 DSH 子代理。

实现见 [Flutter 协作](../flutter_ui/lib/tools/team.dart) 和 [ToolsApi](../app/src/main/kotlin/com/tanuki/tools/ToolsApi.kt)。对照项目[预置依赖锁](../app/src/main/assets/dsh-locks/0.3.0-rc.4.json)核验了官方 [终端接口](https://unpkg.com/@deepseek-ai/dsh-api-terminal-controller@0.3.0-rc.4/lib/typert.remote-client.d.ts)、[子代理接口](https://unpkg.com/@deepseek-ai/dsh-subagent@0.3.0-rc.4/lib/typert.remote-client.d.ts)与[团队投影](https://unpkg.com/@deepseek-ai/dsh-agent-team@0.3.0-rc.4/lib/types/types.d.ts)。其他版本或远端部署的实际能力以调用结果为准。

## 手机协助

手机协助默认关闭。它使用 Android 无障碍节点，提供读取当前可见文字和点击已列出节点两种操作。**不要在含有真实个人信息、登录、支付或其他敏感内容的应用中授权。** 页面识别依赖目标应用提供的节点标记和敏感词，不能保证发现所有敏感场景。允许读取后，结果会交给所选客户端。本机助手可能把这些文字作为上下文发给模型提供方。

1. 打开「手机协助」，阅读说明，进入系统无障碍设置并手动启用「豆芽 · 手机协助」。仅启用系统服务不会开始操作。
2. 返回豆芽，选择接入来源和一个目标应用。核对名称与包名，选择「授权 5 分钟」。在顶部应看到停止条。
3. 点「打开目标应用」，保持它在前台。客户端发起读取后，请核对目标并点「允许一次」或「拒绝」。每次确认最多等待 15 秒。
4. 只允许点击本次读取列出的带 `id` 节点。节点引用最多有效 45 秒且只用一次。每次点击仍需核对屏幕提示。界面变化、拒绝或超时后需重新读取。返回 `accepted: true` 仅表示节点接受了点击动作，业务结果需要重新核实。
5. 随时可点顶栏「停止协助」。锁屏、离开已进入的目标应用、服务中断或授权到期会撤销。要完全关闭系统能力，请在 Android 无障碍设置中停用该服务。

### 本机助手来源

要求本机 DSH 正常运行，当前能使用挂载的手机工具目录。授权后由本机工作区内的 Node 调用。下方示例中的节点引用需要换成本次实际返回的值。

```sh
node /opt/tanuki-phone/phone-control.mjs screen
node /opt/tanuki-phone/phone-control.mjs click 0123456789abcdef
```

客户端通过 Android 抽象本地套接字连接，不监听 TCP。使用支持抽象套接字的 Linux Node 版本。服务限定本应用 UID 和当前本机运行代次，拒绝远程主机与安全模式。应用内同 UID 的进程可能共用这项能力，因此仍需逐次确认。

### ADB 与 Shizuku 来源

使用者需已自行配置授权的 ADB shell，或可使用 Shizuku 的 [rish](https://github.com/RikkaApps/Shizuku-API/blob/master/rish/README.md)。开启时界面会给出当前安装和这次授权专属的命令。先在对应终端使用显示的 `screen` 命令。点击时只把最后的 `screen` 换成 `click` 和返回的节点引用。不要分享这条临时命令。

两个入口都在设备端通过 `app_process` 调用 APK 内的 `PhoneControlCli`。它们共用 Android shell UID 2000，服务无法再区分这两种 shell 的来源。Root 模式、其他 UID 或系统拒绝本机套接字时无法使用。应用不启动调试、不自动授权、不执行外部传入的系统命令。两者均需系统无障碍服务和同样的逐次人工确认。

手机协助不提供截图、输入文本、任意坐标手势或跨应用导航。密码、输入框、标为敏感的节点、WebView、超过检查上限的页面等会被拒绝。服务端检查目标包、前台状态、锁屏、有效期与节点内容，确认后重新读取并比较页面。用户切换授权会废止旧连接。客户端、协议、策略与界面见 [Node 客户端](../app/src/main/assets/device/phone-control.mjs)、[本机连接](../app/src/main/kotlin/com/tanuki/device/PhoneControlSocket.kt)、[权限策略](../app/src/main/kotlin/com/tanuki/device/PhoneControlPolicy.kt)和[无障碍服务](../app/src/main/kotlin/com/tanuki/device/PhoneControlService.kt)。

## 验证范围

2026-12-23 的独立开发验证使用合成会话和节点，未读取真实用户数据。

| 检查 | 范围与结果 |
|---|---|
| `cd flutter_ui && flutter test --no-pub test/tools_test.dart` | 2 项通过。模拟平台通道，验证主会话提交后不伪造成员、手选终端接入、过期快照过滤、Ctrl C 和退出分离。 |
| [ToolsApiTest](../app/src/test/kotlin/com/tanuki/tools/ToolsApiTest.kt) 与 [PhoneControlPolicyTest](../app/src/test/kotlin/com/tanuki/device/PhoneControlPolicyTest.kt) | 独立 Kotlin 编译与 JUnit 共 7 项通过。采用实际 Web 协议源码、模拟终端流和运行时接口桩。覆盖父子地址、任务投影、输入确认、只读拒绝、敏感文字、权限时间和命令白名单。 |
| `node scripts/test-phone-control.mjs` | 2 个正常参数与 7 个拒绝场景通过。仅校验客户端参数解析。 |

在本机隔离的临时目录与 HOME 下，使用 DSH 0.2.2-rc.5 仅监听回环地址。创建空会话，调用 `terminal/create` 启动真实 PTY，经独立 `interactions=none` 连接与 WebSocket `terminal/attach` 接收可写快照。窗口调整和写入分别收到确认，输出顺序连续，收到命令执行后的预期回显，并用 `terminal/close` 关闭。分别验证了普通写入和包含 `typed: true` 的写入。此次使用与应用一致的帧格式，在主机执行协议测试，未调用模型。Agent 控制权移交只做合成测试。

集成环境可执行 `./gradlew -PtestBuildType=debug :app:testModernDebugUnitTest --tests 'com.tanuki.tools.*' --tests 'com.tanuki.device.*'`。此处的独立结果不代替工程构建或设备验收。随后在 0.1.22 的模拟器升级包上验证托管 DSH、真实 PTY 和结束终端，见[测试记录](TEST-REPORT.md)。仍需在专用测试设备上验证多窗口交接、真实模型协作、插件版本兼容、系统无障碍弹窗、锁屏及撤权竞态、ADB 和 Shizuku 接入。不要用真实账号、真实付款或真实敏感信息做验证。
