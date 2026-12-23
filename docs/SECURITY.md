# 安全与来源边界

模型使用 API，必要上下文会发送给所配置的模型提供商。DSH、项目文件、Shell 与依赖安装在 Android 本机执行。不能宣传完全离线或代码绝不离开设备。

默认启动链为 APK 中的 Android ELF supervisor → Bionic PRoot → APK 中的 PRoot ELF loader → Ubuntu glibc 程序。可选的 tawcroot 与 Direct 启动路径见[本机启动方式](RUNTIME-LAUNCH.md)。从 0.1.23 起侧载包采用 targetSdk 28，以允许 Direct 加载私有运行库。使用旧目标版本会改变系统的执行和权限兼容行为，系统可能显示旧应用提醒。不得依赖这些启动方式来隔离不可信代码。无需 Root、Termux App、关闭 SELinux 或修改系统镜像。

外部 Agent 仅在用户确认后安装到所选主机。内置脚本固定 npm 包、版本、平台和 SHA-512，使用独立临时 HOME、缓存和配置执行 `npm ci --ignore-scripts`，校验入口后原子切换。安装器只返回限定的阶段标识，原始诊断不进入聊天。SSH 主机、命令和 npm 自身仍须可信。运行后的 Agent 可使用所选账号的权限访问项目和 HOME，遵循各自的授权配置。

PRoot 不隔离恶意插件与 App 自己的数据，也不提供恶意代码执行的完整边界。官方 DSH 默认权限与审批不被外壳关闭。所选版本的 Linux 沙箱链为 bwrap / Landlock，本模拟器实际返回 `LANDLOCK_ENFORCEMENT=unusable`，首页与诊断保留此结果。不能把程序成功启动当作沙箱成功；不使用假 runner 冒充隔离，也不静默切换 danger-full-access。

固定 Ubuntu 与 Node 的 SHA-256 编译进 APK，首次下载必须匹配；对应上游 HTTPS 地址和选定时的校验值记录在组件清单。选定 DSH 包的 SHA-512 integrity 与 npm 产生的 lockfile 比对，依赖由 npm 校验并保留 lockfile。更新版 integrity 来自本次官方 npm 元数据，通过 TLS 获取并存储，不等于独立的发布者签名认证。当前 Android 安装器未内置 Ubuntu / Node 的 GPG 验签器，也未验证 npm registry 签名或 provenance；不得将这些哈希宣传为已经完成发布者签名验证。离线发布 APK 时，维护者应核验上游签名并审核固定校验值，再使用可信签名密钥签发 APK。

DSH 默认版可用 APK 预置的官方 npm 完整锁，APK 中固定 SHA-256 绑定全部内容，入口仍须匹配选定发布的 SHA-512；其他版本只复用经完整依赖图检查的私有公开数据缓存或带有效 `.installed` 标记的同版本锁。持久缓存绑定实际 Node/npm、DSH 版本/入口校验与解析策略，采用有界单文件摘要与原子提交，拒绝符号链接重定向；每次复用仍重新检查平台、引擎、根依赖和必需依赖，归档仍逐包校验 SHA-512。缓存摘要用于一致性与损坏检测，不是发布者签名，也不能防御已取得 App 同 UID 的恶意代码。更新预置锁须从官方 HTTPS 重新生成并审核，不信任镜像提供的校验值。源码与重建方法见 [组件指南](COMPONENTS.md)。

下载只允许固定上游 HTTPS host，不自动跟随任意重定向；条件续传检查 Range，完整文件再验哈希。归档只在空暂存目录解包，限定文件数和总大小；拒绝绝对条目与路径穿越。普通文件先写入，再构造合法符号链接；绝对客体链接重写为根目录内相对链接。Android 禁止硬链接时记录并由 PRoot 重建，不把尚未完成的环境标记为正常。仅保留普通权限位，不在宿主创建设备节点或 setuid 权限。

管理 WebView 不允许 file:// 访问，没有命令 JavaScript Bridge，不忽略 TLS 错误。管理网页只允许当前精确 origin；新的本机预览端口不被当作管理 origin。第三方 Cookie 关闭；受支持的外部 HTTP(S) 链接在独立浏览器中新建页面，不在管理 WebView 中加载；管理 origin/端口与带管理 token 的外链不转交。官方 HTML 预览的源码声明使用不带 allow-same-origin 的 sandbox iframe；运行时仍需实际验证，不因代码声明就认定所有预览已隔离。当前严格的资源来源策略可能限制外部资源，详见测试结果。

管理页附件由用户主动操作系统文档选择器提供。原生显式读取结果中的 `data` 和 `ClipData`，保留多选且去重，避免内核通用解析只读 `data` 时丢失附件。只允许当前管理 origin/运行身份发起，拒绝本 App 同 UID 的 provider、`file://` 和未知 provider；取消、导航、页面销毁后旧结果不可再次交付。不开放网页直接访问 content/file URI，不新增文件读取桥或全盘权限；`allowFileAccess`、`allowContentAccess` 仍关闭。

独立浏览器分别控制 AI 查看与操作。持有本机有效 capability 且通过客户端身份校验的工具可列出普通标签、读取当前普通页的文字/控件和截图；没有操作授权、用户临时接管或显式收回操作权时仍可查看。读取请求不能隐式切换标签；异步读取结束时重新核对页面身份和有效期，切页或导航前的旧结果不再交付。敏感 OAuth 临时标签从 AI 标签列表过滤，当前为敏感页时不提供活动标签 ID，也不允许 AI 读取、截图或操作；`status` 只提供连接元数据。

AI 操作按用户最新选择默认授权应用当前连接，点击、输入、滚动、导航、标签变更、查找和缩放都需操作授权；RPC 不能自行授权。触碰先暂停操作、使旧操作票据失效并询问，临时接管连续 30 秒无点击、滑动、键盘或输入则交回同一当前连接，交互重置计时；显式撤销 AI 操作权限持久保留，不被计时、后台或重启恢复。切到后台本身不会撤销。前台通知可收回操作权或停止浏览器及下载。浏览器使用独立 WebView profile，与管理页的 Cookie/存储隔离；这是连接级能力，不是模型身份认证或恶意同 UID 代码沙箱。业务提交/付款等仍需另行确认。WebView 子资源回调不保证覆盖每一跳重定向，不能宣称已建立完整网络/SSRF隔离。具体边界与测试见 [浏览器工作区](BROWSER-WORKSPACE.md)。

只有官方管理页可通过精确的 HTTPS 入口 `platform.deepseek.com/dsh/authorize` 发起 DeepSeek 登录。授权参数由平台处理，回调只允许当前本机管理来源的 `/oauth/callback`。聊天里的 Markdown 链接不能申请登录票据。普通浏览器标签和工具也不能打开该平台的 DSH 授权、完成页，即使路径带有编码、点段、查询串或片段。授权使用独立、不给 AI 读取/截图/输入权限、不向 AI 列出且不保存历史的临时标签。当前运行身份变化、超时、重放、其他路径/端口/来源均拒绝；完成时关闭临时标签，账号 Cookie 不复制到管理页。票据/授权码仅内存处理，不写日志；回调由原生对当前本机 host 发请求，不在独立浏览器加载管理 origin，仍由官方 host 校验 OAuth 状态和授权结果。预开空白窗口再异步导航/主框架异步授权不再被无手势拦截，但普通外链没有获得该特例。真实账号登录仍待验收。实现见 `web/DshOAuth.kt`、`web/DshWebView.kt` 与 `browser/AgentBrowserController.kt`。

豆芽 APK 更新只使用本仓库 HTTPS 公开 Release/附件，不调用 GitHub API、不要求账号 token。清单不代替 APK 身份和证书校验；同包/同证书/更高版本/当前 Android、真实大小/SHA-256、归属缓存文件及安装前复验均须通过。应用更新与浏览器下载使用不同FileProvider子类，避免相同组件名的多authority冲突；更新非导出provider只共享专用缓存中的一个已复验APK，Intent使用ClipData和只读标记；安装器预读只向实际匹配APK的系统处理器补充只读授权，不预授权普通关联App、不开放provider或全缓存。补充授权最多10分钟，下一次更新操作/安装启动失败时收回；进程重建只恢复原URI到期回收，不重放安装，不保存凭据。Android系统安装器继续校验签名并等待用户授权；忙碌的DSH/安装/文件任务不允许进入安装。不自动卸载/清数据/换签名；详见[应用内更新](APP-UPDATES.md)。

官方 Blob 导出通过文件专用 WebMessageListener。仅在精确管理 origin 注册；回调验证 sourceOrigin、主 frame、待处理请求与随机一次性 nonce；拒绝无请求和重放消息，传输上限 8MiB，最后经 SAF 确认保存。桥没有 shell、任意文件读或动态执行能力，其他端口不注入。该通道可在设置关闭；专项测试已验证实际 UTF-8 文件字节、伪造 nonce 拒绝和另一个端口没有对象。

官方启动 token 仅保留在当前进程内存，不写入日志或 state 元数据。签名 cookie 由 WebView 与官方服务处理；启动 URL 在进入网页后由官方重定向清理。运行日志过滤已知 Key、token、Bearer 等格式，但模式过滤不能保证识别任意插件输出的所有敏感信息，因此默认不公开导出任意 DSH 错误日志。系统 logcat 只记录运行身份和退出码，测试输出仅用于专用无密钥环境。

API Key 通过官方 Web UI 配置，不编译入 APK 或写进仓库。账号和会话保存在 App 私有空间；关闭 Android 自动备份，并通过 dataExtractionRules 排除云备份和设备迁移。内部快照可能包含凭据，不能直接明文分享。SAF 项目导出不含 userdata，排除常见凭据文件；源文件仍需用户自行检查。文件管理器按用户要求声明所有文件访问权限（Android 11+由系统设置明确授权，旧版为读取存储权限），用于原生手机共享存储浏览；不因此开放其他应用私有数据、网页读取桥或 DSH 自动挂载。外部应用只获得用户选中单文件缓存副本的临时只读 URI，专用 FileProvider 不接受写模式，不共享工作区或整个存储根。权限范围以 [Android 官方说明](https://developer.android.com/training/data-storage/manage-all-files) 为准。

远程主机通过 SSH 直连或自建中继时的边界如下。

- 主机、端口、用户名和远程 DSH 端口是非敏感配置；密码、私钥、私钥口令和远程 token 只经 Android Keystore 的 AES-256-GCM 密钥加密后写入应用私有 SharedPreferences。Keystore 不可用或解密失败时直接拒绝连接，不降级为明文、不导出到项目 ZIP 或日志；`RemoteHostConfig`/`RemoteEndpoint` 的 `toString()` 固定脱敏。
- 首次连接先读取远程主机公钥并以 `SHA256:` 指纹请求用户确认，确认前不发送密码/私钥；之后按 `host:sshPort` 比对，指纹变化直接拒绝。当前每个主机只记录一个活动主机密钥算法，RSA/ECDSA 支持，Ed25519 待后续。
- 远程 origin 仍是精确的 `http://127.0.0.1:<本地转发端口>`；本地转发只绑定 loopback。远程 token 只拼到该 loopback 启动 URL，经 SSH 隧道传输，不直接连接远程端口、不写日志。
- 管理 WebView 的认证 Cookie 按逻辑主机隔离：本地 DSH 与每台远程 DSH 分别保存 Cookie header，切换前清空 CookieManager 并恢复目标主机；切换失败时页面置 `RENDER_ERROR`，连接层 `cookieReady` 门禁拒绝加载、认证、重试和下载；交换前由管理 WebView 停止旧文档并阻断在途请求，guard 失败则取消切换；本地端点发布前必须先成功切回本地 Cookie，不把上一台主机的 Cookie 交给新端点。Cookie 端口不参与作用域，不能只靠 origin 检查隔离。
- 连接失败或隧道断开关闭会话并恢复本地端点；管理 WebView 的 origin 隔离、TLS/明文策略、Cookie 校验和 Blob 导出边界不复用远程主机凭据，也不因远程模式放宽。
- 只有选择“托管 DSH”并完成 SSH 认证后，测试或连接才向目标账号发送固定脚本并启动或复用服务。控制套接字位于远端账号私有目录。托管令牌不写入配置，Cookie 作用域按托管模式、主机和 SSH 用户划分。断开连接保留服务。手动停止同时校验本地连接代次和远端实例代次，目标仅限监督者持有的子进程。
- “仅 SSH”没有 DSH 端点。外部 Agent 启动前复核当前 SSH 连接身份和存活状态，只执行宿主白名单命令。每个 ACP 会话独享进程与管道，限制输入、拒绝未声明的客户端能力，审批绑定会话、轮次与可选项。适配器本身拥有运行账号的权限，请只连接可信主机并安装可信程序。
- DSH Remote 单独加载选定服务的 HTTPS 网页。账号数据保存在该服务的独立 WebView 资料中。未接入 AI 浏览器或原生 JS 桥，禁止混合内容、文件及内容 URI。外部登录回退只传公开首页，设备配对票据不交给 WebView。独立网页不会获得 SSH 密码、私钥、DSH 启动令牌或管理页 Cookie。详见[远程连接](REMOTE-CONNECT.md)。

停止只作用于本 App 记录的 Java Process 与相应进程组，发送信号前检查 /proc starttime，防止 PID 重用；不使用 killall node。supervisor 设置独立 session 和 parent-death 信号，PRoot 额外启用 PTRACE_O_EXITKILL，避免 tracer 消失后客体失去路径转换仍继续执行。进程退出后不自动重放用户操作。系统强制停止后的恢复以实际文件和新进程检查为准。

手机文件工具使用独立loopback RPC、随机短期连接能力与原生授权状态；拒绝网页Origin、未认证/超限/未知方法请求，接口不提供自授权写入方法。DSH只挂载工具客户端与私有连接描述，真实手机卷不直接bind；默认读取，写入必须由用户在原生文件页单独允许，停止DSH/撤回/进程重启默认恢复只读。每次分块及提交核对授权epoch、系统权限与路径/原版本；读写限制作用于此受控接口，不把PRoot或同UID连接能力宣传为恶意代码沙箱。客户端/服务不在日志中输出token或原始手机文件内容；测试只用新建UUID合成文件。实现见storage/PhoneFileAccess.kt、PhoneFileService.kt、PhoneFileIntegration.kt及assets/phone。

无公网 IP 中继切片的边界：

- 中继连接只允许 TLS 1.2/1.3。中继证书必须由系统 CA 加主机名校验，或由配对链接中的 `sha256-<base64url(证书 DER SHA-256)>` 钉扎；钉扎时仍检查证书有效期。没有“忽略证书”、明文 scheme 或无 pin 的信任全部开关，失败不回退明文。
- 配对 token 是 32 字节随机房间秘密，不是 SSH 密码/私钥。中继只在内存保存，手机经 Android Keystore AES-256-GCM 加密后保存；主机端配对文件 0600。token 不写入日志、`toString()`、错误消息或项目导出。
- 中继只转发 SSH 密文字节，不解析 SSH，也不终止 SSH。SSH 主机密钥首次确认/后续比对、用户认证和 `direct-tcpip` 转发仍在手机 JSch 与远程 sshd 之间完成；中继被攻破不能解密 SSH 或替代主机密钥校验，但可以拒绝服务、观察流量元数据或尝试房间抢占。
- 主机端 agent 不监听端口、不执行命令、不读取项目文件；只主动连接中继和本机回环 sshd。中继不能让它连接任意地址/端口。
- 中继模式的管理页 origin 仍是精确 `http://127.0.0.1:<本地转发端口>`；Cookie 按 `relay:<hostId>:<user>:<remoteDshPort>` 隔离。room 不参与，同一服务换房间复用 Cookie；同一主机不同用户/DSH 端口分别保存，切换时不会把上一服务的认证 Cookie 恢复给下一服务。TLS/明文策略、Cookie 校验、Blob 导出和本地/远程回退边界不因中继而放宽。
- 参考中继/agent 用于最小可用验证，不是高可用公网服务：没有持久化、限流、审计、每连接 TLS 握手线程或水平扩展；公开部署前必须补齐。参考实现也不防同 UID 恶意代码，不提供发布者签名验证。


## 豆芽对话和设备权限

- Flutter 接收展示所需的会话、草稿和工具内容。连接令牌、SSH 凭据和原始附件由原生端处理。消息图片不自动发起 HTTP 请求。链接由用户点开，交给现有浏览器策略。
- 使用麦克风前进入通话页并点击开始。Android 的语音服务可能联网。识别出的最终文本会作为消息交给当前 Agent，可能产生费用。离开通话页、切到后台或切换会话会停止录音和朗读。挂断本身不会撤回已提交的任务。
- 外部 ACP 进程与其所在账号共享目录及权限。程序只能由内置参数表选择。仅处理协议明确请求的授权，无法强制外部进程为每一项操作申请审批。选择“始终允许”可能改变适配器后续审批行为。并行任务由用户勾选收件会话，应用不会在 Agent 之间自动共享消息记录。
- 手机协助必须单独启用。ADB 和 Shizuku 的 rish 使用同一 Android shell 身份，读取和点击都需要屏上再次确认。授权边界及限制见[手机协助](WORKBENCH-TOOLS.md#手机协助)。
