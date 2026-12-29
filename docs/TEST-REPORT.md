# 测试现状

## 2026-12-29 · 豆芽 0.1.67 · 逐模型详情与输出上限

基线 642a3b2324c332613c32229c5e3815a2cf913c9d 为 0.1.66 的合并提交。上一阶段修订 140f3fd2913c8ba487d9d11d6aa6c4a4f6abba9c 已通过独立复审和 GitHub verify 52519681621。以下均使用隔离设备、合成身份和临时工作区。

### 首轮候选的渠道、权限与协议

- Android 受管 DeepSeek 账号及兼容密钥渠道可查看模型详情和设置输出上限。设置独立于安装的助手。对临时目录查询限定编辑来源、连接、权限与有效期，拒绝过期表单和陈旧目录。未由供应商声明的能力显示未知。模型设置与原有凭据分开加密，切换地址或密钥不沿用旧限制。
- Magpie 转译与出站上限的 Go 测试八组通过。覆盖 Chat、Responses、Messages 和 Gemini 请求，保留较低原始限制，冲突的限制、非法值、无效配置和超限请求均在本机失败。CLI 共享网关 136 项与桥脚本 2 项定向测试通过。单独对照旧版 32 个未配置上限的请求与两项 12 MiB 边界测试通过。这些为本地协议检查，未以此推断官方平台登录或计费。
- 首次 Flutter 相关测试 125 项中 3 项因合成回复缺少协议版本未通过。补齐模拟数据，定向重跑详情与模型选择 19 项全部通过，六个文件静态分析通过。联调前 JVM 135 项通过。合入 0.1.66 修正和拒答提示后，Modern debug、仪器包和定向 JVM 一起编译 265 秒，140 项通过，无跳过。包括 Responses 同时有输出文字和拒答块的情况，测试不再误报成功。
- Pixel_7_API_34_arm64，Android 14。调试包 com.tanuki.modern.rewrite.workspacecheck，SHA-256 26368e30dbf8ad1f4a87e4fa52b8d28cf217b4be0bee58085e119e33bb584ede。ChannelUsageDeviceTest#isolatedLedger 用时 1.205 秒。Android 运行实际 Go 转译器，回环 HTTP 逐条检查 5 次合成请求。模型一上限 37，模型二上限 128，原请求仅 64 时第二个模型发送 64。三次成功，结构化拒答和 429 各一次，已知 18 Token。检查暂停、撤销、删除与加密保留。

### 首轮候选的真实模型联调

官方 Codex 和 Claude Code 分别通过安卓受管账号链路打开临时普通网页、读取并复述随机文字，耗时 23.228 秒、18.377 秒。每次设两个合成身份，同名模型仅第二个账号设 768 上限。各自验证授权、三次出站请求上限、用量归属和浏览器回执。限额由 Android 实际转换后在发给授权测试服务的请求中执行。共 6 次真实推理，均用本机测试服务的 deepseek/deepseek-flash。两次浏览器临时数据清理和两次残留核对通过。未接触个人登录信息。

### 首轮候选的安装与实际界面

assembleModernRelease 用时 248 秒，APK 为 Android ARM64 开发签名 com.tanuki.modern.workspacecheck，版本码 72，minSdk 26、targetSdk 28。内部包 54,241,451 字节，SHA-256 为 ca500139f0629c357ae5c6f297348c6f718e967ae0cf74e80b9a93e35b87b214。核对证书、原生资源、Magpie 和许可。从已复审的 0.1.66 覆盖安装，用户标识和首次安装时间保持不变。冷启动单次 TotalTime 1750 ms，不用于宣称性能提升。

实际使用签名包，经「登录 / API Key → 按渠道 → ⋮」检查原有 Model-Lab。合成回环只收到一次模型目录请求与四次用户主动的模型测试。

1. 首次测试正文和拒答同时返回，弹窗显示模型拒绝回答。模型目录尚未同步时，页面明确显示未知。
2. 模型一设置 37 后实际请求上限为 37。模型二仍为原测试值 96。刷新渠道目录并保留原密钥，选中的两个模型仍在，已保存上限未丢失。
3. 目录模拟声明 8192 上下文、128 最大输出和工具支持。模拟器界面分别显示并标注来源，输入 129 拒绝保存。恢复默认后重试模型一，实际请求回到 96。
4. 用量页保留旧候选与本次全部 7 条测试，成功 4、失败 3，已知 72 Token。临时服务已退出，反向映射已移除。

未验收真机、真实个人账号授权和扣费、所有供应商的实际目录、每款 CLI 的端到端上限与远程设备。未给任意外部程序增加自动切换模型或代扣费的能力。

### 复审修正和第二轮验证

首个候选 e11d4c22f2497df58dc57023f73226f19ad32138 通过 [GitHub verify 52526120842](https://github.com/leezzou/tanuki/actions/runs/52526120842)，独立审查发现两个缺口，未公开该候选。

- DeepSeek 账号目录暂时为空再恢复。先复现输出上限 37 丢失和历史请求从 1 变 0。授权版本仍随可用性改变，设置和用量单独按凭据版本管理。更换凭据、退出账号不继续使用原设置。首次联编因测试缺少导入中断，随后 188 项中有 1 项首次拉取模型的测试失败，修正首轮版本继承规则后，定向 JVM 188 项全部通过，无跳过。
- 工具回合重组前的思考预算。Node 新增的两个场景先失败，修复后 model-gateway 138 项通过。在 Android 14 ARM64 运行实际 Ubuntu Node、应用内 JS、受管密钥出口和 Go 转译器。第一次合成测试所用临时票据长度不符合网关要求，改用一次性 UUID 后 RebuiltBudgetDeviceTest 通过，用时 1.099 秒。Gemini 请求最大输出 4096，用户上限 256。预算 1024 和 256 两次都本地拒绝，无 HTTP 请求。预算 128 时仅一次出站，限额为 256，回环按预期返回合成 429。用量仅计一次。
- 调试应用 SHA-256 为 ae5823841064a02900d771b90dd8454c79564cee11f0299710407af965615af0。隔离账本重测通过，用时 1.841 秒。
在同一模拟器运行两款官方 CLI，调用获准的 deepseek/deepseek-flash 测试服务。

- Claude Code 打开、读取临时测试页并完成回答，18.465 秒。Codex 首次在导航后第二次模型请求失败，原记录不足以归因，未将其归为 403 或通过。测试增加仅记录请求阶段、状态及代码行号的诊断，没有放宽检查。Codex 重测 21.563 秒通过。两个成功回合共 6 次真实推理，请求每次带 768 上限，未串用另一账号的配置，逐项核对用量及浏览器标记。
- 另一次 Claude Code 测试 16.168 秒。前两次真实推理执行打开和读取，第三次在工具结果回传时注入 403。确认呈现模型请求被拒、用量归属正确、不重发该任务。这个 403 是受控测试，不能说明个人账号拒绝的具体原因。三组成功验证后分别清理隔离页面并验证无残留。

第二轮 assembleModernRelease 用时 249 秒。Android ARM64 开发签名 com.tanuki.modern.workspacecheck，版本码 74，minSdk 26、targetSdk 28，54,243,267 字节，SHA-256 为 e0fd7e32f98ee3dd01db17898130ec2b2b912b5c7038e42b7f5ee78182608726。核对包名、证书、原生资源与许可。因并行测试局域网功能，内部版本码 73 对应预览 0.1.68。按真实版本码 73 → 74 覆盖安装，未降级或清空数据。启动记录 TotalTime 1630 ms。签名应用内看到原 Codex 会话、Model-Lab 的两个模型、四个可见助手与八条用量（七次模型测试和一次 Codex 回合，已知 72 Token）。未做个人账号与真机验收。

## 2026-12-29 · 豆芽 0.1.66 · 渠道用量与健康

基线 488338cbe101640c595073f53a4f6965907267a6 是 0.1.65 的合并提交。上一版电脑端修订 8c35d3b2afc32139181b0ee53858c20a1d9ad833 已独立复审，Host platform 52512345856 的三平台九项检查通过，GitHub verify 52512345867 也已通过。测试使用隔离应用、临时目录和合成身份。

### 计数准确性与界面

- 本机定向 Flutter 六个文件共 176 项通过。包括渠道用量、按账号分配、登录授权、可选模型与渠道切换，分析五个相关文件无问题。检查浅色明细、深色大字、无记录和受限渠道的组件截图。
- 首轮构建和定向 JVM 共耗时 282 秒，163 项中 160 项通过。UsageRoutingTest 三项检查对象引用，启用 JVM 断言时协程会为恢复异步堆栈生成异常副本。改为校验相同对象或相同类型、消息且直接原因是同一原异常。仅改测试文件，增量完成 assembleModernDebug、assembleModernDebugAndroidTest 并重跑该类 4 项，61 秒全部通过。没有重跑全量 JVM。覆盖四种协议、SSE 分段、重复及缺失用量、超时和取消、撤权、加密损坏与旧请求迟到。
- Android 14 ARM64，Pixel_7_API_34_arm64，emulator-5582。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 4113e5094320e7cd7a0c59f20008180a8b733a2f1ba7c094b0b84ab1a4f37e6d。ChannelUsageDeviceTest#isolatedLedger 通过，1.351 秒。四次合成 HTTP 推理含一次主动测试，三次成功一次限流，输入 12、输出 6、总计 18，另一次未报告。核验按助手和模型分组、重新打开、撤权、暂停、换渠道、删除、密文和统计窗口。

### 两个账号与浏览器工具回传

每个场景用两个独立的合成 DeepSeek 登录身份，获取模型后只分配第二个账号。实际使用官方 CLI 和测试设备的独立 WebView。页面是临时生成的内存测试页，要求模型主动调用打开及读取，检查工具回执和随机文字。端侧走 Messages 和流式回复，回环将经过筛选的请求交给获授权的本机模型服务，使用 deepseek/deepseek-flash。未读取个人凭据或订阅数据。

| 场景 | 真实模型请求 | 端侧请求归属 | 仪器用时 |
|---|---|---|---|
| Claude Code 打开并读回 | 3 | 已选 3 次成功，另一个 0 | 18.670 秒 |
| Codex 打开并读回 | 3 | 已选 3 次成功，另一个 0 | 22.616 秒 |
| Claude Code 回传工具后受控拒绝 | 2 | 已选 2 次成功、1 次 403，另一个 0 | 16.206 秒 |
| Codex 回传工具后受控拒绝 | 2 | 已选 2 次成功、1 次 403，另一个 0 | 19.317 秒 |

四项均通过。两项拒绝由测试服务在确认真实工具回传后、第三次请求送往上游前注入。界面事件明确区分浏览器已接收指令和 DeepSeek 拒绝，没有提示重登。退出 CLI 后复核未重放，两个账号仍登录。每个场景另起两个进程删除和复查临时浏览器资料，八项均通过，临时反向映射已移除。未复现个人账号在真实第三方网站操作后的供应商 403，无法据此判断其根因。

### 首次候选的升级和入口

assembleModernRelease 用时 257 秒。Android ARM64 开发签名 com.tanuki.modern.workspacecheck，版本码 71，minSdk 26、targetSdk 28。初始候选 54,201,939 字节，SHA-256 为 f45babd322f130d068306a3090a5ddbfe9de185ab41544a089f49f61c35c33c8，未公开发布。签名、Magpie、原生资源与许可核对通过。从 0.1.65 覆盖安装，应用身份、首次安装时间、测试渠道、Codex 选择和原先分配保留。单次冷启动 TotalTime 2233 ms。

实际从发布包点「账号与模型 → 按渠道 → ⋮ → 用量与健康」，先看到无记录。使用合成服务分别测试同一渠道的两个模型，第一次成功并上报 11 输入、1 输出，第二次 HTTP 403。页面显示测试 2、推理 0、成功 1、失败 1、已知 12、未报告 1。刷新、今天、近 30 天、按助手及展开详情均无额外模型请求。确认临时回环、反向映射已清除。

未测试真实手机、个人账号扣费、云端余额同步或设备之间的账单合并。本版不导入升级前的历史请求。

### 复审后的拒答与缓存计量

初始候选 2c66975caba8a537b7bee1c8f23781ead8cdad4b 通过 GitHub verify 52516440491，独立审查仍发现两项计量问题。增加测试后 22 项中 2 项先失败。修正后 22 项全部通过，覆盖 Chat、Responses、Messages、Gemini 的显式拒答、缓存写入分项和工具参数同名字段。用量页静态分析及 15 项 Flutter 定向测试通过。重新构建 Modern debug 及仪器包用时 284 秒，五类 JVM 测试 54 项通过，零跳过。

新版隔离调试包 SHA-256 为 d2e175c4e315078d8c117d6e6d99eb38fa33f96c022e02962ab4997779c00688。再次通过设备计量测试，用时 1.101 秒。沿用上述两套合成账户和真实 WebView，再以 Claude Code 执行两次真实推理，工具回传时受控返回 403，验证不重放与归属，用时 17.807 秒。Codex 三次真实推理读回页面随机文字并核对计量，用时 21.844 秒。两次清理和两次残留检查通过。这五次请求与初始候选十次分开记录。

修正后 assembleModernRelease 199 秒。最终包 54,203,091 字节，SHA-256 为 aea1795285723e91434ad51ce91538e9906d66e84d877c14dd87a6d559c35a05。同一证书、包名和版本码，覆盖安装前一候选，应用身份与首次安装时间不变，冷启动单次 TotalTime 2011 ms。进入首页确认原渠道、Codex 和两个模型仍在。经「测试模型」发送一次合成 SSE，HTTP 200 同帧返回 delta.refusal、stop 以及 11 输入与 1 输出，未重试。「用量与健康」显示模型拒绝回答，保留之前两次测试，共三次测试、成功一、失败二、已知 24，未报告一次。独立测试弹窗本身仍将该类失败合并为“模型服务返回错误或回复中断”，安排在模型详情阶段统一。临时服务已退出并移除映射。

## 2026-12-29 · 豆芽 0.1.65 · 电脑端独立启动与扫码引导

基线 47f5031a3469da6d88207c4ae25ea84da666bfff 是 0.1.64 的合并提交。上一版最终提交 55fc07365e0f3a7b69bbb67f801ddc867765c33a 经独立复审，GitHub verify 52507150580 成功。测试仅使用隔离目录、获准的模拟器和合成账号。

### 电脑端和发布链

- 自研 host-service 沿用受限源码清单，捆绑上游 Node 24.24.0 和 npm 11.21.3。普通用户不必另外安装 Node。权限仍在电脑上单独确认。Windows、Unix 入口各自使用同一目录下的运行时。
- Python 运行 host-service/test/portable_package_test.py、scripts/test-publication.py、scripts/test-app-release.py、scripts/test-merge-release.py 分别通过 4、27、35、47 项。旧实现上复现版本化附件清单错误，再核对旧发布重试与 14 份新附件。
- scripts/test-publication-runtime.py --cache <官方归档缓存> --packages <六包目录> 对候选逐平台复算 Windows、macOS、Linux 各 x64 和 ARM64。核对已固定的原件、运行时树与公开内容，六包通过。独立复核各入口与源码，Windows 批处理按 CRLF 比对。
- python3 -B host-service/ci/build-portable.py 在 Mac ARM64 普通用户、Docker 内 Ubuntu ARM64 无外网普通用户上通过，分别打包、自校验和实际启动。测试 PATH 无全局 Node，解压路径含空格和汉字。执行内置 Node、npm 和帮助，确认回车退出及输入 p 前未监听。版本查询用合成助手，核对回环邀请、TLS 指纹、权限、撤销和端口释放。另见下方真实 Codex 验收。

### 手机引导和跨设备会话

- Android 14 ARM64，Pixel_7_API_34_arm64，emulator-5582。assembleModernDebug、assembleModernDebugAndroidTest 和 testModernDebugUnitTest 定向 ComputerDownloadTest 共 248 秒，3 项通过。调试包 4aa1a936d7b4f95af53db9849e6ffaa601c2b36b3ad5f1ae995065d1b246f10c。ComputerConnectionDeviceTest 定向 6 项全部通过，64.725 秒。覆盖 6 个下载入口、已有电脑跳过下载、窄屏、保留 SSH 地址与 SSH 地址卡。实际打开发布包，走到 Mac 的「Apple 芯片」和「复制电脑端下载链接」，保留安全弹窗的截屏保护。
- 在 Mac 便携包内发现并启动官方 Codex 0.180.0。使用临时项目和新 HOME，隔离 Responses 回环只接受两条指定问题，第二条须带第一条回执。文件、安装申请、终端默认关闭。把电脑终端实际生成的二维码按黑白格转为临时图片，手机系统选择器「从图片识别」，逐字核对应用呈现的证书指纹与此次临时证书，然后「确认配对」。模拟器通过 ADB 反向映射到 Mac 本机回环。连续两轮均读到指定回执，实际发生两次合成推理请求。
- 发现完成后仍展示「正在处理」。新增回归在原界面复现，修正后 flutter test --no-pub test/network_chat_test.dart 共 32 项通过，flutter analyze 定向两文件无问题。保留授权拒绝及变更记录，只有本轮最新重试提示在运行时显示。手动断开后覆盖安装修订包，重连原设备并打开最近对话，两条历史和回复均恢复，旧提示消失，模型请求仍为两次。执行「撤销并移除」后退出电脑程序，临时图片、测试 HOME 和反向映射均已清理。
- Android ARM64 开发签名 com.tanuki.modern.workspacecheck，版本码 70，minSdk 26、targetSdk 28。初次 assembleModernRelease 201 秒，Flutter 修订后增量 46 秒。最终包 54,143,471 字节，SHA-256 为 2c4e0d1273ba2b6b7215dd0d2c964bf8212607383ac70ace16d84eb03b5d0be0。签名、Magpie 和原生资源检查通过。从 0.1.64 到 0.1.65 再到修订版两次安装身份与首次时间相同，冷启动 TotalTime 2256、1574 ms，仅单次观测。

未测真实相机扫码、家庭局域网、跨公网、Root、Windows 图形桌面、Mac 从浏览器下载后的系统安全提示。此处的 Codex 用真实 CLI 和合成推理，未在桌面上使用私人账号或计费渠道。

### 电脑端证书兼容性修订

- 首次平台检查 52510654497 中 8 项通过，macOS 15 便携包的 TLS 初始化失败。本地复现于 Python 3.14 和 OpenSSL 4.1.1，Python 3.9 和 LibreSSL 2.8.3 未复现。原证书没有主机名，新增主机名回归在旧实现失败。
- 新建的电脑身份使用带 douya-host.localhost 域名的自签名证书。Unix 使用临时配置，Windows 使用 .NET SubjectAlternativeNameBuilder。仍以配对时核对的指纹验证主机。实测先用旧程序创建身份再换新程序，原 Host ID 和指纹不变。
- 修订后 node --test host-service/test/service.test.cjs 共 6 项通过。macOS ARM64 的两套 TLS 环境均通过 portable.py --run，离线 Ubuntu ARM64 容器也通过。重做一次 Mac 便携包到手机的图片配对、证书确认、官方 Codex 两轮合成任务及撤销，观测到两次模型请求。已清理临时图和测试端口。此次修订未改 Android 代码，沿用以上签名包。

## 2026-12-29 · 豆芽 0.1.64 · 流式回复、文件差异与对话设置

基线 f2455251ad26e770c8a1e3b50c051d58e4da277d 是 0.1.63 的合并提交。该版修订经独立复核、GitHub verify 52502129378 通过。八份预发布附件摘要已核对。

### 消息与对话设置

- 本批三个组件和三个新增测试 dart analyze 无问题。在本批组件与主树逐字节相同的 Flutter 副本，执行 chat_polish、chat_controls、chat_follow、streamed_reply、native_chat、chat_layout、model_actions、questions 共 186 项以及 tool_diffs、session_details 共 10 项通过。旧版无法直接打开折叠步骤的文件差异，异常片段展开会触发类型错误。修复后 4 个新增差异用例通过。
- 测试时钟下 390 × 710 逻辑像素，18 段 Markdown 每 8 ms 加一字，共 72 次，正文组件构建 72 → 19。重复同一正文、24 次更新思考状态，正文额外构建 24 → 0。手指按住时追加四段，原位置位移 144 → 0 dp。短对话展开 6 个工具上沿最大位移 277.39 → 小于 0.001 dp。这些是合成组件对照，不能用来推断整台手机的帧率。窄屏集成测试使用应用支持的 120% 字号。
- Android 14 ARM64，Pixel_7_API_34_arm64，emulator-5582。从 0.1.63 保留数据更新至聊天候选。打开 Codex，输入区点手机图标，核对设备、助手、渠道、模型和目录，点「渠道与模型」查看两款测试模型。返回聊天，软键盘输入和收起，未发送。点顶部关闭回到新对话页。没有登录第三方订阅。

### 网关与真实 CLI

- node --test scripts/test-model-gateway.mjs 共 136 项通过。本次 9 项整包转流式回归改动前全失败。覆盖推理字段、扩展签名、用量、第二轮工具结果、非流式保留、不完整和未声明的工具、重复 ID、截断及禁止重试。独立审查发现首版没有对照本轮工具子集，补充 10 组整包用例后复现 6 项失败。修订后整组检查工具范围，拒绝夹带未开放调用的批次，强制调用时纯文本不算成功。
- macOS ARM64 官方 OpenCode 1.19.6 接合成渠道和工具。旧网关给流式客户端回一次完整 JSON，下一次请求仍是同一段输入，没有工具回执。仅改用 SSE 即正常。修复后用 JSON、SSE 分别验证文字和工具共四项。文字各一次请求，工具各三次请求、两次动作并正确读回标记。
- Android 仪器目标 com.tanuki.modern.rewrite.workspacecheck。豆芽环境没有 DSH，仅限合成项目和获授权的本机服务，未用 ChatGPT、Claude 或 Gemini 订阅。各项只允许指定 CLI，临时授权同一款 DeepSeek Flash。上游实际推理，验收中继只提交核验过的合成内容并请求非流式返回，客户端使用流式协议。审批由测试程序核对指定工具与内容后通过。

| 仪器方法 | 通过轮次的实际推理数 | 核对结果 | 仪器耗时 |
|---|---:|---|---:|
| claudeEditsProject | 5 | 两轮读项目，更新后重新读取，再提出并审批一次修正。独立固定命令复核文件 | 6.788 秒 |
| approvedCommandAndScopedRevocation | 3 | Codex 调用受限 MCP，唯一获准的固定命令对合成输入计算摘要。撤销后继续提问无上游调用，Claude Code 沿用自己的权限完成回答 | 8.426 秒 |
| geminiReadsPage | 3 | Gemini CLI 0.74.1 在独立空目录完成信任挑战。打开隔离页面、读快照并准确答出随机标记 | 20.401 秒 |
| opencodeReadsPage | 3 | OpenCode 1.19.6 在修订网关完成同一过程。三次请求依次对应导航、快照、回答，无重复执行 | 19.963 秒 |

浏览器使用真实 Android WebView 的合成页面，前两次请求不带答案。每次单独移除本次资料再跨进程确认。首轮 Gemini、OpenCode 均在一次实际推理后被本地验收中继拒绝。两次也计入测试消耗。Gemini 的回包带不可信内容边界，按上游格式修正验收解析，生产信任逻辑未改。OpenCode 收到 JSON 后没执行导航便重复提问，修复了产品网关。两者均先用离线合成响应复核再跑真实推理。验收中继拒绝不能说明个人账号曾经的 403 已消除。

- 聊天候选调试包 SHA-256 为 d315724d5da39c29b68987983159bb4f5ea8a2c6db7cee0e80ddabd9de8e891b。前三项在该包执行，最后一项在网关修订调试包 2a5046998e0a1accd97baaf264992677a9c118e485e0647a7b086e76169b760d 执行，其他协议未重复跑全套。按审查意见修订本轮工具范围后，调试包 abc67b996979a0caa1d91f19030dc069d940e4c2a740d1f932fba950dc30a31c 再跑 OpenCode 网页流程，另计三轮真实推理，25.599 秒，跨进程确认移除资料。
- 初次 assembleModernDebug 和 assembleModernDebugAndroidTest 耗时 2 分 57 秒。增加定位和合成契约后只编译仪器测试，最后一轮 53 秒。网关修订后增量调试包 10 秒，assembleModernRelease 57 秒。工具授权修订后分别为 10 秒和 63 秒。Android ARM64 开发签名 com.tanuki.modern.workspacecheck，版本码 69，minSdk 26、targetSdk 28。54,131,895 字节，SHA-256 为 d63f30ac7678d190f04555d7446fd055ede3bdbe76ddb7d5f49c9a9bcff6cc9a。签名、Magpie 和原生资源校验通过。核对同签名及摘要，从 0.1.63 到首个聊天候选再到两次同版本修订包安装身份与首次时间不变，冷启动 TotalTime 分别为 2810、1878、2594 ms。未测物理机、Root、私人账号、三平台桌面端和正式账单。

## 2026-12-29 · 豆芽 0.1.63 · 登录后直接分配模型

远端基线 765c29a9eb69527179b07a85026ace7e8bbae888 来自 PR #153。0.1.62 的八份公开附件已与修订版摘要逐一核对。Windows 2025、macOS 15、Ubuntu 24.04 分别跑通官方 Codex 对合成模型的回环和原生终端的 HTTPS 审批。Linux x64 修订后从固定摘要的原包解压 Node 与同版头文件。上版首个 SHA 的旧检查已因修订被 CI 取消。

### 账号和模型

- 首版定向构建 assembleModernDebug、assembleModernDebugAndroidTest 和 testModernDebugUnitTest，用时 4 分 34 秒。ModelGrantTest、AccountProfilesTest、AccountRoutingTest、ChannelPassesTest、CliModelSwitchTest、DeepSeekAccountTest 共 108 项通过，无跳过。Flutter 定向 model_grant、account_consent、channel_scope、model_actions 共 149 项通过。包括无环境配置、隐藏渠道只开放一个模型、已可见范围保留、过期页面、其他助手和模型不变、撤销与切换。
- Android 14 ARM64 的 Pixel_7_API_34_arm64（emulator-5582）在同签名 0.1.62 上覆盖安装。原 Codex 和合成渠道仍在。打开「登录 / API Key → 按渠道 → 分配给助手」。用原有两个模型、两个助手的合成密钥渠道为 OpenCode 明确选定一个模型。确认后可见助手变为三位，Codex、Claude Code 的默认值不变。进入「按 Agent」，OpenCode 仅列出已选的一个模型。尚未分配的 Gemini CLI 能通过空状态直接进入「账号登录」。没有接触个人订阅。
- 审查修订使已排队的确认在离开前台、切换会话或销毁页面后失效。再次构建调试、仪器 APK 并定向执行 ModelGrantTest，3 分 44 秒，11 项全部通过，包含先离开后返回的两项新回归。调试包 SHA-256 为 f7d32f0429c77c84bd564ac0b80cb5f6096bb4ec0e320bf9d959421fa9f12b1c。重新运行 switchThenRevoke，用时 7.204 秒。两次真实推理后停用，未增加第三次请求。

### Codex 真实工具任务

以下三项在首版候选执行。仪器目标为 com.tanuki.modern.rewrite.workspacecheck，调试 APK SHA-256 为 5cc46c88f273e24fce3684520aa1a5a92227a799689d7de0609770534708e4d8。在豆芽 Linux 环境未安装 DSH 时，运行 CodexWorkDeviceTest。独立的官方 Codex、手机模型网关、工具、会话和审批路径使用测试目录与受控渠道。核对已授权测试服务列出的 Flash 和 Pro 模型，再临时建立端口映射。每条测试结束撤回映射。三项合计十次真实推理，未登录 ChatGPT。

| 方法 | 推理次数 | 经过的步骤 | 仪器耗时 |
|---|---:|---|---:|
| readResumeProposeAndCheck | 5 | Flash 两轮连续对话。读取测试文件，沿用前次工具结果，重新读取新版本后提议只把减号改为加号。经正式草稿审批路径写入。验证程序再通过当前后端调用固定的 grep 确认目标行只出现一次 | 12.827 秒 |
| switchThenRevoke | 2 | 同一会话从 Flash 明确改为 Pro，校验请求的模型 ID 和两轮历史，未改全局默认。停用后再发送，草稿保留，历史不增长，本机回环与上游都没有新增请求 | 4.984 秒 |
| readBrowserMarker | 3 | Flash 指挥官方 Codex 通过受控 MCP 打开 Android WebView 中的测试页、读取页面快照，最后答出前两次请求中没有的随机标记。包含浏览器释放耗时 | 24.516 秒 |

另起两个独立仪器进程执行 releaseBrowserProfile、verifyBrowserProfile，分别用时 13.284 秒、0.252 秒，确认隔离浏览器资料已移除。以上测试均验证完成标记和仪器成功。对外只发送限定的合成内容，端侧请求为流，回环向授权上游请求非流式真实推理。工具选项有意限制。固定命令由验收程序发起，未让模型执行任意命令。网页为真实 WebView 加载的隔离夹具，未向外站登录。未验证服务内部路由、个人 DeepSeek 授权后的 403 和计费。

### 预发布包

修订后 assembleModernRelease 用时 3 分 12 秒。开发签名 com.tanuki.modern.workspacecheck，版本码 68，Android ARM64，minSdk 26、targetSdk 28。54,107,175 字节，SHA-256 为 87a96fc1a749b8dd6384b86adb80ca41c9c199e0637487e6d43d49b8c931cc33。签名、包身份、Magpie 与原生资源检查通过。adb install -r 升级核对首次安装时间、应用身份及升级前后 APK 摘要，从 0.1.62 升到首个候选后冷启动 TotalTime 1823 ms。再用同版本修订包覆盖，冷启动 2331 ms。模拟器中三份原分配仍在。选择第四位助手 Gemini CLI 的另一款合成模型，确认前回桌面再返回，点确认后仅该助手获得新默认值。没有人为在设备上阻塞存储，排队失效由 JVM 用例覆盖。未做物理手机、Root 设备或整套桌面回归。本版界面参考实测另见[对照记录](PRODUCT-REFERENCES.md)，不能计入豆芽端到端验收。

## 2026-12-29 · 豆芽 0.1.62 · 电脑终端与模型调用修复

基于 main 587d9602c2d4e98d4f3e9d67403623a9dcd327ef。上版 PR #152 的 Android 与桌面检查通过，0.1.61 八份附件摘要与本地一致。本次使用 Android 14 ARM64 的 Pixel_7_API_34_arm64，序列号 emulator-5582。仪器测试目标是独立的 com.tanuki.modern.rewrite.workspacecheck，豆芽环境中没有安装 DSH。参考应用单独安装，账号与文件没有互通。

### 模型与浏览器

- 初版调试包 SHA-256 为 34cc93a413be150b396235f769b01e46bd0dc303bf44313ec70ec1290b9f2d13。PRoot 中分别运行 OfficialCliTest#localGatewayTurn，在获授权的本地模型服务调用同一款 DeepSeek Flash。两种模型清单接口均能查询到三个选项，只选定具体模型，未启用自动路由。每个助手使用独立临时配置。下表为单次真实文字任务，首条答复和完成均从该次测试计时点起算。没有复用个人订阅。

| 官方 CLI | 首条答复 | 完成 |
|---|---:|---:|
| Codex | 4877 ms | 6192 ms |
| Claude Code | 2052 ms | 2120 ms |
| Gemini CLI | 10068 ms | 11225 ms |
| OpenCode | 4542 ms | 4594 ms |

- Claude Code 的 BrowserLoopbackDeviceTest#claudeReadsPageMarker 通过。真实模型三轮推理，打开和读取模拟器中的测试网页，工具结果回传后回答包含该页标记，耗时 4425 ms。回收了测试配置。这不能证明用户个人登录渠道上的 403 已经消失。
- SharedChannelDeviceTest#codexAndClaudeKeepPinnedModels 与 #deepSeekUnauthorizedOnlyBlocksSharedLogin 分别通过。两助手固定到各自模型并发调用、暂停授权、错误类型为 text/plain 的流、403 与 401 的影响范围均以合成上游验证。Node 的 test-plan 与 test-model-gateway 选定回归分别 21 与 20 项，包含工具调用后才出现的上游错误。未将文字、工具及合成请求合计成全流程。
- BrowserColdStartDeviceTest 首次手动可见 5416 ms，工具首次调用 70 ms、可见 3349 ms。整页截图、尾部像素和 AI 缩放测试通过。DshCookieIsolationTest 使用合成凭据通过三项。TaskCenterDeviceTest#watchStopAndRouteAnApproval 通过。

### 电脑、终端与切换地址

- 在独立的 macOS ARM64 测试目录，电脑端 node --test 最后一轮 220 项中 218 项通过，两项实际 CLI 回环另行启用并通过。Qwen Code 0.32.0 和 OpenCode 2.6.7 调用合成模型。ci/platform.cjs --pty 实际安装 node-pty，验证了 macOS 的原生 PTY 与 HTTPS 审批。新增并发探测另测 29 项，计数有重叠。六项合成慢查询的调度时间一次由 46.51 秒降到 15.50 秒，单项延迟 120 ms 的五次中位数均为 121.7 ms。真实电脑耗时还受 CLI 和网络影响。
- 在 macOS 真实 TTY 下用合成助手和网卡检查简化配对。只有一个常用地址和一位助手时，从七次输入简化为项目路径与确认两次。未用实体手机扫码。
- scripts/test-desktop-hosts.py --clean-base-emulator emulator-5582 --codex 初跑在 restart-address 失败。Android 加密存储把修改地址也视作重新绑定。改为持锁核对旧身份及地址后只替换地址，常规保存仍禁止改变绑定。修订调试包 SHA-256 为 fa22be04d1238922411c66103aba2b5c5d69beeb0365a04d0e931744cde65361。重跑两个本机 HTTPS 服务、官方 Codex 合成模型、改端口、拒绝冒名主机、掉线补读与终端授权代次检查通过，模拟器网络已恢复。此处的终端为内存回显，真实 PTY 见上项。
- JVM 首轮 48 项通过。修订版选定 HostVaultTest、DesktopAddressTest、ModelProbesTest 共 27 项，26 项通过，1 项断言错误。改用等价绑定比较解密后重建的对象，单独补跑该用例通过。Flutter 修复终端路由、尺寸和登录入口后，desktop_terminal_test.dart、network_chat_test.dart 共 54 项通过。

### 交付与性能

开发签名 ARM64 预发布包 com.tanuki.modern.workspacecheck，versionCode 67，minSdk 26，targetSdk 28。构建 4 分 19 秒，54,093,563 字节，SHA-256 为 2ce27e480061d737d6e5027376d0f0957a4910738e0bc9a663f986c836540077。通过 APK 原生组件和 Magpie 打包检查。确认发布包签名与上版一致，adb install -r 覆盖 0.1.61，核对安装前后摘要、应用身份与首次安装时间。冷启动成功，仍显示原 Codex 与合成模型。三次 am start -S -W 的 TotalTime 为 1393、1374、1578 ms，中位数 1393 ms，0.1.61 为 1518 ms。期间另装参考应用并在测量前停止其引擎。样本少，不据此推定普遍加速。未验证物理手机、Root 容器、跨公网穿透、个人付费渠道与实体多电脑。

### 电脑平台实测与修订

PR #153 第一轮在 Windows 2025、macOS 15、Ubuntu 24.04 通过了官方 Codex 回环。Windows 和 macOS 的原生终端、HTTPS 授权通过。Ubuntu x64 在校验安装环境时退出 48，日志无法确认是哪项输入不满足要求。在本机 Ubuntu 24.04 ARM64 临时容器中，普通用户使用官方 Node 22.23.5、g++ 13、隔离 HOME。允许组写入头文件目录时复现同一失败阶段和退出码。使用经过校验的原始权限后，同一份电脑端通过 terminal-install 6 项、terminal 15 项、terminal-wire 12 项，含真实 node-pty 和 HTTPS 授权。

已将 Ubuntu 的终端 CI 调整为下载经固定 SHA-256 核验的同版 Node 与头文件，独立解压到私有目录，避免共享工具缓存影响。电脑端本身的权限、完整性和版本检查不变。修订只涉及 CI 与记录，复用完全相同的 APK 和电脑端产品文件。最终 x64 结果以本次 PR 最新提交为准。

## 2026-12-29 · 豆芽 0.1.61 · 跨设备协作与开机启动

### 基线及参数

合并 PR #151 后远端 main 为 7002a6a1bd47d44dada30d68eeccbfd1671199c2。[0.1.60](https://github.com/leezzou/tanuki/releases/tag/v0.1.60) 的八份附件与本机摘要一致。PR 的 Windows 2025、macOS 15、Ubuntu 24.04 托管环境均通过官方 Codex 回环。Android 构建、JVM 和 lint 通过。在未安装 DSH 的 Pixel_7_API_34_arm64（emulator-5582，Android 14 ARM64）上验证。仪器测试面向独立的 com.tanuki.modern.rewrite.workspacecheck，首次候选调试应用 SHA-256 为 e59044c00bfa97552c8e954667321475ec78f7d1969b605acd0d06198f170dfb。

### 协作

- 运行 scripts/test-host-network.py --clean-base-emulator emulator-5582 --team。手机运行官方 Codex，模型用合成回复。配合两个临时 SSH 测试端点，三份分工分别投递。切换设备后，验证回复、草稿、会话归属和三份协作结果。首次把本机 ADB 的 HOME 一同隔离，设备名为空，尚未派发就被拦截。已改进模拟器名称校验，保留 ADB 原有环境，合成端点继续使用各自的临时目录。
- 运行 scripts/test-desktop-hosts.py --clean-base-emulator emulator-5582 --codex。用一台 Mac 上两套独立 HTTPS 测试服务，验证配对、两台设备同时执行、跨设备审批、断线补读、撤销配对、协作派发和结果。第二台以官方 Codex 连接合成模型。两次设备测试期间关闭外网，测试结束恢复模拟器原网络。未接入两台独立物理电脑。
- Android Debug 应用与仪器 APK 编译成功。首轮发现 4 个仪器文件仍按旧签名传入 lambda，已改为显式 spawn 参数。testModernDebugUnitTest 限定 TeamPlanTest、TeamPortsTest、TeamControlTest、BootActivationTest、AgentLaunchTest、LocalAgentLeasesTest，64 项通过，无跳过。覆盖单成员取消、授权变更、同目录冲突、限时预览、断线、阻止重复投递、开机启动和本机准入。Flutter 定向执行 team_board_test.dart、workbench_team_test.dart 共 21 项通过。

### 修订验证

- 首次独立审查后保留草稿、不发布首次候选，取消被替换的旧提交构建。补上断线补读、取消失败和 DSH 实际提交冲突三处回归。TeamControlTest 先观察到三处失败，修复后单独运行 20 项通过。DshSubmissionGateTest 独立运行 3 项通过。合入后重新构建调试包、仪器包并执行 28 项 JVM 定向测试，均通过。修订后调试应用 SHA-256 为 94598b2ecd960ba378970f89338d0b81e8b977fccea2d0a594f07022f2a8a27b。
- Flutter 协作面板首跑 19 项通过、1 项失败。修复同步判断后补跑失败用例通过。再次运行双 HTTPS 电脑的 --codex 场景。让第二台电脑完成任务后，在读取该任务事件时模拟一次连接中断，验证任务工作目录仍被占用。暂停、重连后只读原答复，得到预期的第二条消息，无重复投递。测试网络已恢复。没有安装 DSH，DSH 的拦截仅作 JVM 验证。

### 开机、构建及覆盖安装

- 在设置中依次打开「开机检查环境」和「开机启动环境」。确认设备空闲后，执行 adb -s emulator-5582 reboot。系统开机次数从 2 变为 3，豆芽收到系统广播，记录一次启动尝试。上次开机状态最终为 ACTIVATED，启动方式为 TAWCROOT。手机界面显示「上次启动 · tawcroot 已启动，按需运行」。空闲后未发现残留的 Node、tawcroot、PRoot、DSH、Codex 或 Claude 进程。关闭开机检查后两个开关均关闭，启动目标已清除。未清空模拟器数据。
- 首次候选 assembleModernRelease 用时 5 分 17 秒。由 0.1.60 [覆盖安装](APP-UPDATES.md)并冷启动一次，系统报告 2,327 毫秒。原先选择的 Codex 和合成模型仍显示在首页。最终候选 assembleModernRelease 用时 4 分 16 秒，以相同版本码 66 再覆盖安装，冷启动一次为 2,686 毫秒，两次安装的应用身份和首次安装时间均保留。数字为单次观测，无性能提升结论。
- 最终候选核对开发签名、包名、目标版本、原生程序与 CLI 资源，APK 共 54,040,851 字节，SHA-256 <code>ac4623505ab2278d68e0fb51ff6204d597f7a5f78d6c674d4ec9836ed941eacf</code>。
- 电脑端源码和协议无变化。未重复本机全量 JVM、Flutter、完整 lint 或跨系统官方 CLI 矩阵。远端检查以对应 PR 为准。未验收 Root 真机、各厂商后台策略、公网弱网、个人账号扣费或手机进程被杀后自动还原协作面板。单人取消、权限变化和模型路由以定向回归为依据。

## 2026-12-29 · 豆芽 0.1.60 · 任务、审批与电脑助手管理

### 范围和基线

基线为 b6c8cd16aff3a6c14ee6b7ef0a0a9113fc997bc2，已合并 PR #150。[0.1.59](https://github.com/leezzou/tanuki/releases/tag/v0.1.59) 的五个托管任务成功，八份公开附件与本机摘要一致。本次沿用无 DSH 的 Android 14 ARM64 专用模拟器 Pixel_7_API_34_arm64，emulator-5582。仪器目标 com.tanuki.modern.rewrite.workspacecheck 与发布包分开，调试 APK SHA-256 为 ba9fec29f48510087ed288dc886f4dfec09f49443379c15f04a18af65d65d994。电脑端为本仓库独立实现。

### 发现的问题与回归

- 模型测试曾把文字增量后的 [DONE] 当成所有协议的终态。用缺少 response.completed 的 Responses 回归复现，四种流式协议各自检查完成事件。单独 JUnit 9 项通过。
- 旧归档和新分支重放历史时触发一轮完成，应用每重启一次就多一组已完成任务。模拟器和 JUnit 均复现。改为仅重建消息和预览，保留原时间，不触发新轮次。第一次修正遗漏自定义 CLI 分支预览，完整 JVM 最初 2,756 项中失败 1 项。补回预览后归档、消息交付与模型切换 38 项通过。
- Android 自动分组会新增系统摘要。第一轮通知测试将其误判为重复投递。修正夹具后检查实际通知的标识和投递时间，重复更新五次都不变。真实前台服务的启动、通知隐私、定位、过期票据、静音和常驻通知停服通过，操作不自动审批。真实设备上的消息机密性和系统省电策略未验收。
- 电脑端曾在旧 Codex 仍退出时报告归档完成，手机立即恢复收到忙，模拟器停在 restored。用延迟关闭的适配器复现。改为先提交数据库，等这个会话释放后再返回，重新检查撤权。期间其他会话仍可使用。会话历史 13 项通过，修正后两次单独重跑和最终调试包再跑一次均通过。

### 本版实际结果

- 使用预览构建脚本构建 ARM64 调试包和仪器包。最后一次编译 2 分 1 秒。Android 的 testModernDebugUnitTest 共 2,756 项通过，无跳过，lintModernDebug 为 0 错误、130 警告、2 提示。两项合计 4 分 57 秒。Flutter 分析无问题，97 个源文件格式通过，847 项测试通过。以上数字包含本地全量检查，后续增量修复优先检查受影响模块。
- Node CLI、模型转换、账号、MCP、安装和 SSH 共 240 项通过。客体 PTY 19 项通过。电脑端全套 154 项通过，其中包括 macOS 上隔离配置的官方 Claude 回环。合并发布、应用打包、脱离 Git 的发布源码和上传检查脚本分别通过 47、34、14、23 项。RPC 契约和原生能力清单检查通过。
- Android 调试包验证通知、模型网关、目录共 5 项通过。连续两次重启应用，任务记录摘要相同，未生成新任务。首次调试版测试时写入的历史行仍在专用测试盘，未删除历史数据。
- 运行 scripts/test-desktop-hosts.py。用同一台 Mac 上两个隔离的 HTTPS 服务接入 Android，验证配对、并发、审批、文件传输、停止其中一台、断线补读、未读、归档、恢复和撤权。两次场景分别为合成助手、第二台使用官方 Codex 和合成推理。断开模拟器外部网络，仅用回环，结束后恢复网络。未使用两台独立物理电脑。
- 运行 scripts/test-ssh-team-device.py。回环自测和 Android 端各一次通过。一个 SSH 连接上同时运行两个合成 CLI，经实际桥接完成三轮，并核对终端尺寸、回显和通道回收。另用 macOS ARM64 的官方 Claude Code 2.1.358 和 Gemini CLI 0.74.1，经加密 SSH 和从实际编译类生成的远程命令连接独立合成 API。逐项核对文字、续聊、换钥拒绝旧连接、移除授权、拒绝工具调用。不使用订阅。
- 经用户指定的回环服务与 DeepSeek 测试模型，Android PRoot 官方 Codex、Gemini CLI 首个回复分别耗时 15,685 和 15,182 毫秒，完成分别为 17,365 和 15,434 毫秒。来自 OfficialCliTest.localGatewayTurn，单次结果含推理时间。用 BrowserLoopbackDeviceTest 测试 Claude Code 请求页面、读取快照并返回临时标记，3 次请求后 11,188 毫秒验证通过，24.457 秒仪器结束，另行验证临时浏览器资料释放。只用合成页面，未读取真实账号、个人资料或第三方订阅。未复现用户原账号遇到的 403。
- 开发签名包 53,936,563 字节，SHA-256 <code>e000e650f7975cd352c453b2924334234752c010957c4b79eb0c3e3bc112d08e</code>。在保留原安装的情况下完成[覆盖升级](APP-UPDATES.md)。本轮未测真实用户计费、跨互联网弱网、Root 真机、所有 Android 仪器及各厂商后台限制。
- 同一 SHA 3e57e493804cf0cb94c1bc94fe1db0ddbcbfe9fe 在上版触发了三次 Android 和脚本工作流、两次电脑端矩阵。本版将两套工作流的 push 目标限制到 main，保留 PR、必要的合并确认和手动运行。检查两份 YAML 和实际差异，CI 结果以对应 PR 的检查为准。
- 预发布 Gradle 构建 3 分 43 秒成功。外层临时命令在打印末尾摘要时退出 1。已单独复查构建日志、签名检查结果、实际输出与交付 APK 字节摘要，二者一致。覆盖安装后首次冷启动 2,186 毫秒。这是单次读数，未做统计比较。

## 2026-12-29 · 豆芽 0.1.59 · 账号和模型网关

### 范围和基线

从 58e06dbccb29c56d41b971ec3277868df5d3407c 开始，已核对 [0.1.58](https://github.com/leezzou/tanuki/releases/tag/v0.1.58) 对应 PR #149，五个托管任务成功，八份附件校验通过。复用 Pixel_7_API_34_arm64 的专用无 DSH 测试盘，Android 14 ARM64，emulator-5582。调试应用 com.tanuki.modern.rewrite.workspacecheck 运行仪器，开发签名预发布应用 com.tanuki.modern.workspacecheck 单独核对覆盖安装。保留安装和项目，不读取个人凭据。具体使用步骤和请求授权边界见[账号、模型和 Agent](MODEL-GATEWAY.md)。

### 首轮设备检查

- 调试 APK 的 SHA-256 为 `e462249fcc839c5b37955ed6c44e4c961ec5de839d571286f64a4e85248f6042`。覆盖旧调试版前后检查运行目录、工作区标识和官方 CLI 链接，合成渠道两个模型仍在。页面实际选择「登录 / API Key → 按渠道 → ⋯ → 测试模型」。在本机受控服务上分别让第一项由流式文字成功结束、第二项收到 403，核对发出的模型及授权错误提示。无自动换路或补发。
- [MagpieGatewayDeviceTest](../app/src/androidTest/kotlin/com/tanuki/chat/MagpieGatewayDeviceTest.kt) 从 Android 应用进程通过单次票据调用 APK 里的 Go，检查两款助手、第二个模型、模拟密钥、撤权和重复使用。与 ModelCatalogDeviceTest 合计 4 项通过。
- 实际使用的 CLI 为 Codex 0.180.0、Claude Code 2.1.358、Gemini CLI 0.74.1。分别用原协议和手机转换的 Chat 协议连接获准的本机 Magpie 服务，真实模型 deepseek/deepseek-flash 的 6 次短句回复通过。不安装 DSH、不登录这三个 CLI 的个人订阅。另以 Codex 完成测试项目的 sum.js 修复，真实模型三次返回，两个工具的结果回传和应用更改均验证。该回环只向模型开放两项工具和测试文件内容。详见[运行基准](RUNTIME-BENCHMARK.md)。
- [IndependentAccountDeviceTest](../app/src/androidTest/kotlin/com/tanuki/chat/IndependentAccountDeviceTest.kt) 验证无 DSH 的基础环境和启动、DeepSeek 匿名授权初始化及取消。独立账号的工具回传使用合成账号服务，Codex 调用 list_agent_models 后再发一轮，Claude Code 调用 ToolSearch。初次将仅覆盖旧工具的脚本用到新版 Claude 时找不到工具，更新夹具后必须从 CLI 实际声明选取并核对真实回执。没有向测试服务以外的端点发送账号信息。
- 在 Claude 已经打开合成页面后，分别验证搜索成功、拒绝、断流、401、402、403、422、503、本机票据无效和发放前撤权。检查实际浏览器回执和每条错误来源。不能由此判断用户当时的 403 是哪一个服务拒绝。
- 另在关闭测试机外网时完成 6 项。Codex 与 Claude 共享渠道且各自固定模型、运行中切换、重开会话、共享登录失效，以及两个 CLI 的项目修改测试。修改测试分别包含应用、冲突、放弃三个结局。测试后恢复原有移动数据、Wi-Fi 和飞行模式设置。在线尝试被测试前置检查拒绝，未算作通过。
- 首轮签名候选在模拟器覆盖 0.1.58 后，包名、签名、首次安装时间和应用标识不变。Model-Lab 的两模型、两助手范围保留，实看 CLI 专用登录列表没有 Gemini 或 Claude。首次启动时同时运行编译任务，系统返回冷启动 3680 毫秒，仅单次记录。

### 发现的问题与回归

- 修正了 Google 代理地址重复追加版本，以及受管 Messages 动态工具声明缺少固定功能头。两条 [KeyTransportTest](../app/src/test/kotlin/com/tanuki/chat/KeyTransportTest.kt) 在旧代码分别复现路径错误和缺失标记，修复后均通过。只有符合结构的工具变更块触发标记，文字和工具参数不会添加 HTTP 头。
- 先以七个合成截断用例复现不完整的直通和转换回复。现在即便 HTTP 状态为 200，关键结束事件缺失时也不提交待确认工具，不允许同一轮重新取票。完整请求的工具回传不受影响。
- 旧浏览器回环夹具要求从授权返回值取到密钥，无法通过新的单次票据路径。改为检查票据不含密钥和地址，并保留回环服务对实际 HTTP 认证的校验。仅清理这次新建的隔离浏览器资料，另起测试进程核实已经释放。
- 先用缺失渠道与本机 Gemini 认证冲突回归复现，确认认证冲突后不能再向这次连接提交目录信任。目录信任、项目设置与个人登录分别处理。
- macOS 独立电脑端用合成服务、本机回环、隔离 HOME 和官方 Claude Code 2.1.358 执行首次对话、关闭后续接、取消、无专用密钥拒绝、错误回复与不跟随跳转。桌面 Node 默认 99 项，显式打开官方 Claude 用例后 100 项通过，后者包含前者。重新检查时最初临时测试目录缺少 Claude，放回隔离的官方可执行文件后按原断言验证。
- 回归覆盖的本机网关、CLI、工具和账号 Node 用例共 230 项，Python PTY 19 项。Go 使用 [test-magpie-core.py](../scripts/test-magpie-core.py) 校验 4 种协议组合、预设与拒绝输入。Flutter 93 个文件格式通过，静态分析无问题，811 项测试通过。RPC 契约与 166 行功能清单检查通过。
- 发布脚本测试分别为合并队列 47 项、应用打包 34 项、源码 14 项和发布检查 23 项。初次把脚本测试临时目录放在工作树内，第二次用了 macOS 临时目录别名，均触发路径保护相关断言。使用仓库外的规范化临时路径复测通过。未启动发布队列服务。

### 隔离授权后的复测

- 调试 APK 的 SHA-256 为 `f605b7b4f65e94d4a3e52900a692a4542646acefe0a54abc23fca18051656d5f`。PRoot 下用全新空目录复现官方 Claude Code 2.1.358 的启动失败。桥强制启用额外子进程隔离时，CLI 在模型请求前因缺少 bubblewrap 退出。移除桥的额外启用要求，保留调用方的强制策略、独立配置、环境变量白名单、--bare 和临时票据。Node 合成回归先复现再通过。保持该版本个人订阅不可用。
- 模拟器上再次验证实际 Claude、Gemini、Codex 经 Chat 转换访问授权的真实 DeepSeek 测试模型，三项通过。另用 [BrowserLoopbackDeviceTest](../app/src/androidTest/kotlin/com/tanuki/chat/BrowserLoopbackDeviceTest.kt) 仅开放回环网页导航和快照。三次推理、两次工具调用得到页面临时标记。14.302 秒验证完成，27.389 秒释放，另两个仪器进程分别清理并检查测试资料不存在。未涉及真实用户网页。
- 官方隔离启动模式只声明 Bash、Edit、Read 和显式提供的 MCP 工具。旧的 ToolSearch 和任务列表夹具在该模式失败。保留独立的发现断言，新增直接工具调用路径，检查实际声明、调用 ID、回执、快照内容和推理次数。不能把直接调用当作 ToolSearch 测试通过。
- 更新仪器夹具后重新运行，调试 APK 校验值不变。直接浏览器回合 3 次请求与 3 次授权均匹配，网页只导航一次，后续快照回执含预期标记。Read 仅访问新建的合成项目文件并检查随机内容，完成后删除。Codex 的工具回合仍核对原会话继续对话。断开测试机外网后，本版再次完成前述 6 项渠道和项目回归，恢复原网络设置。
- 构建任务 assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest（单独强制重跑）、lintModernDebug 和 assembleModernRelease 通过。JVM 2704 项，零跳过，lint 无错误、129 条警告和 2 条提示。电脑端在受限回环另跑 100 项全部通过。原生应用和仪器的不同包名分别核对。
- 最终仪器更新后重跑 12 项 Claude 工具与回执测试，按导航后直接读快照、读合成文件、本机拒绝、授权前撤权、401、402、403、422、503、超时映射 504、断流和拒绝逐项核对，没有跳过。错误用例均使用合成服务。
- 最终开发签名 APK 共 53,818,511 字节，SHA-256 `ce0726b01aeaecf759c29b0df32a21bda2b7fdd3676d853534cb56d89216f133`。首次候选从 0.1.58 升级后，在同一模拟器上用最终签名包再次覆盖，安装标识和首次安装时间不变，模型和可见范围仍在，展开的专用登录中无 Claude 或 Gemini。详情见[覆盖安装记录](APP-UPDATES.md)。
- 未验收真实用户授权、用户原来的 403、物理设备 Root、弱网及全部 Android 仪器用例。此次使用的模型来自用户指定的本机测试服务。桌面 CLI 测试使用隔离的空白配置和合成服务。未读取或导入个人订阅。

## 2026-12-26 · 豆芽 0.1.58 · 电脑端与跨设备对话

### 环境与版本

- 以 9c9fd819e936eb41ec0fa25858360301fa8b0a89 为起点。0.1.57 的 [PR #148](https://github.com/leezzou/tanuki/pull/148) 对应 c2123389aadd920111e223ef85834dc87eeeb1de。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `d17b2eea58d0b2e5b81460d5819c5d4b52ec1f9b378abd1716435b1791caf83d`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 63，32,454,656 字节，SHA-256 为 `f67357477934fe404557265b9edcd7fbdaf6ec012cc1bd422f0daa08cc70a45a`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,678 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 129 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 800 项，静态分析无问题，格式检查 93 个文件未修改。

### 多台设备与会话

- [设备切换](../app/src/androidTest/kotlin/com/tanuki/chat/SharedChannelDeviceTest.kt)在 5584 使用本机 Codex、两个独立 SSH 服务和项目。校验两份主机密钥，分别发送消息，三个任务并行。切回本机和电脑时核对草稿、运行状态和旧页面操作。断开一台后，另一台收到自己的最终回复。手机、SSH 和 Bridge 为实际实现，两台服务在同一台 Mac 上运行，远端助手与模型使用合成协议。
- JVM 分开检查主机登记、连接切换、断开回收和旧授权生效范围。Flutter 验证[多设备侧栏](../flutter_ui/test/host_drawer_test.dart)的搜索、选择、展开和确认流程。没有把协议测试计为真实跨公网重连。

### 组件重装复测

在无 DSH 的 5584 测试副本中，组件回归首次 10 项有 1 项超出单步 720 秒上限。保留断言、缓存校验、数据完整性检查及回收要求，单独给真实镜像安装过程的等待增加分步计时和 1,800 秒上限。重新构建并安装测试仪器，复核目标应用摘要未变。生命周期 4 项和重装 10 项全部通过，后者合计 2,319.699 秒。以下是单次运行的后台操作等待时间，单位毫秒，不能代表真机安装速度。

| Node 卸载 | Node 重装 | Ubuntu 卸载 | Ubuntu 重装 | Ubuntu 修复 |
| ---: | ---: | ---: | ---: | ---: |
| 1,010 | 6,570 | 811 | 844,844 | 1,000,691 |

### 电脑端验收

- [Windows 的独立服务检查](https://github.com/leezzou/tanuki/actions/runs/51972925669)在重启后的目录权限处理步骤失败。以 SID 直接验证目录所有者和受保护访问规则，避免每次启动都对既有目录执行权限写入。增加菜单和服务重复打开同一专属目录的测试。本机重跑服务 4/4，整套电脑端 94/94。Windows 实际结果仍以最终工作流为准。

- [三平台复测](https://github.com/leezzou/tanuki/actions/runs/51972176793)中 macOS、Linux 通过，Windows 报配对测试失败。调整顺序，在安装 CLI 之前独立测试服务，补充 Windows 受限的失败行号和错误分类检查。

- [复核电脑服务](https://github.com/leezzou/tanuki/actions/runs/51971530684)定位到 macOS 的系统名称校验和 Windows TLS 环节。增加长域名配对、异常名称拒绝和重启后指纹一致回归。Mac 本机 Node.js 22.24.0 的服务测试从 3/4 恢复到 4/4。Windows 新建身份用系统 CNG 和 PEM，不使用系统证书库，原有 PFX 继续按原路径读取。首次 [Android 云端编译](https://github.com/leezzou/tanuki/actions/runs/51970297810) 报 Kotlin 编译器堆空间不足，已将 CI 上限从 1024 MiB 调整到 2304 MiB，保持设备侧内存参数和构建任务不变。

- [首次托管检查](https://github.com/leezzou/tanuki/actions/runs/51970297798)中 Linux 通过，Windows 和 macOS 在服务测试阶段失败。已补齐 Windows 独立测试目录的启动文件，并添加受限诊断。Mac 本机 Node.js 22.24.0 以独立 HOME 和临时目录复测服务 3/3。托管检查结果以最终提交为准。

- 复测记录。首次运行发布服务测试时把临时目录设在了工作树内，触发服务目录保护。改用工作区外的隔离目录后，发布服务 47 项、应用打包 34 项全部通过。文件导出异常测试的首次 JVM 运行未考虑协程栈恢复对同类型异常的复制，补充对直接原因和原异常实例的核对后全量重跑通过。电脑连接引导测试此前仍要求显示 WSL，已改为验证 Windows 原生助手指引并重新构建仪器，27 项连接测试与 5 项中继向导全部通过。另修正了测试驱动中 Android 仪器目标包标记的解析，核对完整执行器与包名后重新验证两台 HTTPS 电脑。以上调整只涉及测试和测试目录，未更改应用二进制。

- macOS 使用隔离的临时 HOME 与项目，在真实伪终端中运行[电脑端入口](../host-service/host.cjs)。三次均发现官方 Codex 并生成 31 行配对码，在菜单分别用 Ctrl+C、SIGTERM 和 q 退出，进程退出码均为 0，原监听端口均已关闭。此前真实 readline 在等待输入时无法结束，修正后通过[停止信号回归](../host-service/test/service.test.cjs)。

- [消息页](../flutter_ui/test/network_chat_test.dart)和[会话同步](../app/src/test/kotlin/com/tanuki/host/net/DesktopSyncTest.kt)覆盖查看旧页时拒绝发送和审批、长审批切换目标、已读水位及未发草稿。测试曾复现手机还在读旧页就能批准新操作，修正后需先回到最新。另测结束会话和归档使用独立标记。

- [手机与服务端](../scripts/test-desktop-hosts.py) 在 5584 通过两台独立 HTTPS 电脑的配对、并行执行、审批、断线补读、设备记录重载与撤权检查。两个服务都在同一台 Mac 上，一个运行官方 Codex 和回环模型，另一个是合成助手。没有使用真实个人项目、登录或账单。
- [电脑端](../host-service/test) 运行 Node 测试 94 项，含授权、会话恢复、工具、审批、目录隔离和文件传输。[手机通信](../app/src/test/kotlin/com/tanuki/host/net) 与 [Flutter 对话](../flutter_ui/test/network_chat_test.dart) 另测协议错误、跨设备选择与重复收件。打包用例分别为 47 和 34 项。
- 在 macOS 的隔离目录运行官方 Codex 0.180.0、Claude Code 和 Pi，对接合成模型。本机预检中主机清单的 15 秒读取上限曾在并发负载下失败，现按清单调用单独设 35 秒，并复跑慢清单用例。ARM64 Linux 虚拟机准备阶段先后缺少证据目录和 Main.kt，补齐输入后重跑。
- Windows 和 Linux 的官方 CLI 验收单独查看本提交 [Host platform 工作流](https://github.com/leezzou/tanuki/actions/workflows/host-platform.yml)，只以各系统上成功结束的任务为准。本报告生成时未据此计为通过。配对使用链接。断线在受控连接上模拟，未模拟物理主机断电或运营商切换。

### 基础环境与恢复

- [目录识别](../app/src/test/kotlin/com/tanuki/runtime/InstallationLayoutTest.kt)与组件回归覆盖安装标记缺失、损坏、版本冲突、重定向和恢复。已有程序、可选助手和基础环境分别校验。损坏镜像不能借旧记录标为准备完成。
- [安装进度](../app/src/test/kotlin/com/tanuki/runtime/AptProgressTest.kt)覆盖含架构限定的包名、下载后解包与配置、未知总量和迟到的计数。在两份全新环境按 200 毫秒采样面向用户的安装阶段。记录只反映观察到的阶段，短阶段未采到的标为未捕获。详见[运行基准](RUNTIME-BENCHMARK.md)。
- Android 组件生命周期 4 项，覆盖卸载时保留其他组件与数据、拒绝使用已有 Ubuntu 挂载目录作为 Node。组件重装组核对 Ubuntu 与 DSH 同时损坏后分别处理，启动排队期间撤销合成锁时不执行、不自动重试、显示版本随清单更新。Flutter 界面另测仍收到过期版本号时打开「修复 DSH」，不切走用户助手。

### 账号、模型与权限变化

- [账号测试](../app/src/test/kotlin/com/tanuki/chat/AccountProfilesTest.kt)与[手机界面](../flutter_ui/test/channel_scope_test.dart)覆盖独立模型范围、授权变化和重新获取目录。

- 在无外网的合成账号场景中，模拟暂时隐藏再恢复已选模型。验证等待重选期间未发请求、恢复后保留选择，随后检查登录过期时的共享渠道拒绝。同一账号的模型权限和连接版本均在宿主复核。
- [设置栏](../flutter_ui/test/hub_chrome_test.dart) 在不同宽度、字体和滚动位置检查返回按钮、更新入口和标题。滚动后接收版本信息不会移动下面的设置。搜索结果只保留一个更新入口。
- [终端解析](../flutter_ui/test/terminal_pressure_test.dart) 覆盖纯文本、彩色日志、宽字符、跨片控制序列和备用屏。终端完整输出、按键与 Android 显示基准单列。解析器耗时不能代替实机帧率。

### 开始对话

- [首页测试](../flutter_ui/test/phone_start_test.dart)在完整清单、唯一内置助手、明确的账号和可用模型下测试新建对话、重复点击与二次核对。同名账号、版本改变、可见范围缩小、切换主机、读取超时、已有草稿或会话时，保留用户选择，不自动转到个人登录。
- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)用触摸事件上翻合成对话。连续追加六次，最终合并消息，阅读行最大偏移 0 px，容差 3 px。点回到最新消息后核对末尾内容和操作入口。

### 后端维护

- 命令路由在 JVM 验证完整的注册表以及维护和登录限制。Android 后端组单独核对手选 Root 失效后改回自动、本机 MCP 检测使用既定桥接与 DSH 未绑定、留有 DSH 安全记录时 HTTP 独立于 npm。独立虚拟机的启动器由本版装载选择和指令构建逻辑生成。

- [停机确认](../app/src/test/kotlin/com/tanuki/chat/RuntimeStopPlanTest.kt)覆盖自动回退至 PRoot 后释放最后一份租约的判定。保留原偏好、工作区、授权和前台检查。组件重装测试临时移开 npm 入口，在没有 DSH 的环境检查已有客户端的停止、恢复、Node 命令与重启限制。未在实体手机复现原回退时序。
- [服务与更新保护](../app/src/androidTest/kotlin/com/tanuki/DshUpdateGuardDeviceTest.kt)共 8 项。停止环境、恢复任务排队、后端需要确认、更新标记未提交和最终服务状态写入失败都不能消费待恢复的切换记录。另测恢复与启动 6 项、基础工具 1 项、[组件操作界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComponentControlsDeviceTest.kt) 4 项。使用临时目录与合成状态，未对个人 DSH 安装执行降级。
- JVM 覆盖后端不提供维护能力、延迟执行时后端或版本变化、旧确认重放与手动停止、装载器选择和工具补齐的前置条件。新增单元测试随整套执行，前置的独立编译不重复计数。

- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 1,410.659 秒，Claude Code 898.545 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 27 项。其中四项覆盖窄屏高字号跨网引导、主动扫码或粘贴、无旧账号转交、过期入口和超时后切回同一网络。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 0.1.56 应用内更新至 0.1.57。核对 10 条原有会话和分助手选择，修复测试夹具的端口缺失后验证重试、历史不完整时的切换提醒和新对话的跨模型上下文。另验两次合成 SSH 登录、终端输入和清除当前配置。
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。另跑同一终端用例的 --relay 路径，以临时证书运行本机 TLS 中继与主机端。默认向导生成仅 SSH 配置，核对 SSH 主机指纹后打开并关闭三个交互窗口，全程无 DSH 服务探测。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 2503 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。厂商定制系统安装器未覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 31708 毫秒。显式撤权不会随定时恢复。
- 5582 中继向导 5 项、引导入口 3 项、安装界面 22 项、版本页与取消 6 项、文件界面 17 项、菜单与进度退出 7 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 10 项，共 2319.699 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 13 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、Ubuntu 损坏与可选助手分开恢复、重启后文件与锁复核 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 0.1.56 应用内更新至 0.1.57。核对 10 条原有会话和分助手选择，修复测试夹具的端口缺失后验证重试、历史不完整时的切换提醒和新对话的跨模型上下文。另验两次合成 SSH 登录、终端输入和清除当前配置。 | 仍需复核本版更新和不同厂商的安装器 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具、缺 npm 的已有客户端与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 模型下架与恢复、调整部分助手权限、暂停渠道、分页撤权与待重选期间禁止模型请求 | 合成 Key 与受控协议 |

### 跨设备第二阶段

| 场景 | 验证情况 | 边界 |
| --- | --- | --- |
| 1. 无 DSH 的 Codex | 5584 运行本机 Codex，另单独安装 | 合成模型 |
| 2. 同时使用两台电脑 | 两个独立 HTTPS 服务，另测两条独立 SSH | 同一 Mac 上的独立进程和项目 |
| 3. 设备间切换 | 两条 SSH 与本机并行，核对各自草稿和回复 | 应用进程存活 |
| 4. 断线补齐 | 电脑服务继续任务，恢复目录和消息，校验未读、序号和单次执行 | 受控的传输中断，直连 SSH 的任务仍可能中断 |
| 5. 单机异常 | 断开一台、撤销配对，另一台仍能执行 | 无物理断电 |
| 6. 三种系统 | Mac 本机验证，另见对应 SHA 的平台工作流 | 不以本机结果替代 Windows 与 Linux |
| 7. 归属 | 任务、审批、消息、项目与文件权限隔离，手机账号和电脑账号独立 | 合成账号，不含个人账单 |
| 8. 升级 | 见[上版覆盖安装](APP-UPDATES.md) | 本次新配对仍需下一版做实际覆盖检查 |

## 2026-12-26 · 豆芽 0.1.57 · 多台设备与会话

### 环境与版本

- 以 960df0f105cde80083f41907136e0215a0d4e6cc 为起点。0.1.56 的 [PR #147](https://github.com/leezzou/tanuki/pull/147) 对应 2977c6f21424f269b993239928f2150b03e8267b。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `957f6205eeacba15a9da2ceb77b8896d9940870cb55cb08c3ee3747f3cbfd052`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 62，32,269,784 字节，SHA-256 为 `9df1ec6324060446d135504010192c2e50bc1481d40e5d7dc2bae81cf85c2eb0`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,623 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 776 项，静态分析无问题，格式检查 91 个文件未修改。

### 多台设备与会话

- [设备切换](../app/src/androidTest/kotlin/com/tanuki/chat/SharedChannelDeviceTest.kt)在 5584 使用本机 Codex、两个独立 SSH 服务和项目。校验两份主机密钥，分别发送消息，三个任务并行。切回本机和电脑时核对草稿、运行状态和旧页面操作。断开一台后，另一台收到自己的最终回复。手机、SSH 和 Bridge 为实际实现，两台服务在同一台 Mac 上运行，远端助手与模型使用合成协议。
- JVM 分开检查主机登记、连接切换、断开回收和旧授权生效范围。Flutter 验证[多设备侧栏](../flutter_ui/test/host_drawer_test.dart)的搜索、选择、展开和确认流程。没有把协议测试计为真实跨公网重连。

### 基础环境与恢复

- [目录识别](../app/src/test/kotlin/com/tanuki/runtime/InstallationLayoutTest.kt)与组件回归覆盖安装标记缺失、损坏、版本冲突、重定向和恢复。已有程序、可选助手和基础环境分别校验。损坏镜像不能借旧记录标为准备完成。
- [安装进度](../app/src/test/kotlin/com/tanuki/runtime/AptProgressTest.kt)覆盖含架构限定的包名、下载后解包与配置、未知总量和迟到的计数。在两份全新环境按 200 毫秒采样面向用户的安装阶段。记录只反映观察到的阶段，短阶段未采到的标为未捕获。详见[运行基准](RUNTIME-BENCHMARK.md)。
- Android 组件生命周期 4 项，覆盖卸载时保留其他组件与数据、拒绝使用已有 Ubuntu 挂载目录作为 Node。组件重装组核对 Ubuntu 与 DSH 同时损坏后分别处理，启动排队期间撤销合成锁时不执行、不自动重试、显示版本随清单更新。Flutter 界面另测仍收到过期版本号时打开「修复 DSH」，不切走用户助手。

### 账号、模型与权限变化

- [账号测试](../app/src/test/kotlin/com/tanuki/chat/AccountProfilesTest.kt)与[手机界面](../flutter_ui/test/channel_scope_test.dart)覆盖独立模型范围、授权变化和重新获取目录。

- 在无外网的合成账号场景中，模拟暂时隐藏再恢复已选模型。验证等待重选期间未发请求、恢复后保留选择，随后检查登录过期时的共享渠道拒绝。同一账号的模型权限和连接版本均在宿主复核。
- [设置栏](../flutter_ui/test/hub_chrome_test.dart) 在不同宽度、字体和滚动位置检查返回按钮、更新入口和标题。滚动后接收版本信息不会移动下面的设置。搜索结果只保留一个更新入口。
- [终端解析](../flutter_ui/test/terminal_pressure_test.dart) 覆盖纯文本、彩色日志、宽字符、跨片控制序列和备用屏。终端完整输出、按键与 Android 显示基准单列。解析器耗时不能代替实机帧率。

### 开始对话

- [首页测试](../flutter_ui/test/phone_start_test.dart)在完整清单、唯一内置助手、明确的账号和可用模型下测试新建对话、重复点击与二次核对。同名账号、版本改变、可见范围缩小、切换主机、读取超时、已有草稿或会话时，保留用户选择，不自动转到个人登录。
- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)用触摸事件上翻合成对话。连续追加六次，最终合并消息，阅读行最大偏移 0 px，容差 3 px。点回到最新消息后核对末尾内容和操作入口。

### 后端维护

- 命令路由在 JVM 验证完整的注册表以及维护和登录限制。Android 后端组单独核对手选 Root 失效后改回自动、本机 MCP 检测使用既定桥接与 DSH 未绑定、留有 DSH 安全记录时 HTTP 独立于 npm。独立虚拟机的启动器由本版装载选择和指令构建逻辑生成。

- [停机确认](../app/src/test/kotlin/com/tanuki/chat/RuntimeStopPlanTest.kt)覆盖自动回退至 PRoot 后释放最后一份租约的判定。保留原偏好、工作区、授权和前台检查。组件重装测试临时移开 npm 入口，在没有 DSH 的环境检查已有客户端的停止、恢复、Node 命令与重启限制。未在实体手机复现原回退时序。
- [服务与更新保护](../app/src/androidTest/kotlin/com/tanuki/DshUpdateGuardDeviceTest.kt)共 8 项。停止环境、恢复任务排队、后端需要确认、更新标记未提交和最终服务状态写入失败都不能消费待恢复的切换记录。另测恢复与启动 6 项、基础工具 1 项、[组件操作界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComponentControlsDeviceTest.kt) 4 项。使用临时目录与合成状态，未对个人 DSH 安装执行降级。
- JVM 覆盖后端不提供维护能力、延迟执行时后端或版本变化、旧确认重放与手动停止、装载器选择和工具补齐的前置条件。新增单元测试随整套执行，前置的独立编译不重复计数。

- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 576.095 秒，Claude Code 526.722 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 27 项。其中四项覆盖窄屏高字号跨网引导、主动扫码或粘贴、无旧账号转交、过期入口和超时后切回同一网络。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 开发签名 0.1.55 → 0.1.56。侧栏红点和更新卡片、系统覆盖、9 条归档、两个模型分配、无 DSH 的 Codex 换模两轮均核对通过。文件摘要一致，另测直接 SSH 换用户和中继保存重连。
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。另跑同一终端用例的 --relay 路径，以临时证书运行本机 TLS 中继与主机端。默认向导生成仅 SSH 配置，核对 SSH 主机指纹后打开并关闭三个交互窗口，全程无 DSH 服务探测。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 3514 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。厂商定制系统安装器未覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 32431 毫秒。显式撤权不会随定时恢复。
- 5582 中继向导 5 项、引导入口 3 项、安装界面 22 项、版本页与取消 6 项、文件界面 17 项、菜单与进度退出 7 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 10 项，共 1311.822 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 13 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、Ubuntu 损坏与可选助手分开恢复、重启后文件与锁复核 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 开发签名 0.1.55 → 0.1.56。侧栏红点和更新卡片、系统覆盖、9 条归档、两个模型分配、无 DSH 的 Codex 换模两轮均核对通过。文件摘要一致，另测直接 SSH 换用户和中继保存重连。 | 仍需复核本版更新和不同厂商的安装器 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具、缺 npm 的已有客户端与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 模型下架与恢复、调整部分助手权限、暂停渠道、分页撤权与待重选期间禁止模型请求 | 合成 Key 与受控协议 |

### 跨设备第一阶段

| 场景 | 验证情况 | 边界 |
| --- | --- | --- |
| 1. 仅手机 Codex | 5584 在没有 DSH 的环境执行已安装 Codex，另用独立目录单装 Codex | 测试账号 |
| 2. 同时连接两台主机 | 真 SSH，独立连接、指纹、进程和回执 | 同一电脑上的两个服务，非两台物理机 |
| 3. 切换时并行执行 | 本机与两条 SSH 连接，切换后核对每个任务及草稿 | 前台进程存活期间 |
| 4. 断网后补齐 | 未在本阶段实现持久服务 | 直连 SSH 断开后可能中断任务 |
| 5. 断开一台 | 单独断开后另一台完成输出，手机仍可用 | 主动断开和过期操作，未模拟主机断电 |
| 6. 三种桌面系统 | 本阶段未覆盖 | 远端 CLI 用合成助手 |
| 7. 主机归属 | 三路会话、草稿、状态与旧页面校验，另有本机渠道与 SSH 相关测试 | 未覆盖桌面端审批与跨设备文件传输 |
| 8. 覆盖升级 | 上版签名安装见[更新说明](APP-UPDATES.md) | 本版新连接的下一次升级仍待核对 |

## 2026-12-26 · 豆芽 0.1.56 · 基础环境和安装进度

### 环境与版本

- 以 5ba83e16afc32767fd072e4e09715eb89c8e89eb 为起点。0.1.55 的 [PR #146](https://github.com/leezzou/tanuki/pull/146) 对应 54bbbf235b1cfa1158b3f211753f36346dd56abb。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `d90c422a3ce7bcdb577948d38b2b0e6070d93f687c220835fa48031040b0d8b3`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 61，32,211,716 字节，SHA-256 为 `6c0a702483cc108387ff7a0a03870555d18fd765a1816edd89a97b692876b7dd`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,600 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 758 项，静态分析无问题，格式检查 89 个文件未修改。

### 基础环境与恢复

- [引导测试](../app/src/androidTest/kotlin/com/tanuki/ui/OnboardingStartEntryTest.kt) 原先以 synthetic 代替 Ubuntu 摘要，启用正式清单核验后走到修复工具分支。将测试版本和摘要改为当前安装清单的成对常量后，保留原启动与连接断言，复跑 3 项。两次测试代码修订均重新构建调试仪器、检查 lint 和 APK 摘要。探针沿用原来只跑终端性能的测试包。

- Android 文件组首次 17 项中的大目录场景在打开文件页的 12 秒等待内未看到返回入口和文件操作。当时侧栏已选择该页，尚未走到搜索断言。退出并发编译后以相同应用和时限重跑完整文件组。
- [容量保护回归](../app/src/androidTest/kotlin/com/tanuki/WorkspaceStorageTest.kt) 首轮的隔离目录只标记了 DSH，新增的基础组件检查提前返回，未走到容量断言。补齐隔离目录的测试标记和入口后重新构建测试包，在 emulator-5582 仅替换仪器并复跑 6 项启动恢复、8 项版本保护和 4 项组件界面测试。保留原容量限制及断言，发布 APK、探针应用和调试应用字节未改动。

- [目录识别](../app/src/test/kotlin/com/tanuki/runtime/InstallationLayoutTest.kt)与组件回归覆盖安装标记缺失、损坏、版本冲突、重定向和恢复。已有程序、可选助手和基础环境分别校验。损坏镜像不能借旧记录标为准备完成。
- [安装进度](../app/src/test/kotlin/com/tanuki/runtime/AptProgressTest.kt)覆盖含架构限定的包名、下载后解包与配置、未知总量和迟到的计数。在两份全新环境按 200 毫秒采样面向用户的安装阶段。记录只反映观察到的阶段，短阶段未采到的标为未捕获。详见[运行基准](RUNTIME-BENCHMARK.md)。
- Android 组件生命周期 4 项，覆盖卸载时保留其他组件与数据、拒绝使用已有 Ubuntu 挂载目录作为 Node。组件重装组核对 Ubuntu 与 DSH 同时损坏后分别处理，启动排队期间撤销合成锁时不执行、不自动重试、显示版本随清单更新。Flutter 界面另测仍收到过期版本号时打开「修复 DSH」，不切走用户助手。

### 账号、模型与权限变化

- [账号测试](../app/src/test/kotlin/com/tanuki/chat/AccountProfilesTest.kt)与[手机界面](../flutter_ui/test/channel_scope_test.dart)覆盖独立模型范围、授权变化和重新获取目录。

- 在无外网的合成账号场景中，模拟暂时隐藏再恢复已选模型。验证等待重选期间未发请求、恢复后保留选择，随后检查登录过期时的共享渠道拒绝。同一账号的模型权限和连接版本均在宿主复核。
- [设置栏](../flutter_ui/test/hub_chrome_test.dart) 在不同宽度、字体和滚动位置检查返回按钮、更新入口和标题。滚动后接收版本信息不会移动下面的设置。搜索结果只保留一个更新入口。
- [终端解析](../flutter_ui/test/terminal_pressure_test.dart) 覆盖纯文本、彩色日志、宽字符、跨片控制序列和备用屏。终端完整输出、按键与 Android 显示基准单列。解析器耗时不能代替实机帧率。

### 开始对话

- [首页测试](../flutter_ui/test/phone_start_test.dart)在完整清单、唯一内置助手、明确的账号和可用模型下测试新建对话、重复点击与二次核对。同名账号、版本改变、可见范围缩小、切换主机、读取超时、已有草稿或会话时，保留用户选择，不自动转到个人登录。
- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)用触摸事件上翻合成对话。连续追加六次，最终合并消息，阅读行最大偏移 0 px，容差 3 px。点回到最新消息后核对末尾内容和操作入口。

### 后端维护

- 命令路由在 JVM 验证完整的注册表以及维护和登录限制。Android 后端组单独核对手选 Root 失效后改回自动、本机 MCP 检测使用既定桥接与 DSH 未绑定、留有 DSH 安全记录时 HTTP 独立于 npm。独立虚拟机的启动器由本版装载选择和指令构建逻辑生成。

- [停机确认](../app/src/test/kotlin/com/tanuki/chat/RuntimeStopPlanTest.kt)覆盖自动回退至 PRoot 后释放最后一份租约的判定。保留原偏好、工作区、授权和前台检查。组件重装测试临时移开 npm 入口，在没有 DSH 的环境检查已有客户端的停止、恢复、Node 命令与重启限制。未在实体手机复现原回退时序。
- [服务与更新保护](../app/src/androidTest/kotlin/com/tanuki/DshUpdateGuardDeviceTest.kt)共 8 项。停止环境、恢复任务排队、后端需要确认、更新标记未提交和最终服务状态写入失败都不能消费待恢复的切换记录。另测恢复与启动 6 项、基础工具 1 项、[组件操作界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComponentControlsDeviceTest.kt) 4 项。使用临时目录与合成状态，未对个人 DSH 安装执行降级。
- JVM 覆盖后端不提供维护能力、延迟执行时后端或版本变化、旧确认重放与手动停止、装载器选择和工具补齐的前置条件。新增单元测试随整套执行，前置的独立编译不重复计数。

- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 758.725 秒，Claude Code 507.426 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 27 项。其中四项覆盖窄屏高字号跨网引导、主动扫码或粘贴、无旧账号转交、过期入口和超时后切回同一网络。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 0.1.54 → 0.1.55 应用内覆盖，保留 8 条归档和模型分配。无 DSH 的 Codex 两轮使用不同合成模型，回执核对上下文且无重复。两组 SSH 用户分别收发终端输入，断开移除成功。
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。另跑同一终端用例的 --relay 路径，以临时证书运行本机 TLS 中继与主机端。默认向导生成仅 SSH 配置，核对 SSH 主机指纹后打开并关闭三个交互窗口，全程无 DSH 服务探测。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 4710 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。厂商定制系统安装器未覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 32488 毫秒。显式撤权不会随定时恢复。
- 5582 中继向导 5 项、引导入口 3 项、安装界面 22 项、版本页与取消 6 项、文件界面 17 项、菜单与进度退出 7 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 10 项，共 1507.493 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 13 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、Ubuntu 损坏与可选助手分开恢复、重启后文件与锁复核 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 0.1.54 → 0.1.55 应用内覆盖，保留 8 条归档和模型分配。无 DSH 的 Codex 两轮使用不同合成模型，回执核对上下文且无重复。两组 SSH 用户分别收发终端输入，断开移除成功。 | 仍需复核本版更新和不同厂商的安装器 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具、缺 npm 的已有客户端与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 模型下架与恢复、调整部分助手权限、暂停渠道、分页撤权与待重选期间禁止模型请求 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.55 · 模型选择、终端和设置

### 终端写入器

- 两版源码在同一个 Dart AOT 进程交替执行。每种输入 21 个读数，另用 [对照脚本](../scripts/benchmark-terminal.py) 重放十个场景，核对文本、光标与写入状态。用一对颜色指令包住的长日志从 59.180 毫秒降到 8.178 毫秒。每行频繁切色时增加 3.9%，普通多行日志增加 1.5%。实测范围与逐项中位数见[运行基准](RUNTIME-BENCHMARK.md)。

### 文件和弹窗

- [文件页交互](../app/src/androidTest/kotlin/com/tanuki/FilesBrowserPresentationTest.kt)验证复制时跳过重名文件，进入阅读页后点「查看」立即显示对应结果，关闭提示后仍停留在阅读页，原有目标文件内容保持不变。
- 文件进度抽屉的关窗测试先在整组和单项两次失败。Android 新窗口完成布局前，冻结的 Compose 测试时钟已经快进入场动画。仅改 [TanukiModalSheetInteractionTest](../app/src/androidTest/kotlin/com/tanuki/ui/TanukiModalSheetInteractionTest.kt)，打开时等待真实窗口可见，退出时保留逐帧断言。重编测试 APK 和 lint，核对调试 APK 摘要未变。emulator-5582 覆盖安装测试 APK 后，单项连续三次及七项整组均通过。其他先前运行的测试沿用同一应用代码，未重跑未改动的测试类。
- 合成 WebView 输入在并发回归时先失败两次。首次设置组合文字返回 false，单独重试一次通过后又遇到接管请求尚未出现。仅在 [BrowserInputThreadTest](../app/src/androidTest/kotlin/com/tanuki/BrowserInputThreadTest.kt) 等待窗口绘制和主线程空闲，保持输入线程的拒绝超时、权限判定和每步单次调用。同时运行另一台模拟器时再次出现一次未接管，三次中两次通过。分开设备负载后，独立复测 3 次和整组 6 项均通过。应用调试包及预发布包未变化，无法凭这些结果确定失败的唯一原因。
- [终端测试](../app/src/androidTest/kotlin/com/tanuki/TerminalDisplayDeviceTest.kt) 首轮批次的 PRoot 第二次启动及单独重试均在空闲断言停止，未进入传输。保留测试前的空闲核对并等待 Activity 启动时的环境检查与清单进程退出。重新构建仪器包并完整复测。启动预检与数据传输分开计时。12 次读数中有 2 次启动预检等待超过 1 毫秒，最长 520 毫秒。首次组合探针和调试仪器构建时 Gradle 只登记了一个测试类型，改为顺序构建后通过。
- [弹窗交互](../app/src/androidTest/kotlin/com/tanuki/ui/TanukiModalSheetInteractionTest.kt)覆盖触摸退出、快速重开、键盘焦点和文件任务退出动画。旧版对两项新增布局断言失败。浏览器与主机菜单对退出后的回调另做状态核验。没有测试所有外接键盘或屏幕阅读器组合。

- 文件页连续跳过两批同名文件时可依次查看结果，切换工作区后不再显示上个工作区的详情。按住取消时替换或增加任务、只更新字节进度、窗口卸载后重用回调均有单独回归。引导页覆盖按住「取消准备」时更换任务，宿主另测拒绝过期任务编号。

- [版本页](../app/src/androidTest/kotlin/com/tanuki/ui/SetupVersionEntryTest.kt)和[取消测试](../app/src/androidTest/kotlin/com/tanuki/VersionQueryCancellationTest.kt)覆盖失败或取消后不自动重试、忙时延后、原有查询仍在执行、迟到的响应和错误、提交后不再接受取消。

### 环境与版本

- 以 9c1219c732a1af27bfbebc437fe46a4fe1722e54 为起点。0.1.54 的 [PR #145](https://github.com/leezzou/tanuki/pull/145) 对应 339c17772629b88efd0d5b5f688b0d860f37a526。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `bfad2a416f6325ed9bac91e2bc58f76a34fd8fbbb5fba373ddca5c3e0c800610`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 60，32,191,780 字节，SHA-256 为 `c0e744d961d55c23027919e5df8bd25fa477c8b5c50da808b5d295608149f15e`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,576 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 749 项，静态分析无问题，格式检查 89 个文件未修改。

### 冷启动的助手选择

- 在上一版覆盖安装后复现首页要先进入选择器才可直接对话。用[首页回归](../flutter_ui/test/phone_start_test.dart)重现清单为空时未检测，修复后验证只读一次、新清单显示、无自动启动和无自动发信。另测[后端限制](../app/src/test/kotlin/com/tanuki/chat/PhoneInspectionTest.kt)。

### 账号、模型与权限变化

- [账号测试](../app/src/test/kotlin/com/tanuki/chat/AccountProfilesTest.kt) 与 [手机界面](../flutter_ui/test/channel_scope_test.dart) 覆盖首次限制、使用同一密钥的助手、默认或独立选择的模型被移除、目录恢复、模型编号和重新授权。先用旧实现复现缩小范围后的自动替换和保留原样却扩大权限的行为。随后复现扩大可选范围时已分配模型变化。修复后的独立 K2 组合编译与 JVM 363 项通过，界面分组 127 项通过。这些用例纳入本版整套测试，未累计计数。
- 在无外网的合成账号场景中，模拟暂时隐藏再恢复已选模型。验证等待重选期间未发请求、恢复后保留选择，随后检查登录过期时的共享渠道拒绝。同一账号的模型权限和连接版本均在宿主复核。
- [设置栏](../flutter_ui/test/hub_chrome_test.dart) 在不同宽度、字体和滚动位置检查返回按钮、更新入口和标题。滚动后接收版本信息不会移动下面的设置。搜索结果只保留一个更新入口。
- [终端解析](../flutter_ui/test/terminal_pressure_test.dart) 覆盖纯文本、彩色日志、宽字符、跨片控制序列和备用屏。终端完整输出、按键与 Android 显示基准单列。解析器耗时不能代替实机帧率。

### 开始对话

- [首页测试](../flutter_ui/test/phone_start_test.dart)在完整清单、唯一内置助手、明确的账号和可用模型下测试新建对话、重复点击与二次核对。同名账号、版本改变、可见范围缩小、切换主机、读取超时、已有草稿或会话时，保留用户选择，不自动转到个人登录。
- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)用触摸事件上翻合成对话。连续追加六次，最终合并消息，阅读行最大偏移 0 px，容差 3 px。点回到最新消息后核对末尾内容和操作入口。

### 后端维护

- 命令路由在 JVM 验证完整的注册表以及维护和登录限制。Android 后端组单独核对手选 Root 失效后改回自动、本机 MCP 检测使用既定桥接与 DSH 未绑定、留有 DSH 安全记录时 HTTP 独立于 npm。独立虚拟机的启动器由本版装载选择和指令构建逻辑生成。

- [服务与更新保护](../app/src/androidTest/kotlin/com/tanuki/DshUpdateGuardDeviceTest.kt)共 8 项。停止环境、恢复任务排队、后端需要确认、更新标记未提交和最终服务状态写入失败都不能消费待恢复的切换记录。另测恢复与启动 6 项、基础工具 1 项、[组件操作界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComponentControlsDeviceTest.kt) 4 项。使用临时目录与合成状态，未对个人 DSH 安装执行降级。
- JVM 覆盖后端不提供维护能力、延迟执行时后端或版本变化、旧确认重放与手动停止、装载器选择和工具补齐的前置条件。新增单元测试随整套执行，前置的独立编译不重复计数。

- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 367.028 秒，Claude Code 332.296 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 27 项。新增四项覆盖窄屏高字号跨网引导、主动扫码或粘贴、无旧账号转交、过期入口和超时后切回同一网络。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 0.1.53 升级至 0.1.54 保留 7 条历史和两种模型分配，运行官方 Codex 两轮后归档为 8 条。签名包直连换登录和中继断开再连均收到交互终端回执
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。增加同一终端用例的 --relay 路径，以临时证书运行本机 TLS 中继与主机端。默认向导生成仅 SSH 配置，核对 SSH 主机指纹后打开并关闭三个交互窗口，全程无 DSH 服务探测。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 2645 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。厂商定制系统安装器未覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 31978 毫秒。显式撤权不会随定时恢复。
- 5582 引导入口 3 项、安装界面 22 项、版本页与取消 6 项、文件界面 17 项、菜单与进度退出 7 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 8 项，共 1223.036 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 12 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、重启后文件与锁恢复 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 0.1.53 升级至 0.1.54 保留 7 条历史和两种模型分配，运行官方 Codex 两轮后归档为 8 条。签名包直连换登录和中继断开再连均收到交互终端回执 | 仍需复核本版更新和不同厂商的安装器 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 模型下架与恢复、调整部分助手权限、暂停渠道、分页撤权与待重选期间禁止模型请求 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.54 · 开始对话与运行环境维护

### 环境与版本

- 以 7d7fcbed02d7838e7dc24c815fd8e4f5eb9c55c2 为起点。0.1.53 的 [PR #144](https://github.com/leezzou/tanuki/pull/144) 对应 5e861a0c4862f2419217fdab96601f76c378515e。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `c51544600b46412e5f003cacff57fb0d93a2ed1869d1e8612bdfc6a8f5bf495c`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 59，32,165,380 字节，SHA-256 为 `e5ffd2a2f9d72c4c1c33f891618c41a153456f75040fe5a36d14837eb2a71cb4`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,550 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 724 项，静态分析无问题，格式检查 88 个文件未修改。

### 开始对话

- [首页测试](../flutter_ui/test/phone_start_test.dart)在完整清单、唯一内置助手、明确的账号和可用模型下测试新建对话、重复点击与二次核对。同名账号、版本改变、可见范围缩小、切换主机、读取超时、已有草稿或会话时，保留用户选择，不自动转到个人登录。
- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)用触摸事件上翻合成对话。连续追加六次，最终合并消息，阅读行最大偏移 0 px，容差 3 px。点回到最新消息后核对末尾内容和操作入口。

### 后端维护

- [服务与更新保护](../app/src/androidTest/kotlin/com/tanuki/DshUpdateGuardDeviceTest.kt)共 8 项。停止环境、恢复任务排队、后端需要确认、更新标记未提交和最终服务状态写入失败都不能消费待恢复的切换记录。另测恢复与启动 6 项、基础工具 1 项、[组件操作界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComponentControlsDeviceTest.kt) 4 项。使用临时目录与合成状态，未对个人 DSH 安装执行降级。
- JVM 覆盖后端不提供维护能力、延迟执行时后端或版本变化、旧确认重放与手动停止、装载器选择和工具补齐的前置条件。新增单元测试随整套执行，前置的独立编译不重复计数。

- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 663.789 秒，Claude Code 470.954 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 27 项。新增四项覆盖窄屏高字号跨网引导、主动扫码或粘贴、无旧账号转交、过期入口和超时后切回同一网络。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 0.1.52 自动提示升级，系统安装完成页直接打开 0.1.53。保留六条归档、共享渠道与环境，只用 Codex 完成双模型对话后归档。直连 SSH 经顶部「修改登录」换用户名，两次各开一个终端并收到按键回显。使用的是合成渠道和本机 SSH 测试服务。
- 修复前 TLS 配对已到达本机测试电脑，手机未显示主机指纹。Android 14 单独复现默认回环地址为 ::1，连接 127.0.0.1 被拒绝。以 -Djava.net.preferIPv6Addresses=true 运行 RemoteRelayTest，修复前 22 项中有 1 项被拒绝，统一手机本地地址后 22 项通过。重新构建后两台模拟器都重跑设备组与 SSH 中继的三窗口终端，包含未安装 DSH 的测试盘。外部中继域名和 IPv6 地址的解析保持原样。
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。增加同一终端用例的 --relay 路径，以临时证书运行本机 TLS 中继与主机端。默认向导生成仅 SSH 配置，核对 SSH 主机指纹后打开并关闭三个交互窗口，全程无 DSH 服务探测。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 3047 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。厂商定制系统安装器未覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 32074 毫秒。显式撤权不会随定时恢复。
- 5582 引导入口 3 项、安装界面 22 项、文件界面 15 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 8 项，共 690.6 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 12 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、重启后文件与锁恢复 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 0.1.52 自动提示升级，系统安装完成页直接打开 0.1.53。保留六条归档、共享渠道与环境，只用 Codex 完成双模型对话后归档。直连 SSH 经顶部「修改登录」换用户名，两次各开一个终端并收到按键回显。使用的是合成渠道和本机 SSH 测试服务。 | 仍需复核本版更新和不同厂商的安装器 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 独立模型目录禁止越权选模，禁用后已有绑定失效，分页期间撤权 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.53 · 对话、浏览器结果与安装恢复

### 环境与版本

- 以 b5d7cd51188ee6af0463569511a158ce0291bd09 为起点。0.1.52 的 [PR #143](https://github.com/leezzou/tanuki/pull/143) 对应 2fc687e9090235cc5059505ac2ec7938cb5522cf。提交、合并请求和标签均通过远端校验。七份发布附件回读一致。模拟器做了同签名覆盖升级，记录见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `03f2382de42745e2b222cd1fd2d4cbe225f081fe94d72cd27355c85786cd50d8`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 58，32,125,800 字节，SHA-256 为 `e8432ecb2bb4b07965f01ccba5b04523fd4f217c19ec5b6211ae9c9b13b6c240`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,523 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 145 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 714 项，静态分析无问题，格式检查 86 个文件未修改。

### 阅读位置、工具结果与模型拒绝

- [阅读位置测试](../app/src/androidTest/kotlin/com/tanuki/FlutterChatFollowDeviceTest.kt)在 Android 真实窗口发出触摸手势，通过像素采样检查正在阅读的行。六次流式追加与最终落盘期间，这一行的最大偏移为 0 px，验证容差为 3 px。点返回最新消息后再次核对末尾内容。使用固定文本和布局，未测不同厂商的实际输入法帧率。
- 第一次设备回放中，测试从 Activity 直接分发手势时未命中 Flutter，日志还漏读了首个阶段，结果作废。改用窗口获得焦点后的屏幕触摸注入，按原始事件读取全部阶段并核对坐标。同一应用 APK 复测，保留对像素偏移和最终位置的原要求。5582 先测得到跟随移动 189 px、主动回看移动 452 px，之后最大偏移 0 px，容差 3 px。上条记录另取自无 DSH 的 5584。
- 官方 Claude Code 在受控环境使用豆芽浏览器。打开网页后注入模型拒绝，核对本机工具完成后才提供查看入口。模型返回 401、402、403 等状态时另有渠道入口。按钮操作在 Flutter 验证。未用真实账号或实际收费请求证明某次 403 的原因。
- 模型请求使用合成账号验证普通工具声明、追加工具、结果回传、标记范围和非法字段拒绝。只在校验出追加工具后携带固定兼容标记。没有根据拒绝状态重放问题或改用另一个计费账号。

### 恢复安装与只安装单个助手

- 在临时文件树中，用本地 HTTP 服务重现主源下载到一半、备用源错误地写满数据并在校验前退出的情况。修复前 25 项下载回环测试有 1 项失败。修复后 25 项通过，已写满的文件先验证摘要，断点排序仅考虑未完成且有强校验标识的分片。也核对无网络时离线提交已通过摘要校验的完整分片。
- Android 安装恢复 2 项。恢复未完成的 Ubuntu 目录提交，不会提前标记工具已就绪。模拟主源保留 98,321 字节、备用源短传和错误整包，按原来源与偏移续传，手动选择未被覆盖。
- 两个独立临时目录先准备基础环境，再分别安装 Codex 和 Claude Code。Codex 用时 793.4 秒，Claude Code 444.523 秒。清单从 0/9 变为 1/9，重建管理器后打开终端，并向受控服务发出请求。Codex 另测安装前合成 DeepSeek 授权、恢复和回答。使用本地安装缓存，时间包含环境和清理，不作为在线下载速度。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 23 项。上次直连也可在卡片上修改登录。核对连接中与断开后的入口、指纹确认及命名和托管电脑使用原来的编辑方式。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- [RemoteRetryTest](../app/src/test/kotlin/com/tanuki/runtime/RemoteRetryTest.kt) 使用内存存储和受控隧道。未命名直连缺少凭据的用例在修改前 29 项中失败 1 项。修复后新增验证，30 项通过。第一次独立联编的类路径同时包含旧版控制器，导致 12 项方法不匹配。去掉重复类后通过。Gradle 验证独立执行。
- [从 0.1.51 更新至 0.1.52](APP-UPDATES.md) 后检查了五份旧归档、只装 Codex、两轮中途换模、第一和第二个电脑登录、两个终端回显。旧版发起安装后点「打开」回到桌面。
- 另 1 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 5738 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。从 0.1.52 发起的「打开」另需验证真实覆盖。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 8 项。一次接管结束到系统自动恢复的记录为 32628 毫秒。显式撤权不会随定时恢复。
- 5582 引导入口 3 项、安装界面 22 项、文件界面 15 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 6 项，共 798.002 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 12 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 另用独立目录安装，仅 Codex 一个助手。使用合成授权 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 另用独立目录安装，仅 Claude Code 一个助手。模型回环使用合成数据 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、重启后文件与锁恢复 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 两台调试包覆盖，同签名 0.1.51 升至 0.1.52 后保留环境、5 条归档、模型默认值和账号 | 还需从 0.1.52 发起下一次更新，确认系统安装后可打开应用 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源短传、错误整包、安装取消和目录提交恢复 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 独立模型目录禁止越权选模，禁用后已有绑定失效，分页期间撤权 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.52 · 电脑登录、运行后端和安装确认

### 环境与版本

- 以 545d8bec36d42a8f5e3305193bea66c6f9abbd63 为起点。前一版 0.1.51 的 [PR #142](https://github.com/leezzou/tanuki/pull/142) 对应 393a3ccfa61312c48ad2d18b9cb214ad7bbd0f09，提交、合并请求和标签的三次 GitHub 校验均通过。七份发布附件回读一致。覆盖升级时保留环境、对话、账号和模型，安装完成页的返回问题见[应用更新](APP-UPDATES.md)。
- 复用 Pixel_7_API_34_arm64 的两份受控测试盘。Android 14 ARM64，emulator-5582 有按需安装的 DSH，emulator-5584 的本机环境未安装 DSH。调试包 com.tanuki.modern.rewrite.workspacecheck 的 SHA-256 为 `980014a694e9b224c03914283e9102dc1fbd7ddb62f65fd003fcebbefddd0fd7`。开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 57，32,112,564 字节，SHA-256 为 `b50df7f1357ede3fe11442abbad04bd68d6286b2037401d56e6299d57d71d87e`。调试包与预发布包数据独立。
- Gradle 完成应用、仪器、开发签名和终端性能包构建。JVM 共 2,494 项，其中桌面网关互操作 11 项，均通过，无跳过。Android lint 为 0 个错误和 125 条警告、2 条提示。RPC 契约通过。Node 模型与工具两组分别 144 和 91 项，另跑浏览器、手机、远程、Direct 和路径缓存脚本。Python PTY 共 18 项。Flutter 测试 691 项，静态分析无问题，格式检查 85 个文件未修改。

### 手机连接电脑

- [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt)单独运行 21 项。首次连接时准备入口可见，选择操作系统只展开该系统的步骤。窄屏下能看见表单提示。修改登录不会把旧密码、私钥或口令填进新表单。
- 第 22 项在本机回环 SSH 服务上运行，核对指纹、认证失败、修改、重试和连接。另测手动连接、三窗口 Flutter 终端，以及三轮双助手桥接。SSH 与 PTY 真实执行，账号、电脑身份和双助手任务使用合成数据。未测相机、跨公网配对和用户电脑的防火墙。
- JVM 覆盖更换登录时的写入中断、取消和旧回调。对已保存的电脑，保存前复核来源。提交选中记录和当前连接时使用同一次配置更新。UI 回执与存储测试分开，未模拟设备物理断电。

### 助手、模型和权限

- 5582 用指定回环模型完成 23 次正式 CLI 通道测试，实际首段和总耗时见[运行基准](RUNTIME-BENCHMARK.md)。已安装的 DSH 单独运行网关问答。另在三种免 Root 配置上测试模型、计划、提问、团队和授权，包含一项计划错误检查。设备上的固定 DSH 样本不决定用户安装版本。
- 5584 的 Codex 和 Claude Code 使用合成模型服务。切断这台模拟器的外网后检查共享授权、不同默认模型、纯文本历史重开和切换、同一过期授权的影响范围，完成后恢复联网。另在界面确认未完成的回答会先结束再换模型，无自动重发。
- Claude Code 与豆芽浏览器共 12 项。验证打开网页后模型回复被拒绝、登录失效、余额不足、请求格式、服务不可用、超时、断线及网页搜索等情形。合成模型返回 403 的用例用时 3617 毫秒，不能据此判定某次真实拒绝的原因。没有提取个人登录信息或消费个人额度。
- 5582 另测模型目录 3 项、工作区与运行保护 6 项、助手退出与更新准入 1 项、中继 2 项、语音相关 5 项和 Flutter 聊天集成 1 项。停用渠道后已有绑定失效。语音测试未检验真实麦克风、回声消除和声学全双工。

### 系统安装器、浏览器和本机环境

- [安装页与授权](../app/src/androidTest/kotlin/com/tanuki/ApkInstallAccessTest.kt) 5 项。用有界的临时权限校验系统安装器读取应用名及原任务的界面数，普通匹配应用未取得预读权限。返回而不确认安装，随后恢复该包原授权状态。此处没有演练安装完成后的「打开」。
- 初次使用由手动打开和本机助手调用各测一次。浏览器元信息 9 项、集成与资料库 6 项、输入 6 项、标签生命周期 3 项、控制权限 14 项、客体调用 1 项、工作区 13 项、悬浮窗 7 项。一次接管结束到系统自动恢复的记录为 31309 毫秒。显式撤权不会随定时恢复。
- 浏览器输入 6 项初测有 1 项失败。真实 WebView 的按键被阻止，返回时未观察到操作暂停提示（BrowserInputThreadTest.kt 第 162 行）。同一 APK 连续两次单独复测该项，再跑全组 6 项均通过。主线程忙时超过 500 毫秒会拒绝输入并取消排队的权限判断。初测未单独测量该时长，不能将超时认定为确定原因。没有放宽输入授权或修改测试门槛。
- 5582 引导入口 3 项、安装界面 22 项、文件界面 15 项、装载和终端等 10 项，另测断点续传 2 项、版本选择与旧 Node 恢复各 1 项。5584 的 Ubuntu 与 Node 组件组 5 项，共 925.05 秒。包含重装、失败恢复和取消。未安装完整 DSH。
- 清理进程 7 项、基准格式 3 项及运行后端 12 项。Android userdebug 的 chroot 执行夹具和独立 Linux ARM64 虚拟机的三种配置通过。虚拟机运行 16 份固定命令，核对 180 次持续写入。保留真实后端适用范围，模拟器和虚拟机无法验证不同手机的 Root 管理器和厂商内核。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 调试盘同时有其他 CLI，预发布盘有单独安装的 Codex，上版更新已验证 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 本次使用已有的 CLI，0.1.50 的独立安装见该版记录 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、重启后文件与锁恢复 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 两台调试包覆盖，同签名 0.1.50 升至 0.1.51 后保留环境、4 条归档、模型默认值和账号 | 还需从本版发起下一次更新，确认系统安装后可打开应用 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源和安装取消 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 独立模型目录禁止越权选模，禁用后已有绑定失效，分页期间撤权 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.51 · 电脑终端、共享账号和运行诊断

### 适用范围

基于 [0.1.50 合并提交](https://github.com/leezzou/tanuki/commit/f1820459ebf7ef9f59495ca35d761643aac27518)。沿用两台 Android 14 ARM64 测试模拟器 Pixel_7_API_34_arm64。emulator-5582 已安装 DSH，emulator-5584 没有 DSH。使用合成账号、独立目录、电脑回环 SSH 和获准的本机模型。保留原开发环境及应用数据，未操作个人手机。

- 调试包 com.tanuki.modern.rewrite.workspacecheck，0.1.51 / 56。六个候选的调试应用 APK 逐字节相同，SHA-256 为 bd1527e8e7e65877fff82e28d3fb77d46ff3f945b9678ee5c6313adbf5239763。后五个候选只改动了 PTY 或浏览器的设备测试程序。保留第一个候选已完成的独立测试，没有重复计入相同用例。
- 开发签名预发布包 com.tanuki.modern.workspacecheck，版本码 56。详情见[取包说明](ARTIFACTS.md)。核对 AOT 探针包中的 23 项运行库、AOT 文件和脚本与预发布包内容一致。调试包与探针包仅用于验证。
- Gradle 调试应用、测试 APK、预发布与 AOT 探针构建成功。JVM 2,471 项，含桌面网关互操作 11 项，无失败或跳过。Android lint 为 0 错误、125 警告与 2 条提示。RPC 契约通过，Node 两组分别 144、91 项，Python PTY 18 项，Dart 格式检查 85 个文件，Flutter 静态分析和 685 项测试通过。数量不合并为设备覆盖率。

### 连电脑

- 5582 的 [连接界面](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt) 16 项，以及中继 2 项、语音与账号相关 5 项、Flutter 聊天集成 1 项通过。准备指引支持打开二维码脚本说明。取消准备不会发起登录。真实相机扫码、跨公网和用户电脑当时无法连接的具体原因未验收。
- 本机回环服务使用合成 Ed25519 主机和测试登录。未信任指纹时不认证，表单覆盖只查服务、密码失败、原样重试、取消、修改后核对指纹和连接。真实 Flutter SSH 终端验证三个窗口、输入不串窗、窗口尺寸和退出回收。另执行三轮双助手 SSH 测试，使用合成 CLI 与实际桥接，检查通道释放。
- Flutter 组件测试覆盖首次确认、双击、横屏、切主机、收到空清单和创建回执中断。模拟回执丢失后只核对窗口，未自动再开终端。无 Node.js 或无助手时，普通 SSH 仍可进入终端。这部分模拟了网络返回值。

### 账号、模型和网页操作

- 5584 暂时关闭测试盘的外网，在本机运行 Codex、Claude Code 及可控服务。一个渠道分配给两个助手，四次请求保留各自模型。重开纯文字对话，显式换模后共两次请求。另用 Codex 验证回复中换模、保留草稿和默认选择，服务收到五次请求。测试后已恢复原网络设置。
- [共享授权](../app/src/androidTest/kotlin/com/tanuki/chat/SharedChannelDeviceTest.kt) 模拟 401，经独立账号层确认后，仅共享同一次过期授权的助手需要重新登录。另一个账号未被停用。JVM 另测退出再登录后旧请求迟到、授权版本变化和重复授权。模型列表按账号重试、未安装助手时刷目录、勾选多个模型与默认值分离由 Flutter 测试覆盖。
- 5584 的 Claude Code 和浏览器交互共 12 项通过。模型服务可控，覆盖真实打开请求、搜索、操作权限、本地渠道拒绝、401、402、403、422、503、断流、超时与拒答。403 用例中第 2,016 毫秒确认网页导航，第 2,552 毫秒收到模型错误，第 2,555 毫秒完成错误归属检查。保留授权，没有重开网页或改用其他账号。只能证明这条故障路径已区分，用户当时的实际 403 仍无同一请求证据。
- 5582 使用用户指定的回环服务 deepseek/deepseek-flash，八个官方 CLI 分别验证 Magpie 兼容配置及 OpenAI 兼容配置。再为其中七个程序运行方案账号用例，共 23 次。没有用个人账号验证收费或额度。另测本机 DSH 0.3.0-rc.4 在三种免 Root 模式下的官方 CLI 握手、Antigravity 版本、模型、方案、提问、双助手和授权，tawcroot 另测方案错误及本机真实模型。

### 运行、浏览器和文件

- 5584 的 [组件重装](../app/src/androidTest/kotlin/com/tanuki/ComponentReinstallTest.kt) 5 项用时 681.167 秒。在隔离临时目录独立移除再安装 Ubuntu 24.04.5 和 Node.js 24.24.0。验证项目、配置和独立组件保留，原 Node 二进制摘要不变。验证事务中断、下载失败、最后时刻取消和旧诊断结果清理。未安装 DSH。
- 5582 下载官方 Ubuntu 归档，524,288 字节处中断，首次重试进度 524,288，最终 29,936,675 字节通过 SHA-256。另验备用源中断、保留用户选择与 Node 替换中断后恢复。未声明已测所有网络故障和真正断电。
- 5584 分别对三条免 Root 路径做后台自检，每次验证 60 次计时写入，仪器测试用时依次为 60.733、61.913、61.795 秒。另测终端打开期间可复检、安装事务互斥、工作区映射失效后拒绝继续使用旧别名。5582 的装载、PTY、浏览器和同步命令等 10 项通过。覆盖后第一次连接测试进程失败，未执行用例。确认闲置后重新执行，通过全部 10 项。
- 0.1.50 进入普通聊天时已触发浏览器准备。0.1.51 首次从抽屉打开前没有浏览器控制器。分别验证手动打开和工具先访问，再打开同一控制器。两次从开始操作到可见分别为 10,720 和 6,275 毫秒，包含测试操作和当时并发负载。工具先访问时控制器返回用了 33 毫秒。另在已安装 DSH 的模拟器上核对会话主动请求浏览器状态，9,256 毫秒完成。不能以这三次操作推断一般启动耗时。
- 5582 文件与浏览器界面 15 项通过。5584 浏览器元数据 9 项、资料库与集成 6 项、输入 6 项、标签页生命周期 3 项、控制权 14 项通过。另验 Linux 客体访问浏览器 1 项、浏览器工作区 13 项、悬浮窗 7 项。包括普通页面可读、临时接管超时、显式撤销不自动恢复和登录页隔离。
- 先在 0.1.50 的 PTY 复现暂停读取时按键和尺寸更新都受阻。0.1.51 第一轮已传递操作，数据末尾多出测试程序 116 字节的异常文本。诊断确认 1 MiB 前缀正确，Android 拒绝了测试程序等待输出排空的操作。第二轮只修改测试程序，记录拒绝并逐字节核验实际输出和退出码。三种方式全部通过。独立的 AOT、CLI、Shell、Git、离线 npm、文件、内存和虚拟机结果见[性能对比](RUNTIME-BENCHMARK.md)。

- 5582 还验证独立模型目录 3 项、工作区保护 6 项、助手退出与更新准入 1 项、引导入口 3 项。用同一条合成密钥给 Codex 和 Claude Code 分配不同模型，Claude 无权选择的模型被拒绝，停用渠道后原绑定失效。

### 浏览器触摸补测

- 第二个候选在浏览器工作区 13 项中通过 12 项。底部控件用例的第二下触摸没有产生点击，失败画面出现 Android 文字选择菜单。「更多」文字被选中，浏览器仍在前台。该次没有记录系统实际按压持续时间。
- 第三个候选只修改测试注入和合成 HTML 的观测逻辑。按下后不再等待系统完成所有窗口同步，再按实际系统时钟发送抬起。检测页面的真实指针事件、系统长按阈值、上下文菜单和点击次数。未用脚本触发网页操作，也不重发失败的点击。在 5582 额外执行三轮单项和一次工作区测试，在 5584 执行两轮。六轮共 18 个控件事件，网页记录的按压持续时间为 74 至 112 毫秒，每个控件只收到一次操作。
- 第三个候选在 5584 的工作区 13 项中通过 11 项，另有两项失败。选回默认 Windows 模式时旧的模式和请求头也满足等待条件，随后读取网页脚本超时。另一项在主线程回调两次更新之间读到已恢复授权、通知为空的状态。
- 第四个候选的合成服务器给主文档请求单独编号，核对窗口绘制、文档序号和请求与页面两侧的浏览器标识。5582 的模式切换单项和资料库 / 集成 6 项通过。
- 第五个候选在主线程回调后一次性读取授权、倒计时和通知，并检查等待时间下限。5582 的接管单项和 5584 的全组都在 30 秒后恢复，显式撤销后再等 31 秒仍无授权。5584 的工作区 13 项通过，包含 Windows、Mac、移动端三次主文档重载。两次从发起临时接管到读到交还提示分别耗时 32.332 和 32.484 秒，包含界面操作与轮询。
- 第五个候选在 5584 通过悬浮窗通知停止后，下一项因前台服务启动超时而中止。系统记录显示恢复授权启动服务和测试清理阶段停服只间隔 25 毫秒。测试过早保存了授权已生效而服务还在启动中的快照。第六个候选等前台服务注册完毕后再保存和恢复测试状态。5584 的悬浮窗 7 项、文件与浏览器 15 项均通过。上述修改仅涉及测试，不代表已修复其他原因造成的系统杀进程。
- 第六个候选在 5582 首次运行工作区 13 项时，Android 首次全屏教学窗口遮挡了退出全屏按钮。全屏往返和底部像素用例各失败一次。确认系统教学后，其他 11 项通过。保持同一应用、同一测试 APK 和原始记录，单独重跑 4 项全屏场景均通过，核对退出按键与返回手势、工具栏坐标、网页底部像素和文档未被重载。5584 的完整 13 项成绩来自第五个候选。
- 5582 的 SetupPresentationTest 22 项通过，包含不同字号、安装阶段进度、浏览器、文件页和设置与原生聊天之间的切换。未测试所有 TalkBack 和 RTL 组合。

### 逐项验收

| 场景 | 本版实际验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | 首次引导、独立临时目录准备基础环境、Ubuntu 与 Node 分别重装 | 已有模拟器，未抹盘 |
| 2. Root 设备首次安装 | 独立 Linux ARM64 虚拟机启动实际命令，userdebug 的 chroot 夹具 | Root 手机从安装到授权未测 |
| 3. 内核缺能力 | JVM 策略与虚拟机私有 proc、无 proc 两条路径 | 厂商内核未测 |
| 4. 拒绝 Root | 模拟拒绝和不可用状态，验证免 Root 恢复与选择 | 没有借 Android 应用申请宿主权限 |
| 5. 只用 Codex | 无 DSH 环境运行官方 CLI，使用独立授权、换模、重开历史 | 同一调试盘有其他 CLI，未在空白盘仅装一个 |
| 6. 只用 Claude Code | 无 DSH 环境执行 Claude Code 与浏览器操作 | 同样未在空白盘仅装一个 |
| 7. 安装前配置 | 独立模型目录与合成 Key、账号入口和引导，验证多个模型和默认值 | 未使用个人账号完成真实登录 |
| 8. Codex 搭配 DeepSeek | 实际 Codex 调用指定的 DeepSeek 回环模型，另测合成授权与协议 | 未使用 ChatGPT 登录或验证个人计费 |
| 9. 多个助手共用渠道 | Codex 和 Claude Code 的独立默认模型与授权撤回 | 关闭外网使用受控服务 |
| 10. 对话中切换模型 | 进行中的回答结束后再切换，保留原默认值，不重发。重开会话再次换模 | 不把工具记录复制到不兼容的模型 |
| 11. 异常退出与恢复 | 进程中止、安装事务回滚、重启后文件与锁恢复 | 未模拟物理掉电 |
| 12. 后端切换 | tawcroot、Direct、PRoot 及租约互斥 | 未在真机同时切换 Root 与非 Root |
| 13. 覆盖更新后保留数据 | 两台调试包覆盖，本轮补记上一版从 0.1.49 升级验证 | 本版发布前无法验证公开更新链接 |
| 14. 输出与输入 | AOT 九次 1 MiB 输出、60 次按键，另测管道写满时的输入 | 真机帧率、温升和电量未测 |
| 15. 断网、安装失败与续传 | Ubuntu 官方包中断后续传并核对摘要，另测备用源和安装取消 | 未穷举跨源切换或长时间弱网 |
| 16. 撤销 Root | 设备测试使用合成授权状态和自动恢复流程 | 未在真实 Root 管理器中撤权 |
| 17. 停止和清理 | ARM64 虚拟机三条路径、Android 平台夹具与进程回收检查 | 真机后台挂载与厂商进程回收未测 |
| 18. 未授权助手 | 独立模型目录禁止越权选模，禁用后已有绑定失效，分页期间撤权 | 合成 Key 与受控协议 |

## 2026-12-26 · 豆芽 0.1.50 · 手机连电脑、助手与模型

### 适用范围

- 从 3bcf18eb862a1af1369cdebab6ba5a3329b5a4cd 开始。Android 14 ARM64 测试模拟器沿用 Pixel_7_API_34_arm64。emulator-5582 安装 DSH 0.3.0-rc.4，emulator-5584 不安装 DSH。调试包为 com.tanuki.modern.rewrite.workspacecheck，SHA-256 `a08d1a1a2eae9cbf1df6e43956086fe435704beeb5e15409b6ae35865e352c35`。开发签名预发布包为 com.tanuki.modern.workspacecheck，见[取包说明](ARTIFACTS.md)。
- 在 5584 实测 **0.1.48 → 0.1.49** 应用内更新。侧栏显示红点，下载有真实字节数和进度。确认系统安装器显示「豆芽」，安装后与发布 APK 摘要相符，恢复临时授予的安装权限。基础环境、Codex、3 个历史对话、合成渠道和 2 个模型仍在。原对话中用 Codex 走回环模型完成后续回复，取消换模没有新请求。这是上一版的覆盖结果。本版更新需要发布后单独检查。
- 设备使用隔离数据、受控服务和用户指定的本机回环模型。没有读取个人密钥、使用个人登录、清除应用数据、卸载旧版本或恢复模拟器快照。

### 手机登录、模型与实际界面

- 最初的调试候选在已有模型时只给出图标，Android 语义树也不能直接定位「登录 / API Key」。在显示模型名的同时保留可点文字，给模型按钮加上「切换模型」操作名。
- [FlutterChatIntegrationTest](../app/src/androidTest/kotlin/com/tanuki/FlutterChatIntegrationTest.kt) 运行真实 Flutter 引擎，使用内存账号和合成会话。覆盖重连、替换引擎、打开账号页、「按 Agent」给 Codex 修改默认模型、关闭后重开确认、切换助手、终端列表读取失败、本机空列表及取消创建。当前会话模型保持不变。画面与语义检查不代替真实登录。
- 检查第二个候选的模拟器画面时，只有 Codex 可见的有效渠道让总列表误报缺模型。复现后修正。单独测试隐藏、停用、空授权和指定单个助手的情形，保留真实无法取回目录时的刷新，不默认改走 CLI 自带账号。
- 代码审查发现按助手修改默认项后，已打开的纯文字对话仍提示能携带上下文。新增回归先失败。补上渠道版本复查，授权失效后的旧申请不能再携带原文，迟到的核对不会覆盖用户随后明确选择的新对话。

### 编译与宿主测试

- 第十个调试候选实际执行 2,458 项 JVM 用例，零失败、错误或跳过，其中 [DesktopGatewayInteropTest](../app/src/test/kotlin/com/tanuki/relay/DesktopGatewayInteropTest.kt) 11 项。Android 调试应用与仪器 APK 构建通过。Lint 报 0 错误、125 条警告。第九个候选首次调用没有设置桌面互通路径，跳过 11 项。随后配置实际 DSH Go 测试路径并完整重跑，后续统计不含这次跳过。开发签名包及性能测试包另行构建，实际核对方法见[运行基准](RUNTIME-BENCHMARK.md)。
- Flutter 静态检查通过，85 个 Dart 文件格式无变化，643 项测试通过。RPC 契约检查、两组 Node 测试 144 + 91 项和 Python PTY 14 项通过。各轮候选结果不重复累加。

### 首次引导的账号选择

- 第六个候选的引导里，手机已经有 DeepSeek 账号，Codex 没有获准使用任何模型时，点开始可能直接使用 Codex 自带账号设置。独立审查指出后用 Flutter 测试复现。改为明确提供「设置可用模型」与「使用 Codex 自带设置」，前者返回时复核最新授权和模型，未选择不会用其他账号。
- 第七个候选在账号页打开、关闭、返回或切换步骤时仍可能接受先前的异步结果，4 项回归先失败。第八个候选在离开步骤时作废未完成操作，启动前再查当前主机、助手和界面。引导相关用例共 38 项通过，包含用户实际点击切换可见范围。旧请求不能越过跳过、返回及新选择启动会话。
- 对比第六与第八个候选。第六个调试包为 `46c33ee143ef15ff83e641ea2538480a51ab21c2cb3d18a6fb832fd5149da074`。除签名外，应用 434 个文件中 432 个完全相同。修改了 Flutter 引导、输入区和引导测试，另将 ComputerConnection.kt 的一条注释改为中文。设备上有差异的文件为 Flutter 调试内核和 classes8.dex。核对 DEX 后，指令差异为 31 个源码位置和 25 个 Compose 源码跟踪标识。两个候选仪器包 SHA-256 同为 `01def04d5733fb08093a6550ea9b3d5b407c1017a69d27feae1c6e859c9358b3`。下面按实际执行的候选分别列出。

### 电脑连接与终端

- 第八个候选在 5582 完成 [ComputerConnectionDeviceTest](../app/src/androidTest/kotlin/com/tanuki/ui/ComputerConnectionDeviceTest.kt) 15 项及权限用例。包括拒绝连接后进入电脑准备、识别粘贴、二维码无法使用时切换输入、地址和账号分离、切换电脑或认证方式、旧请求回包、指纹变化与取消。不会自动转送草稿里的凭据。
- 通过 scripts/test-ssh-device.py 驱动真实 SSH 测试服务。验证未登录探测、错误指纹、合成账号验证和表单内先取消再无修改重查，全流程 7 次预期握手。scripts/test-ssh-terminal-device.py 经真实 Flutter 界面检查三个窗口、输入路由、解析应答、网格和字号、退出码、关页释放、断开失效。scripts/test-ssh-team-device.py 三轮均完成单次授权、2 个合成助手、真实桥和终端，回收 3 条通道。语音和账号浏览器用例共 5 项，未实测物理麦克风。
- 第六个候选对接 DSH Go 上游 `9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2`，在无外网的 Linux ARM64 虚拟机用 Apple Virtualization 代替 scripts/test-desktop-device.py 的容器传输，沿用测试协议与断言。四组分别完成 DSH 配对、会话与重连，Codex 和 Claude 的选择及撤销，四轮界面交互与一次批准，五轮原实例恢复、取消和收尾。使用真实 DSH 和合成的 Codex、Claude 进程，不调用推理服务。验证配对内容与持久化，未用实体相机扫描另一台电脑。

### 第六个候选的助手、浏览器和运行环境

- 测试盘 5582 含 DSH 0.3.0-rc.4，覆盖三种免 Root 方式的握手、合成任务、计划、提问、团队、单独授权和 Antigravity 路径。另测计划错误、网关、装载器、备用和恢复。桌面连接相关 2 项、文件界面 15 项。5584 不安装 DSH，覆盖模型目录 3 项、基础工具 2 项、终端、项目、快照和损坏恢复、进程归属、安装失败回滚、组件重装、启动状态和版本保护。
- 通过用户指定的 127.0.0.1:3425 回环模型测试实际 CLI。tawcroot 下 Magpie 和兼容配置各 8 个程序，计划模式 7 个，共 23 个组合通过。使用受控端点分别检查 Codex 及 Claude Code 在 Chat Completions、Responses、Gemini 三种请求上的转换。独立测试关闭模拟器外网后的共享授权、两种会话换模、项目恢复和编辑。恢复模拟器移动网络与 Wi-Fi 原设置。
- Claude Code 在受控网页上实际使用浏览器工具，5.002 秒确认网页标记，18.317 秒内含资源回收。另测导航、授权、合成 402、403、422、503、断连、超时、文本拒绝和搜索等。模拟 403 时，1.930 秒确认导航，2.469 秒收到模型拒绝，2.472 秒核对失败阶段与状态码。页面已经打开的反馈保留，未把模型拒绝当作网页打不开，未自动切换账号。未复现个人 DeepSeek 账号的真实拒绝原因。
- Android WebView 元数据、书签、输入与标签页测试 24 项，浏览器权限与用户接管 14 项。账号登录页不进入助手列表。

### 环境与性能边界

- 在首个调试候选上，并发的构建和图形测试期间，PRoot 的渠道用例曾超时。单跑原用例三次分别为 22.815、22.587、22.433 秒，均通过。第二个候选上 41.224 秒通过。同轮测试另遇宿主休眠。休眠跨度及并行执行的耗时不计入[性能对比](RUNTIME-BENCHMARK.md)。
- 独立 Linux ARM64 虚拟机可在隔离环境里执行真实容器和 chroot 任务，另做基础工具复核。首次两轮 30 项，更新 Bridge 后两轮各测 15 项。Android 的授权对话、设备内核、真实 Root 管理器与移除权限仍需在真机验收。

### 第八个候选无 DSH 独立安装

[FreshCliDeviceTest](../app/src/androidTest/kotlin/com/tanuki/FreshCliDeviceTest.kt) 在 5584 新建两份独占空目录，真实安装 Ubuntu、Node 和指定助手。两轮都经过基础工具检查、安装清单、官方 CLI 启动、主目录快照和恢复、独立终端、回环任务与清理。只处理本次新建的目录。表中为阶段结束时的累计秒数，两轮来源、程序及并行负载不同，不能用总耗时比较下载方式。

| 助手 | 基础归档 | 基础就绪 | 仅指定助手已安装 | 恢复后终端核对 | 回环回复 | 含清理共用 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| Codex 0.180.0 | 联网，空下载目录 | 346.742 | 375.836 | 378.891 | 382.031 | 385.881 |
| Claude Code 2.1.358 | 已校验本地归档 | 218.068 | 243.135 | 244.184 | 246.155 | 247.451 |

Codex 测试在第 0.256 秒完成合成 DeepSeek 授权回调入库，限制仅 Codex 可见并选定模型，再安装基础环境。核验重新下载的 Ubuntu 24.04.5 和 Node 24.24.0 的大小及 SHA-256，分别为 29,936,675 和 58,151,492 字节。两轮初始助手清单均为 0/9，安装和恢复后均为 1/9。Codex 在第 380.894 秒经豆芽网关收到合成 DeepSeek 服务的回答，无需登录 ChatGPT。表中回环回复为随后单独的 CLI 检查。登录和模型服务用夹具提供，未验证个人授权与计费。

### 第八个候选的界面与浏览器

- 5584 的真实 Flutter 测试耗时 34.035 秒，人工核对聊天、重连、更换引擎、账号、按助手分配、弹层、更新默认值、选助手、终端读取失败和本机终端 10 个合成画面。测试账号先为 Codex 分配 test-code，再改成 test-next。渠道总数、可见助手数和当前对话未变。
- BrowserRuntimeIntegrationTest 在隔离目录内实际启动 Linux 端服务，第 212.287 秒完成。没有操作权时可以列出普通标签，不能导航和输入。控制权申请等待用户决定。
- BrowserWorkspacePresentationTest 13 项耗时 396.951 秒。包括视口底部颜色、全屏恢复、搜索缩放、书签、滚动、下载及接管与撤权。

### 网址输入与悬浮窗恢复

- 第八个候选 [BrowserOverlayPresentationTest](../app/src/androidTest/kotlin/com/tanuki/BrowserOverlayPresentationTest.kt) 6 项中通过 5 项。点网址栏后可以提交字符，实际键盘没有弹出。单独复测仍失败。第九个候选尝试监听点按，在全套测试前单测两次仍失败。模拟器原先已启用连接实体键盘时显示软键盘，没有改输入法或系统开关。
- 临时调试包只跟踪触摸阶段、焦点、待显示请求和 Android 输入法回执。第一次抬手让编辑器取得焦点，没有触发点击。原生输入法请求在 PHASE_CLIENT_VIEW_SERVED 失败。窗口约 105 毫秒后才取得焦点，系统随后把编辑器列为当前输入目标。参照 [Android 输入法可见性](https://developer.android.com/develop/ui/views/touch-and-input/keyboard-input/visibility)和 [Android 14 原生文本控件](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-14.0.0_r1/core/java/android/widget/TextView.java)，在 [BrowserOverlayWindow](../app/src/main/kotlin/com/tanuki/browser/BrowserOverlayWindow.kt) 等原生控件处理完抬手后检查是否新获得焦点。无需另设手势识别器。焦点和输入法连接就绪后再显示。待显示请求最多保留 1 秒，下次按下、焦点丢失、收起或关闭会取消等待。未将调试输出打入发布包。
- 预演用例首次点击后确认真实键盘显示，随后才设置地址、提交字符，验证键盘上方仍能点击「前往」。在撤销系统权限后，应用已直接恢复浏览器，测试仍在找对话抽屉。改为等待前台页面就绪，核对原 WebView、网址、返回聊天和网址栏。另测收起、展开、重新点击和撤销权限。第十个候选上键盘用例单跑 33.815 秒，整组 7 项用时 234.367 秒。也覆盖首页、拖动、尺寸、整页截图、缩放、不同显示密度与通知关闭。测试后复核系统悬浮权限及密度。
- 第十个候选相对第九个只修改 BrowserOverlayWindow.kt 和 BrowserOverlayPresentationTest.kt。第九个候选相对第八个只修改前者。第八个调试 APK 的 SHA-256 为 `103e3643f08dbeb35df63f303bf7cea9564aeebca55e36e5bc5d1547e96e67b1`，第九个为 `204ed5ecedcdd3e679f2f6a5eb1fa831924ba8689bc3d1b2e36a9d8ba2317d55`。第九个候选复测了上述电脑表单 15 项、权限、取消后原地重查、三窗口终端、三轮协作以及语音和账号浏览器测试。
- 第九个候选在 5582 第一次覆盖安装时空间不足。确认 0.1.25 后已不再使用旧版适配器路径后，仅移除该调试包内旧版四组可重建的 npm 依赖，保留包清单和锁文件。可用空间从 596,892 KiB 增至 1,208,616 KiB，随后成功覆盖。没有处理个人资料、当前安装的 CLI 或账号配置。

### 按候选包区分结果

- 第二个候选的真实浏览器界面用例共 13 项，经 443.168 秒通过。第一轮曾有 8 项失败。排除系统首次全屏提示的影响后，按可输入编辑器、可点击开关、真实授权状态和 WebView 已经提交的帧重新定位。保留浏览器底部原采样点、颜色阈值、30 秒手动接管和明确撤权的断言。
- 第三个调试候选 APK 的 SHA-256 为 `86f7af7cfbcbf785f901bab400bff6a7c3a697714a702a3a8d28e0f189035ef2`。与第四个候选逐项核对。两个版本只变更 Flutter 的 `agents.dart` 和 `agent_setup_test.dart`，后者新增暂停授权后重新检查的用例。没有更改 Kotlin、原生管理组件、脚本、桥接协议或 Android 测试代码。比对实际安装的第三个调试 APK 与第四个候选。除签名项外 434 个文件中，433 个内容完全一致，唯一不同的是 assets/flutter_assets/kernel_blob.bin。两个仪器 APK 的 SHA-256 一致。
- 第三个候选在 5582 完成 7 项 RuntimeTreeCleanupTest、1 项备用源中断及离线续传。另测真实 Ubuntu 官方归档。主动中断时保留 524,288 字节，重试首次进度同为 524,288 字节，下载完成并校验了 29,936,675 字节，用时 9.756 秒。
- 在 5584 进行 3 项 ModelCatalogDeviceTest、2 项 BaseReviewDeviceTest、1 项组件事务恢复和 1 项受管终端测试。tawcroot、Direct、PRoot 的终端各检查 8 个命令及 2 个真实版本。快照、损坏导入、启动提示、安装器名称、版本保护等 19 项通过。
- 第三个候选在 5584 通过 BrowserMetadataTest 9 项、BrowserIntegrationTest 和 BrowserLibraryTest 共 6 项、BrowserInputThreadTest 6 项、BrowserTabLifecycleTest 3 项及 AgentBrowserControlTest 14 项。包括新加的仅有临时索引、保存回执、下载中写入失败和并发截图保护。临时模式下不向新下载地址发起请求，保留原索引及旧文件。
- 早期审查发现临时浏览仍能建立失去索引的新文件，重启后不能打开或删除。修正为先持久化登记再写数据，完成状态提交失败时只清理本次文件。复查同时发现已分配的暂停渠道仍显示「刷新模型」。第四个候选改为「重新检查」，只读本机状态。若在其他窗口重新开放授权，需再次点「刷新模型」才会向模型服务发起请求。

### 排障与复测

- 第四个候选在真实 Codex 0.180.0 上首次重开测试失败，第一轮只发出 1 次请求，界面却认为历史无法确认。在独立 HOME 和合成回环模型上复现。Codex 对不在内置目录的模型先发一条缺少元数据的警告，紧接着才开始回合。第五个候选仅认可与当前模型完全匹配、发生在回合及推理开始前、字段符合该版本的这条警告。模型名、级别、内容、时机或字段不符的用例继续拒绝回放。脚本测试先失败再通过。本机官方 CLI 同一输入在修改前返回 unknown，修改后返回 text。没有修改厂商程序或账号权限。
- 第四个候选的 23 个官方 CLI 组合中，Goose 的兼容协议用例有一次在启动前被拦截。相同条件单独复测两次通过，用时 1.374、2.018 秒。该测试直接调用装载器，绕开了正式入口的恢复等待。现场未记录自检结束，无法唯一归因。为逐项选择运行方式的测试补齐和正式入口一致的等待，继续要求实际装载器与指定项相符。
- 另在进程输出测试中确认，子进程在首次查询空管道后写入最后一段并立即退出，可能漏掉成功标记。新增三项回归，旧逻辑漏读一项。现在只在管道空且进程已结束时复查可读字节，不等待其他写端关闭。用宿主合成子进程固定时序，两条输出通道各 20 次均取到尾段，错误标志和非零退出仍各 20 次被拒绝。该实验独立于上面的 Goose 启动问题。
- 第五个候选在 SSH 指纹卡上取消再立即重查时失败。旧测试在取消后改了密码，让表单恢复，掩盖了问题。用真实 SSH 测试服务重现，完成 4 次握手后「检查连接」仍不可点。修正为只释放本次确认关联的表单状态。第六个候选原地重查、修正凭据、再次核对指纹和连接成功的完整 7 次握手均通过。取消和检查都没有将凭据传给电脑，也没有提前记住指纹。
- 5582 首次覆盖第六个候选时 Android 报 INSTALL_FAILED_INSUFFICIENT_STORAGE。确认运行环境空闲，仅删除调试包内三处可再生的 Node 编译缓存，合计约 54 MiB。保留下载包、已安装程序、项目和配置。重新覆盖成功，核对两个模拟器的应用与仪器包散列值。

### 18 个验收场景

| 场景 | 本次验证 | 边界 |
| --- | --- | --- |
| 1. 免 Root 首次安装 | FreshCliDeviceTest 空目录建基础环境，初始助手数为 0 | Codex 联网安装，Claude Code 使用已校验的基础归档 |
| 2. Root 首次安装 | Linux ARM64 独立虚拟机运行原生管理组件，检查文件系统和工具 | Android App 在 Root 真机首装未测 |
| 3. Root 但内核能力不足 | BackendSelectionTest 与 RootBaseReviewTest 验证选择和复核，另测有限 proc 的 chroot | 模拟授权与内核能力，未在 Root 手机上触发 |
| 4. 拒绝 Root | RuntimeBackendDeviceTest 在无应用授权的 Android 上验证拒绝状态及普通路径 | 第三方 su 授权弹窗未测 |
| 5. 只安装 Codex | 空环境内安装、核对清单并完成合成对话 | 无 DSH |
| 6. 只安装 Claude Code | 独立空环境内安装、核对清单并完成合成对话 | 无 DSH |
| 7. 无助手时先配置账号 | DeepSeekAccountTest 合成授权，ModelCatalogDeviceTest 验证安装前选模型、保存与撤销 | 未登录用户账号 |
| 8. Codex 使用 DeepSeek | 实际 Codex 通过本机网关使用指定回环模型，另验合成 DeepSeek 授权分配 | 未用个人账单验证 |
| 9. 共享渠道 | 关闭模拟器外网，Codex 与 Claude Code 共用一个合成渠道，按模型固定请求 | 4 次回环请求 |
| 10. 运行中换模型 | LiveModelDeviceTest 验证当前回复结束后才切换，不重发、不改默认值。另测重开纯文字对话 | 受控服务分别收到 5 次、2 次请求 |
| 11. 异常与恢复 | RuntimeTreeCleanupTest、RuntimeRepairDeviceTest 和组件事务回滚 | 构造中断状态，未做物理断电 |
| 12. 切换后端 | RuntimeBackendDeviceTest 验证三种免 Root 路径、独占、停止和重启 | Root 与免 Root 真机互切未测 |
| 13. 更新后数据 | 验证调试包覆盖和上一版应用内升级，检查项目、配置与对话 | 见上方版本说明 |
| 14. 大量终端输出 | 同版 AOT 9 次输出 1 MiB，60 次 Tab，独立测量输入及回显 | 实体机帧率未测 |
| 15. 安装失败和断点 | ComponentReinstallTest 验证失败和取消回滚，DownloadRecoveryTest 验证镜像不可用、续传及离线提交 | 详情见独立安装 |
| 16. 撤销 Root | RuntimeBackendDeviceTest 构造失效选择，验证不再获准运行、可回到普通方式 | 使用真实 Root 管理器动态撤权未测 |
| 17. 残留进程与挂载 | 独立 Linux 虚拟机和 Android 特权测试夹具核对退出清理 | 真实手机长期后台未测 |
| 18. 越权模型调用 | 模型目录翻页期间撤权、团队成员未授权、共享渠道失效和跨渠道计费保护 | 受控账号和服务 |

## 2026-12-26 · 豆芽 0.1.49 · 独立安装、渠道和终端

### 版本与覆盖安装

- 合并基线 6f1382b703c1900e036ca14c6a31fae3e976141c。调试包 com.tanuki.modern.rewrite.workspacecheck 在两个 Android 14 ARM64 测试模拟器上覆盖安装。Pixel_7_API_34_arm64 的 emulator-5582 已有 DSH 0.3.0-rc.4，emulator-5584 无 DSH。调试 APK SHA-256 为 24e92128c0fac1ddfbc95f2d4a3cd9881b86a2943f5af10feb3d6c5d164c01fa。测试只接触隔离夹具、合成数据和用户指定的本机回环服务。
- 上一版 GitHub 的 7 份附件下载核对通过。开发签名应用 com.tanuki.modern.workspacecheck 在 5584 通过应用内更新从 0.1.47 覆盖到 0.1.48，安装后的 APK 与发布文件相同。账号、模型选择、历史和 Codex 可用。模拟器安装权限在测试后恢复。0.1.47 的旧安装完成页出现应用类名，0.1.49 使用系统可直接读取的「豆芽」名称，另有 AppBrandingTest 和 APK 资源检查。0.1.49 的应用内升级实测须在发布后进行。
- 在 0.1.48 开发签名应用上确认切换前保留原对话，切换确认框停留到正在生成的回复结束后仍可确认。下一轮才使用新模型，三次回环请求按照选择依次落在第二、第一、第二个合成模型。未接入第三方真实账号。

### 独立安装与快照

[FreshCliDeviceTest](../app/src/androidTest/kotlin/com/tanuki/FreshCliDeviceTest.kt) 在 5584 使用独立空目录，每轮只复用校验过的公开 Ubuntu 24.04.5 和 Node 24.24.0 归档。完整执行基础环境准备、工具检查、选定助手安装、主目录快照和恢复、真实版本检查及对话。初始安装列表 0 项，完毕仅指定的 1 项已安装。每轮都拒绝出现 DSH。未从网络重新下载两个大归档，没有清空手机已有环境。

| 选项 | 基础就绪 | 命令行版本 | 用例总时长 | 结果 |
| --- | ---: | --- | ---: | --- |
| Codex | 243.037 秒 | 0.180.0 | 306.008 秒 | 通过，tawcroot |
| Claude Code | 278.041 秒 | 2.1.358 | 318.387 秒 | 通过，tawcroot |

- Codex 场景在准备 Ubuntu 之前走完 DeepSeek 授权挑战、合成回调、仅允许 Codex 和选模型。恢复后通过真实 CLI、网关与模拟的 DeepSeek 服务完成问答，再走回环协议。未登录 ChatGPT。[BoundCliChecks](../app/src/androidTest/kotlin/com/tanuki/chat/BoundCliChecks.kt) 另验旧历史、重试、暂停渠道和离线 DSH 不会被误用，原渠道可以继续。
- 各轮恢复后检查主目录回滚、项目新版本保留、旧的 CLI 登录标识失效、程序链接与版本仍然匹配。BaseSnapshotDeviceTest、恢复事务、文件占用保护、安装名称及版本切换保护合计 19 项通过。只恢复同一组基础组件。快照含主目录内的程序和可能存在的 CLI 凭据，不能替代异机备份。
- 无 DSH 的场景覆盖真实 CLI 和合成账号，并单独测试指定的兼容回环网关。没有拿模拟的登录、网页、响应或本机网关代替第三方账号的真实登录和扣费。

- 另用第 4 个调试候选（SHA-256 8ff7dd115058f6f41a677496d16861781a20b308d799a4c32c6a23daad9835b5）在独立目录准备基础工具。249.225 秒就绪，随后单独申请 DSH，官方 npm latest 返回 0.3.0-rc.4。实装和启动后停止服务，创建快照，恢复旧文件，删除测试程序入口，再检查版本，修复同一版本，正常启动后验证恢复记录与项目，合计 629.73 秒。没有启动、读取或替换用户自己的 DSH。最终候选复测版本准入和恢复守卫，没有再重复整轮 npm 安装和修复。

### 网页与账号

- 5582 的 ModelChannelDeviceTest.localPlanFailureRoundTrip 通过，6.331 秒。使用已安装的 DSH，模拟模型服务异常，确认错误返回正确的会话。弱网下迟于 15 秒的失败标记可能失效。没有依靠用户数据、网页标题或模型生成的文字判断 HTTP 原因。

- 在无 DSH 的 5584 上用官方 Claude Code 配合合成 DeepSeek 接口，模拟工具返回后拒绝下一次推理。导航工具成功回执 1.621 秒，页面确认 1.727 秒，核对模型服务 403 提示 2.260 秒。另测正常导航、按需发现、断流、拒绝、本机授权变化、402、422、超时、503。Claude Code 和 Codex 分别走三种图像回传协议，共 6 项。通过只代表错误来源和工具状态识别符合预期。
- 实际 Claude Code 调用用户指定的回环模型读取受控 WebView 页面，3.995 秒确认页面标记，随后验证测试浏览配置已清理。没有向用户的 DeepSeek 账号发送验证请求，也不能由这些测试推断用户遇到的 403 具体来自何处。
- 早期候选中一次拒绝场景在启动空闲检查失败，尚未发送模型请求。修复初始化和项目恢复的时序后，先连续跑三轮断流、拒绝和 403 回归，再在最终候选完整复测。未将当时的重试结果当作原版修复。

### 渠道权限与多助手

- 5582 三种免 Root 方式各验证 5 项，含账号和模型、提问、分会话团队状态和团队委派，15 项通过。另用真实 DSH 连接用户指定的回环模型，切换装载方式后重新读取，1 项通过。八个官方 CLI 各用 Magpie 与 OpenAI 兼容配置调用 deepseek/deepseek-flash，16 项通过。另有七个 CLI 的方案协议测试通过。这些测试不证明真实供应商的某个账号有相应额度。
- 5584 上两个真实 CLI 同时使用一个合成渠道。临时关闭测试实例的 Wi-Fi 和移动数据，观察 4 次请求，逐个撤销助手授权，验证另一个助手继续对话。36.627 秒完成，原网络状态已恢复。另测运行中换模五次模型请求及拒绝推理强度时无跨轮污染。

- 实际 DSH 的主会话委派经合成方案账号发送。待确认时不投递，重新选择并确认后收到回复，暂停渠道后拒绝再发。续聊成员采用合成主子投影验证，只在同一计费渠道、两个模型均获授权时放行。当前未用真实子助手做端到端验收。
- 实时语音用模拟音频、阻塞连接和合成渠道验证密钥替换、停用、删除、通话中撤销以及权限窗口时序。不代表已使用真实语音模型。

### 连接电脑和维护

- [SSH 多助手测试](../scripts/test-ssh-team-device.py) 在临时服务器先完成 SSH 身份核对，再经同一连接启动两个合成电脑端 CLI，使用真实的手机与电脑间桥接协议，经过三轮任务和汇总，PTY 输入、尺寸、回显正常，结束后检查三条通道关闭。另验只填地址检查连接且握手不带认证、错误指纹不提交口令、输错密码和取消后重新连接、改正后返回对话，以及三个 Flutter 终端的窗口切换、输入路由、网格复用、字号重排与退出。手机未向电脑转发模型凭据。
- 通过项目映射 2 项、工作区占用保护 6 项、停止计划、自定义脚本、修复中断各 1 项。桌面重连 3 项、安装权限返回 1 项、电脑准备、扫码帮助、检查连接、取消与返回、身份确认及私钥替换共 11 项。DownloadRecoveryTest 两项通过。
- 清理本次开发工作区内前几轮测试的 17 份临时 Flutter 构建缓存，以及与保留的发布文件逐一比对 SHA-256 相同的 24 份下载副本。保留 AVD、Linux 虚拟机、构建工具和正式归档。没有清除模拟器数据。


### 原生显示和语音

- SpeechCallTest、SpeechAudioPipeTest 和 AccountBrowserTest 在 5582 共 5 项通过。使用合成读写事件，不申请真实麦克风、不使用真实登录。
- FlutterChatIntegrationTest 在 5582 验证真实 Flutter 绘制表面，测试数据为合成对话。在同一宿主换连接时复用表面，在替换引擎时重建表面。登录入口、模型入口、助手列表与终端页能打开。截图复核发现，这份历史夹具没有提供 WorkspaceHub，模拟在线时后端仍处于停止状态。因此账号读取和会话终端列表在这份夹具中均失败，助手行重复显示账号错误，终端同时显示错误和空列表。没有把这项入口测试当作两条完整功能链路通过。模拟账号、连接和终端的独立覆盖见上文。

### 运行环境和终端

- 在 emulator-5584 使用发布模式探针复测冷启动、三种装载方式各三次 1 MiB 输出和每种 20 次 Tab 按键。终端显示和按键往返的测量范围见[运行基准](RUNTIME-BENCHMARK.md)。其 23 份库、AOT 代码和受管资产与开发签名 APK 一致。完成后重新覆盖安装同版本调试包，再做运行环境测试。
- RuntimeTreeCleanupTest、RuntimePerformanceProtocolTest 和 RuntimeBackendDeviceTest 分别通过 7、3、8 项。应用侧复测 tawcroot、Direct、PRoot 和 PTY。Android 调试镜像允许测试用的独立 shell 夹具获 Root，执行 chroot 基准、运行检查和回收流程。DroidSpaces 在这台模拟器上缺少内核能力。没有向应用或助手开放宿主特权。未以模拟器结果替代真实 Root 手机的安装、撤权和重启验收。

### 主机检查

- Flutter 格式检查 84 个文件，0 处变化。flutter analyze --no-pub 无问题。flutter test --no-pub --concurrency=1 通过 576 项。运行的是调试与组件测试，发布路径吞吐另测。
- :app:testModernDebugUnitTest 共 2403 项通过，含上游桌面网关相关 11 项，无跳过。:app:compileModernDebugAndroidTestKotlin 及 :app:lintModernDebug 通过，0 错误、124 警告、2 提示。调试、仪器、发布及终端探针分别构建和核对。
- 首次 JVM 运行有 1 项失败。主、子会话改用同一渠道后，测试在等待主机确认新可见范围时过早期望主会话可发。只改 DshTeamGrantTest，先断言两边暂停，再确认范围并断言只有获准模型可以发。重跑全部通过。设备测试所用应用和仪器源码不变。
- Node 运行模型桥、工具和协议等 144 项通过，RPC 契约与 SSH 多助手脚本自测通过。实际应用与测试包版本分开检查，APK 另查签名、ARM64、targetSdk 28、Flutter、原生组件和第三方许可。
- Android Root 真机、低版本系统、厂商安装器、真实 DeepSeek 账号的原始 403、真实跨公网连接、长时续航和声学回声未验收。未在本版重跑的特权、弱网和后端用例见 0.1.48 的逐项记录。

## 2026-12-26 · 豆芽 0.1.48 · 运行环境、助手账号与电脑

### 范围

- 从合并 0.1.47 的主线 48c7c77f9386bc986b690768e4bd7c7ee73c93ac 开始。调试设备是两台 Android 14 ARM64 userdebug 模拟器，均使用 Pixel_7_API_34_arm64 测试镜像。5582 有 DSH，5584 默认只含基础环境和外部助手。调试包 com.tanuki.modern.rewrite.workspacecheck 和发布渠道 com.tanuki.modern.workspacecheck 分开。测试只使用合成账号、临时项目和用户指定的回环模型。
- 下面区分同版不同候选、合成测试及历史验证。真实 DeepSeek 授权、真实手机和公网中继均未代验。所有 Root 测试都区分调试 shell、普通 Android 应用和独立虚拟机。
- [后端和终端实测](RUNTIME-BENCHMARK.md)含计时定义、运行条件和重现步骤。对话获取首字的时间包含上游等待。终端显示回执包含调度和平台通道。

### 按需求回归

| 场景 | 验证与边界 |
| --- | --- |
| 1 免 Root 首装 | 独立临时目录载入经过哈希校验的公开 Ubuntu、Node 压缩包，重装组件并复核工具。没有 DSH 启动或安装要求。无缓存从零联网首装须另测 |
| 2 Root 首装 | 独立 ARM64 Linux 中使用内置管理组件启动 Ubuntu，验证 PID、挂载、普通 UID、能力清理和终端。Android Root 手机安装流程未验收 |
| 3 内核能力不完整 | AVD 的调试 shell 有特权但内核探测值为 8179。完整容器不通过，在独立夹具中实际执行兼容 chroot |
| 4 拒绝授权 | APK 无可用 su，验证拒绝状态不反复请求，后台与恢复路径另有 JVM 回归。真实 Root 授权弹窗未验收 |
| 5 只使用 Codex | 0.1.47 升级测试环境只有 Codex 且没有 DSH。此版本另在无 DSH 的调试环境中对 Codex 单独发起真实回环任务 |
| 6 只使用 Claude Code | 无 DSH 时独立运行官方 Claude Code 和浏览器工具。与其他 CLI 共存，纯 Claude Code 的全新安装未单独复测 |
| 7 先登录、后安装 | 账号入口、合成授权、目录与模型可见性用 JVM 和 Flutter 回归。未使用用户真实账号完成授权 |
| 8 Codex 选择 DeepSeek | 官方 CLI 实际使用回环 deepseek/deepseek-flash。豆芽登录协议另以合成服务验证。没有把本机网关当成个人登录 |
| 9 共用渠道 | 无 DSH 的官方 Claude Code、Codex 并发共用单一合成账号和不同模型。临时关闭测试机 Wi-Fi 和移动网络，检查共四次调用及选择性撤权，原网络设置已恢复 |
| 10 运行中换模型 | 验证当前轮延迟切换、仅切换同一授权下的模型、跨账号确认、撤销与上一轮迟到的回执。真实外部客户端竞态见下文 |
| 11 异常退出 | 临时夹具验证残留写入标志、切换中断、恢复与修复。未模拟厂商强杀后全部系统行为 |
| 12 切换运行方式 | 三种免 Root 方式实测生命周期、活动终端、项目、文件传输互斥。Root 方式在单独内核中测，不当作手机无缝热切换 |
| 13 覆盖更新 | 0.1.46 → 0.1.47 开发签名实测保留 Ubuntu、Codex、合成账号、多模型与历史。0.1.48 调试候选亦原位更新。预发布签名版本再次升级结果须在发布后核对 |
| 14 大量终端输出 | 逐字节核验 1 MiB、再次附着和尺寸调整，另测 Flutter 显示回执。真实手机帧率、触摸延迟未测 |
| 15 失败与网络 | ComponentReinstallTest 失败回滚、取消及中断事务使用隔离目录。DownloadRecoveryTest 实测中断官方 Ubuntu 下载后的恢复与 SHA-256 校验，另测合成的断网与来源隔离。未做真实蜂窝断网长程下载 |
| 16 撤销 Root | Android 侧模拟先前授权失效，验证回到免 Root，手动选择失效时阻止启动。未在 Root 管理器中人工撤权 |
| 17 停止清理 | Linux ARM64 及 AVD 独立夹具核对进程、锁、挂载和退出。真实厂商内核未验收 |
| 18 渠道隔离 | 账号暂停、助手范围、模型范围、编辑版本、授权撤回、旧会话重播和 DSH 选择回执均有拒绝路径。没有静默改投其他渠道 |

### 电脑连接与工具

- 通过临时 Ed25519 SSH 服务器测试首次核对、取消、密码修正和重连。三个独立终端验证输入和输出路由、窗口调整、退出和断开。设备测试另覆盖换私钥、主机公钥变化、扫码图片、粘贴和切换地址。终端可独立于电脑上的 Node 和 DSH 使用。
- 本版第四、第六个候选在 5584 上均通过上游 DSH Go 桌面网关的四套测试。电脑为独立 ARM64 Linux 虚拟机，连接经受控回环。实测 DSH 实例、配对、退出、恢复和撤销。Codex 与 Claude Code 使用上游电脑网关和合成助手，测试原生操作、批准一次、取消以及跨连接恢复。在新地址验证成功前保留原始配对。未用真实电脑摄像头、真实网络账号或公网配对。
- SSH 重试的 JVM 测试复现原电脑断开时，错误重试另一个刚失败目标的问题。重试切换需重新确认，测试连接不能升级为保存或安装。未复现真实跨网卡掉线。

### 模型与浏览器

- 官方 Claude Code 在受控 WebView 页面中读回随机标记。标记不出现在问题里。真实模型由用户指定的 127.0.0.1 端口 3425 提供。第四个候选在 4.901 秒读回标记，第六个候选在 4.450 秒读回标记，两次各发出三次模型请求。第六个候选主用例共 17.57 秒，另清除测试浏览器配置并独立确认已删除。
- 第六个候选在合成 403 场景中，1.978 秒工具返回导航成功、2.094 秒收到页面确认、2.631 秒核对到服务端拒绝提示。用合成的手机 DeepSeek 账号接口测试导航成功后，模型拒绝继续处理工具结果、本机授权变化、首个请求拒绝、格式不兼容、超时、断流、402、403、422、503。验证不自动重复打开网页、不把本机拒绝报告成供应商拒绝。没有用户原始服务端响应，无法判定该次 403 的实际原因。原生 DSH 的独立账号适配器未按 CLI 的方式显示全部细分原因。
- 实际官方 CLI 验证 8 个助手各两种回环配置及 7 个合成方案。Codex、Claude Code 另验证 Responses、Chat Completions、Gemini 协议及拒绝不兼容思考强度后下一轮状态。DSH 在 tawcroot、Direct 和 PRoot 各验证模型、计划、提问、团队协作四个流程。通过回环模型发送并在重新连接后查看原会话。
- [DeepSeek 思考模式与工具调用](https://api-docs.deepseek.com/guides/thinking_mode)要求在带工具的多轮请求中保留协议所需的推理字段。官方文档对缺失该字段描述的是 400。不能据此推断手机账号遇到 403 的具体原因。工具历史不完整的显式思考请求不会以更弱模式自动重试。
- DSH 模型设置与发送是两次独立 RPC。已核对会话、渠道、模型、权限和回执序号，仍不能向用户保证另一台设备不会在最后一次检查与发送之间并发修改。

### 构建与专项测试

- 在隔离 Flutter 副本执行 `dart analyze lib test` 和 `flutter test --no-pub --reporter expanded --concurrency=1`，最终候选分析干净，541 项通过。执行 Gradle 的 `:app:assembleModernDebug`、`:app:assembleModernDebugAndroidTest`、`:app:compileModernDebugUnitTestKotlin`、`:app:testModernDebugUnitTest`、`:app:compileModernDebugAndroidTestKotlin` 和 `:app:lintModernDebug`。2,338 项 JVM 全部通过，零跳过，含指定上游桌面网关的 11 项。lint 0 错误、124 条警告，未将警告记作清零。
- 第四个候选按 verify 工作流在隔离 HOME 执行 25 组主机检查，均成功。macOS 与独立 ARM64 Linux 的 216 项 Node 集成回归通过。检查离线二维码助手对 ED25519、RSA 与三种 ECDSA 主机公钥的显示和拒绝路径，合成指纹不用于信任设备。Linux 还通过 15 项监护者测试，验证退出、孤儿回收、拒绝危险的进程控制和互斥。相关原生实现及工具脚本在后续两个候选未再改动。
- 第五个候选的 ComponentReinstallTest 在 5584 上用时 558.931 秒，三项实际执行均通过。临时目录只从公开缓存复制并校验 Ubuntu 和 Node，重新安装、取消、失败、回滚和原项目保护均有断言。刻意移除 npm 后，检测到受管目录内的额外配置时保留原样并提示备份，移除合成干扰后原版本恢复，DSH 哨兵没有执行。
- 第六个候选在 5584 上运行 ProjectMappingDeviceTest 两项、WorkspaceRuntimeGuardDeviceTest 六项、RuntimeStopPlanDeviceTest 一项、CustomCliDeviceTest 一项、RuntimeRepairDeviceTest 一项、SharedChannelDeviceTest 一项、DesktopRelinkDeviceTest 三项、DownloadRecoveryTest 两项、UpdateInstallDeviceTest 一项和 ComputerConnectionDeviceTest 四项，22 项通过。验证活跃租约和残留写入时恢复不会覆盖数据或误标恢复失败，解除后能恢复并保留变更前内容。真实测试中断 Ubuntu 下载并完成公开哈希核对，另测合成断网和离线提交。
- 第四个候选的 PRoot 提问首次连接异常，原样重跑通过。第五个候选所有 12 项一次通过。第六个候选在 lint 与另一台设备同时高负载时，PRoot 合成渠道清理步骤在 69.415 秒后发生 SocketException。相同代码、参数和原始超时，改为单独运行后 22.489 秒通过。未找到能确定因果的服务端证据，保留并发高负载的风险。没有调整超时或自动重发写入。
- 串行复测 PRoot 的模型、计划、提问、团队共 4 项通过，耗时分别为 22.489、15.738、18.102、29.25 秒。随后在 5582 实测 23 组 CLI 加一轮真实 DSH 网关请求。5584 另跑思考强度回归一项、设备主流程 51 项（含再次验证部分下载和 SSH 场景）及真实浏览器三个阶段。临时 SSH 服务器、回环端口及测试页面已清理。
- 在没有其他设备回归或 Gradle 构建的时间段运行 RuntimeTreeCleanupTest 七项、RuntimePerformanceProtocolTest 三项以及 RuntimeBackendDeviceTest 八项，全部通过。ADB 特权调试夹具另用 NDK 27.2.12479018 的 aarch64-linux-android26-clang 编译，执行 `python3 -B scripts/test-root-runtime.py --compiler "$NDK_BIN/aarch64-linux-android26-clang" --serial emulator-5584 --confirm-test-data --benchmark`，输出 guest verified 和 OK。Android 侧的两个特权后端没有主动弹出授权。运行时数字分列在[基准](RUNTIME-BENCHMARK.md)。

- 执行 `:app:assembleModernRelease`、`:app:assembleModernProbe` 与 `:app:assembleModernProbeAndroidTest`。使用 aapt、apksigner 与逐项 ZIP 内容校验，确认开发签名、版本、目标包、许可、ABI 和运行库。23 个关键文件逐字节一致。应用冷启动到首屏单次 1,318 毫秒。每个免 Root 模式用 TerminalDisplayDeviceTest 各跑三次，共九次均完整收到 1 MiB 并收到终端查询应答，随后恢复同签名调试包。中位轮等待 Flutter 回执时间为 1,427–1,569 毫秒，包含调度和平台通道，仍有优化空间。
- 预发布包 com.tanuki.modern.workspacecheck 0.1.48（53）共 31,965,068 字节，SHA-256 `29f22cf96bb93279bd184febe8272760fc41d60e6204b7f7a8046faa6c615887`。开发签名证书 SHA-256 与 0.1.47 一致。包名沿用更新渠道，应用名称是豆芽。公开附件状态见 [0.1.48 取包说明](ARTIFACTS.md)。
- 公开检查将 5 行带用户名的合成 SSH 地址标为可能的邮箱，工作树、暂存区与压缩包合计 15 处。仅在三份测试源码中改用保留域名 .example，单独保留不带用户名的 .local 样例。重新执行 `:app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest`，2,338 项通过。向 emulator-5584 仅覆盖安装测试包，重跑 UpdateInstallDeviceTest 一项和 ComputerConnectionDeviceTest 四项，均通过。复查候选源文件清单，产品源码与已测 APK 摘要不变。

## 2026-12-26 · 豆芽 0.1.47 · 电脑会话、工具回传和本机恢复

从 060e83df2febc3e0851b40146153bdcc0f2aefd8 构建。[历史记录](DEVELOPMENT-HISTORY.md)列出交付边界。两台设备为同一 Pixel_7_API_34_arm64 的受控 Android 14 实例。5582 保留 DSH，5584 的新版调试包没有安装 DSH。测试包与开发签名预发布包使用不同包名，测试分组可能重叠。

### 从发布渠道安装和启动

这组是已发布的 0.1.45 到 0.1.46 升级，对 0.1.47 的验收见下文。5582 已有空白安装。5584 已存一个合成渠道，两个模型，Codex 与 Claude Code 各可见一个。通过应用界面的红点进入更新，从 GitHub 下载并确认系统安装，保留原账号范围和默认设置。检查更新到出现提示约 6 秒，安装后一次启动约 2.36 秒。恢复安装权限为关闭。以上为单次观察，受宿主负载和网络影响。

在升级后的 5584 通过引导只安装基础环境。用交互终端核验 Ubuntu 24.04.5、Node.js 24.24.0、npm 11.21.3、Python 3.12.3、pip 24.0、Git 2.43.0、gcc、make、curl。没有安装 DSH。通过选择页只安装官方 Codex，以原合成渠道对话，未登录 ChatGPT。隔离回环确认只收到一次 Chat Completions 请求并且屏幕出现预定答案。关闭助手后单独放开 Codex 的第二个模型，Claude Code 保留原范围。这个测试没有消耗用户的真实模型账号额度。

在 5584 的开发签名包上再从 0.1.46 升级到 0.1.47。手动检查后的 1.04 秒采样仍在检查，3.15 秒采样已显示新版本与红点。从 GitHub 下载、授权后由系统覆盖安装，安装文件 SHA-256 与公开包相同，版本码 52。随后将安装权限恢复至测试前状态。一次 am start -W 的 COLD TotalTime 为 1158 毫秒，仅计 Activity 启动。Ubuntu、单独安装的官方 Codex、双模型合成渠道和历史对话保留。合成服务按顺序收到 3 次请求，使用模型 B、A、B。一次在生成时打开选择器、回复结束后再确认，误报会话状态变化，重选成功。此竞态留待下一版处理。

### Linux 测试启动参数

v0.1.47 的 GitHub Android 作业通过，主机作业在 Goose 用例以 spawn E2BIG 失败。原测试把约 134 KB 的桥源码作为单个参数。使用页大小 4096 字节的隔离 Ubuntu ARM64、普通用户及 Node.js 24.24.0 重现。仅将 scripts/test-douya-mcp.mjs 改为与 APK 一致的 gzip 和 Base64 传参并校验上限。Linux 和 macOS 分别运行 node --test 下的 douya-mcp、mcp-session、model-gateway、plan、douya-account 共 130 项及 cli-setup 63 项，均通过。此次跟进不改产品和已发布附件，标签原作业结果保留。

### 0.1.47 基础设备与主机

- 首个候选在 5584 上的 ComponentReinstallTest 共 3 项，671.983 秒。在独立临时系统目录中安装工具、故意移除受管 npm 入口，修复后仍为 Node 24.24.0，npm 与项目内容验证通过。另验收取消、下载失败与回滚。加入额外配置保护后在第七个候选上再次通过这 3 项，共 587.084 秒。使用经原哈希核对的 Ubuntu 和 Node 缓存，工具安装实际执行。DownloadRecoveryTest 的 2 项中，一项保留 65536 字节后续传并核验 150123 字节。断网和切源使用合成服务。
- 隔离 HOME 运行 8 组 Node 测试 208 项，另跑浏览器、手机、远程托管等 7 个脚本以及 RPC、原生一致性检查。Python 发布、构建等 193 项和中继 49 项通过。
- 在独立、无外网的 Linux ARM64 虚拟机验证 Ubuntu 索引签名和包哈希。以普通 UID 20003、清空权限、临时文件系统运行两个原生项目文件测试及 test-guest-supervisor.py 的 13 项，均通过。与 Android 真机权限无关。
- 第二候选通过上游 DSH Go 网关互操作测试。手机读取合成二维码并保存加密配对记录，验收 Codex 和 Claude Code 的创建、交互、批准、取消与撤销。分别用四轮、五轮脚本实际操作原生界面。电脑端核对断开时任务空闲、恢复后实例与目录保持、批准一次，没有重放输入，结束后无残留会话。电脑助手使用隔离的程序夹具，未登录电脑端真实账号。
- DSH 路径使用 Linux ARM64 的实际 DSH 及上游网关。运行 scripts/test-desktop-device.py 的配对、阶段验证及审计代码，容器拉起和字节中转适配为 Apple Virtualization.Framework 独立虚拟机。网关仅监听临时回环。DSH 初次在实时订阅后未通过重连，未捕获具体异常。加入仅输出异常类名和行号的临时诊断后，连续 5 次完成创建、实时快照、重连、撤销、拒绝旧身份和清理。未关闭主机身份校验。真实 Wi-Fi、相机、局域网发现、远程公网中继与物理电脑的睡眠唤醒仍待验证。

### 候选回归与交付版验证

- 在 Flutter 隔离副本上运行 dart analyze lib test 及 flutter test --no-pub。413 项通过。编译 modernDebug、对应的 AndroidTest、modernRelease。使用固定的上游 agent-host 运行 :app:testModernDebugUnitTest，共 2166 项通过，无跳过，其中 10 项为桌面网关互操作。:app:lintModernDebug 为 0 错误、126 警告，其中一项新增建议使用包含可回收缓存的存储空间 API。自动更新仍按当前实际可用空间保留余量。
- 真实浏览器和模型使用严格限制的回环。官方 Claude Code 只获得打开指定合成页和查看该页的权限。页面正文由 WebView 在内存中生成，标记没有出现在问题中。豆芽经用户授权的 127.0.0.1 端口 3425 发出三次模型请求，两次工具成功，第七个候选分别在 13.880 秒和 13.945 秒收到正确标记并核对通过。第八个候选分别为 7.096 秒和 7.161 秒。关闭、删除和全新进程复核分三次执行，删除前后只操作有空白测试凭据的专用资料。没有访问用户账号或真实网页。
- 上述真实模型路径经 OpenAI 兼容网关访问 deepseek/deepseek-flash。另用合成的 DeepSeek 账号接口配合官方 Claude Code 覆盖按需搜索、断流、拒绝、本机授权变化、402、403、422、超时、503 和正常多轮，要求保留已接收内容、避免重复导航和计费。不能据此判定个人账号上游曾经拒绝的具体原因。
- 模拟器 5584 在同一份无 DSH 的基础环境上用官方 Codex 演练选择、撤销、同账号换模型、权限变化和跨账号确认，合成渠道收到预期的 5 次调用。分别验证已拒绝的思考强度不带到下一轮，六组 Claude Code / Codex 经 Responses、Chat Completions、Gemini 收到截图，项目发布与恢复 23 项，以及两种 CLI 的合成项目审阅和 Codex 对真实本机模型建议修改的审核与应用。所有文件均在受控项目内。
- scripts/test-ssh-device.py 及 --ui 使用本机临时 Ed25519 服务完成指纹、拒绝、修正密码、重新确认及重连。scripts/test-ssh-terminal-device.py 验证三窗口、路由、应答、调整行列、退出和断开。另验收脚本二维码图片与粘贴、换私钥清空旧凭据。DownloadRecoveryTest 在最终候选再次完成两项，含 Ubuntu 官方包中断、重新下载和 SHA-256 校验。
- 5582 上的启动、更新、生命周期与主要功能共 25 次仪器调用通过。第七个候选上，DSH 在 tawcroot、Direct、PRoot 上分别运行计划、提问和团队三项，共 9 次。外部助手共 16 次真实本机模型问答和 7 次模拟 Plan 调用，均通过。
- 测试机 ARM64 Linux 6.12.117 使用 Android NDK 编译 scripts/root-fixture.c 和正式的容器、目录、降权与监护源码。无虚拟网卡，只有临时文件系统和只读合成资料。未启用 cgroup v2 时标志 14335，挂载后 16383。两个场景均完成独立命名空间的容器与普通 chroot 工作负载。模拟 Android 的 uid_10192 父组，任务运行中观测到子组内有 3 个进程。3 次额外容器探测验证普通 UID 10192、PID 2、父进程 1、有效能力为空、NoNewPrivs 和 seccomp。覆盖只读系统、Node 子进程、挂载和映射、脱离会话后回收。chroot 在用时进入另一后端被拒绝，释放后再进入成功。退出后挂载计数不变、子组删除、无遗留测试进程。未模拟真实 su 管理器和 Android 的 SELinux 域。
- 第八个候选再次执行隔离桌面网关的四套测试，分别通过扫码与信任、两种助手的四轮界面交互、跨连接五轮交互以及真实 DSH 创建、实时、重连与撤销。电脑侧验证恢复原实例与目录并完成清理。模拟器 5584 主回归共 51 项，另有思考强度 1 项和真实模型浏览器三阶段。

### 本机助手实测

在 5582 上使用 tawcroot。单位为毫秒，自同一轮开始至桥就绪、首个正文事件与回答完成。第七个候选使用相同的本机深度求索模型和两个明确选择的渠道配置，每项单次运行。数值包含 CLI 与网关开销，受宿主构建负载与模型响应波动影响，不能用作真实手机的延迟承诺。

| 程序 | Magpie 就绪 / 首字 / 完成 | 兼容网关就绪 / 首字 / 完成 |
|---|---:|---:|
| Claude Code | 337 / 2495 / 3024 | 258 / 2134 / 2685 |
| Codex | 221 / 1780 / 2709 | 279 / 1403 / 2373 |
| Gemini CLI | 247 / 4759 / 4825 | 218 / 4437 / 4520 |
| OpenCode | 265 / 3990 / 4037 | 266 / 3380 / 3427 |
| Qwen Code | 346 / 2880 / 2953 | 311 / 2968 / 3015 |
| Goose | 240 / 1257 / 1287 | 362 / 1375 / 1441 |
| Pi | 221 / 1157 / 1183 | 229 / 1114 / 1136 |
| Antigravity | 343 / 2310 / 3282 | 239 / 1300 / 1859 |

### 运行方式与终端

在 5584 上按顺序测量。耗时单位为毫秒。每种方式执行三轮取各列中位数，总耗时含启动、脚本与清理。PTY 单独首开一次、往返 30 次、输出 1 MiB 一次。tawcroot、Direct、PRoot 的 PTY 进程常驻内存样本为 17.6、19.9、19.9 MiB。Direct 的交互终端通过 PRoot 执行。Git 测本地初始化及暂存，npm 测本地包安装，不含公网下载。

| 方式 | 总耗时 | Shell | 128 个小文件 | Git | 离线 npm | PTY 首开 | 往返中位 / P95 | 输出 1 MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tawcroot | 475 | 3.7 | 7.2 | 22.4 | 312.7 | 62 | 1.671 / 2.16 | 365 |
| Direct | 3493 | 42.1 | 21.8 | 461.7 | 2763.7 | 277 | 2.165 / 3.672 | 178 |
| PRoot | 3662 | 18.3 | 176.6 | 427.5 | 2800.4 | 274 | 1.983 / 2.867 | 173 |
| chroot（ADB） | 337.3 | 2 | 4.5 | 10.3 | 228.3 | 81.4 | 1.9695 / 2.561 | 99.3 |

chroot 通过模拟器调试 shell 下的 su 运行，启动与应用内路径不同。内核标志 8179，不具备完整容器所需命名空间，未给 DroidSpaces 填入兼容方式的数字。该模拟器不给普通 APK 授予 Root。完整容器的独立 Linux 验收见上文。

下表记录真实 PTY、宿主通道与 Flutter AOT 终端显示 1 MiB 后的回显。TerminalDisplayDeviceTest 复用合成工作台状态。探针包有独立的测试包名，与开发签名发布包逐字节核对 23 个运行文件相同，包括 libapp.so、原生库和脚本。单批上限为 32768 个 UTF-16 单元。数值是回执间隔和整段吞吐时间，不能直接换算成帧率或单键延迟。

| 方式 | 实际 PTY | 批次 | 回执中位 / P95 | 首次输出至回显 |
|---|---|---:|---:|---:|
| tawcroot | tawcroot | 32 | 123.037 / 224.909 | 4318 |
| Direct | PRoot | 32 | 107.532 / 195.719 | 3606 |
| PRoot | PRoot | 33 | 167.433 / 349.714 | 5555 |

### 失败与限制

- 上一候选用相册导入完整的深色二维码时偶发失败。在 447 个合成样本中复现 12 例，增加完整方码模式后这 12 例均可读。自动化覆盖两种底色和空白图。模拟器再次验收普通 SSH 地址卡和桌面网关配对。没有把图片识别当成物理相机测试。
- 自动升级 Node.js 的旧实现只在同一版本检查受管目录中的新增文件。补充跨版本原始发行内容比对，JVM 覆盖嵌套目录里与新版本恰好同名的文件。真实设备仅测试同版本修复。

- 旧代码把桌面端保留的中断消息当成完整回答。先复现缺少「回复未完成」，添加逐条状态后，实时、后续轮次及重连检查通过。阻塞写测试在旧代码上等待测试保护定时器约 4 秒，修复后两种关闭路径各重复 100 次通过。压力复测另发现释放流与遍历并发，现用同一把锁维护集合。
- WebView 同进程删除已加载资料失败，另一个进程报告删除后，下一冷启动仍能看到旧索引。增加创建、删除写回等待及第三个进程的复查。旧版未持有测试凭据的资料不做猜测删除。此等待只影响仪器测试。
- SSH 表单测试新加了本地私钥回归，旧脚本把整个类的返回当成一次，握手成功仍误判。现指定握手方法并单测本地替换。前期一次主机休眠的 Node 超时不计入通过，重跑完整 208 项无跳过。
- 开发签名 APK 沿用 com.tanuki.modern.workspacecheck。尚无 Android 真机 Root、物理相机、真实个人登录、跨公网弱网、长时后台、跨品牌电池和真实扬声器回声验收。普通 chroot、PRoot 不承担隔离恶意代码的保证。后续覆盖升级验证以预发布记录为准。

## 2026-12-25 · 豆芽 0.1.46 · 手机连接电脑、模型回传和项目文件

基于 main 2661a58c05f001c288daf04b4c45686d023253e5。[历史记录](DEVELOPMENT-HISTORY.md)包含发布包标识。测试在两台已有的 Pixel_7_API_34_arm64 实例上进行。调试包 com.tanuki.modern.rewrite.workspacecheck 最终 SHA-256 为 9c6f3483d7e97b5c704364b73947e8291d929d62369ee7278d36a7d7322d3246。所有工具验收使用隔离文件和合成授权，模型交互分别标注。各组可能有重叠。

最后一次重建只更换 SSH 表单地址提示、合成样例和说明。重跑 JVM、Lint、5582 基础和更新、5584 连接电脑和浏览器模型回归、图文与项目测试。八款程序统一时序、三模式 DSH、模型矩阵和性能记录取前一候选，运行库、桥和 Flutter AOT 与发布包逐文件核对。新旧候选 APK 解包后仅 classes3.dex 和 dexopt 的 baseline.prof 不同。

### 构建和自动化

- 构建 modernDebug、对应 androidTest 和开发签名 modernRelease，检查包名、签名、SDK、ARM64、运行资产和许可证。Flutter 静态分析无错误，376 项通过。JVM 2054 项通过，0 跳过，包括与固定 [DSH Go agent-host](https://github.com/ccch1mneyyy/dsh-Go/tree/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/runtime/agent-host) 的互通。Android Lint 0 错误、125 警告。
- 六组 Node 测试共 183 项，含四种模型协议、图片、工具闭合、请求大小、授权与扩展。独立复核额外运行 27 个合成边界用例。Python 发布、源码、工具链等 187 项，中继 49 项。RPC 契约与原生对应检查通过。
- 隔离 ARM64 Linux 测试文件发布 4 项、恢复 11 项、客体进程监督 13 项。覆盖共享 IPC、后代离开进程组、终止超时、启动计数失效和误占用。未在 Root 真机测试容器。本机 PRoot 和普通 chroot 不能用作恶意程序的安全沙箱。

### Android 14 模拟器

- 5584 无 DSH。真实 Ed25519 SSH 客户端连接临时 Paramiko 对端，确认错误指纹没有提交口令。真实表单验证口令失败、原样重试、取消、更正、核对指纹、连接与断开。Flutter 电脑终端三窗口验证按键、拆包、回显、尺寸、解析应答、尾帧、退出码、回收和重开。电脑配对使用真实上游网关、合成 DSH 对端和隔离配对记录，走二维码解码、配对、重连、撤销和删除。连接通过模拟器回环转发，未覆盖真实 Wi-Fi 组播、相机或外网中继。
- 同一模拟器的 Claude Code 在 WebView 打开受控页面，确认动作完成后对后续模型请求分别注入 402、403、422、503 和超时，验收各自的安全提示和单次失败，另有正常多轮回复。Claude Code、Codex 分别使用 Responses、Chat Completions 和 Gemini 合成服务，共 6 条浏览器截图路径。未登录个人 DeepSeek 账号，无法据此判断用户的 403 是否真由上游返回。
- 官方 Codex CLI 0.180.0 配合隔离回环与合成 DeepSeek 账号。本次先发默认请求 A，再发无法续接的高强度请求 B，最后发默认请求 C。无工具时 3 次授权、2 次模型请求，带 8 次浏览器和文件工具时 11 次授权、10 次模型请求。两组均只有 A 和 C 的内容送到模型。Android 上另用 IndependentAccountDeviceTest 验证 B 留在草稿，C 只带已确认的历史。合成 CLI 另外覆盖非预设 ID 和 CLI 自带强度。
- 项目回归 23 项，通过合成模型检查 Codex 和 Claude Code 的文件修改。另用经允许的回环模型验证 Codex 读取、提出修改、用户确认和落盘。未自动修改真实项目。
- 5582 保留 DSH。基础回归 21 项，包含登录页隔离、工具、运行环境、CLI 和中继。生命周期和更新测试 4 项。三种免 Root 启动方式分别完成计划、问题和团队模式共 9 项。8 款官方 CLI（含 Antigravity）经共享渠道、协议转换两条路径完成 16 次本机模型交互，另 7 项用合成服务验证方案协议。未测试真实外部账号和计费。

### 失败与复测

- 早期测试使用没有入库的模拟配置编号，更严格的身份检查正确拒绝了它们。改用隔离的真实记录，保留删除配置后拒绝复用的测试。另有托管脚本模拟超时，修正测试后整套 JVM 通过。
- 更新用例通过反射查找已迁移的私有方法，首次报 NoSuchMethodException。改为调用共享 APK 身份函数并核对当前构建变体。发布 APK 再用独立工具检查。
- SSH 第二窗口一次未收到预期退出结果。用服务器先关输出、75 毫秒后发退出码的顺序复现。修正后先交付尾帧，拒绝后续输入，最多等 1 秒确认退出码，缺失保持未知。另有两次复测在窗口未切换完成时发出按键，改为核对同一可访问性树中的选中标记和可输入状态。修改后同一候选连续 4 次、随后两次候选也分别通过。

- 宿主首次把渠道校验完成当作已发送，导致 CLI 在本地拒绝 B 后续用带有 B 的线程。仅检查两款预设模型时，CLI 主动指定思考强度仍能触发这个问题。改为所有本机受管 Codex 均等网关允许模型请求后再提交。独立回归还发现过早阻止整条 MCP 连接会导致初始化失败，已分开协商、列举和实际调用。CLI 在模型请求前伪造的文本或成功帧不能提交草稿。
- 桌面网关一次在配对成功后未到创建阶段，首次未保留具体异常，原因未确认。相同候选单独复跑两次和最终候选均完成所有阶段。没有关闭任何主机身份校验。
- 继续核对真实 Claude Code 时，合成服务复现按需发现工具的 tool_reference 兼容问题，以及部分文本流缺少完整结束帧仍被识别为成功的问题。这两项与真实 HTTP 403 分开处理，未计入本版修复。DSH 恢复标记影响独立程序、MCP 的加载方式和手动后端选择仍待加固。

### 运行环境对比

在 5584 按顺序执行。单位为毫秒，每组 3 轮取各列中位数，分别测 Shell、128 个小文件、Git 初始化与暂存和离线安装本地 npm 包。总时长还包括启动、脚本和清理。PTY 首开和 1 MiB 输出各一次，每组 30 次往返。三种免 Root 方式的 PTY 样本常驻内存依次为 17.5、20.1、20.1 MiB。Direct 的 PTY 使用 PRoot。

| 方式 | 总耗时 | Shell | 文件 | Git | 离线 npm | PTY 首开 | 往返中位 / P95 | 1 MiB 输出 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tawcroot | 463 | 3.3 | 6.4 | 18.4 | 310.4 | 75 | 2.14 / 4.707 | 353 |
| Direct | 3241 | 36.9 | 19.9 | 464 | 2569.6 | 305 | 2.592 / 4.523 | 192 |
| PRoot | 3334 | 14.5 | 134.9 | 357.1 | 2536.9 | 301 | 2.74 / 14.299 | 195 |
| 受限 chroot | 435.9 | 2.2 | 5.9 | 12.2 | 314.7 | 71.5 | 2.158 / 2.615 | 124.8 |
| Android 完整容器 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 |

受限 chroot 通过 userdebug 的 adb 调试入口运行，时间包含 adb 调用。内核能力标志 8179，缺少所需的 PID 和 IPC 命名空间，DroidSpaces 未启用。已验证普通用户运行、终端和回收，未验证手机应用获得 Root。

### 发布模式终端

在 5584 执行 TerminalDisplayDeviceTest。通过真实 PTY、宿主通道、Flutter AOT 和 xterm 显示 1 MiB，再输入一条校验命令。工作台状态由合成夹具提供，独立探针 APK 与开发签名发布包核对 23 个运行文件逐字节一致，包含 libapp.so、原生库和桥。单批上限 32768 个 UTF-16 单元，回执间隔和命令回显受模拟器及开发机负载影响，不能换算成屏幕帧率或触摸延迟。

| 方式 | PTY | 批次 | 回执中位 / P95（毫秒） | 首次输出至回显（毫秒） |
|---|---|---:|---:|---:|
| tawcroot | tawcroot | 32 | 102.713 / 168.514 | 3442 |
| Direct | PRoot | 32 | 114.628 / 167.407 | 3833 |
| PRoot | PRoot | 33 | 89.441 / 164.992 | 3171 |

### 助手与手机工具

在 5584 运行 IndependentAccountDeviceTest。启动真实 CLI，每项一次，单位为毫秒。先确认基础环境就绪且未安装 DSH，再分别运行八款程序的浏览器、技能、MCP 与小项目测试，Codex 另测保留上下文的工具调用。以下使用浏览器回合，合成模型按固定步骤返回。首段可见文字包含工具往返。测试期间开发机也在编译，不能视为单机冷启动基准。授权测试核对了变更可见范围后拒绝旧会话。

| 官方 CLI | 打开程序到桥就绪 | 就绪到首次渠道请求 | 打开程序到首段文字 |
|---|---:|---:|---:|
| CODEX | 279 | 854 | 2190 |
| CLAUDE | 351 | 1839 | 3147 |
| GEMINI | 347 | 5454 | 7029 |
| QWEN | 477 | 2951 | 4221 |
| OPENCODE | 332 | 5830 | 8216 |
| PI | 301 | 1035 | 1854 |
| GOOSE | 359 | 1040 | 2626 |
| ANTIGRAVITY | 258 | 2208 | 3183 |

未测项目包括 Root 真机、低 API 机型、真实个人授权和额度、长时后台耗电、跨公网弱网和本版整套首装恢复。模拟器结果不能推算所有手机的续航或性能。

## 2026-12-25 · 豆芽 0.1.45 · 账号、助手与工作区

基于 main 5afe41a3246197fac48e1db04b4a10ad43c4c1af。[版本记录](DEVELOPMENT-HISTORY.md)。在两台 Pixel_7_API_34_arm64 测试实例上使用 Android 14。Debug 包 com.tanuki.modern.rewrite.workspacecheck 的最终 SHA-256 为 6a6e21e81404842d28746e3049686b3ec4601963659bad48fdeeaf356fae9533。未读取用户凭据。合成授权、工具夹具和本机模型的结果分开计数，各组可能重复覆盖同一功能。

### 编译与回归

- Flutter 分析无问题，350 项测试通过。JVM 1917 项通过，无跳过。Android Lint 0 错误、125 警告、2 提示。Node 176 项、Python 236 项、客体 PTY 4 项。特权监控测试另含 9 个情形。DSH 软件包依赖锁检查 737 项、拒绝样例 3 个。Debug、AndroidTest、开发签名 Release 和 AOT 终端探针编译与身份检查通过。
- 在无 DSH 的 emulator-5584，项目工具 11 项，文件管理器与终端联动 2 项，存储限额与无 DSH 启动 2 项，中断与安装回滚 2 项。文件管理、存储与传输另有 32 项。工具独立打开、Codex 独立对话、Codex 调用工具及 Claude 独立对话 4 项。应用覆盖安装后基础环境和已装助手保留。Android 运行时 4 项覆盖拒绝授权与撤权、互斥与状态、独立终端和命令计时。
- 5584 上共用同一份基础环境。官方程序为 Codex 0.180.0、Claude Code 2.1.358、Gemini CLI 0.74.1、Qwen Code 0.31.1、OpenCode 1.19.6、Goose 1.64.0、Pi 1.11.0、Antigravity 1.6.4。逐个启动真实 CLI，8 项浏览器、8 项扩展均通过。前者覆盖 WebView 访问、读取、点击、撤销操作后拒绝导航但能查看。后者涉及技能、MCP、项目文件拒绝与允许、实际运行创建的脚本。页面、工作区、模型回答和授权均为合成数据。这一组不证明多模态截图能被所有上游模型识别。
- emulator-5582 保留 DSH 与升级过的工作区。生命周期、应用更新 2 项，核心 21 项。tawcroot、Direct、PRoot 各 2 项 DSH 交互加 7 项 CLI 的模拟 ChatGPT 方案共 13 项。8 款 CLI 再分别访问用户指定的本机网关两种协议，16 项独立模型对话通过。此实例 Claude Code 为 2.1.357。先前候选在旧版 Antigravity 1.6.3 上按能力拒绝两次运行，随后用「选择 Agent」的更新入口完成 1.6.4 下载、切换与核验。最终候选复测使用升级后的版本。
- 旧版在测试渠道上可能把选作默认助手与允许访问的助手混淆。在新的表单测试中覆盖空范围、只保存不设默认、多个助手各自模型、修改既有权限与失效重登。补测已连接 DSH 的同地址、同模型换密钥或更改鉴权方式，验证重新同步、错误和过期回执。未实际动用用户的 DeepSeek 或 ChatGPT 额度。
- Android userdebug 调试入口内核标志 8179，PID 和 IPC 空间不满足要求，完整容器判为不可用。单独用测试权限完成受限 chroot、普通用户 PTY、进程和挂载回收。另在无外网的 ARM64 Linux 夹具得到内核标志 16383。完整容器和带私有 proc 的 chroot 都验证进程编号 2、普通 UID 10192、两轮 Claude Code 2.1.358 工具请求、关闭与回收。没有将调试入口计作 APK 获得 Root。
- 未验收 Root 真机、厂商后台限制与真实开机、完整 Android 容器、长期功耗、电池和低内存、真实个人授权和公网上游、麦克风与扬声器回声、跨公网对端。普通 chroot 与 PRoot 不提供可靠恶意代码隔离。升级后存量渠道的可见范围原样保留。额外 UI、握手与公开附件的复测结果见对应 GitHub 预发布说明。

在官方 Claude Code 2.1.358 与合成 DeepSeek 请求中，模拟网页打开后第二轮模型服务拒绝。旧 CLI 会显示一条含 403 的回复并再次报错。PlanPort 对 14 个常见状态中的 10 个错误地返回 403，不能将用户反馈简单归于登录失效。此候选未包含针对这项反馈的修改，待下一批单独回归。

### 命令和终端

在 5584 顺序执行，单位为毫秒。每种运行方式各测三轮 Shell、小文件、Git 和离线 npm，取各列中位数。PTY 首开和 1 MiB 输出各测一次，交互按同一轮样本统计。Direct 的终端使用兼容路径。受限 chroot 通过独立调试入口，包含 adb 调用。单次模拟器结果受宿主负载与调用方式影响。

后端功能探测分别用时 85、345、300 毫秒。PTY 样本中常驻内存依次为 14.8、17.2、17.3 MiB。

| 方式 | 总耗时 | Shell | 文件 | Git | 离线 npm | PTY 首开 | 往返中位 / P95 | 1 MiB 输出 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tawcroot | 471 | 3.3 | 6.5 | 19.7 | 324.5 | 37 | 1.67 / 2.074 | 461 |
| Direct | 3401 | 40.1 | 22.3 | 490.7 | 2673 | 266 | 2.326 / 4.346 | 193 |
| PRoot | 3938 | 16 | 147.1 | 370.2 | 3069.7 | 266 | 2.109 / 2.835 | 171 |
| 受限 chroot | 426.8 | 2.6 | 7.3 | 12.3 | 282.4 | 108.3 | 2.404 / 3.206 | 131.1 |
| Android 完整容器 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 |

### 发布模式下的终端显示

在 emulator-5584 通过 TerminalDisplayDeviceTest 启动真实 PTY，经过原生通道、Flutter AOT、xterm 后输入一条校验命令。探针使用独立测试包，核对 libapp.so、原生库和桥的 16 个文件与发布包一致。工作台外层由合成状态驱动。以下计时包含显示回执和返回输入，每次 1 MiB，单批最多 32768 个 UTF-16 单元。不能据此推算屏幕帧率、触摸延迟或真机表现。

| 运行方式 | PTY | 批数 | 每批回执中位 / P95（毫秒） | 首次输出到命令回显（毫秒） |
|---|---|---:|---:|---:|
| tawcroot | tawcroot | 32 | 118.182 / 269.544 | 4179 |
| Direct | PRoot | 32 | 100.146 / 153.791 | 3486 |
| PRoot | PRoot | 32 | 94.841 / 162.575 | 3212 |

## 2026-12-25 · 豆芽 0.1.44 · 本机扩展、项目与工具

在 main 86337dff3010e211d5573a725c0594301c06ee58 上集成。[历史记录](DEVELOPMENT-HISTORY.md)。测试用 AVD 是 Pixel_7_API_34_arm64，Android 14。Debug 包 com.tanuki.modern.rewrite.workspacecheck 的最终 SHA-256 为 6fc175751de76673cc9a4dc359fea1cf8400af0c69bd2842d9b85e9666a5b415。两台实例均使用可测数据。浏览器与工具用本地合成页面、授权和模型响应，不含私人凭据。

- Flutter 格式和分析通过，320 项测试。JVM 1860 项，无跳过、错误或失败。Lint 0 错误、123 警告、2 提示。Node 158 项，包含 32 项模型协议转换和隔离验证。Python 回归 235 项，客体 PTY 4 项。DSH 依赖锁检查 737 条及 3 个拒绝用例。Debug、AndroidTest、开发签名 Release 和 APK 内容校验通过。
- 在 emulator-5584 没有 DSH 的基础环境上，ProjectToolsDeviceTest 11 项和文件管理器 2 项通过。另一组隔离 Linux 测试 16 项。5000 次拒绝前后描述符数量均为 11。并发置换 74253 次、读取 5000 次，成功读取授权目标 283 次，越出目录 0 次。竞争创建 800 次，成功 100 次，拒绝 700 次，部分写入 0 次。安卓设备不允许的硬链接操作由 Linux 夹具覆盖。
- 七款真实官方 CLI 均通过独立浏览器场景。包括 Gemini CLI 0.74.1、Claude Code 2.1.358、Codex 0.180.0、OpenCode 1.19.6、Qwen Code 0.31.1、Pi 1.11.0、Goose 1.64.0。验证打开页面、读取、点击按钮、撤销操作后拒绝导航但仍允许查看。Gemini 仅在收到信任请求后确认本次合成目录。Qwen 使用显式渠道的单次模式，避免后台自动记忆产生额外请求。
- Codex 和 Claude Code 各完成一轮独立扩展测试，包括读取技能、连接本机 MCP、调用工具、拒绝一次写入、允许新建和读回脚本。真实 Node 运行该脚本后得到 5。没有替换官方 CLI，也未放宽其原生命令策略。分别验证无 DSH 的工具、Codex 对话及工具往返、Claude 对话共 4 项，以及运行时和基准 4 项。
- emulator-5582 保留旧环境，直接覆盖 0.1.43。更新与生命周期 2 项，3 种运行方式各 2 项 DSH 测试与 7 种 CLI 方案协议共 13 项，核心设备回归 21 项。7 款 CLI 分别连接用户指定本地测试网关的两类协议，共 14 项。其余界面和三种运行方式的全部 CLI 握手在预发布后补充，以公开版本说明为准。
- 在手动测试候选 f174b10b24e5a157089595775467e9afda3d86f6894d5262745d00964876b2b0 中，从文件管理器新建 BeanQA，选定项目，在原生对话用 Codex 同意建立与读取 sum.js，拒绝第二份文件。核对脚本摘要及磁盘上被拒文件不存在。最终候选中用另一个脚本 twice.js 重测，内容 SHA-256 为 31e7bf8a56a2c58ba13ded3a749786bb0abf457cb86d9510da5225efe0c52722，被拒绝的 decline.js 不存在。关闭并从归档重开 Codex 仍显示三项操作，含一次未授权。
- 在 Android 模拟器用独立测试入口执行特权组件，内核位 8179，缺 PID 与 IPC 空间，不能启用完整容器。普通用户 chroot、PTY 和退出回收通过。受限 proc 下 Claude Code 报工作目录不可用，识别该情况并提示用户切换。另在断开外网的 ARM64 Linux 夹具验证内核位 16383 的完整容器和带私有 proc 的 chroot。在两种环境中以普通用户启动 Claude Code，通过合成服务完成两轮请求，验证 PID 2、文件句柄和进程挂载回收。该夹具没有 Android WebView。
- 未验收真实 Root 设备、真实授权或真实计费、长时间耗电与内存表现、手机协助操作第三方应用、低版本 Android、麦克风与扬声器回声、跨公网对端、厂商系统升级。未将模拟器上的 su 调试入口计为 APK 能获取 Root。具体边界见[运行方式](ROOT-RUNTIME.md)和[工作台](WORKBENCH-TOOLS.md)。

同一 5584 实例的数据。后端功能探测分别耗时 85、346、301 毫秒。PTY 测试中记录的常驻内存依次为 15,622,144、18,214,912、18,169,856 字节。每次包含 Shell、小文件、Git 和离线 npm，三次中位数，单位毫秒。PTY 首开与 1 MiB 输出各测一次，交互为同轮往返样本。Direct 使用兼容终端，受限 chroot 通过 adb 测试入口独立计时并包含 adb 开销。宿主负载与调用层不同，不能据此推算真机耗电或绝对排名。

| 方式 | 总耗时 | Shell | 文件 | Git | npm | PTY 首开 | 往返中位 / P95 | 1 MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tawcroot | 386 | 2.9 | 6.5 | 18.5 | 256.3 | 54 | 1.792 / 3.022 | 440 |
| Direct | 3232 | 41.3 | 20.3 | 466.7 | 2531.2 | 264 | 2.671 / 4.532 | 202 |
| PRoot | 3338 | 14.6 | 136.5 | 394.4 | 2552.6 | 260 | 2.067 / 3.718 | 158 |
| 受限 chroot | 438.6 | 2.9 | 8 | 20.9 | 306.5 | 92.4 | 2.294 / 3.828 | 204.5 |
| Android 完整容器 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 | 未测试 |

## 2026-12-25 · 豆芽 0.1.43 · 本机助手工具与浏览器

- 以 93faa15fc03c53dfa4ebd145037568ed5f696a23 为基线。候选 Debug APK 为 com.tanuki.modern.rewrite.workspacecheck，SHA-256 为 75f78444d9ca53235a87a5c59e2a5386cc7e89556e165b3384cdae876ea8cb7a。以下设备测试均使用 Android 14 ARM64 模拟器 Pixel_7_API_34_arm64，不代表零售真机或正式签名验收。
- Flutter 格式和分析通过，测试 271 项。JVM 1811 项，失败、错误和跳过均为 0。Lint 0 错误、122 警告、2 提示。Node 自动测试 124 项、Python 回归 235 项、客体 PTY 4 项，DSH 依赖检查 737 条和 3 个拒绝用例。Debug、AndroidTest、开发签名 Release 编译及 APK 内容校验通过。
- emulator-5584 使用独立测试数据，不含 DSH。Claude Code 2.1.358、Codex 0.180.0、OpenCode 1.19.6 均通过 `IndependentAccountDeviceTest` 浏览器场景。每个程序用合成 DeepSeek API 实现完成六轮模型请求，真实启动官方 CLI、新标签与快照、点击 DOM 按钮、撤销操作权后拒绝导航、继续查看普通页面、关闭连接。用时依次 7.18、12.774、8.736 秒（含清理）。没有借用模型供应商登录。该设备的 WebView 113 不支持独立资料，验证拒绝后只在受控模拟器切换到已有的 Chromium WebView 159 复测。
- 应用内另以本机测试渠道读取两个模型并分配给三款助手。Claude 从聊天打开真实测试网页并点击按钮，浏览器标题、按钮回调、页面标记与模型回传一致。覆盖候选 APK 后能找回渠道、模型、之前的文字和草稿。再次发消息，新一轮四次调用合为一张可展开的卡片，关闭重开尚不保留这些步骤。Codex「仅查看」与 Claude「可操作」独立，选项高度一致。合成服务仅在本机使用，结束后已撤掉端口。
- 无 DSH 的工具、Codex 对话和工具往返、Claude 对话 4 项及运行环境权限降级、进程互斥、终端和命令基准 4 项通过。emulator-5582 保留原测试环境，更新与生命周期 2 项，三种运行模式各 2 项 DSH 测试及 7 款官方 CLI 方案协议共 13 项，核心设备回归 21 项。7 款 CLI 分别通过 2 组本地测试网关对话，共 14 项。该组使用用户许可的本地模型端点，不代表供应商实际账户验证。
- 再测最小 chroot 夹具（内核位 8179）。普通 UID 能进入 /workspaces，Claude 能报告版本，但执行对话时在发送模型请求前报告工作目录不存在。/proc/self/fd、cwd 和 exe 均不可用。未将宿主 /proc 作为修复。未验收真实 Root、完整 Android 容器、手机协助实机操作、其他助手的本机工具、长时间后台与真实耗电。

下表为同一 5584 环境的观测值。命令负载含 Shell、小文件、Git 和本地 npm，分别取三次中位数，单位毫秒。PTY 的 1 MiB 为读取时间，首开和输出各一次，交互为该次往返样本。Direct 的交互终端回退到 PRoot。测试与另一台模拟器和构建共用宿主机，仅用于本次比较。

| 方式 | 总耗时 | Shell | 文件 | Git | npm | PTY 首开 | 往返中位 / P95 | 1 MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| tawcroot | 647 | 4.2 | 9.5 | 29.4 | 492.6 | 47 | 2.229 / 3.382 | 447 |
| Direct | 5785 | 73.7 | 43.1 | 657.3 | 4763.9 | 412 | 3.898 / 7.748 | 412 |
| PRoot | 4738 | 17.9 | 200.1 | 419.2 | 3260.4 | 492 | 2.864 / 13.581 | 196 |

开发签名预发布 com.tanuki.modern.workspacecheck，0.1.43 / 48，minSdk 26、targetSdk 28，ARM64。29010297 字节，SHA-256 为 1bab6a3715f53b124020931b8fa649b2c56449589dea3c9f587f80d2fbed453d。签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。发布后回下载与覆盖结果见 [GitHub 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.43)。

## 2026-12-25 · 豆芽 0.1.42 · 受控 Root 与运行环境

- 代码起点 main 11be0e46ef342e6885c962d4f5d7cbcbfdea7157。Flutter 3.50.4 静态检查无问题、267 项通过。Gradle assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug、assembleModernRelease 通过。JVM 1,807 项，无跳过。lint 0 错误、124 警告、2 提示。Node 120 项、Python 235 项、独立 PTY 4 项、官方依赖锁 737 项与三组拒绝回归通过。
- 两台 Android 14 ARM64 模拟器均从 0.1.41 原地升级调试包。APK SHA-256 为 af6ad843f00ab288f2b74368486efdb272a1be6565461f362f25bc42031defd9。emulator-5584 没有安装 DSH，8 项通过。包含开发工具、官方 Codex 与 Claude Code 的合成 DeepSeek 渠道、Codex 工具回传、取消 Root 资格后真正调用 APK 启动器并收到拒绝、三种后端切换与项目保留、终端和命令性能。emulator-5582 上生命周期与更新 2 项、DSH 三种方式各 2 项、7 个官方 CLI 的模拟方案渠道、核心 21 项及获准的测试模型 14 项通过。个人真实授权、消费额度与外部 CLI 使用内置浏览器未据此验收。
- 脱离应用的测试程序由 shell 调试权限启动同一份 C 管理组件。Android 14 ARM64、Linux 6.1.23、SELinux Enforcing 返回标记 8179。PID 和 IPC 命名空间不支持，强制尝试容器在隔离阶段拒绝。chroot 可用，普通 UID 10192、网络组 3003，Node.js 24.24.0、Python、Git、PTY 和只读系统目录实测通过。隔离网络对保留测试地址返回 ENETUNREACH。退出后监护和挂载未残留。应用 UID 本身没有 su 许可。
- 独立 ARM64 Linux 7.2.12 使用无外网的临时容器验证。默认 Docker 策略禁止 pivot_root。测试专用配置只为该临时容器在已有 CAP_SYS_ADMIN 规则中准许 pivot_root，保留其他系统调用限制。完整标记 8191，容器内 hostname 为 douya、客体 PID 2，CapEff 和 CapBnd 为零、NoNewPrivs 为 1。两种模式分别验证挂载、用户、只读目录、Node 子进程、参数原样传递、分离子进程清理。chroot 占用同一目录期间容器被拒绝，同后端可以并用，退出后切换保留文件。
- 早期夹具出现挂载命名空间变化后目录描述符失效、绑定后重挂载指向旧对象、无用户映射、测试二进制 TLS 对齐和终端数据先于退出帧到达等问题。已分别重新打开并核对 inode、改用只读身份映射、对齐生产构建链接选项并按帧读取退出结果。使用脚本从头复测通过。
- 开发签名预发布 com.tanuki.modern.workspacecheck，0.1.42 / 47，minSdk 26、targetSdk 28，ARM64。28968307 字节，SHA-256 为 e45f187742ad5cd8a6b6544a2dffbc1aee5aa529b39524dd7ba475c24d32e525，证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。aapt、apksigner、APK 内的 ELF、授权说明和脚本核对通过。后续设备测试及公开附件见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.42)。

### ARM64 模拟器复测

RuntimeBackendDeviceTest 和 scripts/test-root-runtime.py --benchmark 使用相同的 Node 命令负载。shell 检查 /dev/null，文件为写入和读回 128 个 384 字节文件，Git 为 init、add、status，npm 安装本地目录且禁用脚本和网络。数值为三次运行的中位数，单位为毫秒。免 Root 从应用计时，chroot 外层包括 ADB 调试夹具，内部工作负载计时不含传输。编译与其他任务可能影响本组数据。

| 运行方式 | 总计 | shell | 小文件 | Git | 离线 npm | 总计三次 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| tawcroot | 579 | 3.8 | 13.1 | 31.9 | 446.5 | 1284、555、579 |
| Direct | 4104 | 63.2 | 33.6 | 680.7 | 3051 | 6698、4104、3905 |
| PRoot | 4606 | 22 | 168.9 | 473 | 3398 | 4444、4814、4606 |
| chroot 经 ADB | 417.4 | 2.2 | 13.5 | 13.6 | 287 | 512.5、417.4、389.7 |
| DroidSpaces 在此 AVD | 未测 | 未测 | 未测 | 未测 | 未测 | 缺少 PID、IPC 命名空间 |

30 次 PTY 输入回显，含建立终端、调整尺寸、确认 1 MiB 全量内容与退出码 7。单位为毫秒。直接装载 Node 的 Direct 采用 PRoot 终端。chroot 数据包含 ADB 管道。未测 Flutter 逐帧显示与触屏端到端延迟。

| 方式 | 开启 | 回显中位数 | P95 | 1 MiB |
| --- | ---: | ---: | ---: | ---: |
| tawcroot | 95 | 2.615 | 4.545 | 545 |
| Direct | 299 | 3.13 | 5.86 | 261 |
| PRoot | 335 | 3.371 | 9.607 | 277 |
| chroot 经 ADB | 76.1 | 2.389 | 3.225 | 125.1 |

Root 真机首次安装、Root 管理器弹窗与撤权、独立 cgroup 分配、断网续传、开机自启、耗电和长时间稳定性未验收。上述环境无真实个人账户，未对真实账号发起登录或消费。

## 豆芽 0.1.41 运行环境与本机终端（2026-12-25）

基线 main e5aa1fa3e1b55c6bdeefb572c937f56796195e34，对应[上一版](https://github.com/leezzou/tanuki/releases/tag/v0.1.40)合入后的源码。[历史记录](DEVELOPMENT-HISTORY.md)和[运行环境架构](RUNTIME-ARCHITECTURE.md)说明范围。0.1.40 的六项公开附件核对通过，候选与 GitHub APK 一致。同签名覆盖 0.1.39 保留用户数据，PR #131 和合入后的 CI 均已通过。

### 未安装 DSH 的设备回归

- Android 14 ARM64，Pixel_7_API_34_arm64 的隔离测试盘 emulator-5584。沿用 0.1.40 准备的 Ubuntu 24.04.5、Node 24.24.0、Python 3.12.3、Git 2.43、Codex 0.180.0 和 Claude Code 2.1.358，全程没有 DSH 安装标记。0.1.41 通过覆盖安装测试，未擦除数据。
- IndependentAccountDeviceTest 按 clean-base 执行基础工具检测与启动、Codex、Codex 工具结果续聊、Claude 4 项。使用真实官方 CLI、合成响应和临时工作目录。RuntimeBackendDeviceTest 按 isolated 执行生命周期互斥、独立 PTY、命令基准 3 项。覆盖安装后选择、映射、启动、停止、重启、活动标签与传输阻止切换、重连、尺寸变更、命令退出码及三条路径。7 项通过，测试日志核对了实际耗时，未将前提不符的提前返回计入。
- 在未装 DSH 的手机首页点右上角「⋯ → 终端」创建 Bash。手动验证 Node、Git、Python 和架构。返回工作台，活动标签阻止切换，重新连接后保留输出，结束标签后可以切换和停止。最初 PRoot 活动时统计遇到 000 临时硬链接映射入口，修复后手工确认终端运行中可显示 656.7 MiB，空闲统计为 688,588,110 字节。未计工作区及账号目录。

### 相同工作负载的免 Root 基准

在同一调试构建、同一隔离盘依次测试，每种 3 次，单位毫秒。实测 /bin/sh、128 个 384 字节小文件写入与校验、git init/add/status、npm install 本地合成依赖（离线、禁用脚本），结束后只清除自己的临时目录。总耗时含启动与收尾。各列独立取中位数。主机同时运行构建，结果用于观察差异，不能外推到所有机型。

| 选择 | 总耗时 | shell | 小文件 | Git | npm | 三次总耗时 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| tawcroot | 707 | 4.7 | 12.6 | 77.2 | 438.4 | 1781、573、707 |
| Direct | 4039 | 70.1 | 34.4 | 567.5 | 3034 | 5848、4039、3733 |
| PRoot | 4115 | 15.4 | 147.8 | 454.4 | 3253.4 | 4849、3464、4115 |

每个模式打开一个 Bash，连续 30 轮 printf 哨兵，统计宿主写入至收到客体对应输出。单次大输出逐字节计数 1 MiB 的有效负载，包含启动 Python。RSS 为采样时该终端进程树之和。

| 选择 | PTY | 首次响应 ms | 往返中位 ms | P95 ms | 1 MiB 到达 ms | RSS MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| tawcroot | tawcroot | 136 | 2.315 | 7.604 | 367 | 14.8 |
| Direct | PRoot | 510 | 3.081 | 6.926 | 292 | 17.4 |
| PRoot | PRoot | 379 | 3.309 | 6.163 | 285 | 17.4 |

- 先期 AOT 预览包一次冷启动 am start -W TotalTime 2,077 ms。执行 seq 1 150000 后，实拍最后一行及提示符仍在，随后能继续操作。SurfaceFlinger 对 Flutter SurfaceView 的采样包含输入，新增 17 次呈现，跨度 1,125.4 ms，间隔中位 58.45 ms，最长 184.2 ms。这里只能说明该次画面呈现的间隔，不能当作稳定帧率或无掉帧。负载下单次冷启动推荐可能变化，手动选择保持。
- 未测真实 Root 手机、开机广播、跨重启后台存活、长时电耗、弱网下载断点、真实个人账号授权及计费。Codex 原生 exec_command 受 Android 隔离能力限制。此次不含 Root 后端、完整扩展解耦或对这些限制的修复。

### 其他验证

- Flutter analyze 与 264 项测试通过。Node 回归 120 项，Python 回归 235 项，独立 PTY 4 项。官方 DSH 锁定数据校验 737 条完整性项和 3 条反例，无下载。
- assembleModernDebug、AndroidTest 和 lintModernDebug 完成。JVM 1,801 项通过，无跳过。lint 0 错误、124 警告、2 提示。两台模拟器的调试 APK SHA-256 为 5f4fd464e6472ec80afcee0c7364f88c2196db0f5621b47bf0d3dc4c4a60da88。开发期间曾在构建进行中改动测试方法签名导致先后两次编译不匹配，最终按同一份源码重新构建并复测。
- emulator-5582 上启停与更新 2 项、DSH 三种启动方式各 2 项、7 种官方 CLI 的合成方案渠道各 1 项通过。
- assembleModernRelease 与 APK 校验通过。开发签名预发布 com.tanuki.modern.workspacecheck，0.1.41 / 46，ARM64，minSdk 26、targetSdk 28。28812844 字节，SHA-256 为 1cb8359daadfebd2b403fd68ce3b5e344ef8dac47df8b3394b204b6e8fb7677e，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。公开下载、后续验证和 CI 见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.41)。

## 豆芽 0.1.40 独立环境、账号和应用更新（2026-12-25）

基线 main aff73c3451c226c45f23fa466cfa686981514cbd。[研发历史](DEVELOPMENT-HISTORY.md)和[源码对照](RUNTIME-ARCHITECTURE.md)列出验证范围。0.1.40 优先交付基础环境与账号，暂不包含完整的多后端切换和 Root 管理。

### Android 14 ARM64 设备操作

- 同一 Pixel_7_API_34_arm64 配置的独立空白数据盘 emulator-5584，没有导入快照。早期调试包从头下载 Ubuntu 24.04.5 ARM64，安装基础工具、Node.js 24.24.0、npm，自检 Bridge，到选择 Agent 约 6 分钟。在这里仅安装 Codex 0.180.0，界面显示 75 秒。没有 installed.json 或 DSH 引擎内容。
- 早期版本新建对话后用旧会话号退出引导失败。最终调试包实测从「重新查看引导」选 Codex、跳过账号后进入新会话成功。关闭后显示「基础环境已就绪」。没有自动拉起 DSH。
- 最终调试包 5584 的 6 项显式设备用例通过。toolsWithoutDsh 运行基础工具和自检，尝试启动未装 DSH 后服务仍停止。anonymousAuthorizationStartAndCancel 仅调用官方匿名初始化和取消。externalCliUsingIndependentAccount 实际启动官方 CLI，测试替身仅提供凭据库、目录与模型端点。Codex 首次普通回答和工具回传分别通过。工具轮 list_agent_models 由 CLI 实际声明，收到工具结果、再次授权和第二条提问响应，启动到完成第二轮 2,848 毫秒，进程租约释放 5,967 毫秒。撤销可见性后原绑定被拒绝。只把此测试盘的 Codex 临时移出受管目录，addMissingProgram 安装 Claude Code 2.1.358 共 48.28 秒，Claude Code 单独走独立账号得到合成回复 3,236 毫秒，随后恢复原测试目录。
- 单独通过 adb run-as、同版 supervisor 和独立 Python PTY 启动两个客体。初次 stty 返回 tawcroot 124.1 毫秒、PRoot 338.6 毫秒。每种 30 次 echo 往返中位数 1.9 / 3.8 毫秒，P95 为 2.6 / 5.4 毫秒。窗口 101×26 改到 83×32，分别在 130.1 / 181.2 毫秒内接收全部 1,048,576 个测试字符，正常退出。同期有宿主编译，数字含 ADB，未测 Flutter 绘制、手机电量或长时负载。
- 复现 Codex 使用上一轮端口导致第二轮失败。改为 exec 逐次指定本机地址后，两种后端都完成两轮。Codex 的另一个工具 exec_command 仍失败。PRoot 中 bubblewrap 建立挂载隔离失败，tawcroot 中创建统一执行进程报 ENOENT。不能把内置工具回传当成命令执行通过。没有降低沙箱或审批。
- emulator-5582 从同签名开发调试包 0.1.39 覆盖，原 DSH 0.3.0-rc.4、原模型和合成对话保留。桌面冷启按偏好进入已有会话，右上角「关闭 DSH」可用。
- Android su 只有 ADB shell 能用，应用 UID 被拒绝。实际 unshare 检测挂载、网络、UTS、cgroup 可用，PID、IPC、用户命名空间返回 EINVAL。模拟器内核 6.1.23 未启用 PID_NS、SYSVIPC 和 USER_NS。另用本机 OrbStack Linux ARM64 7.2.12 和相同校验归档在无网络测试容器内建立 PID 1。后者仅核对测试条件，未验 Android Root 容器。没有修改 SELinux、刷机或改系统分区。

### 候选检查

- Flutter 格式 62 个文件未变化，analyze 通过，测试 262 项。Node 9 组计数 120 项，Python 15 组计数 235 项，另有 4 项 PTY 测试和 DSH 依赖锁 737 条及 3 个反例，均通过。
- assembleModernDebug 与 AndroidTest 构建成功。JVM 1,790 项通过，无失败、错误或跳过。lint 0 错误、115 警告、2 提示。两台模拟器用同一个调试 APK，SHA-256 为 c0f72f179d09dbc9582d8ebaba3efde9547f9fe40210a4866e90fb06ede0d0b2。早期编译漏导入 usingPhone，修正后重跑通过。
- emulator-5582 的启停与更新 2 项、DSH 三种启动方式各 2 项、7 种真实 CLI 和合成 ChatGPT 渠道各 1 项通过。
- assembleModernRelease 和 APK 归档验证通过。开发签名预发布 com.tanuki.modern.workspacecheck，0.1.40 / 45，ARM64，minSdk 26、targetSdk 28。APK 28744512 字节，SHA-256 为 fde10701865c9caf9c007fa539974e421235df615b433aad696ab89146548b29，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。上传后的公开包、其余设备测试和 CI 见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.40)。

## 豆芽 0.1.39 暂停渠道与草稿恢复（2026-12-25）

基线 main 80f9dfaf8707d1e3cea140b3ecd3407baef0d7fe，见[开发历史](DEVELOPMENT-HISTORY.md)。合成输入，不使用用户会话或个人授权。

### 复现与对照

- 0.1.38 的[六个公开附件](https://github.com/leezzou/tanuki/releases/tag/v0.1.38)均已下载比对，源码压缩包内 1,185 个公开文件与 2b810242bc0747f9f7b618ec1ebb02e6bd723994 一致。Android 14 测试模拟器通过应用内检查更新、下载、签名核验，再经 ADB 从同签名 0.1.37 覆盖安装。保留合成渠道的 Flash 和 Pro，再检查无重复更新。100 项设备测试及合入后 CI 通过。
- 在 0.1.38 的调试包中，打开 Qwen Code，停用其渠道后点发送。未通过检查的提问同时成为标题、气泡和草稿。关闭、恢复渠道再从归档打开，三个位置仍显示同一输入。保留这条归档用于升级验证。
- 使用两个官方 Qwen Code 0.31.1 进程、隔离的临时主目录及本机模拟流式上游，分别运行旧版和候选桥。两边都能在一轮输出中关闭一个 Agent，另一个完成回答。第 2 个问题已回答，第 4 个问题在第一次渠道授权时被拒。在同一连接恢复后手动发第 5 个问题。旧版上游收到第 4、5 个问题。候选版只带第 2 个问题和新问题，未重放第 4 个问题。未统计厂商辅助请求的真实计费。
- Flutter 与 Node 专项测试均先复现失败。另测 CLI 返回空结果且退出码为零时的恢复，旧桥仍会继续指定旧会话，修复后改用已确认的文字。第一次 JVM 归档恢复测试发现读取辅助方法未同步加载状态，统一生产与测试的恢复过程后，5 个专项类共 26 项通过。最终全量另含自带登录的管道失败保护。

### 设备操作

- 在 Pixel_7_API_34_arm64，emulator-5582，Android 14 上用 adb install -r 从 0.1.38 调试包升级。未清理数据。从桌面打开时 DSH 自动启动，原归档显示「草稿」与原文摘要，恢复后标题是 Qwen Code，文字只在输入框，无重复气泡。
- 点输入框的钥匙，暂停 Qwen 所用的合成渠道。返回后显示「渠道已暂停」，右侧按钮打开「切换模型」，仅列另一条测试渠道的 Flash 和 Pro。点「管理渠道」恢复，输入保留，未自动发送。接着从可见范围只隐藏 Qwen Code，9 个可见助手变为 8 个，当前对话显示「渠道未开放」。恢复原有 9 个助手后，在「按 Agent」核对 Qwen 仍使用原渠道的 Pro。
- 将旧输入改为新问题后手动发送。实际 Qwen Code 0.31.1 使用获准的本机测试模型，只显示一个新问题和一条 OK39 回复。点「⋯ → 更新 Agent」显示已是最新。点标题检查全部时可见 Claude Code 2.1.357 → 2.1.358。启动 Claude Code 后从该对话打开更新，确认页显示将影响 1 个已打开的对话，取消，没有在本次模拟器上安装 Claude 新版本。
- 同时打开两个 Agent 后，「关闭全部」确认页列出两个名称，取消后用电源键只关闭 Claude Code。侧栏「运行中」剩下 Qwen，点 × 并确认，从归档重开仍是新问题和一条回复。关闭 Qwen 及本机 DSH，核对占用进程退出，移除临时端口转发。

### 最终候选

- bash scripts/verify-flutter.sh 通过，61 个文件格式无变化，静态分析无问题，253 项通过。Node 9 组、Python 15 组均通过，计数测试分别为 117 与 235 项。另验证 737 个 DSH 锁定项及 3 个反例。
- assembleModernDebug 与 assembleModernDebugAndroidTest 成功，JVM 1,775 项通过，0 失败、0 错误、0 跳过。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 44 的 SHA-256 为 e5f4de3a1931e5fd8f93eb333af0466fa865d4480b3867e10fb5274c01d00bd1。
- Android 14，Pixel_7_API_34_arm64，emulator-5582，用户 0，合成测试数据。AndroidJUnitRunner 的 ModelChannelDeviceTest#localPlanRoundTrip 和 localQuestionRoundTrip 在 tawcroot、Direct 和 PRoot 下分别通过。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi 和 Goose 分别运行 OfficialCliTest#localGatewayTurn，使用模拟方案授权和上游通过，共 13 项。另测 Agent 生命周期、应用升级提示与加密归档往返共 3 项通过。
- assembleModernRelease 成功。检查签名、包名、启动 Activity、原生运行文件、脚本及许可。开发签名预发布版 com.tanuki.modern.workspacecheck，0.1.39 / 44，minSdk 26、targetSdk 28，ARM64。APK 28,702,075 字节，SHA-256 为 7166ce1115717bfacb9ffbbe6a7fe4342909515bf952ba75062267e9a96502f7，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本文记录到上传前。上传后的公开包下载升级、草稿恢复、补充设备测试和 CI 结果见[0.1.39 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.39)。尚未验证真机、真实个人授权和方案额度、公网与弱网、实际通话与 Antigravity 厂商会话。

## 豆芽 0.1.38 启动时恢复 Agent 与关闭后找回对话（2026-12-25）

基线 main ea96f3aded7cf5d849261f84092e548a85b561a9，见[开发历史](DEVELOPMENT-HISTORY.md)。测试数据均为合成内容。

### 复现与对照

- 0.1.37 的 GitHub 公共 APK 已在相同签名的 0.1.36 上验证。应用内联网检测、下载、签名检查均通过，保留系统安装来源设置，使用 ADB 覆盖，保存的 Flash、Pro 仍可选。已在 GitHub 更新[发布后验证](https://github.com/leezzou/tanuki/releases/tag/v0.1.37)。上版发布页下载的六个附件全部复核，归档中 1,184 个公开文件与该版本提交一致。
- 0.1.37 调试环境实测，Qwen Code 答到第 263 行时关闭，归档恢复了已显示的文字，但回复下方只显示耗时。同时关闭两个 Agent 后，运行环境空闲时可以恢复 Codex 草稿。在启动 DSH 期间点相同归档时却要手动重试。重试成功后 Codex 进程存在，「运行中」列表仍为空。两个仅有草稿的 Codex 在侧栏中标题和说明完全相同。
- Flutter 回归先观察到空闲 Agent、草稿摘要和中断提示的断言失败。当前两个专项文件共 20 项通过。JVM 三个专项类共 19 项通过，覆盖启动代次切换、切换主机、取消、超时、归档顺序和工具分段。

### 设备操作

- Android 14 ARM64 模拟器上覆盖 0.1.37 调试包。启动后立即点侧栏的 Codex 草稿，先显示「连接中」，随后自动连接，输入框保留原文。「运行中」能看到空闲的 Codex，点「×」确认后对应进程退出，两个 DSH 进程保持。最近关闭的草稿排在归档前面，按首行搜索可打开正确的一条。
- Qwen Code 经临时转发的本机测试模型输出第 401 至 650 行。在流式回答期间按电源键确认关闭，重开后已收到的文本保留到第 506 行，文末标明「已中断」。从「⋯ → 更新 Agent」看到 Qwen Code 0.31.1 已是最新，点标题检查各助手时能看到 Claude Code 2.1.357 可更新到 2.1.358。
- 关闭本机 DSH 并确认进程全部退出后重启应用。启动期间重开同一 Qwen 归档，已保存的文字与中断标记仍在。显示「连接中」时按电源键确认关闭，稍后 DSH 就绪，「运行中」列表为空，仅余两个 DSH 进程。通过菜单停止 DSH，核对进程退出并移除测试端口转发。

### 最终候选

- bash scripts/verify-flutter.sh 通过，61 个文件格式无变化，静态分析无问题，252 项通过。Node 9 组、Python 15 组均通过，计数测试分别为 116 与 235 项。另验证 737 个 DSH 锁定项及 3 个反例。
- assembleModernDebug 与 assembleModernDebugAndroidTest 成功，JVM 1,764 项通过，0 失败、0 错误、0 跳过。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 43 的 SHA-256 为 054b33eb321979ec8d226c1b11e07d9a8d819842af1f0f762ce1b15abd2bdc0e。
- Android 14，Pixel_7_API_34_arm64，emulator-5582，用户 0，合成测试数据。AndroidJUnitRunner 的 ModelChannelDeviceTest#localPlanRoundTrip 和 localQuestionRoundTrip 在 tawcroot、Direct 和 PRoot 下分别通过。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi 和 Goose 分别运行 OfficialCliTest#localGatewayTurn，使用模拟方案授权和上游通过，共 13 项。另有 AgentLifecycleDeviceTest、ApplicationUpdatePresentationTest 共 2 项通过。两条管道同时打开时安装被拦截，进程依次退出后安装恢复，320dp 大字号下检查按钮可触及。另验证 OfficialCliTest#privateArchiveRoundTrip，确认私有归档可恢复草稿、最近使用时间和中断标记。
- assembleModernRelease 成功。检查签名、包名、启动 Activity、原生运行文件、脚本及许可。开发签名预发布版 com.tanuki.modern.workspacecheck，0.1.38 / 43，minSdk 26、targetSdk 28，ARM64。APK 28,697,267 字节，SHA-256 为 e2e83d1bbedd700a80d637b87ef129fa5d9ba25b726c881cd52a028691ada07e，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本文记录到上传前。上传后的公开包下载升级、草稿恢复、补充设备测试和 CI 结果见[0.1.38 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.38)。尚未验证真机、真实个人授权和方案额度、公网与弱网、实际通话与 Antigravity 厂商会话。

## 豆芽 0.1.37 在对话中更新和关闭 Agent（2026-12-25）

从 main 46a8da16997665b121ddafb64f15e71754fcf3a6 开始，见[研发历史](DEVELOPMENT-HISTORY.md)与[发布说明](https://github.com/leezzou/tanuki/releases/tag/v0.1.37)。使用合成测试数据，未登录真实用户账号。

### 更新与关闭实测

- 在 Android 14 ARM64 测试模拟器中把调试环境从 0.1.36 覆盖到先期候选。Qwen Code 0.31.0 先向获准的本机测试模型发一条短消息，打开「⋯ → 更新 Agent」，确认切换到 0.31.1。实测更新页显示耗时 75 秒，期间收起面板、输入草稿。原聊天桥进程持续存在，升级后直接发送草稿，第二条消息得到了回复。
- 同时打开 Qwen Code 和 Codex。关闭后台 Qwen 后，只有对应进程退出，Codex 和 DSH 仍在。恢复后在应用更新页「关闭全部」，两个 CLI 进程均退出，DSH 继续运行。分别从侧栏恢复 Qwen 两轮对话和 Codex 未发送草稿，电源键可关闭当前进程。用 DSH 菜单停止本机服务后回到启动页。
- 先期候选复现两个交互问题。冷启动时 DSH 首次绑定会话让已打开的选择器失效。检查应用更新后关闭按钮随进度区域移动。最终修订仅接纳同主机启动时第一次绑定，进程按钮置于可变状态上方。菜单单独更新只查询当前应用的上游。已中断工具显示中断状态。
- 临时隔离目录中使用旧版脚本安装官方 Qwen Code 0.31.0，以相同旧条目运行 0.1.37 的官方检查及升级流程，查到 0.31.1。联网重新校验注册表签名、锁和入口，更新完成后验证旧目录仍在。另对八个 CLI 的本机平台元数据和内置摘要进行匹配。三段版本、降级、冒名、无效签名和回复轮次切换另有离线回归。

### 最终候选

- bash scripts/verify-flutter.sh 通过，61 个文件格式无变化，静态分析无问题，248 项测试通过。Node 9 组、Python 15 组均通过，分别含 116 和 235 个计数测试，另验证 737 个 DSH 锁定项及 3 个反例。
- assembleModernDebug 与 assembleModernDebugAndroidTest 成功，JVM 1,758 项通过，0 失败、0 错误、0 跳过。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 42 的 SHA-256 为 2ff67d35fbacf55ba47045d9b3e463c29c2a25f1f5d2fa15bb83905fb3397885。测试模拟器首次覆盖调试包时连续两次提示空间不足。清理可重建的 Node 编译缓存，将不用的测试版 Node 目录校验后移出设备，随后覆盖成功。保留当前 Node 环境与应用数据。
- Android 14，Pixel_7_API_34_arm64，emulator-5582，用户 0，合成测试数据。AndroidJUnitRunner 的 ModelChannelDeviceTest#localPlanRoundTrip 和 localQuestionRoundTrip 在 tawcroot、Direct 和 PRoot 下分别通过。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi 和 Goose 分别运行 OfficialCliTest#localGatewayTurn，使用模拟方案授权和上游通过，共 13 项。另有 AgentLifecycleDeviceTest、ApplicationUpdatePresentationTest 共 2 项通过。两条管道同时打开时安装被拦截，进程依次退出后安装恢复，320dp 大字号下检查按钮可触及。
- assembleModernRelease 成功。检查签名、包名、启动 Activity、原生运行文件、脚本及许可。开发签名预发布版 com.tanuki.modern.workspacecheck，0.1.37 / 42，minSdk 26、targetSdk 28，ARM64。APK 28,690,655 字节，SHA-256 为 f2fca3b3975c2700a3f1302f49d9dd5e6cffda185a773916f2b3aad85e31be77，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本文记录到上传前。上传后的公开包下载升级、草稿恢复、补充设备测试和 CI 结果见[0.1.37 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.37)。尚未验证真机、真实个人授权和方案额度、公网与弱网、实际通话与 Antigravity 厂商会话。

## 豆芽 0.1.36 发送首帧与启动状态（2026-12-25）

基线为 main f1df981b11ea406a1f364bf2bd6d1eca8e77d957，详见[发布历史](DEVELOPMENT-HISTORY.md)和[发布后验证](https://github.com/leezzou/tanuki/releases/tag/v0.1.36)。

### 0.1.35 上传后验证

- [v0.1.35](https://github.com/leezzou/tanuki/releases/tag/v0.1.35) 对应 af0ab92c40905068c827f16a1aee178246df0435。GitHub 六个附件的大小和摘要核对通过。从 GitHub 下载 APK 与候选包逐字节一致。PR #126 三项检查与合并后主分支检查均通过。
- 两个 Android 14 ARM64 测试实例均覆盖同签名 0.1.34，安装路径内 APK 与下载文件一致。emulator-5582 保留 Codex、Qwen 不同的模型范围。emulator-5590 由桌面打开后自动连接 DSH，未见底部错误。暂停渠道后重开应用，未发出的草稿仍在，选模、账号登录与填写 Key 入口均可以原路返回。恢复渠道后手动发送，收到 RESUMED。选择同一渠道的 Pro 收到 PRO READY。将 DSH 限定为 Flash，保持 Gemini 不可见。模拟 USB 键盘的 Ctrl + Enter 进入选模页只见 Flash，选中后再次按键收到 FLASH READY。普通 adb input keycombination 没有硬件扫描码，不作为快捷键通过依据。
- 用在 DSH Go 测过的同一问题请求在茶和咖啡中选择，选茶后回执原位出现，并收到中文标题、两条要点及 JavaScript 代码。录屏按原始时间戳解码至 216 × 480 灰度帧，抽取消息区域与草稿区域。45.084 秒起连续 9 帧两处都没有灰度低于 147 的文字，45.593 秒才见完整气泡。该次观测间隔约 0.51 秒，包含模拟器负载与录屏开销。另一次暂停渠道冷启动时，已恢复草稿的发送键先于模型状态短暂可用。实际点击仍由宿主阻断并保留原稿。
- 对应源码 Android 仪器测试 98 项通过。包括 13 项方案与问答、21 项核心回归、14 项七个 CLI 实际模型与协议转换、5 项设置搜索、14 项浏览器操作、6 项输入、3 项收藏历史和 22 项安装界面测试。

### 0.1.36 候选验证

- 将新测试放在旧实现上，61 项定向测试有 3 项失败。首条和再次发送时首帧文字区域深色像素为 0。草稿恢复早于模型确认时提前显示发送键。修复后覆盖多行首尾、首帧与确认帧像素、键盘逐步收起、消息元素复用、减少动效、等待期间禁发、受限后选模、CLI 和远程隔离。
- Flutter 3.50.4 / Dart 3.14.4，格式和分析通过，241 项测试通过。Node 9 组，计数 112 项通过。Python 15 组含 235 项单元测试、RPC 契约和 166 行功能对照表检查。依赖锁模拟检查 737 项 HTTPS/SHA-512、658 个目标归档和 3 个负例通过，未执行额外下载。
- assembleModernDebug 与 assembleModernDebugAndroidTest 成功，JVM 1,753 项通过，0 失败、0 错误、0 跳过。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 41 的 SHA-256 为 f1332d679b9949298665cd3b5755cc7d8a5cd962946b5b5bbb30588ab9b178c2。
- Android 14，Pixel_7_API_34_arm64，emulator-5582，用户 0，合成测试数据。AndroidJUnitRunner 的 ModelChannelDeviceTest#localPlanRoundTrip 和 localQuestionRoundTrip 在 tawcroot、Direct 和 PRoot 下分别通过。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi 和 Goose 分别运行 OfficialCliTest#localGatewayTurn，使用模拟方案授权和上游通过，共 13 项。
- assembleModernRelease 成功。检查签名、包名、启动 Activity、原生运行文件、脚本及许可。开发签名预发布版 com.tanuki.modern.workspacecheck，0.1.36 / 41，minSdk 26、targetSdk 28，ARM64。APK 28,653,863 字节，SHA-256 为 dd1fc6d8cd4ffe74dca39db7de0d4f2560d1e9bf07dcb0168c7cd3ec750d8437，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本文记录到上传前。上传后的公开包下载升级、草稿恢复、补充设备测试和 CI 结果见[0.1.36 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.36)。尚未验证真机、真实个人授权和方案额度、公网与弱网、实际通话与 Antigravity 厂商会话。

## 豆芽 0.1.35 渠道恢复与发送前选模（2026-12-25）

基线为 main 7b9d29e01a328ae222e76ad18fa7d9a4eacb9db0，详见[归档](DEVELOPMENT-HISTORY.md#2026-12-25-渠道恢复与发送前选模)。

### 0.1.34 上传后验证

- [v0.1.34](https://github.com/leezzou/tanuki/releases/tag/v0.1.34) 对应 c925c2fc3ee56751b2709c11b763eb53dff5fc0e。六项附件摘要一致，PR #125 的三个工作流和合并后的主分支检查通过。从 GitHub 下载开发签名包，与候选 APK 逐字节相同，安装后再次核对摘要。
- Android 14 ARM64，既有 Pixel_7_API_34_arm64 测试设备 emulator-5582 和同型号临时隔离实例 emulator-5590，均由 0.1.33 覆盖到 0.1.34。保留不同助手的选模，前者 Codex 使用 Flash，Qwen Code 使用 Pro。后者 DSH 用 Magpie 的 Pro，切到 Flash 继续对话，渠道选择器同时列出两个模型。
- 从桌面进入已经安装本机环境的应用，顶部显示启动进度。连接期间输入的草稿、键盘和光标都在，接通后手动发送，实际收到 UPGRADE OK。手动停止后前台保持停止。关闭「打开豆芽时启动 DSH」后冷启动未启动服务。重新启用并从桌面返回后自动启动。Direct、PRoot 和默认 tawcroot 依次接回同一会话，分别收到 DIRECT OK、PROOT OK、TAWCROOT OK。复测桌面图标启动，先输入后手动发送，收到 STARTED。这些回复来自用户指定的测试网关。耗时受模拟器并发负载和环境影响。
- 复用 DSH Go 实测的茶或咖啡问题。0.1.34 录屏 11.489 秒仍有原选项，11.570 秒选项淡出与答案一起绘制，11.770 秒回执已稳定。没有看到 0.1.33 的空白帧。打开「减少动效」时改选蓝色后提交，直接出现蓝色回执，模型按最终选择回答。临时完全权限仅用于隔离测试会话，实际运行 pwd 和 uname -m，输出 /workspaces 和 aarch64。助手列出六项手机工具，与 douya-mcp.mjs 对照后把会话权限调回工作区内修改。该问答未执行系统授权和屏幕点击，也没有账号切换权限。
- 同一修订的调试版 Android 仪器共 98 项通过。除下面已记录的 13 项，还完成 21 项核心测试、7 个官方 CLI 分别对接 Magpie 和协议转换的 14 项实际模型测试，以及设置搜索 5 项、浏览器控制 14 项、输入 6 项、收藏历史 3 项、安装界面 22 项。
- 在临时实例暂停唯一渠道后点发送，原文可以恢复，页面出现短暂的待发消息和重叠的两条提示。选模页只提供新增 Key，无法直接恢复渠道。通过账号页重启该渠道后恢复正常，再暂停并保留未发送的草稿用于升级验证。

### 0.1.35 候选验证

- 先在旧实现新增回归，三项失败，分别是已知渠道阻断仍发送、快捷键未转入选模、渠道在提交时失效重复提示。修复后 channel_scope_test.dart 共 15 项通过。另覆盖账户页只返回一层、选择可用模型、恢复后保留原稿、重答与分支、独立分享、远程与独立 CLI 不受本机状态影响。
- Flutter 3.50.4 / Dart 3.14.4，格式和分析通过，236 项测试通过。Node 9 组，计数 112 项通过。Python 15 组含 235 项单元测试、RPC 契约和 166 行功能对照表检查。依赖锁模拟检查 737 项 HTTPS/SHA-512、658 个目标归档和 3 个负例通过，未执行额外下载。
- assembleModernDebug 与 assembleModernDebugAndroidTest 成功，JVM 1,752 项通过，0 失败、0 错误、0 跳过。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 40 的 SHA-256 为 d118586ec08d0138ce1c7e22b09d49e338ff36c48048fb47af5425c984562040。
- Android 14，Pixel_7_API_34_arm64，emulator-5582，用户 0，合成测试数据。AndroidJUnitRunner 的 ModelChannelDeviceTest#localPlanRoundTrip 和 localQuestionRoundTrip 在 tawcroot、Direct 和 PRoot 下分别通过。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi 和 Goose 分别运行 OfficialCliTest#localGatewayTurn，使用模拟方案授权和上游通过，共 13 项。
- assembleModernRelease 成功。检查签名、包名、启动 Activity、原生运行文件、脚本及许可。开发签名预发布版 com.tanuki.modern.workspacecheck，0.1.35 / 40，minSdk 26、targetSdk 28，ARM64。APK 28,653,299 字节，SHA-256 为 3696b8481c056227f52a66bcdcecb1f76e495eb98debc60f9c561a67214c8800，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本文记录到上传前。上传后的公开包下载升级、草稿恢复、补充设备测试和 CI 结果见[0.1.35 预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.35)。尚未验证真机、真实个人授权和方案额度、公网与弱网、实际通话与 Antigravity 厂商会话。

## 豆芽 0.1.34 提问卡片与启动验收（2026-12-25）

基线为 main 489cc56e810fd5be5b5687cf6a4e3a65a16df73f，详见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-25-提问卡片与启动验收)。

### 0.1.33 公开包复测

- [v0.1.33](https://github.com/leezzou/tanuki/releases/tag/v0.1.33) 对应 6135f6119d842caac8defd7e9967a09a17dbdbe5。标签、六个附件与本地校验一致。下载的 APK 与已验证候选逐字节相同。三个合入前工作流通过，PR #124 已合并。
- Android 14 ARM64 测试 AVD 为 Pixel_7_API_34_arm64。此前遇到系统看门狗的临时测试实例重启后核对安装状态，停止未完成的测试安装，使用 adb install --no-streaming -r 正常覆盖。没有清理用户数据、卸载或恢复快照。桌面冷启动时进度在顶部，输入框未出现连接错误。连接后草稿与键盘仍在，用户操作发送以后，测试模型实际回复 READY OK。
- 手动停止 DSH 后暂停 Magpie 测试渠道。保留账号页切到桌面，重新打开豆芽后自动启动 DSH。无需离开当前页面，待同步标记消失，已暂停状态保留，选模器中没有该渠道。恢复后保留原渠道和模型。新建会话后同 DSH Go 实测题目，选茶并提交，收到中文标题、列表和代码。重开后回执可见。
- 另用同一机型的全新临时数据盘，emulator-5590。从 GitHub 下载安装上述 APK，使用默认 tawcroot，下载组件、离线解包、启动和首次选择助手均完成，应用进程未变。安装期间保存一个多模型测试 Key，选 Pro，暂停后两项都隐藏，恢复后 Pro 仍为预选。限制 Codex 仅可用 Flash，Gemini CLI 不可见。首次 DSH 就绪后未手动重选，当前渠道为 Magpie，Pro 有勾选标记，Flash 也可用。按 Agent 页显示 DSH Pro、Codex Flash。实际首条回复 RESTORE OK。
- 该版提交时虽然布局高度在变化，录屏在 13.316 秒至下一帧 13.412 秒显示空白，问题已消失而回执尚未出现。时间来自这一次模拟器录像，不能外推成所有设备的固定耗时。原本只测坐标，没有检查实际绘制内容。

### 0.1.34 验证

- 在原实现复现首帧旧选项丢失和关闭动效时的 RenderAnimatedSize 布局断言。第一版修复在下一题随即到达时仍会叠放两张卡，新增用例先失败再通过。最终测试检查提交首帧相同位置文字像素、触摸命中、答案提交次数、中间帧、连续切题、减少动效和稳定位置。
- Flutter 3.50.4，格式、分析及 230 项测试通过。首次分析因增加 dart:ui 导入改变原有注解位置而发现一处过时依赖提示，恢复注解到原导入并重跑。Node 9 组通过，测试计数 112。Python 15 组通过，unittest 计数 235，另含 RPC 契约和 166 行功能对照表。依赖校验为 737 条 HTTPS/SHA-512、658 个目标归档和 3 个不兼容 Node 版本，模拟校验不下载或安装。
- Debug 与 androidTest 构建成功。JVM 1,752 项，失败、错误、跳过均为 0。lint 0 错误、115 警告、2 提示。调试包 com.tanuki.modern.rewrite.workspacecheck / 39，SHA-256 为 e748dd272587bf950791bd13ac58c35f17768a1c5610b4bea422a1c9a439a4a6。
- 测试 AVD emulator-5582 上首次推送和流式安装均被 PackageManager 以空间不足拒绝。确认没有安装、实际任务或正在运行的引擎，只清理该调试包生成的 Node 24.24.0 编译缓存。未更改系统阈值和安装位置，未删除配置、CLI、应用数据目录或会话。按原身份流式覆盖调试包和仪器包成功，重新核对摘要、包名、版本和测试目标后开始设备回归。
- AndroidJUnitRunner 在 Pixel_7_API_34_arm64、Android 14、emulator-5582 上验证 tawcroot、Direct、PRoot 三种方式下的 DSH。每种分别运行 ModelChannelDeviceTest 的 localPlanRoundTrip 和 localQuestionRoundTrip，共 6 项。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi、Goose 实际启动官方 CLI，接入模拟的 ChatGPT 方案上游，7 项通过。这些测试不消耗真实个人账号额度。
- :app:assembleModernRelease 成功，签名、包名、启动 Activity、原生运行文件、远程脚本与许可通过校验。开发签名预发布 com.tanuki.modern.workspacecheck，0.1.34 / 39，ARM64，minSdk 26、targetSdk 28。APK 为 28,653,431 字节，SHA-256 为 e3591cfc3121a05e6d18e052cc2b04366ccaa3504f7798745b16d202f6992c68，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。

本记录截止到上传前。用户要求优先交付安装包，公开下载覆盖、选择题录屏及后续设备组另行核对，结果见[预发布页](https://github.com/leezzou/tanuki/releases/tag/v0.1.34)。未进行真机测试、个人账号授权、真实 ChatGPT 额度、公网远程、Antigravity 厂商账号、真实听筒和麦克风通话验证。

## 豆芽 0.1.33 渠道恢复与对话动效（2026-12-24 至 25）

基线 234d270c1fc7f32f5bcba5f88fd78cb912640d00。见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-渠道恢复与启动验证)。

### 复现与修正

- 上一版 [v0.1.32](https://github.com/leezzou/tanuki/releases/tag/v0.1.32) 标签对应 73f4fb4563052c50478e285ddc686d04e2ba0088，六个附件与本地摘要相同。GitHub 下载 APK SHA-256 为 5b8a28f6591b18302b4559d73fb3700510cdc34072b724507f4fb73ae10d49d9。同签名覆盖 0.1.31 时，Codex 和 Qwen 的不同选择均保留。#123 合入 main 后的远端检查已通过。
- 在独立的 Android 14 ARM64 测试实例上从头安装 0.1.32。本机组件下载、离线解包、启动完成，同一应用进程保留。授权的本地网关提供 Flash 和 Pro。给 DSH 两个模型、Codex 一个、Gemini 零个，选择器分别验证。安装中暂停再启用，原选择丢失。同名模型容易与 DSH 的默认值混淆。明确改选后实际回复 FRESH OK。手动停止 DSH 后再次暂停已关联的 Key 失败。两处均在本轮修正。
- 对比 DSH Go 实际提问和豆芽同题录屏，单选卡收缩和第一段回复都会使先前消息突然位移。新测试先在原实现复现 244 和 109 个逻辑像素的首帧位移。最初把提问组件随工具行搬动，迟到的工具行会重置选择。固定提问位置后改为同步收放。首次展开保留非零高度，让富文本首帧可挂载。回归覆盖中间帧和收尾位置，不把模拟器截图用作真机帧率结论。

### 本次验证

- Flutter 3.50.4 格式与分析通过，227 项测试通过。覆盖不同来源同名模型、离线提示、已打开页面刷新、受限模型隐藏、迟到工具行、提交与首段回答位移。
- Node 9 组命令通过，计数器列出 112 项。Python 15 组命令通过，unittest 列出 235 项，另含 RPC 和 166 行原生功能对照表检查。依赖检查覆盖 737 项 HTTPS/SHA-512、658 个目标归档与 3 个不兼容 Node 版本。依赖模拟没有执行真实安装。
- 单击实际桌面启动入口使用的 MAIN/LAUNCHER 意图，隔离设备为 Pixel_7_API_34_arm64，Android 14。emulator-5582 使用原测试 AVD，emulator-5590 使用同一机型的临时数据盘。只操作合成数据和授权的测试网关。没有卸载、清空或恢复快照。
- 第一候选开发签名 APK b54da45890a604f2a8989e04cebdbb1e4b4a7a6e92417131d16aeb4b93378bf2 在 5590 覆盖 0.1.32。自动启动期间顶部显示进度，底部保留输入，草稿和键盘在接通后仍在。点发送后本地网关实际回复 START OK。手动停止后离线暂停成功，重新打开后 DSH 仍为暂停。账号页一直打开时「待同步」未及时消失，返回重进后正确。修正为仅在对应范围成功写入、版本匹配时通知界面。
- 第一候选 debug 760cefe7084bb07ffef21dd400bbc67fca0415d88cd41d2dcc4f90e689e9fe4a 在 5582 完成 98 项设备测试，含 50 项独立界面测试。设置搜索 5、浏览器授权 14、输入线程 6、浏览器库 3、引导与运行界面 22。宿主休眠延长了墙钟用时，最后一组以仪器明确返回的 22 项成功为准。第一候选没有作为发布附件。
- 最后一次范围同步后原位刷新账号列表。针对原提示残留增加回归，原实现失败，修正后通过。Debug、androidTest、开发签名 release 构建成功。JVM 1,752 项通过，无失败、错误或跳过。lint 0 错误、115 警告、2 提示。最终 debug 的 SHA-256 为 15c54967a2cb6d77e18a8a40fc3553ced61b8697a961582f8b325915e9c59faf。
- Android 设备复测涵盖三引擎下本机 DSH 的方案和提问各 3 项，7 个官方 CLI 使用模拟 ChatGPT 方案各 1 项，浏览器、登录回调、归档、扩展、Flutter 宿主、渠道、引擎、终端与配对 21 项。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi、Goose 各通过 Magpie 多协议和转换路径实际调用本地网关，合计 14 项。真实模型与模拟的方案上游分开统计。
- 最终候选在 5582 完成 48 项设备复测。签名包以 adb install --no-streaming -r 覆盖同机的 0.1.32，系统返回 Success，安装后 APK 摘要一致。打开「账号与模型 → 按 Agent」确认上一版的 Codex Flash、Qwen Code Pro 及开关保留。
- 在另一台临时模拟器 5590 由首个候选更新至同版本最终候选时，窗口管理服务阻塞 68 秒，Android 系统看门狗终止 system_server，安装命令报 Broken pipe。文件已写入不能当作这次安装成功。该实例的重连提示、最终包全新安装与回答录屏留作发布后回测。
- 发布候选 com.tanuki.modern.workspacecheck 0.1.33 / versionCode 38，开发签名 ARM64，minSdk 26、targetSdk 28，28,652,795 字节。APK SHA-256 为 cfffe2adb441501c0365dbe079434e0c7b26b5bc63876023d9b52bea1f1b092a，签名证书 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。 原生运行组件、Direct、官方 CLI、Magpie MIT、PiPilot 声明和远程组件归档核对通过。

没有登录个人账号或使用真实 ChatGPT 方案额度。未验 Antigravity 的实际账号回复、厂商授权、真机、弱网长时恢复、公网中继、真实双向语音和声学打断。不以模拟器、合成上游或历史通过记录代替这些验收。

## 豆芽 0.1.32 账号渠道、对话和解包（2026-12-24）

从 main c6a065077a88ae92bab38e641602c851c431443b 开始，详见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-账号渠道与会话回执)。本次区分真实 CLI、合成授权与本机测试模型。

### 构建和脚本

- Android ARM64，com.tanuki.modern.workspacecheck，开发签名，versionCode 37，minSdk 26，targetSdk 28。assembleModernRelease 通过，28,642,799 字节，SHA-256 为 5b8a28f6591b18302b4559d73fb3700510cdc34072b724507f4fb73ae10d49d9。
- assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest 通过。JVM 1,743 项，无失败和跳过。lintModernDebug 为 0 错误、117 警告、2 条提示。
- Flutter 3.50.4、Dart 3.14.4。58 个文件格式检查无变化，静态分析通过，218 项全量测试通过。包含立即显示已发文字、失败复原、保留后续草稿、卡片展开、已答问题、代码换行、方案入口及解包阶段。
- 按 verify.yml 运行 Node 9 组、Python 15 组。计数用例 112 和 235 项通过，另有脚本断言、RPC 契约及 737 个锁定项核验。

### Android 14 ARM64

- Pixel_7_API_34_arm64，emulator-5582，com.tanuki.modern.rewrite.workspacecheck，调试 APK 的 SHA-256 为 3df5d01d01286ceb76238e4c2fcbe17761244c57273a948e15ff8d1703702565。模拟器共 98 项通过，包括 3 项 DSH 方案调用、7 项 CLI 方案调用、3 项交互问题、21 项宿主与连接、50 项界面和浏览器以及 14 项实际网关调用。
- DSH 0.3.0-rc.4 的方案调用与交互提问各在 tawcroot、Direct、PRoot 运行。提问从收到选项、提交到重新加载答案。Codex、Claude Code、Gemini CLI、Qwen Code、OpenCode、Pi、Goose 各运行官方 CLI，方案测试只替换上游服务和账号。用户授权的本机 Magpie 测试模型另跑两种协议路径，各 7 个官方 CLI，14 项通过。
- emulator-5590，独立临时实例。0.1.31 已从空环境完成准备、选择同一 Key 下两个模型，实际回复 FIRST OK 和 AUTO OK。在 0.1.31 停止 DSH 后覆盖安装 0.1.32，桌面启动自动连接，底部没有报错，两轮历史和模型均保留。相同 Key 为 DSH 选择 Flash、Codex 选择 Pro。经一次性审批，实际执行 pwd 和 uname -m，结果为 /workspaces 与 aarch64，回复中的代码换行开关有效。两台模拟器同时高负荷运行时，启动中一次 adb input 长文本缺少中段字符，重输完整，需另做启动输入复测。

### 发现和边界

初版方案请求拒绝 DSH 发送的 system 和 developer 消息，修正后重测。工具调用和结果不保证使用同一序号，修复后按调用恢复。退出第二个账号的夹具原先断言撤销第一个身份，改为互异的合成令牌并验证剩余账号仍可续用。期间的编译失败、测试文件名拼错、提示时限断言和 lint 缩进问题均已修正后复跑。未检验真实 ChatGPT 授权、付费额度、微信或其他第三方登录、真机、公网中继或生产签名。语音与远程协议沿用各自前次测试范围。

## 豆芽 0.1.31 首次启动修复（2026-12-24）

基线为合并 0.1.30 的 main e0e2f453c81505ed7e7426f701b68052516af717。前一版的合并后 verify 已通过。详见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-首次安装与工作台生命周期)。

### 复现与修复

在 Pixel_7_API_34_arm64 的空白临时实例上安装 GitHub 下载的 0.1.30，首次准备完成时出现 FlutterJNI 未连接的异常。FlutterView 解绑前工作台已释放引擎。重开后识别已装环境和选中的模型，没有重新下载。另复现勾选完多个模型返回时键盘自动弹出，先补 Flutter 回归并确认原实现失败。

0.1.31 在环境就绪时保留同一连接的工作台。必须更换时，视图和消息通道都释放后才销毁引擎。账户编辑器在弹出选择前移开输入焦点。首次准备页上的「开始对话」可以在空主机直接创建会话。

### 构建和测试

- Android ARM64，开发签名 com.tanuki.modern.workspacecheck，versionCode 36，minSdk 26，targetSdk 28。assembleModernRelease 通过，APK 为 28,554,532 字节。SHA-256 为 678208992abb38730ab8700e8a4d684ecbee3b74c5bfa9c0cf34f6295cc43edf。签名 SHA-256 为 371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f。核对实际包名、版本、证书、APK 压缩内容、原生库、脚本和许可。
- assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest 通过。JVM 1,717 项通过，无跳过，包含工作台释放顺序的三个新增用例。Lint 为 0 错误、117 警告、2 条提示。
- Flutter 3.50.4 与 Dart 3.14.4。选模焦点和引导的两个测试文件共 13 项通过。格式检查与静态分析通过，完整测试 205 项通过。
- Android 14 ARM64 模拟器 emulator-5582，调试包 com.tanuki.modern.rewrite.workspacecheck 和 instrumentation APK 均覆盖安装成功。21 项通过，包含 FlutterChatIntegrationTest 的同连接换通道、先释放父级两次再换引擎、PixelCopy 画面检查、Agent 与终端打开，另含本机账号网页、合成渠道、Codex 和 Qwen 真实模型请求、扩展文件、Ubuntu、tawcroot、Direct 和 PRoot、终端、WebView 与合成配对。测试后移除了本次端口转发。
- Android 14 ARM64 的同一测试 AVD 在 emulator-5590 无快照临时环境中首次安装候选包。本机准备期间，用一条 Magpie 测试 Key 获取 3 个模型，勾选 Flash 和 Pro，键盘保持收起。Ubuntu 24.04.5、Node.js 24.24.0、DSH 0.3.0-rc.4 准备完成后进程未变，无崩溃。点「开始对话」直接进入新会话，已选的 DeepSeek Flash 返回 FIRST OK。
- 用应用开关停止 DSH 后，当前前台保持停止。按 Home 后从桌面重新打开，DSH 自动启动，顶部显示状态，无底部错误。在启动中输入的草稿和键盘均保留到连接恢复，手动发送后得到 AUTO OK。再次停止服务并在空闲时仅结束临时实例上的本测试应用，冷启动也自动恢复了模型和两条问答。

以上是在模拟器测试专用数据上验证。使用本地 3425 网关、合成凭据及无隐私的测试提问。未使用真机、真实第三方账号登录、生产签名、公网中继或真实语音服务。0.1.30 的 7 个 CLI × 2 种协议实测矩阵在该版上传后补跑通过，本次只重测了其中 Codex 和 Qwen。未将旧版矩阵或主机脚本测试算作本轮通过项。

## 豆芽 0.1.30 自动启动、对话与模型渠道（2026-12-24）

基线为合并 0.1.29 的 main bb7dab3f9efa66440be8fe02e217f7a40da5d9d5，详见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-自动启动对话与模型渠道)。0.1.29 的 GitHub 附件中，APK 已下载核对并覆盖安装，两个助手的配置仍各自保留。下列结果仅代表本次所列构建。

### 构建与主机测试

- Flutter 3.50.4 / Dart 3.14.4，`bash scripts/verify-flutter.sh` 格式、分析与 203 项测试通过。覆盖启动时写入草稿、键盘高度边界、切换对话、授权与答题、富文本增量渲染和模型选择。曾复现可用高度 225 到 226 时控件跳动，已移除该高度分支并复测。
- JDK 17、Gradle 8.13，执行 `:app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug`，使用 `scripts/douya-preview.init.gradle`，本机另有依赖重定向。195 个 JVM 测试类，1,714 项通过，0 跳过。lint 0 错误、117 警告、2 提示。
- `node --test scripts/test-*.mjs` 103 项通过，包括协议转换、官方 CLI 配置、账号桥断线重连、受控工具等。13 组 Python 单元测试共 235 项通过，另有 RPC 检查和 166 条原生功能表检查通过。核查 737 个 HTTPS 和 SHA-512 锁定条目及 3 个负例，没有进行全量下载。

### Android 与本机模型

Android 14、ARM64 隔离模拟器 Pixel_7_API_34_arm64，emulator-5582、用户 0。最终调试包 com.tanuki.modern.rewrite.workspacecheck，versionCode 35，SHA-256 `f8f27077e600b5cab6933aa0d0718b6c4c5d19ee5176643c5f8cd92d1b658f36`。安装前核对包名、测试目标和签名。两次调试包覆盖安装遇到空间不足，归档校验后只移走测试环境中旧 Node 24.22.2 的编译缓存，现用 Node 24.24.0、Ubuntu、应用数据和历史保留。

- 使用 AndroidJUnitRunner 和隔离 HOME，21 项基础测试通过。包括应用身份、模型渠道、授权、CLI、PTY、网页服务、三种引擎、Flutter 绘制和连接切换、设备密钥和合成二维码。另跑 `chat.ModelChannelDeviceTest#localQuestionRoundTrip`，tawcroot 8.451 秒、Direct 10.457 秒、PRoot 20.097 秒，均通过。包含真实运行的 DSH、合成模型源、手机工具发现、三种题型和本机账号桥。PRoot 在改动前曾出现并发构建下未及时登记，单测复跑通过，之后改为优先监听并重连，增加握手窗口再重跑三种模式。
- 界面用例 50 项通过。SettingsSearchInteractionTest 5 项、AgentBrowserControlTest 14 项、BrowserInputThreadTest 6 项、BrowserLibraryTest 3 项、SetupPresentationTest 22 项。覆盖授权操作、浏览器输入、设置搜索、安装与传输进度、文件操作可点性及大字号。
- 在本轮候选中，使用用户授权的本机测试网关、真实模型和隔离配置。Codex、Claude Code、Gemini CLI、OpenCode、Qwen Code、Goose、Pi 分别以原生协议和跨协议各完成一次调用。Gemini 先前路径多出一层版本，已修复并复跑两种模式。两种协议的矩阵来自中间构建，最终调试包另复测 Codex、Qwen 和三种运行模式下的账号桥。

### 同题体验与手工验收

- 用相同的测试模型在豆芽和 DSH Go 2.3.3 实际发问。对照边界自查、工具调用、表格、茶或咖啡的选择、中文标题/列表/代码、命令输出。豆芽 0.1.29 上的助手能运行命令、读写测试文件并连接本地测试端口，没有发现 Android 工具。DSH Go 的隔离实例可发现手机工具，执行仍需另行授权。只对测试对话临时设置完全权限，结束后恢复工作区权限。仅用于对照的临时实例 emulator-5590 已关闭。没有授权操作真实手机、登录私人账号或向模型发送用户数据。
- 本轮豆芽候选在对话中选择茶、提交、收到继续回答，展开工具后核对工作目录和 aarch64。用同一测试渠道选择两种模型，按助手限制可见模型和开关，暂停本机引擎后返回桌面、重新点图标可自动启动。发现仅调整 Codex 的授权也影响 DSH，修复后补了作用域和发送前校验。
- 最终调试包冷启动即显示 DSH 正在启动，底部只有输入和账号/模型入口。启动时输入一条合成短句，恢复上次对话后文字、输入焦点和键盘位置保持，发送键在加载完成后可点。手动发送收到 `SPROUT OK`，未自动发出。随后询问模型可见工具，回复列出状态、Android 屏幕与点击、浏览器查看与操作、共享目录读取共六项。此处只验证工具声明，未授予真机操作。单独对 Codex 隐藏当前渠道后，原 DSH 对话继续收到 `DSH OK`，恢复可见时 Codex 仍为原先的 1/2 模型。

### 交付范围

- 开发签名预发布，`com.tanuki.modern.workspacecheck`，0.1.30 / 35，Android 8.0 及以上，targetSdk 28，arm64-v8a。APK 28,553,088 字节，SHA-256 `d6d6d28452dcd4c3461d21fe229609b4adbee3214c3c991a2891bd61d620f412`。包名和开发签名与 0.1.29 一致。版本附件、源码包和外部校验以 GitHub 与 [取包说明](ARTIFACTS.md) 为准。
- 未覆盖真机、真实 DeepSeek 登录和消费、全部账号供应商互通、真实公网中继、生产签名、全部文件/阅读器回归及商用语音服务。官方 CLI 的原生登录不等于用户已授权向其他助手提供订阅用量。本次未引入 DSH Go 的 AGPL 源码。

## 豆芽 0.1.29 工作台、外观与连接体验（2026-12-24）

基线为 0.1.28 的 main a3d9979b5f5aaafbbac89ad2ac706d06ad3b6753，详见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-工作台外观与连接体验)。从 GitHub 下载 0.1.28，APK 与本地校验一致，覆盖前一版后两个助手的测试渠道和模型选择仍在。以下为本轮验证。

### 构建和主机回归

- Flutter 3.50.4、Dart 3.14.4，执行 `bash scripts/verify-flutter.sh`。格式与分析通过，175 项测试通过。覆盖登录和填写 Key 的入口、渠道切换、重名模型、全角和多词搜索、外观回读、工具的启动引导、团队确认、终端切换和小屏键盘。
- JDK 17、Gradle 8.13，执行 `./gradlew --offline --max-workers=1 -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.29 -PtanukiVersionCode=34 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue`。本机另有依赖目录重定向。192 个类、1,691 项 JVM 测试通过，跳过 0，lint 0 错误、116 警告和 2 提示。一次失败来自 OperationProgressLayoutTest 仍依赖阅读器旧代码结构，已更新断言并复跑。
- `node --test scripts/test-*.mjs` 共 85 项通过。11 份 Python 验证脚本共 186 项通过，另核查 737 个官方 HTTPS SHA-512 条目和 3 个负例。原生接口与 RPC 契约检查通过。脚本和依赖未随最后的阅读器修复变化。

### Android 设备

仅使用隔离测试环境 Pixel_7_API_34_arm64、emulator-5582、用户 0、Android 14、ARM64。调试包 com.tanuki.modern.rewrite.workspacecheck，versionCode 34，最终 SHA-256 `6c52823c96952d8a07f4e5a5a34cd0cf5aed1c5b6c01e411be370a547c34f6f4`。安装前核对包名、签名、测试目标和环境空闲状态。模拟器原 WebView 113 缺少多配置支持，给同一测试 AVD 的合成用户 10 启用已安装的 com.android.webview 后，切换系统 WebView 实现至 159.0.8133.0。未涉及真机、清数据或卸载。

- 运行 AndroidJUnitRunner 的 21 项基础回归，全部通过。包括 Ubuntu 应用身份、tawcroot / Direct / PRoot、PTY、网页服务、Flutter 绘制和连接更换、扩展文件、账号授权、渠道读写、归档、已装程序、Codex 和 Qwen 的授权回环模型收发、中继的设备密钥和合成二维码。回环映射仅在相应测试期间启用。上一轮完整 CLI 矩阵未重跑。
- 运行 `chat.ModelChannelDeviceTest#localTeamModeRoundTrip`，使用 `-e douyaFixture isolated -e douyaChannel team`。独立 HOME 的真实 DSH 上建立两个主会话，只开启其中一个的共享任务板，重启后重新核对，通过。该用例未创建模型任务。
- FilesBrowserPresentationTest 14 项、ReaderConfigChangeTest 5 项通过。初测文件组 9 项失败。修复文件被删除或替换后仍反复恢复失效阅读页的问题，测试改为等到输入框出现并核对最终值，校验有行号的正文和含大小的 PDF 标签。重建后重新找节点，检查实际滚动偏移、行号开关和第三段内容。新增文件删除、路径变链接后恢复到目录并打开其他文件的验证。
- DshChatMotionPresentationTest 5 项、DshQuestionFrameTest 1 项通过。旧断言取得过期的无障碍节点，或跳过已禁用的按钮读到父布局。改为逐次读取当前按钮状态。另用可控 Compose 时钟检查选择后下一帧允许提交，提交后下一帧锁定。这里测试的是原有展示组件，未接入 DSH 交互式回答。
- ui.SettingsSearchInteractionTest 5 项、AgentBrowserControlTest 14 项、BrowserInputThreadTest 6 项、BrowserLibraryTest 3 项、SetupPresentationTest 22 项通过。设置搜索初测依赖旧占位语，改为匹配当前控件并检查后续搜索结果。以上 5 组在最终安装上依次重跑，合计 50 项。按设备用例统计，本轮最终调试包共通过 97 项。

### 人工操作与性能

- 早期 0.1.29 调试包在授权的回环渠道上完成 DSH 真实对话，测试标记 DOUYA_BLUE_OK、DOUYA_TABS_OK。冷启动核对蓝色主题、120% 字号、键盘打开时四个快捷操作和跨渠道同名模型选中状态。手动切换两个 bash 窗口并验证各自的回显，关闭第二个返回第一个。高负载下快速输入曾少了末尾字符，改为文本和序号一次提交。Flutter 回归用连续 80 字、80 次旧回显和 80 次当前回显检查合成输入与内容保留，整页监听通知从 240 次降到 1 次。
- 模拟器 1080×2400、420 dpi、软件绘制，终端窗口中运行 `seq 1 90`，字号 120%，收起输入法。每轮 6 次 900 ms 上下往复滑动，按 SurfaceFlinger 的实际呈现时间统计连续帧间隔。TextureView 两轮的 P50 分别为 59.4、56.7 ms，P90 为 97.9、93.1 ms。SurfaceView 两轮的 P50 为 40.3、40.4 ms，P90 为 62.1、58.4 ms。不同合成层的对照只反映本模拟器的趋势，仍有慢帧。
- 切换渲染方式后，在模拟器上首次启动服务一度出现空白。修复为保留同一 FlutterView，连接变化时重新绑定当前工具、会话与语音。设备回归通过 PixelCopy 检查更换连接前后的实际画面。另在中间调试包 `f113633b1fb2fd1d0c626d8ec0c1e078fd4eedd0e0b0fb625472330e6b721f73` 上手动启停本机 DSH 两轮，核对终端、浏览器、文件和返回路径。再次测得 102 个帧间隔，P50 为 46.0 ms、P90 为 65.0 ms。授权回环模型收到完整长输入并返回 DOUYA_DRAFT_OK。最后从外观页恢复默认主题。
- 最终调试包上从抽屉直接打开文件管理器再返回，从工作台打开浏览器退回原页。无 DSH 时打开团队面板，依次核对启动本机引擎、查看准备进度、打开 DSH 团队。开启共享任务板并刷新，核对开关与空任务板，关闭并刷新后恢复原状。手动停止本机服务时，底部正确显示正在停止，列表中短暂沿用上一阶段的已就绪文案。停止后按钮已恢复为启动 DSH，下一版需处理过渡期间的提示。

使用 `:app:assembleModernRelease` 开发签名构建。验证 com.tanuki.modern.workspacecheck、名称豆芽、minSdk 26、targetSdk 28、ARM64、versionCode 34、APK 24791493 字节，SHA-256 `630146e1de893b0f37737081e60dcfef206ecfac4860d8f6106ec0760a997d54`。签名与 0.1.28 相同。已核查 AOT、原生运行库、远程脚本、许可及 ZIP 完整性。

未运行全部 Android 仪器用例、真机输入法与性能、真实个人登录、新环境从零联网安装、公网配对及付费语音服务。设备与主机原始日志均不发布。

## 豆芽 0.1.28 返回导航、权限与官方 Agent（2026-12-24）

开发基线 c02b90c717d57c5d593dbf9dcb51a34c1ce1a251，见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-返回导航与官方-cli)。上一版 v0.1.27 已从 GitHub 下载并覆盖 0.1.26。与上传前 APK 逐字节相同，保留测试渠道及两个 Agent 的不同模型。本版的调试与发布身份继续独立。

- Flutter 3.50.4、Dart 3.14.4，运行 `bash scripts/verify-flutter.sh`，格式、分析和 158 项组件测试通过。增加首次为指定 Agent 添加渠道、按实际人数共享、关闭确认框后键盘焦点、等待汇总授权、可恢复错误、自动检测与安装阶段的回归。初次键盘测试误选消息的可选择文字控件，改为匹配真实输入框的控制器后通过。
- 使用 JDK 17、Gradle 8.13 运行 `./gradlew --offline --max-workers=2 -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.28 -PtanukiVersionCode=33 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug`。JVM 1,683 项，0 跳过，0 失败。lint 0 错误，124 警告，2 提示。开发签名 release 构建、aapt、apksigner、压缩包完整性和关键资产字节对照通过。统一默认版本号并重建，应用 APK 与显式指定版本的早期候选逐字节一致。之后改动宿主进度绘制和下载源无障碍标签，重新构建与核验。
- `node --test scripts/test-cli-setup.mjs scripts/test-managed-remote.mjs` 48 项通过。脚本覆盖归档下载进度、重试、摘要不符与信任目录。另测 browser-client、direct、dsh-path-cache、phone-client、phone-control、session-publish，合计 37 项通过。协议与原生依赖检查通过。另用 Python 3 执行 scripts/test-*.py 全部 11 个离线脚本，10 套 unittest 的 186 项通过，test-dsh-lock.py 核对 737 条官方 HTTPS 与 SHA-512 记录及 3 个反例。
- 设备为 Pixel_7_API_34_arm64 隔离副本 emulator-5582，用户 0，Android 14、ARM64，调试安装身份 com.tanuki.modern.rewrite.workspacecheck。测试前核对设备、目标应用、签名和空闲状态。基础 21 项通过，含 Ubuntu 身份、三种后端、PTY、登录 Intent、Codex 设备授权入口、加密归档、模型渠道、扩展读写、Flutter 会话、配对存储和合成码。
- 最终调试 APK 再跑 `SetupPresentationTest` 全部 22 项通过。初次整组运行在持续绘制进度条时等待主线程完全空闲，定位到 `waitForIdleSync` 后终止该次隔离测试，换成有超时的跨帧等待。复跑发现五项失败，涉及主题测试被已存偏好覆盖、版本和下载源按钮改名、进度条可访问性标签与状态位于不同节点，以及检查环境时误断言上一步文案。修正测试装配和断言，同时为下载源补充具体选择标签，进度动画改为只更新绘制层。复测检查了百分比、总量未知、静默阶段、跨页入口、取消操作和结束后移除。基础 21 项也在此调试 APK 复跑。下文的官方程序、网关和 DSH 设备矩阵使用同版本调整进度动画和下载源标签前的调试候选，未在发布包上重复整套矩阵。
- 通过安装界面补齐 Antigravity，连同 Codex、Claude Code、Gemini CLI、Qwen Code、Goose、Pi 及 OpenCode 共 8 个程序。用 `OfficialCliTest#installedProgramInventory` 检查实际安装状态，`LocalEnginesTest#installedAgentHandshake` 依次指定 tawcroot、Direct、PRoot，检查所选程序、路径与桥的 ready，共 24 组通过。对只走官方账号的 Antigravity，运行 `LocalEnginesTest#installedAntigravityVersion`。三种引擎均实际执行其 ARM64 程序的 `--version`，与安装版本 1.6.3 匹配，未登录账号或使用其模型。
- 用 `OfficialCliTest#localGatewayTurn`，参数 `-e douyaFixture isolated -e sharedGateway magpie -e trustTestWorkspace true -e gatewayAgent <程序> -e bridgeMode <模式>`。每次构建同一份分给 7 个助手的 Magpie 渠道，用真实 Android Keystore 和独立内存后端，保存后重读并检查对应协议、模型目录和引擎，没有回退。通过指定本机 3425 网关对 deepseek/deepseek-flash 发出合成问题。除 Antigravity 外上述 7 个程序各在三种模式收到 DOUYA_OK，21 组通过。Gemini 还检查首次要求信任及明确确认后的原请求重试。
- 一次 Qwen Direct 收发用时 105.329 秒。加上 `-e measureStages true` 单独复跑，2 次分别为 13.162 和 11.824 秒，桥就绪耗时 697 和 634 毫秒，首段文字出现在第 8.102 和 6.808 秒，任务完成在第 10.020 和 8.676 秒，收尾各约 3.1 秒。另跑 Codex Direct 和 Qwen 的其余两种模式，均通过。单次长延迟没有复现，不能据此确定原因或认为延迟问题已解决。
- 在界面中从「按 Agent → Gemini CLI → 添加渠道」选择 Magpie，多协议网关实际返回 3 个模型。选用 DeepSeek Flash，将一个渠道共享给 Gemini CLI、Claude Code 和 Goose。Gemini 首次退出 55，按「查看权限 → 信任并重试」后得到 DOUYA_OK，原消息保留一条。三位成员在同一轮独立答复 TEAM_OK，选定的 Claude Code 收到并汇总 3 份有效回复。随后结束这些测试连接并保留历史。在此基础上修正保存按钮分配数量、汇总前的等待状态与键盘焦点，后续 Flutter 测试覆盖这些更改。
- `ModelChannelDeviceTest#localDshGatewayTurn` 通过真实 DSH 0.3.0-rc.4 收到指定模型回复，分支后停服、换引擎、重启读回。tawcroot → Direct、Direct → PRoot 和 PRoot → tawcroot 三组全部通过。 在另一个本机 DSH 只读对话中请求 pwd。模拟器没有可用的系统命令沙箱，出现提权请求。首屏可见命令、风险、拒绝与允许，等待超过 30 秒后拒绝，提示清除。模型解释目录来自上下文。命令没有执行，没有切换完全权限。
- 仅用隔离文件、合成提问与授权的回环网关，没有访问用户账号、个人会话、真机、付费音频服务或真实公网配对。没有完成低版本系统和所有浏览器内核、无缓存环境全新安装、所有机型的输入法与长时间后台帧率测试。以上数据不可合并为全部功能验收。

## 豆芽 0.1.27 原生对话与远程协作（2026-12-24）

基线 c32b110df2301c9f4a2a351b164f925997fb56ef，见[历史记录](DEVELOPMENT-HISTORY.md#2026-12-24-原生对话与远程协作)。Android 设备验证使用 Pixel_7_API_34_arm64 的隔离测试副本 emulator-5582。Android 14、ARM64、用户 0，测试包为 com.tanuki.modern.rewrite.workspacecheck。仅使用合成账号、指定网关和测试工作区。

- Flutter 3.50.4 的脚本格式检查、分析和 147 项测试通过。覆盖账户与多模型渠道、会话过滤、回复分支与重答、查看进度和改动、权限确认、终端回看与快捷输入、并行分工、语音入口、窄屏和引导内的准备进度。
- 使用 JDK 17、Gradle 8.13 和本地仓库镜像执行 `./gradlew --offline --max-workers=2 -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.27 -PtanukiVersionCode=32 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug --continue`。调试包与仪器包构建通过，1,673 项 JVM 全部通过，无跳过。lint 没有错误，保留 126 条警告和 2 条提示。首次运行时 DshNativeComposerBindingTest 缺少受理回调，补齐后重跑。
- 最终调试包重跑 21 项设备用例及 3 组程序握手均通过。手动开合键盘三次，录屏在 540 × 1200 下采样 166 帧，标题上下沿始终在第 82 至 119 行，回复文字在第 251 至 266 或 267 行。PTY 的 stty size 返回 18 行 50 列，输出 250 行后回看，键盘弹出前后的首行均为 187。退出状态为 0。上述结果限于这台模拟器和所测页面。
- 另在只读会话要求运行 pwd。官方 DSH 提示 SANDBOX_UNAVAILABLE，设备没有可用的 bubblewrap 或 Landlock。手动拒绝提升权限的请求后没有执行该命令。模型给出的路径不能作为命令执行成功的凭据。等待审批期间曾出现回复长时间没有更新的提示，需复核它在审批完成后的状态。
- 执行 `node --test scripts/test-direct.mjs scripts/test-session-publish.mjs scripts/test-dsh-path-cache.mjs`，Direct 8 项、提交行为 2 项及启动缓存 10 种场景通过。主要检查官方清单搜索边界、同名冲突、迁移文件和符号链接拒绝。用隔离目录在 Node 24.24 下加载官方 DSH，复现并修正 Direct 的 agent-preset/invalid。
- 早期候选在模拟器上能启动 DSH 且能保存渠道，但首次提问在会话落盘阶段因 EXDEV 失败。定位到 Android 内核拒绝硬链接，改用同目录的排他重命名，增加首次写入和冲突检查。随后发现 Direct 单独缺失官方预设清单的查找路径，增加仅对当前引擎生效的定位处理。错误只显示预定义分类，提问未进入历史时可取回。
- `node --test scripts/test-cli-setup.mjs scripts/test-managed-remote.mjs` 通过 44 项。macOS ARM64 上使用隔离 HOME、合成密钥和仅允许本地服务的运行环境，实测 Pi 1.11.0 与 OpenCode 1.19.6。OpenAI、Anthropic、Google 三种协议共 12 个请求、6 次接续和 6 次拒绝跳转。
- 调用安装入口 `OfficialCliTest#addMissingProgram` 分别安装和复查 Pi、OpenCode。已有 Codex、Qwen Code。对四个程序执行 `LocalEnginesTest#installedAgentHandshake`，按 tawcroot、Direct 和 PRoot 分别核对实际启动方式及握手。通过 `OfficialCliTest#localGatewayTurn` 使用反向端口转发，4 个程序 × 3 种方式均通过本机 3425 网关得到指定文本 DOUYA_OK。只要求回复合成文本，不要求工具调用。四个 CLI 之外的其他厂商没有在本轮模拟器上验证真实模型。
- `ModelChannelDeviceTest#localDshGatewayTurn` 会启动真实 DSH，建会话、应用合成渠道、选择只读、通过指定模型请求 DOUYA_CHAT_OK，核对消息再创建分支。关闭服务后，以同一份独立数据目录在另一种引擎重启并回读原会话和分支。tawcroot → Direct、Direct → PRoot、PRoot → tawcroot 三组通过。通过 Android 界面另行选择只读、发送指定问题，看到 DOUYA_OK，查看用量、创建分支并打开轨迹。全程未使用真实密钥。
- 设备回归首轮 21 项中 20 项通过。`RuntimeProbeTest#ubuntuRunsWithApplicationIdentity` 因可用空间约 1.2 GiB，被安装检查拦截。区分已校验 Ubuntu 与初次解包之后，原环境重跑 21 项通过。另重跑三组四程序握手通过。覆盖登录 Intent、设备码、加密归档、渠道、文件扩展、Flutter 会话、Ubuntu 身份和超时、引擎自检、PTY、同步子进程、DSH 启动、配对库和合成二维码。两次常规模型请求与前述矩阵有重叠，不按额外程序计算。
- 通过实际 JSch 客户端和临时本机 SSH 服务，将托管脚本传入隔离用户目录。测试连接只读，真实连接从官方 npm 获取 latest，安装并启动，复用同一代次，再按代次停止。一次单独 npm 预检遇到网络超时，后续重试与 SSH 链路通过。未接入用户的电脑或生产服务器。
- DSH Remote 采用官方协议库和合成双方互通。独立 JVM 套件 20 项中含 6 项跨实现互通，验证 v1/v3、请求匹配、心跳、分片、拒绝、列表、历史、跟随、提示、取消和审批。Android 端使用合成码与临时库测解码和 Keystore。未在真实公网服务器上登录、扫码、验证跨网络弱网和 WebRTC。
- Kotlin 分支逻辑连接实际 @deepseek-ai/dsh 0.3.0-rc.4 的 SessionController 与合成内存会话。普通回答和带两条继承队列的历史回答均可创建独立分支，原会话未修改，仅清理子分支的已核对队列。
- 语音使用合成事件与内存音频设备，覆盖协议协商、收发并行、打断与截断、静音和断连释放。未使用真实麦克风、外部付费语音服务、真实账号或真机。本轮用已缓存的基础组件、在线软件源和 npm latest 在模拟器中走完本机准备，显示 Ubuntu 24.04.5、Node 24.24.0、DSH 0.3.0-rc.4。未完成无缓存的全新安装、浏览器新内核复验、真机键盘帧率与长时间后台测试。

## 豆芽 0.1.26 修订（2026-12-23 至 24）

基线 a5b6130495879b1c038012f3b07e93dd7650e0ab，见[交接](DEVELOPMENT-HISTORY.md#2026-12-23-首次选模与导航)。此前 0.1.25 的发布后补测已完成，发布 APK 覆盖旧版，在模拟器上实测引导、选择 Magpie 网关、分配给 Codex 和 Qwen Code、为两个 Agent 选择不同模型并从关联图读回。0.1.25 的开发验证包 18 项设备测试、1,594 项 JVM 测试、lint 与三组 GitHub 检查均通过。

- Flutter 3.50.4 的格式、分析和 98 项测试通过。覆盖安装中配置、账号登录、首个会话选模、按 Agent 分配、跨页搜索、窄屏、引用撤销、朗读按钮、长回复与减少动画。使用合成输入和渠道。初次合入后修正了按键遮挡测试、重复的登录状态请求，以及动态光标无法等待静止的问题。
- Gradle 8.13、JDK 17 离线运行 assembleModernDebug、assembleModernDebugAndroidTest、testModernDebugUnitTest、lintModernDebug，1,602 项 JVM 测试通过，无跳过。新增回归覆盖多会话选模、配置冲突、授权取消、朗读分段、旧进程收尾与新连接。
- Pixel_7_API_34_arm64 模板，Android 14，独立调试包 com.tanuki.modern.rewrite.workspacecheck。emulator-5582 的 19 项通过。包括设备码获取、登录 Intent、归档、扩展、三种引擎、PTY、Flutter 聊天、真实 DSH 多会话与渠道清理。Codex 和 Qwen Code 使用本机授权网关与合成消息。
- 浏览器隔离回归首次在 WebView 113 上失败，控制器缺少 MULTI_PROFILE。产品会提示更新系统内核。没有把普通浏览器切到共享 Cookie。使用同一模板的另一只读副本 emulator-5584、WebView 159，BrowserTabLifecycleTest 的普通授权链接拦截、AccountBrowserTest 的合成授权 Intent 和 BrowserWorkspacePresentationTest 的控制权与返回共 3 项通过。授权 Intent 在两台设备各测一次。
- 没有验证真实第三方登录、真机播音和回声消除、全量公网连接、所有 CLI 或旧内核浏览器。完整功能边界见[功能对照](FEATURE-STATUS.md)。本轮没有把早期版本测试合计为当前通过数。

WebView 159 的控制权切换用例前两次未通过。第一次在 BrowserWorkspacePresentationTest.kt 第 174 行读取 snapshot 断言失败，原因未定。第二次遇到系统界面占焦点，抽屉未展开。唤醒回桌面后同一 APK 独跑通过。时钟跨越休眠，不能据此评估性能。

调试包实测可接续已归档的 Qwen Code 对话，不重填密钥即可获取模型，从 DeepSeek Flash 切到 V4 Pro 并保留原对话。切换成功时曾误报等待 DSH 启动，随后只调整 Flutter 提示及回归测试，重跑 98 项通过并重建签名包。Android 仪器测试早于此提示改动。

## 豆芽 0.1.25 预览（2026-12-23）

基线 ca3aadb，详细范围见[归档](DEVELOPMENT-HISTORY.md#2026-12-23-官方-cli-与统一渠道)。用户要求先发预发布，剩余测试后置。

- Flutter 3.50.4，bash scripts/verify-flutter.sh 格式与分析通过，75 项测试通过。覆盖账号、设备码面板、渠道保存开关、选模、分配、关联图和窄屏。JDK 17、SDK 36 下分阶段跑通调试 APK、AndroidTest 编译、JVM 与 lint。最后一次加入 Magpie 交互后的调试构建已生成 APK，剩余测试为提前发布中止，不计作全套通过。
- Pixel_7_API_34_arm64，Android 14 隔离数据，emulator-5582。调试包 com.tanuki.modern.rewrite.workspacecheck。Ubuntu 24.04.5 镜像和 Node 24.24.0 校验后分步准备，真实设备侧安装管线加载缓存 npm 归档，DSH 0.3.0-rc.4 安装与锁检查通过。非完整在线安装。PRoot、Direct、tawcroot 启动，Direct 和 tawcroot 下 PTY 与 DSH，Direct 同步进程通过。
- 本轮不同调试构建分次通过 OfficialCliTest、LocalEnginesTest 选定用例、FlutterChatIntegrationTest、ExtensionFilesDeviceTest、RuntimeProbeTest、ModelChannelDeviceTest。合成账号目录内，从同一 DSH 渠道切换 OpenAI 和 Anthropic 并回读模型与清理凭据通过。Codex 和 Qwen Code 对用户指定接口实际收到固定回复，另从界面填测试 Key、选取 3 个模型中的一个、绑定 Qwen Code、发出消息、收到 DOUYA_OK 并归档。未使用真实用户资料。曾因缺 CA、终端入口折叠、命令超时异常类型、测试持锁自检和构建时改动触发失败，分别补公共 CA、走菜单、修正断言与持锁顺序，固定源码后复验。
- 本机独立安装 8 个官方 CLI。6 个对本机模拟服务完成多轮交互，Pi 和 Antigravity 仅验证安装、入口与合成协议。本机 DSH 真实 RPC 搭配合成授权平台验证登录初始化、等待和取消。没有完成真实 DeepSeek、ChatGPT 或其他厂商授权。
- Python direct-build、tawcroot-build、app-release、merge-release、agent-workflow、publication、release-source、development-gates、check-handoff、native-cache 共 186 项，中继相关 49 项。RPC、原生对照、DSH 锁测试通过。Node CLI 安装与桥接 29 项，Direct 6、托管远程 4、浏览器 7、手机客户端 18、手机协助 9、路径缓存 10 项通过。
- 未跑全套仪器测试、真实订阅、真机音频、完整远程网络、8 种 CLI 真机对接与所有系统页回归。DSH 首次连接后尚无会话时先新建对话再点选模型。


## 豆芽 0.1.24 原生导航（2026-12-23）

以合并 0.1.23 的 `f3081e7` 为基线。使用 JDK 17、SDK 36、NDK 27.2、Flutter 3.50.4，验证过程见[交接](handoffs/20261223-1708-native-only.md)。

- `bash scripts/verify-flutter.sh` 格式、分析与 48 项通过。覆盖手机抽屉、宽屏侧栏、外观和系统栏、键盘、聊天与终端、Agent 安装、手机登录入口、SSH 首次新建和取消。
- Gradle 使用 `-I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.24 -PtanukiVersionCode=29` 运行 `:app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug`。172 份 JVM 报告共 1,575 项，0 失败、0 错误、0 跳过。Lint 0 错误、116 警告、1 提示。包含本机回调地址检查、取消时管道 EOF、主机阶段、同地址连接凭据归属、指纹确认期间删除、失败重试与通知跳转回归。
- Python 脚本 direct-build、tawcroot-build、app-release、merge-release、agent-workflow、publication、release-source、development-gates、check-handoff、native-cache 共 186 项通过。另用 Python 3.14 运行 scripts/remote-relay 下 test_remote_relay、test_quickstart、test_mdns 共 49 项通过。RPC 与原生对照检查通过。Node.js 验证 direct 6 项、acp-setup 10 项、managed-remote 4 项、browser-client 7 项、phone-client 18 项、phone-control 9 种场景、dsh-path-cache 10 项。
- 模拟器为 Pixel_7_API_34_arm64，Android 14，emulator-5582，临时独立数据。仅在测试包 com.tanuki.modern.rewrite.workspacecheck 上用 `am instrument -w -e douyaFixture isolated -e douyaAgents prepared -e class …` 运行。本轮最终调试包 24 项通过。覆盖 UI 返回、引导续接和重开、远程连接时本机操作阻止、文件尾行和 200% 字号、真实 Flutter 引擎合成会话、浏览器切页保留草稿和底端控件、组件隔离、3 个启动探针与 2 个 PTY 后端。受管 Codex 只验证在本机产生符合要求的浏览器请求，在打开授权页之前终止。未登录真实账号。
- 早期测试发现取消登录被 EOF 覆盖、色值对比度临界、合并语义后的定位器失效、引导遮挡抽屉、旧卸载测试仍要求删除当前版本、可选权限框拦住远程主机。已修复产品和测试。卸载测试验证拒绝选中版本并只移除明确选择的备用版本。修改期间一次 Lint 分析报告三处与实际文件不符的缩进问题，固定最终文件后重新分析无错误。远程主机页仅在点击「查找电脑」时请求附近设备权限。Android 镜像的 WebView 113 缺少独立资料能力，浏览器用例起初无法进入。仅在隔离数据中用项目脚本取得 Chromium 1731338 测试内核后复验，未放宽普通浏览器隔离要求。
- `:app:assembleModernRelease` 传入 `-I scripts/workspace-verification.init.gradle -PdevelopmentReleaseSigning=true` 和相同版本参数。ARM64、minSdk 26、targetSdk 28、版本 0.1.24 / 29、不可调试，24,020,744 字节。使用 aapt、apksigner、解包检查和 SHA-256 核对。在隔离模拟器未安装豆芽的访客资料中安装并冷启动开发签名包，手动验证本机准备、返回重选、远程页未弹附近设备授权、设置与聊天返回、抽屉、WebView 113 更新提示和「返回聊天」。未下载完整环境。

本轮未使用真机或真实账户，没有验证真实模型生成、线上授权回调、跨公网 SSH、中继服务运维或整套 Android 仪器测试。没有复跑 0.1.23 的所有语音、下载与安装验证。目标为侧载开发签名预发布版。

## 豆芽 0.1.23 验证（2026-12-23）

本轮基线为 0.1.22 的 `fde5226`。安装身份沿用 `com.tanuki.modern.workspacecheck`，验证包使用独立的 `com.tanuki.modern.rewrite.workspacecheck`，最低 SDK 26，目标 SDK 28。构建与限制见[交接](handoffs/20261223-1615-duplex-runtime.md)。

### 主机回归

- JDK 17、SDK 36、NDK 27.2，执行 `./gradlew -I scripts/douya-preview.init.gradle -PtestBuildType=debug -PtanukiVersionName=0.1.23 -PtanukiVersionCode=28 :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest :app:lintModernDebug`。离线复用已核对依赖。173 份 XML 共 1,602 项，0 失败、0 错误、0 跳过。Lint 为 0 错误、129 警告、2 提示。针对侧载把 Google Play 的过期目标版本检查保留为警告。
- `bash scripts/verify-flutter.sh` 运行格式、分析和 33 项控件测试。覆盖键盘五帧尺寸变化只同步一次、尺寸折返与退出、横屏 700×180、长列表按需渲染、9→10 条位置、工具展开、分屏、确认安装、切换主机失效和进度。JVM `TerminalOutputTest` 验证合并输出、状态切换顺序和 Unicode 分包。没有在真机测量帧率或输入延迟。
- 分别运行 `python3 -B scripts/test-<名称>.py`，direct-build 5、tawcroot-build 4、app-release 27、merge-release 46、agent-workflow 20、publication 22、release-source 14、development-gates 28、check-handoff 11、native-cache 9，共 186 项通过。RPC 与原生对照检查通过。`node scripts/test-direct.mjs` 6 项、`test-acp-setup.mjs` 10 项、`test-managed-remote.mjs` 最终 4 项通过。
- 本机临时 HOME 与真实 npm 验证四款适配器。原生附件检查覆盖上游归档、许可证、源码恢复和八个 ARM64 文件的字节核对。Direct 使用固定预构建库，未从 GNU 源码自行重编 glibc。

- JSch 2.28.8 实际连接本机回环 Paramiko 临时 SSH 服务，固定合成主机指纹，核对安装命令逐字节一致。测试无 Node 时的其他 ACP、缺 Node、命令缺失、真实 npm 安装 Codex 和复查。未测试公网或用户主机。

### 远程托管修复后的复验

PR #114 首次远程检查在异常启动用例中超时。新增测试先向已接入客户端送入半条查询，令进程退出再交付剩余请求，复现未应答。在监督进程标记退出后，晚到查询立即收到失败应答。四项托管测试连续 10 轮通过。重跑 Android 构建、JVM 与 lint 任务，未变化的 JVM 任务复用 Gradle 结果。最终 release APK 与首轮逐项解包比对，除托管脚本和构建时的版本控制元数据外内容一致。重新从 0.1.22 覆盖升级并冷启动，以下 APK 字节数与散列为最终结果。17 项设备仪器与 Flutter 控件测试为前一次构建结果，没有在仅更改托管脚本后重复。

### 隔离模拟器

沿用 Pixel_7_API_34_arm64，临时数据目录，emulator-5582。使用预置 Ubuntu 24.04.5 ARM64、Node.js 24.22.2、官方 DSH 0.2.1-rc.5、无账号 HOME 和合成工具。没有清除、卸载或改写个人设备数据。临时解包的 Ubuntu 最初缺 DNS，写入模拟器提供的 DNS 后 HTTPS 正常。正式安装流程已有网络配置。

- 在 PRoot 内运行 APK 同源安装脚本，从 npm 官方源下载 Codex ACP、Claude Agent ACP、Gemini CLI、OpenCode。Gemini 首次下载失败，重试成功。手动逐个发送 ACP initialize，四者均返回协议版本 1。没有登录真实账号、发送任务或发生模型费用。
- Android 仪器按类或方法指定 `-e douyaFixture isolated` 与 `-e douyaAgents prepared`。17 项通过。StableNavigationTest 验证逐帧导航避让，SetupPresentationTest 验证官网返回，FlutterChatIntegrationTest 验证真实 Flutter 纹理和合成聊天页、选择器、无服务终端页。LocalEnginesTest 验证 Direct 和 tawcroot 无回退启动、DSH HTTP 就绪、node-pty 输入和窗口大小、Direct 同步子命令、PRoot、自带安装器与四个适配器的真实初始化。SpeechCallTest 和 SpeechAudioPipeTest 通过。
- 语音使用合成的识别与朗读事件和实际 PCM 管道。未验证真机的系统语音服务、硬件回声消除、扬声器环境插话、蓝牙音频或真实模型。Direct 与 tawcroot 的 DSH 就绪及终端结果只适用于本轮环境，未全量验证其他设备和插件。
- 开发签名 APK 24,178,060 字节，SHA-256 `413e760007bf37938370256d8b54df40a6a21e4d08e32e7a7318bfbad89a7f9f`。核对 ARM64、不可调试、证书、八个 Direct 文件、预加载脚本及 ACP 安装器。用 adb install -r 从 0.1.22 / 27 原渠道覆盖升级到 0.1.23 / 28，包名、证书和首次安装时间一致，启动成功。旧版是干净的隔离安装，未验证真实老工作区。

- APK 单独扫描有两条需复核，与 0.1.22 对比，jBCrypt 许可逐字节相同，DEX 四个格式标记后内容长度均为 0。调试 APK 额外超过扫描归档上限，未用于分发。

## 豆芽 0.1.22 候选验证（2026-12-23）

首轮候选对应 `ba529c83`。之后的授权链接修复单独复测，首轮 APK 的散列不作为发布依据。本次沿用 0.1.21 的 workspacecheck 开发签名，候选版本代码 27。测试与实现边界见[研发历史](DEVELOPMENT-HISTORY.md)和[工作台说明](WORKBENCH.md)。

### 修复登录页隔离后的最终候选

独立审查发现聊天链接可能把官方授权页打开为普通标签。现在聊天入口、普通标签与后续导航会拒绝 DSH 授权及完成地址，只有官方管理入口可以创建隔离的临时登录页。相关断言见 `DshOAuthPolicyTest.chatAndOrdinaryTabsMustNotOpenDshAccountPages` 和 `BrowserTabLifecycleTest.chatCannotCreateOrdinaryOAuthTabs`。

- 完整重跑下列 Gradle 构建、测试和 lint，离线复用已校验的依赖，5 分 48 秒成功。167 份 XML 共 **1569 项**，失败、错误、跳过均为 0。lint 0 错误、128 警告、2 提示。Flutter 15 项通过，安全修复没有更改 Dart 源码。
- 同一 Pixel 7 API 34 ARM64 测试 AVD。独立临时数据盘（emulator-5582）的 WebView 113 无法提供多资料隔离，品牌、Keystore、聊天 3 项通过，浏览器测试在创建控制器时失败。改用该测试 AVD 的只读副本（emulator-5584、WebView 159）和独立调试包，以上 4 项全部通过。新增用例验证授权与完成链接无法新开普通标签，历史不变且没有生成 WebView。未接触实际登录数据。
- 在临时数据盘从已校验的 0.1.21 直接覆盖升级到安全修复后的 0.1.22，安装标识、首次安装时间和稍后设置偏好相同。实际启动豆芽首页和 AOT 聊天页。安装后 `base.apk` 与发布候选逐字节散列相同。托管、终端、团队和双路 ACP 的操作证据来自首轮测试，未在这次隔离修复后重跑。
- ARM64、minSdk 26、targetSdk 34、不可调试。沿用下方的既有开发证书。最终 APK 22,414,733 字节，SHA-256 为 `65c65910b324fc6db3392fd73999a8c110e906916e150ca1972f602cd1c2fe86`。单独扫描 APK 的两处提示与首轮同源，已重新对照上版许可文件和四个格式标记。

### 首轮主机测试

- Flutter 3.50.4 / Dart 3.14.4 的 `bash scripts/verify-flutter.sh` 校验工具链、锁文件、格式与静态分析，15 项测试通过。包含窄屏、平板、草稿回声、权限、终端自动回包、挂断和多选任务。
- JDK 17、SDK 36 与 NDK 27.2.12479018。完整 `testModernDebugUnitTest` 产生 167 份 JUnit XML，1568 项通过，失败、错误和跳过均为 0。覆盖启动方式、环境进程互锁、SSH、托管协议、ACP、语音、会话切换与终端。产品与测试分批更新导致的中间构建失败不计入通过结果。
- 首次完整 Gradle 集成构建成功（5 分 4 秒），包含 debug、AndroidTest、release 和 lint。Android lint 0 错误、128 警告、2 提示。
- Node、Python 的工作流、分发、协议、远端中继与合成工具测试见交接命令表。随附 PRoot 与 talloc 源码、tawcroot 许可及固定下载和校验脚本。重建时首次使用 tawcroot 需要联网获取对应上游归档。第三方 POM 与 License 按原字节保留。
- 在仅限回环网络的独立 HOME 测试真实 DSH 0.2.2-rc.5。内置托管脚本启动服务，第二次复用同一实例，随后停止。独立协议客户端创建空会话与真实 PTY，接收终端快照、调整尺寸、输入测试命令、检查回显和序号并关闭，详见[终端验证](WORKBENCH-TOOLS.md)。

本机在已有开发证书和已配置的 Android、Flutter SDK 下，按下列参数生成候选。第二个安装后缀脚本只调整 debug 与 probe，release 使用原包名。构建时本地复用经过中央仓库校验的 Kotlin 编译器缓存。

```sh
./gradlew --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2200m -Dfile.encoding=UTF-8' \
  -PtestBuildType=debug -PdevelopmentReleaseSigning=true \
  -PtanukiVersionName=0.1.22 -PtanukiVersionCode=27 \
  -I scripts/development-signing.init.gradle -I scripts/native-cache.init.gradle \
  -I scripts/workspace-verification.init.gradle -I scripts/douya-preview.init.gradle \
  :app:assembleModernDebug :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:assembleModernRelease :app:lintModernDebug
```

### 模拟器与未验边界

- Pixel 7 API 34 / ARM64，独立临时数据盘。原 AVD 可用空间不足，未卸载或清除应用。中间调试构建在深色模式下，通过 SSH 向回环测试主机发送合成 ACP 请求。Codex 与 OpenCode 各自协商会话，测试单次和两路并行发送。两条通道均返回分片内容。未安装或登录真实供应商适配器。
- debug 专用包通过 `AppBrandingTest`、`RemoteHostKeystoreTest` 与 `FlutterChatIntegrationTest` 三项仪器测试。最后一项使用合成消息和 Flutter 引擎验证浏览对话、选择 Agent 和终端入口，无在线终端服务。
- 从公开版本下载并核对 0.1.21 APK、证书与更新清单，在独立测试盘安装并选择稍后设置。对空闲安装执行 `adb install -r` 升级到 0.1.22 候选。安装前后 appId、首次安装时间及引导选择相同，页头从 Tanuki 变为豆芽。启动 AOT 对话页，核验新图标与标题。
- 在升级后实际 APK 的「托管 DSH」中手动核对临时主机指纹并连接。测试用 SSH 服务仅监听回环，接收与 APK 内置脚本逐字节匹配的请求，在独立 HOME 启动真实 DSH，连接时复用。通过隧道新建 DSH 空会话和终端，使用手机键盘输入 `echo Douya` 与 `node --version`，分别回显 Douya 与 v26.15.1。确认结束终端，打开团队空列表与语音说明页，最后从手机停止托管实例并切回本地。未访问用户工作目录或模型凭据。
- 本次不验收真机、已有 Ubuntu 和模型数据的迁移、真实账号、模型计费任务、跨网 DSH Remote、系统语音引擎、无障碍实控、Shizuku、ADB 协助及实验性运行方式的设备兼容性。API Key 保存问题仍暂停。旧测试报告只适用于原提交。

### 首轮候选签名与公开内容检查

- 用 aapt、apksigner、ZIP 校验及运行时工具逐字节比较，核对 `com.tanuki.modern.workspacecheck`、显示名豆芽、0.1.22 / 27、minSdk 26、targetSdk 34、仅 arm64-v8a、不可调试，包含 Flutter AOT 和完整运行时。开发证书 SHA-256 为 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`，与公开旧包一致。APK 22,413,369 字节，SHA-256 为 `4f9c0d5b426632a2a32262e018683b922f4eb90d52e79e721d943e2c1c15fa4e`。
- 候选源码 ZIP 经 `check-publication.py --archive` 检查，无发现。对 APK 单独运行同一检查返回两处需复核。与官方 v0.1.21 APK 对比，jBCrypt 第三方许可证的内容逐字节一致，四个 DEX 密钥格式判断字符串均止于开头标记，标记后的内容长度为零，数量和长度与旧版相同。保留原始第三方许可和格式校验，不把自动扫描记为零告警。

## PR107最新main冲突修复（仅rebase，未重验）

- 按用户立即合并要求，将公开ad0916三提交rebase到实际main af416b16f6247dd709b2744095314f334ec5fd94，保留106主题和108引导；冲突仅本文插入/标题，双方验证正文保留，代码补丁未变化。未混入受控帧/cursor取证/questions/HostActions WIP。
- 仅轻量差异、源码字节、交接及公开检查，不重跑Gradle/设备，不用历史Host数字或独立G8 question通过推断新head通过。旧7e和G8冻结预检失败继续如实保留；用户明确要求不等待测试诊断，由parent接收新公开SHA后直接处理合并。

## PR108变基维护（main a35c6ba）

- 按用户要求变基已发布UI草稿，保留main的conversationReady与启动接纳契约，保留两屏界面并迁移两条旧引导控件fixture；共用准备页的自动/手动入口等待连接和网页支持。后续未提交的大批UI实现另行保存，不混入这次历史维护。
- 本机未重跑Gradle/JVM/lint或设备；权威G7为发布独占。仅格式、交接和公开源码/归档检查，CI结论以变基后新SHA查询为准；下面原81项与后端数字分别属于原冻结范围，不能替代变基验证。

## 首启与准备界面草稿（2026-11-12，android_agent-105，Host）

- 起始HEAD与远端main实核 `3c56167b94efeff47a20bd609b389708ba080ce5`，分支 `ao/tanuki-onboarding/journey`。两屏首启与共用准备页，保留组件维护；实际组件/工具/环境与运行健康分别门控，主动启动成功后进入对话，当前操作与历史恢复失败互斥。未修改安装运行后端、MainActivity、主题或聊天实现。
- 最终在 `source scripts/ao-worktree-env.sh` 后，以 `--console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime` 执行 `:app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest :app:lintModernDebug`；过滤为 `com.tanuki.SetupJourneyPresentationTest`、`com.tanuki.Onboarding*`、`com.tanuki.OperationProgress*`、`com.tanuki.TanukiStartupPolicyTest`。BUILD SUCCESSFUL（6m3s），退出0。
- XML独立实核 **8类81项、0 failures/errors/skipped**：OnboardingEnvironment 8、OnboardingFlow 14、OnboardingPrepare 11、OperationProgressLayout 7、OperationProgressPresentation 15、OperationProgress 7、SetupJourneyPresentation 15、TanukiStartupPolicy 4。lint **0 errors / 117 warnings / 2 hints**，新准备与引导文件无告警。首轮7类77项/compile通过仅属阶段结果，最终字节以本轮81项为准。
- 新增5项Android点击用例已编译，**未执行**；没有生成或安装设备验收APK，未执行完整JVM/Android仪器/真实下载启动/权限/模型/真机。API Key保存暂停。独立draft PR先基于当前Snapshot交付，后端typed阶段契约合main后需接入并重新验证，不能用本次Host结果替代后续最终SHA的review/CI/设备QA。详情见[本次交接](handoffs/20261112-1050-onboarding-journey.md)。

## PR #107 rebase到main/a35c6ba（仅冲突解决，未重验产品）

- 按用户要求将完整7e3d的原三提交重放到main `a35c6ba9dbe570dc61fee0d61509bf394d26a2c1`。冲突仅本文文首插入，main安装启动验证与107各阶段记录均保留；代码补丁与原PR一致，MainActivity保留新main接线并使用onPromptAccepted。新head不继承旧review/84项Host结果，未启动Gradle或设备。
- 原7e3d由100独立执行DshChatMotionPresentationTest五例4过1失败，单例复跑仍第120行失败；submitting后续断言未达，ADB0不是通过。独立受控帧测试候选、questions生产协议和HostActions均未带入本rebase，故设备阻断继续有效。后续集成候选并刷新基线后需正常native双包、新SHA审查及适用设备复验，不因Git冲突消除就放行。

## 安装与启动后端（android_agent-102，Host候选）

- 原head5292657独立Sol review changes_requested（行内4545424021/25/32），新增原子启动接纳/服务请求代次、旧引导READY/DONE可达入口及会话等待、运行中只读HTTP检查三项静态修复。RuntimeStartAdmissionTest3、RuntimeHealthCheckTest4与下列UserStopStateTest21共新增28项JVM源码；OnboardingStartEntryTest2条真实旧页控件fixture只用合成回调、不启动真实DSH，已编译但未设备执行。已获37/106新明确时段执行job bash-e2e759fc343e4db1（max-workers1）；产品/仪器/JVM源码compile完成，实际14 XML/140项、0fail/error/skip，含新增28项；最终exit0/4m54s、lint实际XML117 Warning/2 Hint且0Error/Fatal，slot正式释放106。2条Compose仅编译未设备运行；随后仅接入101稳定b4bb9e2的pool/test两源码，本分支整合增量已按权威generation1完成，job bash-3d6741cf4c174d12 exit0/3m56s，产品/仪器源码compile、2 XML/11项（pool4+policy7）0fail/error/skip、lint117 Warning/2 Hint且0Error/Fatal，已正式释放；140与11分别覆盖各自冻结范围。旧review/96/lint/CI不能覆盖这些修复；没有把源码存在当设备通过。

- PR109后续stop收尾：37明确授权基于head5292657继续修确认用户stop成功后的runtime旧错误残留，新增UserStopStateTest21项，直接验证快照→FailureCatalog/OperationProgress/按钮分发，包含新事件/新代次、停止失败、取消、中断及非runtime保留。已随本批14套140/0执行通过；产品/仪器源码compile与lint通过，设备fixture未执行。当前已最小整合101稳定b4bb9e290a38b1fec9b2eb0257bb78dd767ae8e3的两源码，首批17 Kotlin源指纹仍匹配，已补产品/仪器源码compile、pool/下载策略两套实际11项及lint通过；首批140与本次11分开记录，未冒充完整套件或设备验证。下列旧96项属于原head，不冒充本批结果。

- 线程池上游收条：101稳定b4bb9e2（parent82f2cb6），pool blob690e3d7a365ccaa5d9e8050abc5ef05b6bb0de03、test blobfd3633e8565daeca23b9b5aff2a5bfc14c2b459b与本分支整合结果逐一匹配。101任务bash-650928645b734c22 exit0/2m56s、单类真实XML4/0fail/error/skip（32轮同步完成仍算一个场景），仅代表上游scope；未替代102整合增量。受控旧窗口active9/target8多领名额能落到7，旧测试20次3失败9/9/10；单次新回归配旧生产负对照JUnit1/1失败、retired expected8/actual9。原PR110 CI1419/1缺expected/actual，未把本机诊断值冒充CI值；修复并原子化计数，下载/挂起/策略回调保持锁外，未改传输重试或信任规则。
- 基线：远端main与初始HEAD均为 `3c56167b94efeff47a20bd609b389708ba080ce5`；分支 `ao/tanuki-startup/install-startup`。本轮不操作设备、不读取凭据或修改API Key保存，不生成发布包。
- Host脚本：`node scripts/test-dsh-path-cache.mjs` 10场景通过；`python3 scripts/test-dsh-lock.py` 通过，模拟Linux ARM64/glibc的Node24.22.2/26.13.0/22.23.4各560归档、锁未变，686项官方HTTPS/SHA-512及3负向场景通过；不下载、不代表Android性能。
- 首轮定向：`compileModernDebugKotlin`、`compileModernDebugAndroidTestKotlin`与7类定向JVM，79项/2失败；失败均为新增StartupProgressTest要求跨协程异常引用相同。异常类型、消息与原始cause保留，协程栈恢复会复制对象；已改断言为类型/消息及原cause链验证，未改产品语义。
- 第二轮完整：同一worktree串行执行 `./gradlew --console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest :app:lintModernDebug`。产品/仪器源码编译通过；JUnit XML实核148套件、1428 tests、1 failure、0 errors、0 skipped，任务退出1（3m53s）。唯一失败是未改动的 `DshComposerControllerTest.onSentReceivesSessionId`：测试等notice“已发送”后立即断言另一个回调变量，实际null；证据已交聊天owner104确认，不将完整套件记通过。lint因测试失败未执行。
- 最终增量：获37/106独占时段，在冻结代码上重做产品/AndroidTest Kotlin compile、10类定向JVM及lint，退出0（4m26s）。JUnit XML为10套件、96 tests、0 failures、0 errors、0 skipped；包括StartupProgress 8、RuntimeDiagnostics 6、RuntimeInitialization 4、RequiredToolsStatus 2、LocalPreparation 11，共31项新增回归，以及官方锁/来源/截止期/失败策略。MainActivity完整准备/完成/实际主题接线、最后旧代次回调防护与沿用选定非默认DSH已纳入本轮编译。lint XML为117 Warning/2 Hint，无Error/Fatal。前一条增量命令把--tests置于lint后，配置阶段10秒退出1，未执行产品任务；已修参数顺序，不能把该次配置失败算通过或产品失败。未重复完整JVM，上一轮onSent失败仍由104根因修复与集成复验。
- 续修整合后公开预检：job bash-e71a0a75962b4daa已收exit0，869公共文件/862旧index/0 findings，源码候选869文件，diff/普通handoff通过；记录结果后刷新实际暂存与归档最终门禁，不沿用旧ZIP。核对原17 Kotlin指纹保持、两pool blob匹配，当前修改严格限定23路径。源码ZIP只作内部检查候选，不是发布版本或用户附件；完整新SHA以PR与本会话最终报告为准。
- 首批原head公开检查：`python3 scripts/package-source.py` 与 `python3 scripts/check-publication.py --git --archive artifacts/sources/Tanuki-0.1.7-source.zip` 检查候选862公开文件、0 findings；普通PR交接与diff检查通过。按脚本默认名生成的ZIP仅为内部检查候选，不是发布版本或交付附件；文档定稿后刷新并核对外部SHA。唯一交接：[安装启动](handoffs/20261111-1601-install-startup.md)。
- 未执行：Android仪器、真实安装/启动/停止竞态、设备冷/热启动耗时、真实模型与账号。历史QA-03首次180秒后重试成功的现场原因仍未证明；本轮不以Host结果宣称已修该现场问题。

## 2026-11-12 导航大字号可读性追加（G10冻结预检通过，后续独立小PR）

- PR106配色已由parent合入main `20b0cd1a85f40a39121c82a8a5821d028bd47bba`，其合入头为45baa，未包含本节导航WIP；不再向已合分支推送。随后main到 `af416b16f6247dd709b2744095314f334ec5fd94`（#108引导页），含真实app变化。仅虚拟叠加两导航源码后，构建输入由G10的721变为724（新增SetupJourney、SetupJourneyPresentation及其测试，另8项变化）；没有checkout、冻结或构建该组合。因此G10不是af416或后续导航小PR的完整输入证明。37最新确认17/18已公开，接受G10准确组件范围的两pixel/手工结果，明确已测导航现在直接开小PR，纯整合不再另加freeze/native/设备。后续保留这些准确测试范围，交当前SHA独立审查与CI，不宣称新main全树设备通过，不阻挡已合功能发布。

- 用户直接要求PR106冲突rebase：已发布配色提交重放到main `a35c6ba9dbe570dc61fee0d61509bf394d26a2c1`，形成 `45baa941d42c15a07612d07de837a5178ebea8ac`；导航修复与像素测试单独恢复到工作区，仍未提交。两份代码保持下述G2 blob，但main新增后端构建输入，旧G6的完整705输入集合不再等于当前树，不能复用其APK或结果宣称当前整合通过。以下保留旧冻结范围真实证据；随后已按G10新授权完成实际整合验证/候选，不重复旧generation。

- **G10实际整合**：精确45baa/a35加四路径，871公开源/721构建输入；manifest SHA-256 `faeae0318f134ed59f738bae866ac4b71ded6169cdb7db8d6ed81f482b94d0fc`、ready-plan `fa7a0e378a3d32f5980672109cb6fa35ec65cd6d8bb220aef7c142af9c30f136`，输入身份 `12b1effe1fd786d1c659f5317148b9f01e7eff061fb1b560f78de19aabc10179`。启动前actual-source及external工具/依赖逐项匹配，单次执行 `./gradlew --no-daemon --console=plain --max-workers=1 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -I <既有opaque签名引用> :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest --tests com.tanuki.ui.design.TanukiDesignTokensTest --tests com.tanuki.ui.design.TanukiPlatformThemeTest --tests com.tanuki.TanukiPageVisualsTest --tests com.tanuki.TanukiContrastTest :app:lintModernDebug :app:assembleModernDebug :app:assembleModernDebugAndroidTest`。正式退出0，**Gradle7m05s／wall449.519s／86任务全部执行**，含正常native；产品/仪器源码编译通过。真实4 XML **46项、0失败/错误/跳过**（25/5/12/4），lint **0 Error/Fatal、117 Warning、2 Hint**。无准备重试、不复制旧JNI/APK、不操作设备；构建后721输入集合/字节/mode复核不变。
- **G10固定双包**：`Tanuki-0.1.14-code19-nav-input-faeae031-qa.apk` **18,047,039B**，SHA-256 `299b04fce9f76814104f1da034d7440e38109dd7aeabbc633f28a2aee3c786bb`；`Tanuki-0.1.14-code19-nav-input-faeae031-androidTest.apk` **1,820,552B**，SHA-256 `b3d789d66f15a4bece08b23c2af01cb8de446c02a3e8dd0a151b494974ac4abc`。实际产品com.tanuki.modern.workspacecheck/0.1.14-code19/debug/ARM64/min26-target34；测试包com.tanuki.modern.workspacecheck.test、AndroidJUnitRunner、target同产品。两包证书SHA-256均 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`；CRC/alignment、两pixel方法DEX及三核心ELF=实际G10生成JNI逐字节实核。只读收据identity SHA-256 `9073a0e168b745850c2e31f7af0e8d35d50fa4452a1ab962ceb40a7b04878eef` 绑定实际命令/JDKSDK/cache/外部匹配/1705模块缓存全集/native结果和输出。生成BuildConfig无应用GitSHA字段；源码及签名流程不读秘密，缓存全集不冒称每项被消费。已正式释放heavy，100重新实际执行新base两pixel **OK（2 tests、JUnit7.57s、exit0）**；200%暗色工作台/浏览器完整、持按稳定、drag CANCEL/commit和中央点击恢复/拖动不误切、1.0浅色稳定基线均符合本轮范围。归档 `navigation-g10-faeae031-precheck`：报告SHA-256 `361df7b57ec0b36cab80504ebb1938f994f94d6a2b44df6c536e1bcd9c328c5a`，机器记录 `2def5c7ecd497e83d9727f3170521908ff2afa2d3437b4838c619f25c02112fc`，原始两项仪器输出 `01f259114571c2a1793f5fc7064a79a96e127e012a057cf6352c883fda969b23`；已核identity9073及13原图逐SHA并读取按压/稳定浅色浏览器图。切浅色首图短黑帧，下一张名含browser但实际首页，均原样保留并不当作浏览器通过；后续settled图片证实实际浏览器/首页基线，不宣称切换全程无黑帧。安装前后均code19，但实际产品SHA由G8的5f8c变为G10的299b04f，不能凭版本混用；恢复font1/light/unroot且无apt/dpkg/node/proot、已emu kill，未启动DSH/模型。此为identity9073/faeae/12b1冻结预检，机器记录releaseGateEligible/publicHeadReceipt=false，不沿G6、不冒称纯45baa或新公开head通过。

- 100对固定f44完整QA包的实际2.0字号/深色截图显示：选中工作台文字左/下裁切并偏移，未选中浏览器换行完整；图SHA-256为 `3600f1fd898e22a358facb8ee9f79097be1b453542719ff627fb687d42ecceb7`。原图不公开。旧CI/审查不等于此视觉门槛通过。
- 静态定位：旧采样Row含真实标签和图标，上方镜片重采样其前景。候选改为背板单独录制、镜片只处理背板、真实前景最后绘制；文字完整居中换行，不改变sp或隐藏标签。槽位/RTL/中央排除/拖动取消提交区段与f44逐字一致，保留105的有效主题消费两行，色板不变。
- 新增 `GlassNavigationReadabilityTest` 两项API33+合成Android回归，覆盖2.0字号/320dp/深色的LTR与RTL，以未选中墨色位置对比选中和按压字形，并检查布局无溢出、单一选中和中央按钮不误触。测试API已核对且G2实际源码compile通过；100随后回执G6冻结候选两selector **OK（2 tests，JUnit5.083s）**。实际200%暗色工作台/浏览器两行完整、按压字形稳定；拖动CANCEL保留工作台、UP提交浏览器；中央点击切换并恢复、中央拖动不误切；1.0浅色最小基线正常。此为G6 identity77b37/c4a9/829输入的组件及交互预检，不覆盖45baa整合树或纯f44，不出公开head passed receipt。100确认同签-r安装时floor19、无DSH启动/真实模型，font1/light/unroot、无apt/dpkg/node/proot并emu kill；归档目录为 `navigation-g6-c4a9d6ae-precheck`：报告 `precheck-report.md` SHA-256 `85e19c93bd9df3f20c1c5eeeaaf06e8763bd24ef2b72380d22d7bf2d2120c25e`，机器记录 `precheck-evidence.json` SHA-256 `f4a8834df68bec375debe4398fbd6be6d50aefd4d0e1c40287e3c76f44e82440`，原始两项仪器输出SHA-256 `115f24fafa1c5eac2e10ea4206e226ba8d9572803038a32d9d7c25104951a6b3`。已读取原输出及两按压图、核12原图清单逐SHA；取消图为回弹中间帧，不当最终背板位置。原图保留私有、不入源码包；无新增设备操作或重跑。
- 本次G2独占Host：`./gradlew --console=plain --max-workers=1 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest --tests com.tanuki.ui.design.TanukiDesignTokensTest --tests com.tanuki.ui.design.TanukiPlatformThemeTest --tests com.tanuki.TanukiPageVisualsTest --tests com.tanuki.TanukiContrastTest :app:lintModernDebug`。正式退出0，BUILD SUCCESSFUL 3m25s，47任务/12执行/35增量；产品及新AndroidTest源码compile通过，JUnit XML **46项/4类/0 failures/errors/skipped**（25/5/12/4），lint XML **0 errors/117 warnings/2 hints**，两改动源码0告警。验证源码blob为Glass `58e737e406e31ad839a02085b8630f14d6c36018`、像素测试 `3500075b6d0c8e17270797671dc09aaefa00cd06`；结束即向37/106释放，不重复generation，不称OS锁。
- G6正常native双包已完成：完整manifest冻结f44加四路径，854公开源文件、705保守APK构建输入，输入manifest SHA-256 `c4a9d6aea226733b279bb7826a2903685f5b19d61e617c233f5dc570b6285479`，构建输入身份 `829558cf83b9484485818504a55e4254bcb71c5031424ca6d7d4e7dcfb3258f5`。实际外部来源/工具链/依赖清单构建前逐项匹配；新代次owner/任务核对后执行 `./gradlew --no-daemon --console=plain --max-workers=1 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -I <既有opaque签名引用> :app:assembleModernDebug :app:assembleModernDebugAndroidTest`，不带native跳过、不复制旧JNI/APK。正式退出0，Gradle **3m08s、72任务全部执行**，含正常buildNativeRuntime；wall211.106s。未重跑G2 JVM/lint，未操作设备或推送。
- 新固定产品 `Tanuki-0.1.14-code19-nav-input-c4a9d6ae-qa.apk` 为 **18,011,783B**、SHA-256 `426fbb1377ff5c5e65882f152503219826e4efd03bfd3fd6fb9008d73633a409`；测试包 `Tanuki-0.1.14-code19-nav-input-c4a9d6ae-androidTest.apk` 为 **1,810,724B**、SHA-256 `82a0975f185cc79ea5005e44bc91f03f3f3e8ab672aa3fdb0152a0d91fad8761`。实际产品com.tanuki.modern.workspacecheck/0.1.14-code19/debug/ARM64/min26/target34；测试包com.tanuki.modern.workspacecheck.test、AndroidJUnitRunner、target同产品，两包完整证书SHA-256均 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。CRC/alignment、三核心ELF64 AArch64逐字节等于实际G6输出及新两像素selector在DEX中均已核验。只读固定双包及收据身份SHA-256 `77b37b2971cbdede2f47548690e09c42164b4376e2f7ddefb7532ed24eddb160` 已交37/106，106独立核过固定双包，100已完成下述G6限定预检；实际新base候选仍待新验证代次。
- G6后705输入仍匹配，生成product/test BuildConfig字段无应用GitSHA，实际命令没有版本/SHA注入；固定上游PRoot版本另记。旧f44包字节不变，不继承旧批准。G6独立预检已过，仅绑定旧冻结工作树；恢复到45baa新base的导航仍未提交，须实际整合输入新验证/候选，再文档/公开检查后一次功能commit/push及当前SHA独立Sol review/最小设备复验。复用同APK必须证明完整构建输入集合/字节/mode与最终提交一致并绑定实际环境/依赖/native输出，不把旧报告换标签；pool修复独立交102，不混本批。

## 全局靛蓝主题（2026-11-12，android_agent-101，Host）

- 起始远端main与HEAD实核为 `3c56167b94efeff47a20bd609b389708ba080ce5`，独立分支 `ao/blue-theme/indigo`。白灰、正文和成功/警告/危险角色保持基线，仅替换每主题10个蓝色角色；同步系统颜色资源、按钮按下态、导航焦点和反色链接。
- 在独立worktree以 `source scripts/ao-worktree-env.sh` 准备JDK17/SDK36，串行执行 `./gradlew --console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest --tests 'com.tanuki.ui.design.TanukiDesignTokensTest' --tests 'com.tanuki.ui.design.TanukiPlatformThemeTest' --tests 'com.tanuki.TanukiPageVisualsTest' --tests 'com.tanuki.TanukiContrastTest' --tests 'com.tanuki.DshMarkdownTest' :app:lintModernDebug`。
- 产品/Android测试/JVM源码compile通过；JUnit XML实核 **62项/5类，0 failures/errors/skipped**（25/5/12/4/16）。浅深共110项用途审计通过，正文配对最低4.52:1，非文字配对最低3.82:1；白字主按钮6.00:1，按下态7.61:1。实际Material配对、资源一致性及按下/停用态均有回归。另在Host以线性sRGB矩阵近似模拟protan/deutan/tritan三类色觉条件，已查表面上的链接最低4.56:1、强调最低3.31:1；状态组件保留文字标签/朗读名称。
- 完整命令 BUILD SUCCESSFUL（19m20s），退出0，47个任务实际执行；lint XML实核 **0 errors / 117 warnings / 2 hints**，本轮改动文件无lint告警。源码复扫无旧天蓝主题色值；DOCX/XLSX格式颜色不改。公开候选扫描0 findings；单一交接见[本轮记录](handoffs/20261112-0015-indigo-theme.md)。
- 未执行完整本地JVM、Android仪器、设备安装/像素验收、TalkBack/个体色觉设备验收或真实运行链路；不生成设备/发布APK，不将跳过原生构建的Host结果当Android运行通过。后续独立QA须绑定最终SHA，对照深浅按钮/链接/选中/焦点/进度和系统首帧。API Key/真实模型/真机暂停项保留；不合并、tag或发布。

## PR #107 follow逻辑流终止追修（android_agent-104，Host复验通过）

- 新行内P2指出641d518仍将外层Job存活当作follow健康；生产mux收到逻辑end/error时原先继续读socket，已有整个Flow结束/抛错回归未覆盖。
- 修复：任一必需follow/events逻辑流end/error退出收集并释放Peer；连接终止Failure显式标terminal，控制器立即使follow失效，收尾窗口不依赖Job是否active；普通Agent业务错误保持健康follow。
- 新增两组生产DshNativeClient回归：本地HTTP合成connect/prompt、受控mux保持入站开放，仅注入follow end/error；随后accepted恢复新follow，并验证历史、工具、流式、正文和running/idle。会话列表/历史读取为合成替身，不是官方Host或真实socket端到端。另补控制器普通/terminal错误与仍开放Flow的区别。
- 按37明确接续授权，以1 worker串行完成产品/AndroidTest/JVM测试源码compile、三类定向JVM及lint；最终 **BUILD SUCCESSFUL，4m09s，退出0**。XML独立实核 **84 tests / 3 XML / 0 failures / 0 errors / 0 skipped**（NativeLive12、NativeController39、Composer33），lint **0 errors / 117 warnings / 2 hints**。最终job已收集且立即释放106，无全套重跑；下节71项仍仅为641d518历史结果。问答WIP隔离，未跑Android仪器或真实DSH/模型/设备端到端。

## PR #107 前次审查修复（641d518，android_agent-104，Host复验通过）

- 独立review绑定 `dfd0ea85fed47f50fa85c6aa4925c36db62543b6`，正文要求修改断流后accepted不恢复follow；旧SHA四条CI成功不抵消必改。问答WIP已完整隔离，未混入修复分支。
- 修复：仅旧live Job失活时恢复连接，复用健康/在途follow，保留历史/工具/流式前缀，旧连接收尾受独立尝试序号约束。新增正常/异常断流两组回归，覆盖连续accepted、后续消息/工具/流式/running/idle、历史晚页和跨会话迟到回执。`onSentReceivesSessionId` 以CompletableDeferred同步真实回调，不再从先发布的notice推断回调已执行。
- 按106稳定提交 `b2b30c4060f825ee6bc0795b6c03f68fc93103ec` 单文件引入 `TanukiSystemBars.kt` 并在独立管理Activity的TanukiTheme首行调用；helper来源验证不冒充本分支集成验证，最终手动主题设备效果未验。
- 按编排接续授权，以 `--max-workers=1` 串行运行产品/AndroidTest/JVM测试源码compile、仅NativeController/ComposerController两类JVM及lint。最终退出0、BUILD SUCCESSFUL（4m48s）；XML独立实核 **71 tests / 2 XML / 0 failures / 0 errors / 0 skipped**（38+33），lint **0 errors / 117 warnings / 2 hints**。完成收集后立即释放时段给106；未重跑全套。完整命令在唯一交接。下列140项是旧head历史结果，不计作本次修复验证。未执行设备、真实DSH/模型或问答端到端。

## 原生聊天第一阶段（2026-11-12，android_agent-104，Host）

- 基线：远端 main 与起始 HEAD 实核 `3c56167b94efeff47a20bd609b389708ba080ce5`，独立分支 `ao/tanuki-chat/chat-flow`。实现忙碌时排队/插话与独立停止、主动发送恢复跟随、accepted 原位补读而非清空历史重建 follow。
- 产品、Android 测试及 JVM 测试源码 compile 通过。最终七类 JVM XML 独立核验 **140 tests / 7 XML / 0 failures / 0 errors / 0 skipped**：ComposerController 33、ChatRender 24、ChatFollowState 5、NativeComposerBinding 8、NativeController 36、NativePaging 16、ChatWindow 18。最终命令退出 0，BUILD SUCCESSFUL（5m38s）；lint XML 独立核验 **0 errors / 117 warnings / 2 hints**，与基线数量一致。
- 中间失败如实保留：首轮在产品编译后继续添加 onPromptAccepted，测试读到新源码而依赖旧编译产物，测试源码编译失败；固定源码离线复跑因四个 lint runtime 依赖未缓存失败；联网复跑 140 项仅 watchdog 等待旧“已发送”文案超时，实际忙碌发送应为队列受理提示，只同步该断言后最终 140 项全过。各次失败不计通过。
- 最终命令及环境详见[本轮唯一交接](handoffs/20261112-0003-native-chat-flow.md)。仅 Host 验证，使用 `-x buildNativeRuntime`，未生成可安装验收包；未执行 Android 仪器、设备/键盘/触屏/大字号、真实 DSH/模型/审批/提问端到端或真机。官方提问契约已查证但本阶段未接线；API Key 保存暂停，不读凭据，不合并、发布或触发审查。

## 0.1.14 / code19 最终 REBUILD（16c07591b）

- 收到新的RBEBUILD后，实际fetch最终main `16c07591b7ba170a77fdc0720b201a77e5477db3`，在原发布分支上git merge --no-commit origin/main；唯一冲突为OperationProgressLayoutTest，完整保留main的加强版本，并按字节确认一致。旧0910cc1候选由本轮替代，PR #105继续更新；默认版本0.1.14/code19。
- 本轮完整命令：source scripts/ao-worktree-env.sh后，`./gradlew --console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug`，无过滤，BUILD SUCCESSFUL（59s）、退出0。完整 JVM **1408 tests / 144 XML / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 117 warnings / 2 hints**。 JUnit/lint XML独立汇总，布局类新增全局失败详情验证后为7项；不继承前轮1407项。
- 核对真实绝对路径属于当前worktree后删除旧artifacts/releases/0.1.14；最后加载环境后，按固定PRoot提交恢复CLAUDE.md到AGENTS.md链接。通过worktree私有Gradle缓存内的init，仅在developmentReleaseSigning=true时引用仓库外既有开发证书，密码经环境提供，未复制密钥至源码或附件。
- 按原普通入口执行 `python3 scripts/prepare-app-release.py --version 0.1.14 --version-code 19 --channel workspacecheck`，BUILD SUCCESSFUL（15s，52个任务UP-TO-DATE，package任务实际执行），六附件一次封装完成；不是复用旧APK封装。应用产品代码未变，原生输入未变所以native任务增量复用，不冒称重新编译全部native。
- 独立aapt2/apksigner/ZIP与更新JSON核验：com.tanuki.modern.workspacecheck、0.1.14/code19、minSdk26/target34、仅ARM64、non-debuggable、必需原生库齐全。APK **13,073,258 字节**，SHA-256 `57c2038c22f206f62a2a3b8424bc435e2bb1c515de397620a024f95cf9b89fff`；证书 SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。 RELEASE-SHA256SUMS、native-source-SHA256SUMS和SOURCE-SHA256SUMS通过shasum -a 256 -c；文档收尾后刷新源码ZIP及外部散列，保持本轮已核APK字节。
- 前轮发布交接及#104交接共2份，在完整正文规范化比对归入DEVELOPMENT-HISTORY后删除，修复引用；当前保留7文件。#104独有的61项定向/1408项全套、离线缺依赖失败、未跑lint/设备等原事实全部保留。前轮失败与签名修正不改记为本轮发生。
- 未执行：Android仪器、设备安装/升级、实际sheet挂载/退出帧、真实DSH/模型/提问/审批/远程/SAF或真机。VQ-01/C批P2及历史QA新包复验继续保留；API Key、真实模型/账号、真机暂停。不合并/tag/创建或上传Release。

## 0.1.14 / code19 前轮候选（efc1d9ae，历史）

- 最终集成基线：`efc1d9ae4e5d62e6492807d965697a1b863a7511`，分支 `ao/release/0.1.14`。收到REBUILD后实际fetch并通过autostash合入最终main、无冲突恢复准备改动；版本仍0.1.14/code19，包含#98/#103。
- 命令：source scripts/ao-worktree-env.sh 后运行 `./gradlew --console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug`，无测试过滤。
- 最终退出0，BUILD SUCCESSFUL（2m17s）：完整 JVM **1407 tests / 144 XML / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 117 warnings / 2 hints**。 JUnit与lint XML已独立解析核对，不沿用准备阶段1393项结果。
- 中间失败保留：最终main首轮全套退出1（2m08s），1407项仅OperationProgressLayoutTest第84行失败。该断言要求旧`if (sheet && runtimeOverlay == null)`，C批已改为常驻TransferSheet的`visible = sheet && runtimeOverlay == null`；人工核对生产入口、关闭副作用、退出缓存及交互禁用保留，只同步该条正则断言，其余断言不变。定向6项通过（30s）后最终全套通过；产品代码未改。准备阶段两轮时序失败保留在下节。
- 构建：`python3 scripts/prepare-app-release.py --version 0.1.14 --version-code 19 --channel workspacecheck` 普通入口release构建成功（2m56s，含native），身份/签名通过；其后原生源码封装因CLAUDE.md链接缺失退出64，未记六附件完成。原因是ao-worktree-env每次加载会清理缓存内已有符号链接；在最后一次加载环境后，按固定提交核对120000模式及AGENTS.md目标并恢复。随后用同一脚本`--verified-apk`和完整实际`--verified-apk-sha256`恢复封装，APK不重编/不重签，最终六附件完成。旧目录在核对真实绝对路径后确认不存在；未改第三方源码或绕过校验。
- 签名修正：独立核验发现worktree自动生成的debug证书为1141466e前缀，不符合要求，该中间包不交付。核对既有开发证书公有指纹为371dc301后，用apksigner以既有debug签名重新签发同一已构建载荷，v2/v3验证通过；随后以修正APK和完整SHA恢复封装，更新清单和全部附件。后续重建必须显式沿用既有开发证书，不能信任新worktree默认keystore。
- 独立实核：aapt2 dump badging与apksigner verify确认包名`com.tanuki.modern.workspacecheck`、0.1.14/code19、minSdk26/target34、non-debuggable、仅ARM64。APK **13,093,605 字节**，SHA-256 `87bc0f8b9701eda85afdc384fdafd4953bce8ce334ee1b1fd1d40e42939c1f8f`；证书 SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。 必需原生库libproot/libproot-loader/libsupervisor均存在。
- 六附件位于`artifacts/releases/0.1.14/`；RELEASE-SHA256SUMS、native-source-SHA256SUMS及SOURCE-SHA256SUMS通过shasum -a 256 -c，清单自身SHA另在最终回执列出。文档收尾后重打并更新源码ZIP及外部清单；APK保持已实核字节，源码ZIP自身SHA不写入包内文档形成循环。
- 交接清理：此前75份记录先迁入6份专题，70份正文已与原Git证据规范化比对；两份设备QA、C批/P2两份独有设备待验记录、本次、模板和印章共7文件。C批旧动效引用已修复；不因已合并就宣称设备复验通过。
- 未测试：设备安装/覆盖升级、Android仪器执行、真实DSH/模型/审批/提问/远程/SAF链路、低API/真机/弱网/视觉帧率。视觉P2代码已合并但新包设备复验未执行，VQ-01真实提问入口及C批记录中的遗留P2保留。API Key、真实模型/账号与真机继续暂停。不合并/tag/创建或上传Release。

## 0.1.14 / code19 准备阶段历史（3ba8ef1f）

- 准备基线：`3ba8ef1fc2ee4aa45347b50677b0c395aa6a88b6`，分支 `ao/release/0.1.14`；只更新版本默认值与文档，C 批/视觉 P2 在独立分支集成，最终包待明确 `rebuild`。
- 首轮命令：`source scripts/ao-worktree-env.sh` 后运行 `./gradlew --console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug`。
- 最终相同无过滤全套命令退出0，BUILD SUCCESSFUL（24s，增量编译，JVM任务实际执行）：**1393 tests / 142 XML / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 116 warnings / 2 hints**。lint报告在单类复跑时生成，最终任务UP-TO-DATE，绑定同一产品/测试字节；独立解析JUnit/lint XML确认。本轮未改产品或测试逻辑。
- 中间失败保留：首轮退出1（4m40s），1393项中1 failure：`DshNativeComposerBindingTest.acceptedSendThenDirectOfficialIdleClearsOptimisticRunning` 第88行等待清除乐观running超时5000ms；随后该类8项全过并完成lint（1m01s）。第二轮全套退出1（24s），1393项中仅 `NpmAdaptiveWorkerPoolTest.downshiftRetiresExcessWorkersAfterCurrentTaskAndKeepsQueueDraining` 失败，应退休8个worker、实际9个，聊天绑定类已通过。NPM类单独复跑通过（8s）后最终全套通过。两个失败轮次均不计通过；复跑通过不等于已证明不存在时序问题。
- 本版 APK、六附件和实际包名/证书/字节/SHA 核验尚未生成/执行；设备、仪器、升级覆盖、真实 DSH/sshd/中继/弱网均未测试。历史设备 QA 分别绑定自己的基线与 APK，不能继承为本版已测。
- 交接清理：75 份中间记录已先迁移到 [研发历史事实](DEVELOPMENT-HISTORY.md)（70 份，保留基线/验证/失败/关键决策/待验项）及五份专题 [界面规格](NATIVE-UI-BEHAVIOR-SPEC.md)、[UX 审计](UX-AUDIT.md)、[第一波计划](UX-WAVE1-PLAN.md)、[动效审计](MOTION-AUDIT.md)、[文案审计](COPY-AUDIT.md)。交接目录保留本次、两份独立设备 QA、模板与印章，共 5 个文件；截图证据目录不删除。
- 尚未闭环：QA-04/07/09/10/12 修复后的设备复验、视觉 QA 的 1P1/4P2、C 批浮层、首次安装/权限/SAF/远程/审批等真实链路，详见当前交接与保留 QA。API Key、真实模型/账号、真机仍暂停。

Tanuki 验证目标：`com.tanuki.modern.workspacecheck`，命名空间 `com.tanuki`，ARM64、minSdk26/targetSdk34。debug/release 构建与证书、宿主与设备执行必须分别记录；源码中存在测试不等于已运行。

## 动效 D 批列表变化（2026-11-11，android_agent-92，Host）

- 起始远端 main / HEAD 实核 `37358849742b2ad3e2b24bc539395ec20801f413`，分支 `ao/motion/batch-d`。会话按 id、文件列表/网格按 path 接入 S-list；排序/增删/归档保持数据集身份，搜索/筛选/目录与主机切换重建行动画宿主并保留外部滚动状态。聊天仅新提交行 alpha，历史 placement 永远为 null，锚定与滚动逻辑未改。
- 第一轮实际执行 `source scripts/ao-worktree-env.sh` 后，以 `--console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime --offline` 运行 `:app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest`；七个 `--tests` 为 `com.tanuki.ui.TanukiListMotionTest`、`com.tanuki.ui.DshMessageMotionTest`、`com.tanuki.ui.design.TanukiMotionSpecsTest`、`com.tanuki.FileListPresentationTest`、`com.tanuki.DshChatWindowTest`、`com.tanuki.DshChatFollowStateTest`、`com.tanuki.DshChatRenderTest`。**BUILD SUCCESSFUL（4m1s）/ 退出 0**；XML 实核 **7 类71项（5/7/5/8/18/5/23），0 failures / 0 errors / 0 skipped**。
- 新增13项覆盖实际文件排序、会话置顶与归档、240ms placement/160ms fade 时间采样、搜索异步提交及清空、目录/来源/隐藏筛选身份、首屏/加载/分页头插/窗口释放、工具组成员更新、占位/流式落盘替换，以及 reduced 全 null。补强一项验证正式消息先到、占位信号后清除时，不会反复补记抑制而漏掉后续新消息入场。宿主时间采样不代表 Android 实际帧行为。
- 最终用相同配置、前三个任务与七类过滤，再追加 `--tests 'com.tanuki.DshNativePagingTest' :app:lintModernDebug` 完整重跑：**BUILD SUCCESSFUL（7m35s）/ 退出0**，产品/AndroidTest/JVM源码 compile 通过；XML实核 **8类88项（5/8/5/8/18/5/23/16），0 failures / 0 errors / 0 skipped**。lint **0 errors / 105 warnings / 2 hints**，公共策略与新增测试无告警。此前独立 lint 一轮亦成功（5m2s），不以首轮71项替代最终88项。
- 编排者已批准并完成工具组的单点扩展：DshToolGroupCard 只增加默认 Modifier 参数并传给原根 Surface，历史/实时段复用同一新增行 alpha 策略，不改结构/展开/内容。初版接线后同套88项通过（5m55s），lint新增1条ModifierParameter警告；将Modifier移至第一个可选参数并同步调用点后，以上文完整八类命令最终重跑 **BUILD SUCCESSFUL（3m34s）/退出0**，产品/AndroidTest/JVM源码compile通过，**8类88项、0失败/错误/跳过**，lint **0 errors/105 warnings/2 hints**，新增警告消失。前述71项和7m35s结果只作为阶段证据。本地未执行完整 JVM、Android 仪器、设备安装/操作、实际 Compose 列表挂载/快速打断或帧率；未生成设备/发布 APK，跳过原生运行时的 Host 编译不作为可安装验收包。API Key/真实模型/真机暂停项保留。完整范围和后续见 [D 批交接](DEVELOPMENT-HISTORY.md#20261111-2043-motion-batch-d)。

- PR #100 CI跟进：首轮head `e2b6417` 的两个Host checks成功；pull_request Android合并候选编译失败，WorkspaceFilesPage重复import TanukiDesign。最新main=`fde9e396c6e2d43bf8f63d03d982c850e9369562` 在文件顶部新增了同一import，与本批另一位置的新增被同时保留。本批移除自己的import、单次工厂访问改限定名；以373基线/fde9/main与修正本分支三方文本合并预检通过，结果恰好1条import。首轮push事件Android build/JVM/lint亦成功，失败仅在pull_request合并候选。修复后同套完整命令 **BUILD SUCCESSFUL（2m47s）/退出0**：产品/测试源码compile、**8类88项（0失败/错误/跳过）**，lint **0 errors/105 warnings/2 hints**。新head合并候选CI以PR Checks为准，不把文本合并或旧head通过当作新head CI通过。

## 视觉验收四项 P2 修正（2026-11-11，android_agent-96，Host）

- 基线为 fetch 与 provider 实核的 `13f1b235207abed24e6a662bc67e71fff369c930`，分支 `ao/visual-qa/p2-copy`。只改 VQ-02/03/04/05 的文案、既有 cwd 字段显示及进度展示映射；不改运行控制、协议或导航逻辑。
- `source scripts/ao-worktree-env.sh` 后串行执行产品/Android 测试源码 compile、定向 JVM 和 lint。最终 JVM XML 实核 **171 项 / 11 类 / 0 failures / 0 errors / 0 skipped**：DshNativeApi 16、DshNativeController 35、DshNativeComposerBinding 8、DshComposerController 29、DshChatRender 24、OperationProgressPresentation 15、OperationProgress 7、OperationProgressLayout 5、OnboardingEnvironment 8、OnboardingFlow 13、OnboardingPrepare 11。最终命令 BUILD SUCCESSFUL（2m41s），退出 0，lint 为 **0 errors / 106 warnings / 2 hints**。
- 首轮四类 67 项通过。扩大验证最初 171 项中 2 项失败：停止提示旧断言、main 已存在的文件传输入口源码断言过时（#99 重构后不再有 `else summary?.let`）。只同步断言至现有文案和互斥条件，未修改文件页产品代码；最终重跑结果以上述 XML 为准。首轮不存在的 OnboardingTest 过滤不计引导覆盖。
- 完整命令、变更映射及公开检查见 [本次交接](handoffs/20261111-2200-visual-p2-copy.md)。首轮包含真实原生构建；最终宿主检查使用 `-x buildNativeRuntime --offline`，未生成/安装设备交付 APK。未执行完整 JVM、Android 仪器、模拟器/真机视觉复验、真实安装/启动或真实模型；API Key、真实模型、真机暂停，独立 QA 与 Codex High 审查需绑定 PR 最新 SHA。

- PR #103 rebase 刷新：已在 `3ba8ef1fc2ee4aa45347b50677b0c395aa6a88b6` 上保留 #100 聊天行动效、#102 完整布局断言；文档冲突保留双方记录，布局测试采用 main 原样内容。原命令追加 TanukiListMotionTest、DshMessageMotionTest、DshNativePagingTest、DshChatWindowTest、DshChatFollowStateTest 后，**BUILD SUCCESSFUL（1m5s）/退出0**，产品与Android测试源码 compile通过，**16类224项 / 0失败/错误/跳过**，lint **0 errors/106 warnings/2 hints**。此前171项与4a832b3中间基线223项为阶段证据；设备/模型边界不变。

## 动效 B 批页面转场（2026-11-11，android_agent-90，Host）

- 起始基线 fetch 实核 `226c3f95e0b71b8e4a34b13f8302ec68abce5314`，分支 `ao/motion/batch-b`；保留本地改动无冲突快进新 main `824c6c9be855389708e2b3d5886f5670cbc6695e` 后刷新验证。编排已批准文件/浏览器最小接线，主目的地、设置、文件列表/查看器、浏览器原生二级、窄屏 TwoPane 共用转场组件；业务页旧入场已清零。WebView 只用原生背景遮罩，旧内容立即卸载，原 BackHandler 和返回目标不改。
- 旧基线宿主阶段：compile 产品/Android 测试源码 + 3 类定向 23 项通过（2m16s）；单独 lint 0 errors / 105 warnings / 1 hint（2m02s）。这是接线前的阶段证据，不替代最终代码验证。
- 最终命令：`source scripts/ao-worktree-env.sh` 后以 `--console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime --offline` 运行 `:app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest :app:lintModernDebug`，五个 `--tests` 为 `com.tanuki.ui.TanukiPageTransitionsTest`、`com.tanuki.ui.design.TanukiMotionSpecsTest`、`com.tanuki.TanukiPageVisualsTest`、`com.tanuki.TanukiSaveableStateTest`、`com.tanuki.FileViewerLayoutTest`。恢复边界修正后完整重跑 **BUILD SUCCESSFUL（2m57s）/ 退出 0**；产品/Android 测试源码 compile 通过，XML 实核 **40 项 / 5 类（8/5/12/4/11）/ 0 failures / 0 errors / 0 skipped**；lint **0 errors / 105 warnings / 1 hint**，新宿主无告警。此前接线阶段同组 40 项与 lint（3m06s）为阶段证据，最终结果以此次重跑为准。
- 新增 8 项覆盖全部主目的地对无位移、层级 320/240ms 曲线与相反方向、RTL 镜像、reduced 在 0ns 已终态、设置/详情/浏览器已有返回目标、WebView 零位移；文件阅读恢复应立即显示、主动重开仍前进。既有保存状态与布局回归一同运行。
- 未执行完整 JVM、Android 仪器、设备安装/操作、Compose 实际挂载/快速打断、WebView/Surface 帧时序与性能；未生成发布 APK。跳过原生运行时的 Host 编译不作为设备包。API Key/真实模型/真机暂停项保留。范围与后续见 [B 批交接](DEVELOPMENT-HISTORY.md#20261111-1900-motion-batch-b)。

## 纯白灰与天蓝主题落库（2026-11-11，android_agent-73，Host）

- 从fetch实核的 `origin/main=4710c5e08ffa8c86d8cdc1bffbec1a1052be0935`（含#87/#88/#89）建立 `ao/theme-colors/sky-theme`。原补丁SHA256 `e91e1787b06113dc597748e5a541ed6bef47c5948f62abe4124bee3450e8b821` 匹配，全部48文件兼容检查通过；精确应用47路径，以本次落库记录替代已完成的1731补丁交付记录，无冲突或手工产品代码调整。保留main动效工厂/设置/令牌、按压时序和章节，完整配色表与landing逐行相同。
- 实际执行 `source scripts/ao-worktree-env.sh` 后，以 `--console=plain --max-workers=2 -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime --offline` 运行主源码/Android测试源码编译与 `:app:testModernDebugUnitTest`，过滤下列五类：`TanukiDesignTokensTest`、`TanukiPlatformThemeTest`、`TanukiContrastTest`、`TanukiPageVisualsTest`、`DshMarkdownTest`。BUILD SUCCESSFUL（1m43s），完整命令见 [落库交接](DEVELOPMENT-HISTORY.md#20261111-1819-sky-theme-landing)。
- XML实核 **58项 / 5结果文件 / 0失败 / 0错误 / 0跳过**，各类23/3/4/12/16；两套主题的生产用途审计各45项，共 **90项通过**，包含普通文字≥4.5、图标/大字≥3以及装饰色不可冒充文字的负向回归。未降低阈值。
- 本轮未执行lint、完整JVM、设备/adb、Android仪器或逐页截图，不生成/分发APK。编译仅既有弃用/API、SDK XML和analytics写权限提示，无编译或测试失败。下节是原实现会话的旧基线结果，不冒充本次lint或设备证据。

## 纯白灰与天蓝浅深主题（2026-11-11，android_agent-87，历史Host）

- 基线：远端 main 与起始 HEAD 均为 `7cfe1446effa76d1e7901f839d6a22996778d013`。仅配色、颜色用途令牌及相关组件映射，未改业务逻辑、协议和布局尺寸。完整取值/硬编码收敛清单见 [设计令牌](DESIGN-TOKENS.md) 第 2 节。
- 最终执行环境：macOS ARM64、JDK17、Android SDK36，`source scripts/ao-worktree-env.sh` 隔离构建缓存；`./gradlew --console=plain -PtestBuildType=debug -I scripts/workspace-verification.init.gradle :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest --tests 'com.tanuki.ui.design.TanukiDesignTokensTest' --tests 'com.tanuki.ui.design.TanukiPlatformThemeTest' --tests 'com.tanuki.TanukiContrastTest' --tests 'com.tanuki.TanukiPageVisualsTest' --tests 'com.tanuki.DshMarkdownTest' :app:lintModernDebug -x buildNativeRuntime --offline`。
- 主源码、Android 测试源码和 JVM 测试源码编译通过。定向 JVM **58 tests / 5 个结果文件 / 0 failures / 0 errors / 0 skipped**，分别为设计令牌 23、平台主题 3、Material 对比度 4、页面映射 12、Markdown 16；未执行完整 JVM 套件。
- 两套主题共 **90 项用途对比度审计通过**。正文/说明/链接/按钮/标签 ≥4.5:1，图标/大字 ≥3:1，装饰与禁用色不参与可读文字阈值。最低正文约 4.52:1，图标/大字约 5.29:1；白字主按钮 5.93:1、按下态 7.56:1；链接/卡片浅深分别 5.93/10.14:1。
- #6B7280 在纯白通过，但在分组/选中浅底分别只有 4.47/4.31:1；`descriptionOn` 在这些底色回退 #5A6068。装饰天蓝配白字的不足通过负向断言明确锁定，不能改低阈值冒充通过。
- 首次 lint 报 2 个 NewApi errors / 103 warnings / 1 hint：把 API 27 的 `windowLightNavigationBar` 放在了 minSdk26 基础资源。已移到 values-v27 / values-night-v27，JVM 同时断言基础资源不能声明此属性；修复后原命令完整重跑 BUILD SUCCESSFUL（5m52s），58 项定向 JVM 全通过，lint **0 errors / 103 warnings / 1 hint**。API 26 不支持导航栏深色图标，不宣称已验证其设备表现。构建另有既有弃用/API、SDK XML 版本和工作区外 analytics 不可写提示。
- 本会话没有启动、操作或安装到设备；Android 测试源码编译不等于仪器执行。深浅逐页渲染、透明导航在真实内容上的像素、系统栏、文档原文色彩、TalkBack/大字体、模拟器/真机仍待独立 QA。`-x buildNativeRuntime` 的宿主产物不是设备/发布包；未合并、未发布，API Key/真实模型/真机暂停项保留。
- 原实现会话Git创建子分支因共享 `.git` ref lock 不可写失败，HEAD/branch未改变，因此交付完整补丁；以上均为7cfe1446上的历史验证。后由android_agent-73从含#89动效的4710c5e0接管，最新落库验证与保留边界见 [主题落库交接](DEVELOPMENT-HISTORY.md#20261111-1819-sky-theme-landing)。原1731阶段交接的有用事实与未验事项已归入本节/设计专题和该记录，不再重复引入已完成的补丁交付记录。

## 0.1.13 发布候选（2026-11-11，android_agent-81，非设备）

**当前候选：0.1.13/code18，workspacecheck，基线 `main=9f5a2fe3c1b16e019144d1ff26f94c5babf12bcf`。** 包名 `com.tanuki.modern.workspacecheck`，ARM64、non-debuggable、minSdk26/targetSdk34，沿用开发证书 `371dc301...`。六附件位于 `artifacts/releases/0.1.13/`，实际大小与 SHA-256 以该目录 `app-update.json`、`RELEASE-SHA256SUMS` 为准。未合并、未创建 tag/Release、未上传。

0.1.13 包含基线已合并的原生聊天历史分页/停靠条、设计令牌接入、首次启动引导、文件导入与复制移动、统一失败出口、局域网发现与远程页、横屏阅读/复制反馈、QA-10 会话同步/QA-07 阅读状态、文本完整字符分页、全局安装进度浮层与文件空态（#62/#67/#68/#70/#71/#73/#74/#75/#76/#79/#80/#82/#83）；#84 为动效盘点与方案文档，不宣称方案已实现。本轮仅更新发布版本与必要文档，不改产品逻辑。

**本轮未验证：** JVM 全套、lint、Android 仪器执行、设备安装/升级、模拟器/真机 UI、真实 PRoot/DSH/sshd/中继、弱网、真实模型/账号；按用户要求不等待 QA，先出候选包。历史测试记录不作为本版已测依据。API Key 保存与真机/真实模型验收继续暂停。

本轮实际执行 `prepare-app-release.py --version 0.1.13 --version-code 18 --channel workspacecheck` 成功（release 构建 8m50s，含原生运行时及 lintVital）；APK 实核包名/版本/minSdk26/non-debuggable/ARM64 与证书 `371dc301...`，**12,950,514 字节**、SHA-256 `888859f1c2afd7f440b6b4f08a2e169d59df188ce29a48466ad1bfa981b3c7a3`；六附件齐全，两份校验清单通过。交接严格检查及公开检查通过（0 findings）。

本轮执行结果见 [发布交接](DEVELOPMENT-HISTORY.md#20261111-1643-release-0.1.13)。下文均保留各自原版本、原 SHA 与历史验证范围。

## 查看器与安装任务的历史验证归档（PR #60/#82）

以下从已完成、被后续方案替代的交接迁入，属于各自旧基线的历史证据，不是 PR #88 或当前 main 的新验证。现行规则见 [文件与查看器](WORKSPACE-STORAGE.md) 和 [组件进度与重试](COMPONENTS.md)；当前实现的验证/设备缺口见 [更新页与安装期只读 follow-up](DEVELOPMENT-HISTORY.md#20261111-1635-update-readonly-followup)。

- **PR #60 固定高度避让**：基线 `f338bdb4194ab697647122de164b0a502b219c6c`，实现 `a8e9667`，后合入 `62e4c30b`。当时使用导航 inset + 48dp 操作栏 + 12dp 间距，修复原定位重叠36dp；现已由实测操作栏高度和统一导航视口方案扩展。定向 `FileViewerLayoutTest` 3项通过；第一次断言误把24+48+12写成72，改为84后通过，实现未变。旧全量 JVM/lint 30分01秒通过：1047项/108结果文件，0失败/错误/跳过；lint 0错误/104警告/1提示。head `b64a27f` 的 GitHub runs 42928990235、42928997485 四项检查通过；均不能证明新 head 的设备触控通过。
- **PR #82 初次重开**：基线 `eaf58ce37b6fc4da654f51c225924e546f97ead2`；保留 main 的 `WorkspaceImportEvent`、命名/打开、复制移动与分类错误，不恢复旧整文件。产品/仪器源码 compile + 定向 JVM 11分11秒79项通过；另跑文件进度5项和实际快照/启动门禁17项，1分38秒通过，首轮合计101项，均0失败/错误/跳过。原过滤项 `FileTransfersTest` 无匹配类，未计覆盖；实际类为 `FileTransferProgressTest`。
- **PR #82 合入 #80**：普通 merge 对齐 `20c9c8291d965c8fe2e1388a269678ac15064e1e`，保留横屏阅读、结果恢复和空间清理。产品/仪器源码 compile + `FileOperationOutcomeTest`、`FileViewerLayoutTest`、`OperationProgressLayoutTest`、`FileEmptyStateTest`，1分57秒共24项通过（9/9/2/4），0失败/错误/跳过；不能把首轮101项当作合并后全套重跑。
- **PR #82 版本路由修复**：原失败重放只保存安装主体，改选版本会漂移到新目标；生产 `operationRetryAction` 改为用 `FailureRetry` 恢复原组件、force、version，再走安装入口。真实组件清单中的 Node/Ubuntu 安装/重装四种情况，在旧实现上8项中4失败（Node期望24.22.2、实际26.13.0；Ubuntu期望24.04.5、实际26.04.1，2分06秒）。修复后产品/仪器源码 compile + `OperationRetryTest`、`FailureRecoveryFollowupTest`、`OperationProgressPresentationTest`，2分05秒共31项（8/11/12）通过，0失败/错误/跳过。现行UI改选会先失效旧编号；保留的原路由用于仍有效的原操作，不把该历史策略冒充当前选择失效策略。

历史复现命令共用 `source scripts/ao-worktree-env.sh`、`./gradlew --no-daemon -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime`：PR #60 全量尾参为 `:app:testModernDebugUnitTest :app:lintModernDebug`；PR #82 的 compile 尾参为 `:app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin :app:testModernDebugUnitTest`，再按上述实际类重复传 `--tests com.tanuki.<类名>`。离线组另用 `--offline --max-workers=2 --console=plain`。未安装或操作设备；未完成的 PDF/文本/图片/全屏视频操作栏点击、任务取消/失败重试、空态导入/完成打开、手机复制移动、窄屏/深色/大字体/TalkBack 统一留在专题与当前交接，不随旧记录删除。

## QA-12 文本多字节分页边界（2026-11-11，android_agent-76，Host 验证）

- 基线：fetch 后 `origin/main=6b0b0b3fe4e327fb62fd30ddcbd979f2737ab446`，分支 `ao/paging-boundary/page-char-boundary`。修复 GBK `.cpp` 首字节在 65535 而 Android 返回 65536、第二页乱码的问题。
- 算法：64 KiB 读取窗口和 4 MiB 截断统一向前最多退 3 字节，逐个按选定编码严格解码并完成 flush，取最长合法前缀。文本与下一页游标使用同一前缀；未消费字节由下一页重读。已知非空来源读不到数据时明确失败，不能虚增游标。空文件停止、跨页单字符能推进、上限内放不下字符时结束空尾页。
- 四组回归均穷举字符内部切点：GBK 双字节 1 个、GB18030 四字节 3 个、UTF-8 三字节 2 个、UTF-8 四字节 3 个。每个切点覆盖下一页只有单字符与带“边界标记：第二页”两类样本，断言预期游标、严格递增、两页无 U+FFFD、文本相等及重编码后逐字节相等；JVM 还覆盖已知/未知大小顺序流，共 54 个跨页场景。
- 最终实际执行：`source scripts/ao-worktree-env.sh; ./gradlew --console=plain -PtestBuildType=debug -I scripts/workspace-verification.init.gradle :app:testModernDebugUnitTest :app:lintModernDebug :app:assembleModernDebug :app:assembleModernDebugAndroidTest`，BUILD SUCCESSFUL（14m31s）。**1243 tests / 124 个结果文件 / 0 failures / 0 errors / 0 skipped**，其中 `TextFileReaderTest` **27/27**；lint **0 errors / 109 warnings / 1 hint**；app 与 AndroidTest APK 均构建通过，未跳过原生运行时任务。第一轮离线验证因缺 `jsch:2.28.8` 失败，联网解析后通过；补齐 flush 前的一次候选验证主动中断，不算最终结果。
- `TextFilePagingBoundaryTest` 新增四项 Android 专项测试，覆盖同样的 18 个文件场景。宿主 JVM 在旧实现上也能保留残字节，不能宣称 Host 已复现 Android 缺陷；需要独立 QA 在最终 SHA 上运行 Android 测试并复测真实查看器下一段/上一段、中文与行号。
- 未验证：Android 仪器执行、真实查看器/SAF 提供方、真机和低 API。本会话未安装、未连接或操作设备；debug 编译不等于设备验收，未合并、未发布。完整交接见 [本次记录](DEVELOPMENT-HISTORY.md#20261111-1456-text-page-boundary)。

## PR #73 普通 merge 对齐 #74/#75（2026-11-11，android_agent-69，非设备）

- 起点：PR head `b2416b6977359e7dcb441eeb1d91cf10c5dc0c11`，工作区干净；fetch 后 `origin/main=6e1e83347b264b588c97fe380214c955bd7ba9c0`，包含已合并的聊天停靠条 #74 与文件导入/复制移动 #75。
- 按要求执行普通 `git merge --no-commit origin/main`，没有 rebase 或强推；唯一文本冲突在本报告顶部，保留双方验证记录。产品源码自动合并，文件页/存储实现保留 main，错误模型、错误条、恢复卡和中文文案保留 PR 实现，不额外改逻辑。
- 合并后实际执行：`JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew -PtestBuildType=debug :app:testModernDebugUnitTest :app:lintModernDebug --offline` 串行通过，4m21s。**1237 tests / 124 个结果文件 / 0 skipped / 0 failures / 0 errors**；lint **0 errors / 99 warnings**。错误分类 8 项、恢复跟进 11 项、命名 8 项、传输 20 项、聊天协调 10 项、停靠条集成 5 项均执行通过。下方 1179/1188 等属于各自原分支的历史结果，不作为当前合并结果。
- 设备由独立 QA 独占，本轮不启动/操作模拟器、真机或 adb 安装；没有设备执行或发布产物。

## 错误出口评审与中文失败文案跟进（2026-11-11，android_agent-69，非设备）

- 起点：PR [#73](https://github.com/leezzou/tanuki/pull/73) 的完整 head `cde1644c98d4e6b10d6fc8295fd506fd87376c05`；provider 为 OPEN/MERGEABLE，本地与 fetch 后远端一致，开始时工作区干净。
- 修复：进程重建/直接写 `error` 的统一展示兜底；当前操作与组件标识优先于旧更新状态/阶段；重试保留原命令、重装标志及目标版本；兼容性错误打开本组件版本选择器；安装引导透传存储导航；版本列表检查失败/空列表先重新获取。断网、超时、域名解析和未知错误主文案中文化，原文只进随错误重置、默认折叠的“技术细节”，含首次启动引导。
- 新增 `FailureRecoveryFollowupTest` 11 项 JVM 回归，调用实际展示兜底及 UI 动作分发；更新 `OnboardingPrepareTest`，校验未知原文只保留在技术详情。原有回归保留。
- 新增 `SetupPresentationTest` 三条仪器回归：引导存储导航、组件兼容性版本选择、异常默认隐藏到技术细节；已编译通过，本轮未执行设备测试。
- 最终验证：`JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew -PtestBuildType=debug :app:testModernDebugUnitTest :app:lintModernDebug :app:compileModernDebugAndroidTestKotlin --offline` 串行通过（5m02s）；**1179 tests / 120 个结果文件 / 0 skipped / 0 failures / 0 errors**，其中新增类 11 项全部执行；lint **0 errors / 98 warnings**；仪器测试源码编译通过，**未运行**。下方 1168 项属于上一轮结果。
- 失败记录：受限启动无法写入 `~/.gradle` 缓存锁；按相同命令获准访问共享缓存。首次未指定 `testBuildType`，仓库默认 probe，导致 Debug 仪器编译任务未注册，任务图阶段退出；未把该尝试算成源码或测试通过。
- 设备边界：`emulator-5554 / Pixel_7_API_34_arm64` 由 android_agent-71 独占 QA。本轮未启动/操作任何模拟器、真机或 adb 安装；本地验证不替代设备截图、点击及手势验收。

## 错误出口组件对齐（2026-11-11，android_agent-69，非设备）

- 范围：PR [#73](https://github.com/leezzou/tanuki/pull/73) 沿用 main 已接入的 `TanukiDesignTheme`；错误块和顶栏读取设计令牌，主次行动与恢复卡使用 `TanukiPillButton`，错误详情使用 `TanukiBottomSheet`。错误模型、状态机、分类、动作映射和测试源码均未修改。
- 基线：重新 fetch 后 `origin/main=8ba7b4b3ecdc82c17a200dca77ef9420924d76b1`（含 #68/#70/#71/#72），`git merge origin/main` 返回 `Already up to date`。全局错误条、组件卡内嵌错误块及 DSH 页恢复卡调用点均保留。
- 本轮已执行：`:app:compileModernDebugKotlin` 通过；组件对齐后的完整 `:app:testModernDebugUnitTest` 1168 项通过，0 skipped / failures / errors。
- 最终源码检查：补齐详情弹层的显式关闭按钮后，`JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :app:testModernDebugUnitTest :app:lintModernDebug --offline` 串行执行通过；JVM **1168 tests / 119 个结果文件 / 0 skipped / 0 failures / 0 errors**，lint 通过。已取消的中间 lint 不计通过。
- 未执行：Android 设备/模拟器点击、底部弹层手势、遮挡、深色、大字体、360dp、TalkBack；本轮未安装 APK，编译/JVM/lint 不能替代设备验收。

## 文件导入命名与手机存储复制/移动验证（2026-11-11，android_agent-70，非设备）

- PR [#75](https://github.com/leezzou/tanuki/pull/75)，分支 `ao/file-import-move/p0-file-import-move`。初始 fetch 基线 `732cb79`，普通 merge 集成 `main=8ba7b4b` 后继续验证，保留已推送历史，不强推；不合并、不发布。
- 覆盖审计 P0 #4/#5 与 R4.1/R4.2/R4.3：导入按源文件名/时间戳建立独立项目，重名 ` (2)`/` (3)` 且保留扩展名；导入完成刷新、Snackbar「打开」与一次性提示；顶部一级「＋ 导入」、更多菜单与空态；手机条目/批量复制移动、目标目录选择、写权限确认、冲突三选/全部应用、真实进度与可取消。
- 实际执行（macOS ARM64、项目 JDK17、Android SDK）：
  - `./gradlew :app:testModernDebugUnitTest --tests com.tanuki.ImportNamingTest --tests com.tanuki.TransferEngineTest --console=plain` → BUILD SUCCESSFUL；**28 tests / 0 failures / 0 errors / 0 skipped**。
  - 最终 `./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle :app:testModernDebugUnitTest :app:lintModernDebug :app:assembleModernDebug :app:assembleModernDebugAndroidTest --console=plain` → BUILD SUCCESSFUL（18m36s）；**1188 tests / 120 个报告文件 / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 109 warnings / 1 hint**；workspacecheck 应用 APK 与 Android 测试 APK 均构建成功，仪器测试未运行。
- 开发验证包 `com.tanuki.modern.workspacecheck`，沿用 0.1.12/code14；17,247,521 字节，SHA-256 `4fde01ef31fc2f2d71f05c37a106ef9ebb2b43c42389312e342dc065ffe5c413`。未安装或交付发布附件，输出元数据不能替代设备验收。
- 新增回归实测名称清洗/重名/真实目录发布/悬空链接/Unicode/扩展名；流式未知大小读取；移动前后源存在性、目录递归、容量拒绝、源同大小同时间戳改写/目录新增、摘要损坏、取消无半成品、删源失败保留副本；真实批量保留两者/替换/跳过/全部应用/部分失败进度。仪器测试新增导入完成反馈与打开用例，并同步菜单路径，仅编译不计设备通过。
- 过程失败保留：早期完整 JVM 曾出现既有 NPM 线程池时序失败（期望 8、实际 9），单独与完整复跑通过；早期 1098、main 集成后 1174 均为过程数字，最终代码用上述 1188 项结果。
- 未执行设备/模拟器安装、Android 仪器测试、真实 SAF 提供方/系统授权撤销/SD-USB 只读卷、复制移动实际进度取消、深色/大字体/360dp/TalkBack；当前 head 独立 Review 与 QA 待编排。宿主结果不替代设备验收。
- 边界：目录、链接及不同类型冲突不替换；移动没有跨应用文件锁，检测源变化后拒绝发布或停止删源并保留副本；发布后新出现文件不递归删除。目录拒绝超过 128 层、链接与特殊文件；现有 SAF 导入 512 MiB/64 MiB 磁盘余量保留。`content://` 查看继续直读，不强制复制。

## 设计令牌页面接入验证（2026-11-11，android_agent-64，非设备）

- 范围：把 PR #59 的设计令牌与基础组件接入根主题、文件页（`WorkspaceFilesPage`）、会话管理页（`DshSessionManagerPage`）与设置段（`TanukiUi`）；新增页面视觉映射的 JVM 回归。起点 `origin/main=62e4c30b`，分支 `ao/token-ui-integration/root`，PR [#70](https://github.com/leezzou/tanuki/pull/70)，不合并、不发布。聊天页与目标/待办停靠条未改源码。
- 实际执行（本 worktree，JDK17、Android SDK、macOS ARM64）：
  - `bash scripts/verify-workspace.sh` → BUILD SUCCESSFUL（最终代码 3m17s）；workspacecheck app/test APK 构建通过；**1059 tests / 109 个结果文件 / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 103 warnings / 1 hint**，改动文件无新增告警。
  - 定向 `TanukiPageVisualsTest` **12 tests**、`TanukiContrastTest` **4 tests** → 全部通过。
  - `python3 scripts/check-handoff.py --pr`、`python3 scripts/check-publication.py --git` → 通过（0 findings）。
  - GitHub Actions：PR #70 的 `Host scripts and handoff checks` 与 `Android build, JVM tests and lint` 在推送 head 上通过；新提交后以 PR 页面当前 head 的检查为准。
- 新增 12 项 JVM 回归：行高/间距/动效/字体令牌取值；状态 chip 容器正文与状态点在浅/深色下的对比度；卡片说明与路径文字对比度；文件大小多单位与 locale 格式化；文件空态四类文案；权限语气（可写/只读/待授权/可授权）；会话状态标签语气与呼吸；会话权限语气覆盖未知值。
- 评审 P1 修复（详情内二级确认被窗口遮挡）：详情是 Material3 `ModalBottomSheet` 的独立窗口，页面内 `TanukiBottomSheet` 会被盖住。重命名/归档/完全权限三条从详情发起的确认改回窗口级 `AlertDialog`（仍用令牌按钮），列表层的新建/批量归档/批量上限保留页面内弹层。新增仪器回归 `SessionManagerDetailDialogTest`：从详情依次进入三条确认，验证确认层出现在详情之上、取消与返回只关闭确认层；`compileModernDebugAndroidTestKotlin` 通过，**无设备，未运行**。
- 评审 P2 修复（弹层正文继承颜色）：`TanukiBottomSheet` 只画 sheet 背景、没有提供 `LocalContentColor`，深色下正文继承页面默认黑色。现由组件在内容根部提供 `textPrimary`，并在 `TanukiPageVisualsTest` 增加 `textPrimary/textSecondary × sheet` 对比度断言。
- 未执行：模拟器/真机上的深色/浅色、1.3x/2x 大字体、360dp 窄屏逐页截图对照、TalkBack、输入法遮挡、滚动手感；Android 仪器测试未运行（含新增用例）；未合并、未发布。编译/JVM/lint 不能替代设备验收。

## 文件页信息层级重构验证（2026-11-10，android_agent-58，非设备）

- 范围：`WorkspaceFilesPage` 顶部 56dp 主操作行、可横滚面包屑/搜索/选择三态第二行、权限 chip 与底部 sheet、传输悬浮胶囊与详情 sheet、Snackbar 提示、列表满高和固定底部避让；同时让文件页隐藏全局传输 banner，新增权限/传输纯状态与格式化回归。起点 `origin/main=1122d3f`，已 rebase 到最新 `origin/main=811b5d2`；分支 `ao/files-layout/info-hierarchy`，PR [#58](https://github.com/leezzou/tanuki/pull/58)，不合并、不发布。
- 实际执行（本 worktree，JDK17、Android SDK、macOS ARM64）：
  - `source scripts/ao-worktree-env.sh && ./gradlew --no-daemon -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugKotlin` → BUILD SUCCESSFUL。
  - 定向 `FileAccessPresentationTest`、`FileTransferPresentationTest`、`FileListPresentationTest`、`OperationProgressTest` → BUILD SUCCESSFUL。
  - `./gradlew --no-daemon -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug` → BUILD SUCCESSFUL（26m44s）；**944 tests / 103 个结果文件 / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 104 warnings**。
  - `./gradlew --no-daemon -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugAndroidTestKotlin` → BUILD SUCCESSFUL（28m16s）；仅编译，未运行仪器测试。
- 新增 10 项 JVM 回归：工作区在 DSH 运行时显示只读并可停止、手机存储未授权/已授权/写入可撤销、挂载位置只读说明；传输百分比只由正总量产生、未知总量不显示整体百分比、多任务按字节加权、二进制大小文本、剩余时间估算的可用边界与中文时长。
- 未执行：模拟器/真机上的深色模式、大字体、360dp 窄屏、触控区实际尺寸、列表滚动锚定、底部 sheet 手势、TalkBack；未安装 APK，未做 Android 仪器测试、独立 Review、合并或发布。编译/JVM/lint 不能替代设备验收。
- 复审 P2 修复（查看器内传输入口）：`WorkspaceFilesPage` 的 `externalDocument` / `openedEntry` 分支原先在 `FileTransferOverlay` 之前 return，查看器内导出/复制后进度被全局 banner 隐藏且无法取消。现把浮层放进两个查看器分支的共同父 `Box`，Snackbar 仍只在列表分支挂载，避免查看器错误行重复。新增 Compose 仪器回归 `viewerKeepsTransferPillAndCancelAvailable`：在查看器点“导出此文件”，注入 4 MiB 长传输（25%），断言浮层可见、取消后消失。
- 复审修复后验证：`compileModernDebugKotlin`、`compileModernDebugAndroidTestKotlin`、`lintModernDebug` → BUILD SUCCESSFUL（6m07s），lint 0 errors / 104 warnings；新增仪器用例仅编译，当前无可用测试设备，未运行。
- 复审 P2 修复（搜索态批量操作）：第二行原以搜索分支优先，搜索中选中文件后批量操作被遮住；关闭搜索又会清空 query，导致“全选”失去过滤。现把选择态提到搜索之前，保留 query 并在操作行显示“筛选：…”，`全选` 仍只作用于 `shown` 匹配结果。新增 Compose 仪器回归 `searchSelectionKeepsBatchActionsAndSelectsOnlyMatches`：搜索 `hello`→选择→断言已选 1、筛选保留、全选后仍为 1、取消选择后 query 仍为 `hello`；仅编译，无可用设备未运行。

## 0.1.12 发布准备验证（2026-11-11，android_agent-60，非设备）

- 范围：`0.1.12/code14` workspacecheck 候选准备，最终基线 `main=f338bdb`（已含 #51/#48/#57/#58/#59）；同步版本/发布/取包/更新/状态文档，新增发布交接；不改产品代码/协议，只改 `app/build.gradle.kts` 的版本默认值。
- 实际执行：
  - `./gradlew -PtestBuildType=debug -PtanukiVersionName=0.1.12 -PtanukiVersionCode=14 -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug` → BUILD SUCCESSFUL（45m38s）；**1044 tests / 107 个结果文件 / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 101 warnings / 1 hint**（JDK17、Android SDK、macOS ARM64）。
  - `python3 scripts/check-handoff.py --pr --record docs/handoffs/20261111-0325-release-0.1.12.md` → 通过。
  - `python3 scripts/check-publication.py --git` → 通过，0 findings。
  - `python3 scripts/package-source.py` → 生成最终 `artifacts/sources/Tanuki-0.1.12-source.zip` 与 `SOURCE-SHA256SUMS`。
  - `python3 scripts/prepare-app-release.py --version 0.1.12 --version-code 14 --channel workspacecheck` → BUILD SUCCESSFUL；APK 实核 `com.tanuki.modern.workspacecheck`、0.1.12/code14、minSdk26、证书 `371dc301...`、ARM64 四个原生库；`artifacts/releases/0.1.12/` 六附件生成并用 `RELEASE-SHA256SUMS` 校验通过。APK **12,295,334 字节**、SHA-256 `27580e6d4c2234466b026cd46c65a3c01794a327c717acc1218cb19ca6949a02`、证书 `371dc301...`。
- 未执行：设备/模拟器安装与升级覆盖、真实 PRoot DSH 的 `/connect`/聊天/审批/会话、真机 PRoot、真实 sshd/中继、弱网/断线、深色/大字体/低 API；Android 仪器测试、`assembleModernDebug`。0.1.11 的 794 tests 与更早附件均为历史，不冒充本轮结果。

## 文本编码识别与兜底验证（2026-11-10，android_agent-57，非设备）

- 范围：修复 `.txt`/`.cpp` 等文本文件因 UTF-8 解码失败而打不开的问题；只改文本读取/解码与查看器显示层，不改 content:// 直开和共享状态文件。基线 `origin/main=4f2a3717`；先 fetch 发现远端已前进到 `326726c`（仅文档），按用户指定 SHA 建 `ao/text-decoding/text-encoding`。
- 实现：识别顺序 BOM（UTF-8/UTF-16LE/BE/UTF-32）→ UTF-8 严格校验 → 无 BOM UTF-16 启发式 → 二进制判定 → GB18030（覆盖 GBK/GB2312）→ Big5 → Shift_JIS → Latin-1 兜底；显示解码使用替代字符，不抛解码异常；4 MiB 显示上限与截断提示；顶部可关闭的编码提示条和手动切换；二进制内容显示专用提示与“用其他应用打开/复制路径”。
- 实际执行：
  - `./gradlew :app:compileModernDebugKotlin -x buildNativeRuntime` → BUILD SUCCESSFUL（JDK17、Android SDK、macOS ARM64）。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.TextFileReaderTest' --tests 'com.tanuki.TextPageLayoutTest' -x buildNativeRuntime` → BUILD SUCCESSFUL，28 tests / 0 failures。
  - `./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest :app:lintModernDebug` → BUILD SUCCESSFUL（5m09s），**802 tests / 90 个结果文件 / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 102 warnings / 1 hint**。
- 新增/更新 JVM 用例：GBK 中文跨页、GB18030 生僻字、UTF-16LE/BE 无 BOM（含纯中日韩与手动 UTF-16 端序解析）、UTF-8/UTF-32 BOM、非法字节 Latin-1 兜底、二进制识别（PNG 头与控制字节）、编码手动切换与错选编码不抛异常、Big5/Shift_JIS 自动识别、4 MiB 截断、64 KiB 页边界与流式读取窗口。
- 未执行：Android 设备/模拟器打开真实 GBK `.txt`/`.cpp`、Android 仪器测试、assemble/安装。`preview()` 编辑入口仍只允许 UTF-8（提示已改为编辑限制而非解码失败）；Big5/Shift_JIS 与 GB18030 字节范围重叠时仍可能误判，需手动切换；Android 上 UTF-32 charset 与文件提供方未知大小流的实际行为未做设备验证。

## 0.1.11 发布准备验证（2026-11-10，android_agent-49，非设备）

- 范围：`0.1.11/code13` workspacecheck 候选准备，最终基线 `main=1f7222d0e4ac`（#40 已合并）；同步版本/发布/取包/更新/兼容性文档，精简 `AGENT-STATE`，修正 #38 交接断链并重建印章。不改产品代码/协议。
- 实际执行：
  - `./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:testModernDebugUnitTest` → BUILD SUCCESSFUL（1m35s），**794 tests / 90 个结果文件 / 0 failures / 0 errors / 0 skipped**（最终 main/#40；JDK17、Android SDK、macOS ARM64）。
  - `./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:lintModernDebug` → BUILD SUCCESSFUL（2m5s），**0 errors / 102 warnings / 1 hint**。
  - `python3 scripts/check-handoff.py --integrate --record docs/handoffs/20261110-1636-release-0.1.11.md` → 通过，刷新 schema 2 印章（671 公开文件）。
  - `python3 scripts/check-handoff.py --release`、`python3 scripts/check-handoff.py --pr` → 通过。
  - `python3 scripts/check-publication.py --git` → 0 findings（672 public files / 671 index entries）。
  - `python3 scripts/package-source.py` → 生成 `Tanuki-0.1.11-source.zip` 与 `SOURCE-SHA256SUMS`；最终源码 ZIP 字节/SHA 以 `RELEASE-SHA256SUMS` 为准。
  - `python3 scripts/prepare-app-release.py --version 0.1.11 --version-code 13 --channel workspacecheck` → BUILD SUCCESSFUL（2m7s）；最终 APK 实核 `com.tanuki.modern.workspacecheck`、0.1.11/code13、minSdk26、证书 `371dc301...`、11,890,210 字节、SHA-256 `192f73f2e07782c63a9b8defc5294153987fd03285181a5c12960531231a976d`，含三个 arm64 原生库；六附件生成并用 `RELEASE-SHA256SUMS` 校验通过。
- 未执行：设备/模拟器安装、升级覆盖、真机/MIUI/低 API；临时 transport 替换仍为后续清理。0.1.10 的 535 tests 与 0.1.9 发布附件均为历史，不冒充 0.1.11 结果。

## 原生界面可交互切片验证（2026-11-10，android_agent-42，非设备）

- 范围：原生界面发送/停止/会话切换/实时流/错误/审批；官方 `/api/remote.mux` 的 `$events` + `session/follow`，一元 `session/prompt|cancel` 与 `$events/result`；通知目标重连、远程 origin 与安全模式兼容；未改官方 WebView 路径/同源策略。基线 `origin/main=0555c3c`。
- 实际执行（本 worktree，`-x buildNativeRuntime`）：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin -x buildNativeRuntime` → BUILD SUCCESSFUL。
  - 目标回归 `DshMuxProtocolTest`、`DshNativeLiveTest`、`DshNativeControllerTest`、`DshNativeApiTest`、`DshUiSwitchTest`、`DshWebSocketTest`、`DshMarkdownTest`、`DshComposer*` → BUILD SUCCESSFUL，96 tests / 0 failures / 0 errors / 0 skipped。
  - 合并 `main=b075725`（#34/#35/#36/#37/#38/#41/#42/#43）后，本轮修复 next 转交失败恢复并补双 Peer 路由：定向 **29 tests / 0 failures / 0 errors / 0 skipped**；完整 `./gradlew :app:testModernDebugUnitTest :app:lintModernDebug -x buildNativeRuntime` → BUILD SUCCESSFUL（1m54s），90 个结果文件、**794 tests / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 101 warnings / 1 hint**。前轮 `NpmAdaptiveWorkerPoolTest` 曾有一次 8/9 时序抖动，本轮完整套件未复现。
- 本 PR 覆盖的回归（包含沿用 main 的组件测试，不按历史新增数字累加）：
  - `DshMuxProtocolTest` 10 项：mux open/item/end/cancel 形状、非法端点/流 id、下行 item/error/end、`$events` ready/waterfall/cancel/status、审批字段（不泄露工具参数）、提问只读字段、snapshot 过滤 replace/注入并按 seq 排序、`text-delta`/baseline 流式聚合与 committed 替换、append-origin 文本、RFC 握手 accept 与客户端掩码/长帧。
  - `DshNativeLiveTest`：`session/prompt`/`session/cancel` 与 `accepted=false`、snapshot/assistant text/status、next 正常/重连转交；HTTP 503、401 不换 Peer 重试、业务拒绝、缺少 ready 均释放聊天 mux 并提示；取消未收到响应的 next 会中止 HTTP，传播取消且不产生伪失败。
  - `DshApprovalRoutingTest`：真实 loopback HTTP/WS、两个 answer Peer 的先后就绪与聊天重连；校验 Cookie/clientId/事件所有者一致，聊天只 next，审批 Peer 的 pending 可见并裁决，状态通知仍可用。
  - `DshMuxWebSocketTest`：真实 loopback 握手/掩码/ping-pong、错误 Accept 拒绝、空闲取消后第二连接；main 的 `DshWebSocketTest` 保留审批通道测试。
  - `DshNativeControllerTest`：发送占位/错误/停止/重发、实时流、发送期间 A→B 成功/失败、工具结果合并、相同文本 seq 下迟到历史页不回退已完成工具；审批 UI/回答测试由 `DshApprovalControllerTest` 覆盖。
  - `DshMarkdownTest` 6 项、composer 客户端/协议/控制器 34 项、transport `call` 1 项、WebSocket 空闲取消 1 项：覆盖 Markdown 块/行内/表格/代码围栏、输入附件草稿/@/斜杠命令、官方 result.value 与业务短码、取消后第二连接。
- 兼容回归：`DshNativeApiTest`/`DshUiSwitchTest` 的 `/connect` 断言更新为 `interactions=answer`，并保留显式 `none` 与非法模式拒绝；通知目标、列表失败回退、401 代次、Cookie 只发 `/api` 等既有用例未回归。
- 未执行：真实 Android 设备/模拟器、PRoot 内 DSH `/connect`/WebSocket Upgrade、真实 `$events`/`session/follow`/审批 waterfall、发送/停止的设备输入法/长文本/深色/大字体、通知点击、远程主机隧道、安全模式 rescue、assemble、Android 仪器测试、真机、合并/发布。
- 结论：JVM 协议层与控制器路径已覆盖，编译/lint 通过；**不能据此宣称设备可用或已验收**。

## 交接机制改造验证（2026-11-10，android_agent-49，非设备）

- 范围：只改宿主脚本、CI 与交接文档，不改产品代码。`scripts/check-handoff.py` 新增普通 PR / 集成 / 发布三模式；普通 PR 只校验自己的记录，CI 用变更清单强制“公开文件有改动必须附带交接记录”；集成模式刷新 schema 2 印章，发布模式只读严格校验；新增 `docs/HANDOFFS.md` 与 `scripts/test-check-handoff.py`。基线创建于 `main=1cb7ad95`；PR 创建后连续合并 `main=2a4a0503`（PR #35）与 `main=0068c872`（PR #36 中继配对），解决交接文档冲突并按新树复跑宿主回归；分支 `ao/handoff-conflicts/pr-mode`，不合并、不发布。
- 实际执行：
  - `python3 scripts/test-check-handoff.py` → 8 tests / 0 failures，覆盖 PR 容忍落后共享状态、记录缺失/空章节/占位符、路径与符号链接、变更集守卫、集成最新记录、发布篡改检测、目录移动可迁移。
  - `python3 scripts/test-agent-workflow.py` → 19 tests / 0 failures（54.318s），含设备锁/模拟 ADB 离线回归，不访问真实设备。
  - `python3 scripts/test-publication.py` → 19 tests / 0 failures；`python3 scripts/test-app-release.py` → 18 tests / 0 failures（并断言发布入口调用 `--release`）。
  - `python3 scripts/check-handoff.py --pr --record docs/handoffs/20261110-1333-handoff-pr-mode.md` → 通过（共享状态允许落后）。
  - `python3 scripts/check-handoff.py --integrate --record docs/handoffs/20261110-1333-handoff-pr-mode.md` → 通过，刷新 schema 2 印章（合并 main 后按新公开文件数重建）。
  - `python3 scripts/check-handoff.py --release` → 通过（记录哈希、公开源码指纹、证据指纹与最新记录一致）。
  - `python3 scripts/check-publication.py --git` → 0 findings；`python3 scripts/package-source.py` → 源码包生成成功。
  - `ruby -ryaml -e 'YAML.load_file(".github/workflows/verify.yml")'` → YAML_OK；`bash -n scripts/verify-workspace.sh` 与 Python 内存语法检查通过。
- 未执行：设备/仪器、PR 独立审查、合并、`AGENT-STATE` 指针 + 最近 N 条实际精简、APK/发布附件；Android 构建/JVM/lint 与 Host 已由 GitHub Actions 在 `c417daa` 验证通过，后续 head 以 PR 页面为准。源码包 SHA 会随最终文档改动变化，以最后一次输出为准，不回填到记录形成循环。
## 无公网 IP 中继切片验证（2026-11-10，android_agent-48，非设备）

- 范围：反向注册中继 + 既有 SSH 端到端最小切片；Kotlin 配对链接/帧/HMAC/TLS 钉扎/重连/loopback 桥；中继配置存储/控制器/设置页；Python 参考中继/主机端 agent；共享协议向量。基线 `origin/main=0555c3c0`，分支 `ao/tanuki-remote/relay-pairing`。
- 实际执行（本轮新跑）：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin -x buildNativeRuntime` → BUILD SUCCESSFUL。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.RemoteRelayTest' -x buildNativeRuntime` → BUILD SUCCESSFUL，22 tests / 0 failures / 0 errors / 0 skipped。
  - `cd scripts/remote-relay && python3 test_remote_relay.py` → OK，7 tests / 0 failures（回环自签名 TLS + pin、主机注册、JOIN/OPEN_OK/DATA 双向、2 MiB 慢消费者、错误 token、未知房间、明文拒绝、日志不含 token）。
  - P1 修复前 `./gradlew :app:testModernDebugUnitTest :app:lintModernDebug -x buildNativeRuntime` → BUILD SUCCESSFUL（2m32s）；66 个结果文件，552 tests / 0 failures / 0 errors / 0 skipped；lint 0 errors / 95 warnings / 1 hint。
  - 合并 `origin/main=533eff4`（PR #34 文件查看器）后、P2 修复前完整 JVM/lint：2m20s，68 个结果文件，575 tests / 0 failures / 0 errors / 0 skipped。
  - P2 修复后、合并 `2a4a050` 前完整 JVM/lint：2m17s，68 个结果文件，581 tests / 0 failures / 0 errors / 0 skipped；lint 0 errors / 95 warnings / 1 hint。
  - 合并 `origin/main=2a4a050`（PR #35 文件复制界面稳定）后 `./gradlew :app:testModernDebugUnitTest :app:lintModernDebug -x buildNativeRuntime` → BUILD SUCCESSFUL（4m06s）；72 个结果文件，**600 tests / 0 failures / 0 errors / 0 skipped**（main 558 + 中继 23 + 复制界面 19）；lint **0 errors / 96 warnings / 1 hint**。
  - PR [#36](https://github.com/leezzou/tanuki/pull/36) P1 修复提交 `ff8b706` 的 Host scripts 与 Android build/JVM/lint 两项 CI 均 pass；合并 main 后的新 head CI 以 PR 页面为准；CI 不替代独立 Review 或设备验收。
- 新增覆盖：配对链接 IPv4/IPv6/域名往返与未知/重复/非规范字段拒绝；帧编解码/64 KiB/1 KiB/截断/未知类型；共享 HMAC host/client 向量；证书 DER SHA-256 钉扎；指数退避与仅瞬时错误重试；假中继配对 + 早期字节不丢失 + DATA 回声；错误 token；中继稳定 `relay:<hostId>` 身份/Cookie 作用域；token 加密存储/篡改拒绝/切回直连；控制器使用稳定身份跳过首次指纹探测。
- 复审修复（PR #36 P1）：中继 Cookie 作用域从 `relay:<hostId>` 改为 `relay:<hostId>:<user>:<remoteDshPort>`；room 不参与，同一服务换房间复用 Cookie，同一主机不同用户/DSH 端口分别保存，避免切回时把 A 的认证 Cookie 恢复给 B。`DshRemoteIsolationTest` 新增对应用户/端口分区与同服务换 room 回归；`RemoteRelayTest` 更新作用域断言。定向 `DshRemoteIsolationTest` + `RemoteRelayTest` 共 27 tests / 0 failures；P1 修复提交 `ff8b706` 的 Host/Android CI 均 pass。
- 复审修复（PR #36 P2）：桥接/会话关闭不再等待 `writerLock`，先关闭底层 TLS socket 解除阻塞写，关闭路径不再同步写 CLOSE；`RelaySshTunnel.close` 先拆桥再关 JSch。`RemoteRelayTest` 新增对端不读、写阻塞时 `RelayBridge.close`/`RelayClientSession.close` 及时返回的回归。`relayRetry` 接入 `RelaySshTransport.join`，最多 4 次尝试、只重试瞬时错误、可取消；新增先失败后成功、耗尽、认证/钉扎/协议不重试、退避取消回归。Python 参考中继去掉 32 帧有损队列，改为每 peer 写锁内阻塞写并在释放 `room.lock` 后发送；新增 2 MiB 慢消费者完整传输回归。
- 未执行：真实 Android 设备到真实中继/sshd/DSH、Android Keystore 真机、真实公网 TLS/域名/CGNAT、弱网/断线、多客户端/限流、二维码扫描、Ed25519、WebRTC/TURN。JVM/Python 回环不能替代设备或公网验收。
## 文件复制界面稳定验证（2026-11-10，android_agent-40，非设备）


- 范围：从手机/SAF 多选「导入文件到工作区」（写入新独立项目）的进度与列表稳定性。基线 `origin/main=0555c3c0`，分支 `ao/copy-flicker/root`；PR [#35](https://github.com/leezzou/tanuki/pull/35)，不合并、不发布。
- 根因（源码路径，不是设备观测）：
  - `WorkspaceStorage.importFiles` 每 64 KiB 调一次 `onProgress`；`MainActivity` 在 `setContent` 根部 `collectAsState()` 传输列表，`TanukiUiModel.transfers` 随之变化，导致整个 `TanukiUi`（含文件列表）随每个分块重组；导入 `track` 未传总量，进度只能显示不定态。
  - `WorkspaceFilesPage` 在重新筛选/排序期间把 `shown` 置空，`LazyColumn/LazyGrid` 项数短暂归零会使 `LazyListState` 回退到顶部；`busy/sorting` 的 `LinearProgressIndicator` 直接插入布局也会推动列表上下位移。
- 修复要点：`FileTransfers` 集中合并中间进度（默认 160ms）、总量变化/最终帧立即发布、同总量下丢弃回退分块、新增协作取消与 `onCancel` 登记动作（用于等待网页回包的 Blob 导出）；导入先读 `DISPLAY_NAME`/`SIZE`，仅当全部大小有效时才显示真实总量；进度流只由 `OperationBanner` 订阅，根组合不再重组；`FileListPresentation` 在同目录刷新时保留旧条目、换目录才清空、内容相等时复用条目列表；`LazyListState`/`LazyGridState` 按目录保存并支持旋转恢复；列表进度槽固定 4dp 高。
- 实际执行（本轮新跑）：
  - `source scripts/ao-worktree-env.sh && ./gradlew --no-daemon -PtestBuildType=debug -I scripts/workspace-verification.init.gradle -x buildNativeRuntime :app:compileModernDebugKotlin` → BUILD SUCCESSFUL。
  - 目标回归 `FileTransferProgressTest`、`ImportProgressTest`、`FileListPresentationTest`、`OperationProgressTest` → BUILD SUCCESSFUL。
  - `:app:testModernDebugUnitTest :app:lintModernDebug :app:compileModernDebugAndroidTestKotlin` → BUILD SUCCESSFUL；69 个结果文件，**554 tests / 0 failures / 0 errors / 0 skipped**（0.1.10 基线 535 + 本次新增 19；合入前）。合并 `main=533eff4`/`1cb7ad9` 后完整套件由 CI 在新 head 复跑，558（main #34）不与 554 相加宣称为本地结果（#32 只加文档/脚本）。
  - 同一组合运行中 `:app:compileModernDebugAndroidTestKotlin` BUILD SUCCESSFUL（新增仪器测试只编译，未在设备执行）。
- 新增回归 19 项：
  - `FileTransferProgressTest` 5 项：固定时钟下 50 个 64 KiB 分块只发布开始帧、最终帧始终发布；总量从 -1 变为已知时立即发布；间隔不足的中间帧合并、回退分块丢弃；取消走 `finally` 清理且进度条消失，未知 id 取消为 no-op；登记式取消动作只执行一次且 finish 后不可再登记。
  - `ImportProgressTest` 3 项：空/含未知/含负数大小不产生总量；溢出保持未知；百分比只由正总量产生并限制在 0–1。
  - `FileListPresentationTest` 8 项：同目录刷新保留旧列表、搜索/排序/显示隐藏不闪空、换目录清空旧结果、完成后显示自身条目、内容相等复用条目列表、隐藏/查询/排序规则、文件夹优先与身份稳定、排序方式与来源区分。
  - `ExportCleanupTest` 3 项：删除成功/失败/异常、取消与失败提示不假装已删除、写入 128 KiB 部分数据后取消会删除截断目标并清空进度。
- 新增仪器测试：`FilesBrowserPresentationTest.sameDirectoryRefreshWithNewFilesKeepsScrollPosition`（同目录新增文件后刷新，列表不回到顶部）与 `BlobDownloadTest.cancelledPendingBlobNeverOpensExport`（取消等待中的 Blob 后不触发 ready）——均仅编译通过，本会话未运行；设备由独立 QA 独占。
- Review P2 修复一：`BlobDownloads.request()` 原先只 `begin()` 不登记取消，点击取消只置标记；现通过 `FileTransfers.onCancel` 登记动作，取消清空 pending 并忽略晚到回包，解码阶段取消协程并立即 finish；新增 JVM 登记动作回归与 Blob 仪器测试源码。
- Review P2 修复二：新开放取消的“保存网页 Blob 文件”“下载网页文件”“导出浏览器文件”在取消/失败时会留下零字节或截断的 SAF 目标；现统一通过 `ExportCleanup` 删除本次 `CreateDocument` 目标，删除失败明确提示，并新增“写入部分数据后取消删除截断目标”的 JVM 回归。
- 未执行：设备/模拟器真实 SAF 导入、大文件/多文件/取消 UI、旋转恢复、真实系统文档选择器、真机；编译、JVM 与 lint 不能替代设备验收。

## 文件查看器格式支持扩展验证（2026-11-10，android_agent-41，非设备）

- 范围：新增 `FileTypeCatalog`（扩展名/MIME/文件类别集中映射），文本查看器新增可开关行号、4 MiB 显示上限与截断提示，未知/不支持类型增加中文说明和“用文本打开/复制路径”回退；`WorkspaceFileManager` 分类、规范 MIME 与内容探测统一走目录；扩展 `TextFileReaderTest`，新增 `FileTypeCatalogTest`、`TextPageLayoutTest`。基线 `main=0555c3c0`，分支 `ao/file-viewer/formats`，PR [#34](https://github.com/leezzou/tanuki/pull/34)，未安装、未发布。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle :app:compileModernDebugKotlin` → BUILD SUCCESSFUL（1m05s，增量）。
  - `... :app:testModernDebugUnitTest --tests 'com.tanuki.FileTypeCatalogTest' --tests 'com.tanuki.TextPageLayoutTest' --tests 'com.tanuki.TextFileReaderTest' --tests 'com.tanuki.WorkspaceFileKindTest'` → BUILD SUCCESSFUL（2m39s），29 tests / 0 failures / 0 errors / 0 skipped。
  - `... :app:testModernDebugUnitTest :app:lintModernDebug` → 最终代码 BUILD SUCCESSFUL（2m49s；此前同结果运行 6m23s/3m27s），**558 tests / 0 failures / 0 errors / 0 skipped**（67 个结果文件），lint **0 errors / 95 warnings / 1 hint**。
- 新增回归 23 项：`FileTypeCatalogTest` 11（C/C++/头文件、`.ts`/`.mts` 与 `video/mp2t` 冲突、常见语言、配置/标记/数据、图片/音频/视频扩展名与 MIME、PDF/DOCX/XLSX/旧版 Office、归档/二进制不探测、无扩展名与已知点号配置、隐藏二进制与 `.env` 前缀媒体、大小写/复合扩展名、纯 MIME 回退）；`TextPageLayoutTest` 9（行号宽度/空文本/末尾换行、关闭行号、搜索下标换算、跨段行号、4 MiB 上限、截断判定、行数统计）；`TextFileReaderTest` 增补 3（64 KiB 页与空文件边界、跨页多字节字符不拆分、UTF-16LE 不完整字符/ISO-8859-1/未知编码）。
- 覆盖点：分类不依赖 Android `MimeTypeMap`，扩展名优先于 MIME；媒体扩展名在缺少 MIME 时仍进入正确查看器；未知类型只在非明确二进制时做有界 UTF-8 内容探测；行号与正文同一段文本，自动换行不错位；搜索仍以原始文本下标计算，再一次性批量换算为带行号下标（避免单字符搜索数千匹配时退化为 O(n×m)）；截断只在文件超过 4 MiB 且仍有内容时提示。
- Review P2 修复：点号配置只匹配已知文件名与 `.env`/`.env.*` 变体；`.DS_Store` 明确归为隐藏二进制并跳过内容探测，`.env-image.png` 因媒体扩展名优先按图片处理；新增隐藏二进制/`.env` 前缀媒体回归（`FileTypeCatalogTest` 11 项），完整 JVM 558 tests 通过。
- 首次定向运行有 2 项测试断言写错（`displayOffset(0)` 未计入行号前缀、无末尾换行的下一段行号多算 1），已修正测试并复跑通过；产品代码未因该失败改动。
- 未执行：assemble、Android 仪器、设备/模拟器上的真实 `.c`/`.cpp`、行号像素对齐、深色主题、大日志截断与复制路径、真实未知类型文件；未复现用户设备上的原始失败，只以分类回归与构造用例覆盖。

## 0.1.10 Pre-release 最终验证（2026-11-09，android_agent-32，非设备）

- 范围：最终 `main=9e7edbb929cbde4e3560e94a7c157803cac11e95` 上的 0.1.10/code12、workspacecheck 渠道发布；包含 PR #21 设备温控、#22 DSH 通知、#23 XLSX、#24 PDF、#25 失败分类、#26 原生界面切换、#27 冷启动、#28 DOCX、#29 远程主机。
- 实际执行：
  - `source scripts/env.sh && ./gradlew --no-daemon -x buildNativeRuntime :app:compileModernDebugKotlin :app:testModernDebugUnitTest :app:lintModernDebug` → BUILD SUCCESSFUL（3m07s），**535 tests / 0 failures / 0 errors / 0 skipped**。
  - `python3 scripts/prepare-app-release.py --version 0.1.10 --version-code 12 --channel workspacecheck` → BUILD SUCCESSFUL（2m05s）；正式 APK 实核 `com.tanuki.modern.workspacecheck`、0.1.10/code12、minSdk26、证书 `371dc301...`、11,485,978 字节、SHA-256 `66cacc393fe5e7633df2079dd278ef21dd2f7731eb6f977f30a97f2638e1563d`；旧 `d9b4aa21` 候选作废。
  - `python3 scripts/check-handoff.py`、`check-publication.py --git`、`package-source.py` → 通过。
- 0.1.9 已发布事实（公开 Release 只读核对）：`v0.1.9` tag `5c680b9`，Pre-release，`versionCode=11`；APK SHA-256 `210b6ec2119e8dd6ee08ec3d2be07889f1fa36720c6e15dd24d74a1d25a49dc8`、10,506,550 字节、证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。
- 未执行：设备/模拟器安装、升级覆盖、真机 QA；本记录不代表 0.1.10 已通过设备验收。

## 设备温控与省电策略验证（2026-11-09，android_agent-30，非设备）

- 范围：新增 `DeviceConditionPolicy`/`DeviceConditionMonitor`，状态 `NORMAL/WARM/HOT/CRITICAL/LOW_BATTERY`；热/低电/低内存降级与迟滞；后台更新检查按具体 Worker 登记/恢复；DSH 依赖下载并发上限；日志展示行数；PDF 预览尺寸/像素上限；设置开关与低电阈值；进程重启状态恢复。
- 分支 `ao/thermal-policy/device-condition-policy`，已合并 `origin/main=0ba11da` 解决冲突，在 `/tmp/tanuki-thermal-30` 独立 clone 验证；未使用共享 worktree 的 `.git` 写操作。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin --stacktrace` → BUILD SUCCESSFUL（5m29s，19 tasks）。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.DeviceConditionPolicyTest' --tests 'com.tanuki.DeviceConditionRefreshQueueTest' --tests 'com.tanuki.DeviceConditionInitializationTest' --tests 'com.tanuki.DeviceConditionConfigWriterTest' --tests 'com.tanuki.NpmDownloadPolicyTest' --tests 'com.tanuki.NpmAdaptiveWorkerPoolTest'` → BUILD SUCCESSFUL；`DeviceConditionPolicyTest` 25 项、`DeviceConditionRefreshQueueTest` 2 项、`DeviceConditionInitializationTest` 2 项、`DeviceConditionConfigWriterTest` 1 项、`NpmDownloadPolicyTest` 7 项、`NpmAdaptiveWorkerPoolTest` 2 项，0 failures / 0 errors / 0 skipped。
- 新增回归覆盖：正常态全额、热等级即时升级、CRITICAL 降级用更低退出边界并持续 30 秒、低电 20%/25% 进入退出迟滞与充电覆盖、未知电量不误报、低内存 60 秒解除迟滞、过热+低电原因并存且取更严格额度、后台检查按具体 Worker 登记与恢复、无 Worker 跳过时恢复不发请求、只恢复实际跳过的一项、登记幂等、待办确认入队后才清除、入队失败保留重试、部分确认只清除已确认项、主线程刷新不内联写盘、突发刷新合并、DSH/前台任务始终 RUN、关闭策略恢复并补跑、进程重启保留延后直至迟滞结束、各状态额度单调下降、`sinceMillis` 仅在主状态变化时更新、非法阈值拒绝、用户单路下载不降并发、依赖下载外部上限恢复。
- 完整 JVM 与 lint：`./gradlew :app:testModernDebugUnitTest :app:lintModernDebug --rerun-tasks` → BUILD SUCCESSFUL（2m17s，35 tasks executed）；59 个结果文件，424 tests / 0 failures / 0 errors / 0 skipped（合并 main 的原生界面/PDF/冷启动/聊天通知/XLSX/安全模式回归后 + 新增 25 策略 + 1 配置写入 + 2 刷新队列 + 2 初始化 + 1 下载上限）；lint 0 个 Error。
- 未执行：真机/模拟器温控回调、电池广播、系统低内存、WorkManager 真实调度与重启恢复、Android 13+ 通知、设置页 UI、PDF 降级实际像素、assemble/仪器测试。编译、JVM 与 lint 不能替代设备验收。
## PDF 原生阅读体验打磨验证（2026-11-09，android_agent-35，非设备）

- 范围：`WorkspacePdfPreview` 从单页重开改为单 `PdfRenderer` 会话 + 连续纵向 `LazyColumn`；当前页前后各预加载 1 页；按字节 LRU 缓存与位图回收；适应宽度/适应页面；双指 1–5x、双击 1x/2.5x、放大后横向平移；页码/总页数、快速跳页；加密/损坏/超大/内存不足中文提示。基线 `main=2f3fac9301c7c3484df85e99091e8f63dddc0a48`，分支 `ao/pdf-reading/native-reading`。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin` → BUILD SUCCESSFUL（改造后增量 3m08s）。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.Pdf*' --tests 'com.tanuki.ZoomPolicyTest'` → BUILD SUCCESSFUL，52 tests / 0 failures（PDF 相关 46 + `ZoomPolicyTest` 6）。
  - `./gradlew :app:testModernDebugUnitTest` → BUILD SUCCESSFUL，365 tests / 0 failures / 0 errors / 0 skipped（rebase 到 `main=0ba11da`，含 main 既有 306 项）；`./gradlew :app:lintModernDebug` 通过。
- 新增回归 59 项：`PdfPageCacheTest` 8（LRU、保护键、超大单页、替换记账、remove/clear、非法参数）；`PdfPageMemoryTest` 14（淘汰回收、显示中延迟回收、关闭全回收、同页替换延迟回收、touch、关闭后存入、显示标记、discard 预算移除与延迟回收）；`PdfPreloadPolicyTest` 10（当前页优先、边界、半径、大文档小窗口、非法半径；可见页 >3 时全部进入渲染计划、首尾预加载、去重/边界、计划大小有界）；`PdfMemoryPolicyTest` 6（堆比例预算上下限、单页像素上限、驻留页数联动上限、位图字节记账、512 MiB 文件限制、渲染计划 + 在途页联合预算）；`PdfJumpPolicyTest` 4（纯数字/`12/50`/`第12页` 解析、越界与非法输入、文案）；`PdfViewportPolicyTest` 10（适应宽度/整页、缩放范围、平移边界、缩放锚点、非 1× 连续放大/缩小补偿、1–5× 首尾可达、中心页判定、页间空隙）；`PdfViewportRenderPolicyTest` 7（A4 视口尺寸、未知视口回退、超大/窄/小页面、像素预算、超采样）。既有 `PdfRenderPolicyTest` 4 项与 `ZoomPolicyTest` 6 项不回归。
- 复审修复（Codex 3 条 P2）：
  - 缩放后的首尾内容进入滚动范围：按 `H×(scale−1)/(2×scale)` 增加上下边缘留白，1× 为 0；单页与多页（1/3/20 页）在 1/1.5/2/2.5/4/5× 下首尾文字均可达。补偿延迟到下一帧（新留白完成测量后）执行，避免旧滚动边界截断。
  - 纵向补偿改为 `(centroidY−H/2)×(1/oldScale−1/newScale)`；新增 2×→4× 与 4×→2× 回归，避免非 1× 起点捏合持续偏移。
  - 渲染集合改为「全部可见页 + 可见范围外首尾各 1 页预加载」；同屏 >3 页时不再长期停留在“正在渲染”。
  - 固定视口裁剪：外层阅读容器 `clipToBounds()`，缩放层不能绘制到标题栏/控制栏；该条依赖 Compose 绘制层，JVM 策略测试无法覆盖，需设备/截图验证。
  - 预留失败原子性：先计算可淘汰页总字节，确认足够才淘汰；失败不改变缓存/界面，避免部分淘汰后丢失已回收键；新增失败→释放显示页→重试成功的回归。
  - 分配前按实际驻留预留：`tryReserve` 淘汰未显示缓存页并返回键，界面在创建位图前移除；`store` 消耗预留并按实际驻留收紧，失败/取消归还；新增 LRU 已满后新计划页的峰值回归。
  - 渲染集合与内存预算联动：单页像素上限按 `renderPlan.size + 1`（含在途页）分配，受保护页总字节不超过缓存预算；上限收紧时先 `discard` 超限旧页、等待组合回收后再按新上限渲染；新增计划 + 预算联合回归（4/8/12 个可见页）。
  - 复审修复后目标测试 69 tests / 0 failures；rebase 后完整 JVM 365 / 0 与 lint 通过。
- 未执行：lint、assemble、Android 仪器/真实设备；真实大文档（≥500 页）连续滚动与内存曲线、真实加密/损坏 PDF、捏合/双击/横向平移手感、5x 文字清晰度、深色主题均未验证。编译与 JVM 策略测试不能替代设备验收。
- 已知限制：单页渲染受长边 2048、4,000,000 像素与缓存预算约束，5x 放大清晰度有限；缓存预算为堆的 1/8（24–64 MiB）；512 MiB 是产品打开上限；只读预览，不含编辑/搜索/文本选择。

## 0.1.8 发布状态（2026-11-06，只读复核）

- `v0.1.8` tag 指向 `c196bbf4d211604bc2076de450a8ed2d52ddde99`（0.1.8 发布点）；远端 `main` 已前进到 `a9aa507c06883c62048a89924384ef0a10e01470`（Wave0 PR #10/#11/#12 合并）。`artifacts/releases/0.1.8/` 六附件齐全：APK、`app-update.json`、完整源码 ZIP、原生对应源码 TAR、`RELEASE-SHA256SUMS`、`native-source-SHA256SUMS`。
- 本轮只读复核 APK：包名 `com.tanuki.modern.workspacecheck`、`versionName=0.1.8`、`versionCode=10`、minSdk26、targetSdk34、arm64-v8a；开发证书 SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`；APK 10,479,850 字节，SHA-256 `eb695a12778652075e0324c65486534dab98848f073daa14ea631291b69b146e`。公开 Release 的 `app-update.json` 与 APK 均返回 HTTP 200。
- **0.1.8 没有对应的设备测试报告。** 未发现 0.1.8 的 JVM、lint 或设备仪器测试记录；不能把 0.1.7 或更早的数字写成 0.1.8 已通过。
- 当前模拟器 `emulator-5572`：API34/ARM64、WebView `159.0.8133.0`，已安装 0.1.7/code9；任务基线记录 `files/runtime` 与 `files/engines` 为空，本轮未提权读取 release 私有目录。本轮只读查看 serial/API/ABI/WebView/已安装版本，未安装、未清数据、未运行仪器。

### 0.1.8 首轮设备冒烟（2026-11-06，android_agent-10，非完整验收）

- 独立 QA 会话 android_agent-10 在 `emulator-5572`（`Pixel_7_API_34_arm64`，API34/ARM64，WebView `159.0.8133.0`）完成：`install -r` 从 0.1.7/code9 升级到 0.1.8/code10（约 1.57s，保留数据，设备 base.apk 与发布件 SHA-256 一致）；冷启动 `LaunchState COLD`、`TotalTime 1616ms`；首启停在 Ubuntu 安装页 1/4，未执行安装；应用内浏览器加载 GitHub Release 页，WebView 正常；logcat 无 FATAL/ANR。
- 本次只覆盖安装/启动/基础 UI/WebView；Ubuntu/Node/基础工具/DSH 安装、真实模型任务、底部导航点击、真机/MIUI/低 API 未验证，不能写成 0.1.8 已验收或完整设备测试。

## 远程主机直连 SSH 切片验证（2026-11-09，android_agent-34，非设备）

- 范围：远程主机配置校验、Android Keystore AES-GCM 凭据存储、known_hosts 首次确认与变化拒绝、JSch 直连 SSH 本地端口转发、local/remote origin 状态机与失败回退、设置页连接测试。未实现中继/WebRTC、远程 DSH 启停和 Ed25519。
- 实际执行（最终代码）：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin` → BUILD SUCCESSFUL。
  - `./gradlew :app:assembleModernDebug -x buildNativeRuntime` → BUILD SUCCESSFUL，D8 正常打包 `com.github.mwiede:jsch:2.28.8`。
  - 远程分支 `./gradlew :app:testModernDebugUnitTest` → BUILD SUCCESSFUL，37 个结果文件、**229 tests / 0 failures / 0 errors / 0 skipped**。
  - 合入 `main=5fd1ab4`（安全模式 + XLSX 预览）后 `compileModernDebugKotlin` + `testModernDebugUnitTest` + `lintModernDebug` → BUILD SUCCESSFUL，65 个结果文件、**535 tests / 0 failures / 0 errors / 0 skipped**；lint 0 errors/95 warnings。
  - Review 修复后 `-PtestBuildType=debug :app:compileModernDebugAndroidTestKotlin` → BUILD SUCCESSFUL；新增 Cookie 隔离与 Keystore 设备回归已编译，未运行。
  - `./gradlew :app:lintModernDebug` → BUILD SUCCESSFUL，**0 errors / 80 warnings / 1 hint**；新增文件无 lint 告警。
  - `./gradlew -I scripts/dependency-inventory.init.gradle tanukiDependencyInventory` → 91 runtime artifacts；随后 `python3 scripts/collect-component-licenses.py` 刷新依赖许可清单。
- 第二轮 P1 复审修复（PR #29）：`removeAllCookies` 改在主 Looper 发起、IO 等待后 flush；Cookie 写入用独立串行锁、UI 读取只读 volatile，避免主线程重组与切换等待互锁；交换前由 WebView guard 停止旧文档并等待 `about:blank`，切换期间请求/导航被阻断；新增主线程并发读取、guard 失败设备回归，测试清理也改主 Looper；A→B 切换先切本地 Cookie 再撤销 A 端点，测试连接取消保留 A；`cookieReady` 门禁覆盖 WebView 加载、认证校验/token 重试、HTTP 下载与本地端点发布，失败时快速中止本地启动。新增 3 项控制器时序回归。
- Review 修复（PR #29）：Keystore 加密改为 provider 生成 IV（`cipher.init(ENCRYPT_MODE, key)` 后保存 `cipher.iv`），新增 AndroidKeyStore 设备回归；管理页 Cookie 按逻辑主机分区（本地/每台远程分别保存 header，切换前清空并恢复，失败关闭页面），新增 JVM 分区测试与真实 CookieManager 设备回归；认证校验/自动重试改绑活动端点，不再要求本地 ServiceState.RUNNING；设备测试夹具改用 `attachLocalEndpointForTesting`，移除已删除字段反射；测试连接确认对话框显示实际 SHA256 指纹。
- 新增 `RemoteHostTest` 24 项、`DshRemoteIsolationTest` 4 项：主机/端口/用户名/IPv4/IPv6/token/私钥校验；token URL 只落临时 loopback 端口并编码；配置与端点 `toString` 脱敏；SHA-256 主机指纹固定向量；本地/远程 origin 切换、本地停止保持远程、失败回退、无本地时清空端点；加密存储往返且不落明文、密文篡改不降级、清除配置/凭据/known_hosts；首次指纹确认前不认证、确认后才信任；主机密钥变化拒绝；测试连接不切换 origin 也不保存配置；失败回退中文错误且不泄露密码；隧道探测失败关闭隧道；HTTP 探测 200/302/401/500 与连接拒绝；Cookie 分区、两远程主机不串 Cookie、本地 STOPPED 不误认证、远程活动端点可认证/重试。
- 未执行：真实 Android 设备到真实 sshd、真实 Keystore 加解密、真实远程 DSH token 登录、弱网/断线、设备 UI、Ed25519、Android 仪器测试、真机。JVM 与 mock SSH 不能替代真实主机/设备验收。
## DSH 冷启动优化验证（2026-11-09，android_agent-27，非设备）

- 范围：DSH `web` 启动期只读路径缓存（`/opt/node`、`/opt/engines`、`/opt/pnpm` 与受控支持目录）与首帧前提前启动（仅 Launcher `MAIN + LAUNCHER` 冷启动；仪器测试/内部显式启动跳过；真实 `Snapshot.operationActive` 与独立更新忙碌信号拦截 STAGING/TESTING/RESTORING）；未改 PRoot 边界、官方 npm 包、DSH UI/协议。
- 实际执行：
  - `./gradlew :app:compileModernDebugKotlin :app:compileModernDebugAndroidTestKotlin` → BUILD SUCCESSFUL（含原生运行时重建；既有弃用/平台告警保留）。
  - 合并 `origin/main=0ba11da` 后 `./gradlew -x buildNativeRuntime :app:compileModernDebugKotlin :app:testModernDebugUnitTest :app:lintModernDebug` → BUILD SUCCESSFUL（2m54s）；45 个结果文件、306 tests / 0 failures / 0 errors / 0 skipped，含 `EarlyRuntimeStartTest` 17 项、`DshStartupConfigTest` 6 项及 main 的安全模式/聊天通知/XLSX 回归。
  - `./gradlew :app:lintModernDebug` → 合并后与 JVM 同次 BUILD SUCCESSFUL。
  - `node scripts/test-dsh-path-cache.mjs` → PASS，10 个场景：缓存命中、符号链接/缺失链接、符号链接+`..`交叉命中、缺失路径不缓存、非只读目录直通、异常编码回退、卸载、官方地址行卸载、超时卸载、环境变量关闭。
- 合并冲突已解决；推送后以新 head 的 Host/Android CI 为准。
- 未执行：assemble、Android 仪器/真实设备、真实 PRoot 内 DSH 启动、真机冷启动计时；Node 测试是宿主行为回归，不能替代 Android 设备与 PRoot 验证。
## DSH 运行失败分类与安全模式验证（2026-11-09，android_agent-28，非设备）

- 分支 `ao/runtime-safe-mode/root`，PR [#25](https://github.com/leezzou/tanuki/pull/25)，功能提交 `b4a6ef5`（rebase 后 `dc0494b`）；范围：新增纯 Kotlin `RuntimeFailurePolicy`，覆盖 `LAUNCH_FAILED/STARTUP_FAILED/CRASHED_EARLY/CRASHED_LATE/KILLED/NO_SPACE` 分类、连续两次 startup/early 进入安全模式、安全模式 rescue 启动参数、probation 2 分钟窗口、自动重启上限/退避、noSpace/killed 不自动重启，以及 `state/failure-state.json` 跨进程恢复。RuntimeManager/RuntimeService 接入安全模式与前端入口。
- 验证环境：`/tmp/tanuki-safe-mode` 独立 clone，基线 `2f3fac9301c7c3484df85e99091e8f63dddc0a48`；JDK17、Android SDK36/Build Tools 35；仅构建时通过临时 `/tmp/mirror.init.gradle` 使用可用 Maven 镜像，未提交、未改仓库构建配置。
- 实际执行：
  - `./gradlew -I /tmp/mirror.init.gradle :app:compileModernDebugKotlin --stacktrace` → BUILD SUCCESSFUL（7m 9s，19 tasks）。
  - `./gradlew -I /tmp/mirror.init.gradle :app:testModernDebugUnitTest --stacktrace` → rebase 前 BUILD SUCCESSFUL（1m）；37 个结果文件合计 **237 tests / 0 failures / 0 errors / 0 skipped**。
  - `./gradlew -I /tmp/mirror.init.gradle :app:testModernDebugUnitTest --tests 'com.tanuki.RuntimeFailurePolicyTest'` → BUILD SUCCESSFUL，新增策略回归 **32/32**。
- P1 复审修复：`FailureEvidence.timedOut` 在 noSpace/launch 之后、killed 之前直接返回 `STARTUP_FAILED`；就绪行已打印但 HTTP 未可用而超时也保持 `STARTUP_FAILED`；`RuntimeManager` 在超时清理时不把 143/137 当作原始退出码。新增 143/137、“Killed”、ready 行后 HTTP 超时与 ENOSPC 优先级回归。
- P2 复审修复：`PROBATION` 且上次服务活动时，进程重启一律回 `SAFE`，不再用重开 App 的墙钟时间把 `PROBATION` 提升为 `NORMAL`；服务未活动时保留试用，下次手动启动重新计时。安全模式成功不提交 `RESTORED_PENDING_CHECK`，只有 normal/probation 实际加载恢复 userdata 的启动成功后才写 verified/SUCCESS。新增长间隔重开、非活动服务、过期手动启动与 SAFE 恢复提交边界回归。
- P2 时间基准修复：日志就绪时刻用于区分早/晚崩溃，HTTP 就绪后才启动 probation 计时；`CRASHED_LATE` 现在先检查实际 probation 窗口，窗口内（如日志 t=1s、HTTP t=11s、t=126s 崩溃）回 `SAFE`，不再直接 `onStable` 转 `NORMAL`。新增延迟 HTTP 就绪回归。
- rebase 到 `origin/main=f5debf5`（含 XLSX PR #23）后复跑：`compileModernDebugKotlin`、完整 `testModernDebugUnitTest` 与 `lintModernDebug` BUILD SUCCESSFUL，40 个结果文件合计 **265 tests / 0 failures / 0 errors / 0 skipped**；`RuntimeFailurePolicyTest` 32/32。
- 新增回归覆盖：六类分类与 2 分钟早/晚崩溃边界、ENOSPC/低磁盘优先、signal/OOM 判为 killed、无致命输出退出判为 killed、连续两次 startup/early 进入安全模式、killed/noSpace/launchFailed 打断连续计数、restart 2s/4s/8s 与上限 3 次、probation 内 startup/early/killed/noSpace 回安全模式、probation 晚崩溃转 normal、人工启动重置计数、过期 probation 提升、进程重启恢复安全模式（含未就绪试用超过 2 分钟）、JSON round-trip/非法数据回退、normal/rescue 启动参数与版本注入拒绝。
- CI：PR #25 的 push run 42602010730 与 PR run 42602805776 均 success（Host scripts + handoff；Android assemble/JVM/lint）。Android CI 使用 `-x buildNativeRuntime`，其 APK 无原生 `.so`，不能用于设备验收。
- 未执行：assemble、Android 仪器/真实设备、PRoot 内实际 rescue 启动、真实 DSH 崩溃/低内存/磁盘满注入、UI 视觉与大字体/深色验证；rebase 后 `lintModernDebug` BUILD SUCCESSFUL。JVM 策略测试不能替代真机运行与恢复验收。
- 未验证项：真机崩溃与低内存、真实磁盘满、真实插件配置导致启动失败、安全模式与用户数据的实际隔离效果。PR/独立 Review/合并未授权或未完成。

## 原生界面切换验证（2026-11-09，android_agent-33，非设备）

- 范围：新增“官方界面 / 原生界面”开关；默认官方；原生只读页通过官方 DSH `session/list`、`session/projections`、`session/page` 读取会话与文本消息；仅显示 append-origin（`surfaceOp=append`）且 `source.kind=user` 的文本；列表接口失败自动回退官方界面并保留用户偏好；切换不重启 DSH、不重建 WebView、不修改官方数据。
- 分支/基线：`ao/ui-switch/native-ui`，已 rebase 到 `main=0ba11da`（PR #24 PDF、PR #27 cold-start、PR #23 XLSX、PR #25 runtime-safe-mode、PR #22 chat-notify 合并后）；rebase 后为单一提交，代码无冲突，文档保留 PDF/cold-start/XLSX 记录。
- 实际执行（rebase 后，`/tmp` clone；跳过 `buildNativeRuntime`）：
  - `./gradlew :app:testModernDebugUnitTest -x buildNativeRuntime` → BUILD SUCCESSFUL，393 tests / 0 failures / 0 errors / 0 skipped。
  - `./gradlew :app:lintModernDebug -x buildNativeRuntime` → BUILD SUCCESSFUL。
  - 新增 `DshUiSwitchTest` 10 项：默认官方、原生需运行、回退不改偏好、`/connect` 同 token、拒绝非 loopback/坏 method、官方信封、端点脱敏。
  - 新增 `DshNativeControllerTest` 6 项：原生通知目标冷启动、已加载页面替换选择、目标不在列表仍可见、原生列表失败保留目标给官方回退、当前会话通知强制重读历史、通知决策+分发集成。
  - 新增 `DshNativeApiTest` 12 项：会话标题/切点、projection 仅 sequenced、只取 append-origin 文本/过滤 replace 与注入上下文、业务错误不回显、Cookie 提取、`rpcId` 关联、本地合成服务器验证端点顺序与 Cookie 只发 `/api`、404 错误不含 token、延迟认证期间 reset 不阻塞且旧 Cookie 不发布、reset 后旧 401 不复活、延迟 401 期间新请求不被旧请求清 Cookie。
- 通知点击：原生偏好下目标交给 `DshNativeController.openSession()`，不依赖 WebView 是否连接；官方模式仍走现有 WebView 路由。
- P1/P2 修复：认证网络 I/O 移出 monitor，`reset()` 只短暂持锁并按代次拒绝旧 Cookie 发布；401 重试必须属于当前代次；消息按官方 append-origin 语义过滤。
- 未执行：assemble、仪器测试、真实设备、真实 PRoot 内 DSH 与 WebSocket/审批/发送。最终 head CI 与独立 Pi Review 以 PR 页面为准。

## 原生审批与工具调用验证（2026-11-10，android_agent-45，非设备）

- 范围：在原生 DSH 界面补齐审批/权限请求与工具调用卡片；官方 DSH `0.2.1-rc.5` 的 `approval/request` waterfall 经 `/api/remote.mux` `$events` 流读取，经 `POST /api/$events/result` 回传 `allowed-once`/`rejected`；工具卡片来自 `session/page` 的 `tool/call`、`tool/result` 与 `meta.diffs`。分支 `ao/tool-approval/root`，基线 `origin/main=0555c3c`，已合入 `main=bc802cf`，PR [#41](https://github.com/leezzou/tanuki/pull/41)；不改官方 npm 包、不写 DSH 数据、不合并/发布。
- 归属边界：`DshNativeApi.kt`、`DshNativeController.kt`、`DshNativePage.kt`、`MainActivity.kt` 由 android_agent-42 独占，本切片已从这四个文件撤回改动；新增文件为 `DshApprovalProtocol`、`DshWebSocketClient`（临时，待收敛到 42 transport）、`DshApprovalSession`、`DshToolTimeline`、`DshApprovalController`、`DshApprovalPanel`、`DshToolCard`。42 接线清单见 [原生界面文档](NATIVE-UI.md)。
- Review 修复（8 项）：
  - P1 审批认证改用独立 `interactions=answer` Peer；只读列表继续 `none`；假服务器改为断言 `answer`。
  - P2 收到审批后按 `request.sessionId + callId` 异步读取该审批所属会话的工具调用；历史后到用 `updateTool(sessionId, tool)` 更新参数/风险，再按本次运行记忆决定自动回答；新增非当前会话与“审批先到、历史后到”回归。
  - P2 有“记住的选择”时面板保持可见，保留“清除记住的选择”入口；新增纯状态回归。
  - P2 断线时清空 answering 代次标记；旧回答退出按代次校验，不误伤重连后的卡片；新增回答中断线后重连回答回归。
  - P2 WebSocket 握手阶段设置可关闭的有界读超时，先发布 socket，握手完成后再切长期流；新增“接受 TCP 但不返回 Upgrade 头”和“握手中 close()”回归。
  - 额外安全：未知/非法 `toolName` 显示“未知审批”，只能拒绝，不能按记忆自动允许；新增协议与控制器回归。
  - P2 认证失效：401/403 不再用新 Cookie 回答旧 clientId；断开并提示重连，由新 `/connect` 创建新 Peer；假服务器按每次连接分配独立 Peer 并校验回答归属。
  - P2 重连查询：`lookupTokens` 按代次去重，新流就绪/重放同一 eventId 时重启 `lookupPending` 查询；旧结果丢弃，避免永久“正在读取参数”。
  - P2 非审批 waterfall：`user-questions/request` 等回 `outcome.kind=next`，不产生审批卡片、不静默吞。
- 新增 JVM 回归 48 项：`DshApprovalProtocolTest` 12、`DshToolTimelineTest` 9、`DshWebSocketTest` 7、`DshApprovalSessionTest` 6、`DshApprovalControllerTest` 14。覆盖 ready/waterfall/cancel/error 帧、字段白名单、`interactions=answer`、官方回答信封、风险分级、本次运行记忆、未知类型拒绝、工具运行/成功/失败/替换/孤儿/截断、命令/diff/文件路径、RFC6455 Accept/掩码/握手超时/大小上限、本地合成 HTTP+WebSocket 服务器的 `/connect`→`$events`→`$events/result` 顺序、401 断开重连/独立 Peer 与非审批 waterfall 回 next。
- 实际命令（worktree 内 `source scripts/ao-worktree-env.sh` 后）：
  - `./gradlew :app:compileModernDebugKotlin -x buildNativeRuntime --console=plain` → BUILD SUCCESSFUL。
  - `./gradlew :app:testModernDebugUnitTest -x buildNativeRuntime --console=plain` → BUILD SUCCESSFUL，**691 tests / 0 failures / 0 errors / 0 skipped**（80 个结果文件；0.1.10 基线 535 + 本切片 48 + PR #34 的 23 + PR #35 的 19 + PR #36 的 23 + PR #38 的 43）。
  - `./gradlew :app:lintModernDebug -x buildNativeRuntime --console=plain` → BUILD SUCCESSFUL，**0 errors / 97 warnings / 1 hint**（存量弃用/可读性告警）。
  - `./gradlew :app:assembleModernDebug -x buildNativeRuntime --console=plain` → BUILD SUCCESSFUL（仅打包验证，未安装）。
- 未验证：真实 Android 设备/模拟器上的原生审批卡片布局、深色主题、大字体、长参数/长 diff、输出折叠与滚动；真实 PRoot 内 DSH `/connect`、`/api/remote.mux` WebSocket、审批 waterfall、`$events/result` 回答、401 Cookie 失效、服务重启与安全模式 rescue；远程 SSH 隧道后的审批流；通知点击后待审批列表过滤；Android 仪器/真机未执行。以上不能计为设备通过。

## XLSX 应用内原生预览验证（2026-11-09，android_agent-32，非设备）

- 范围：新增 `XlsxWorkbookParser` 只读 OOXML 解析（workbook/rels/sharedStrings/styles/sheet）、`XlsxValueFormatter` 显示格式、Compose 原生表格 `XlsxTablePreview`、`FileKind.XLSX` 分类/入口与 `WorkspaceFileViewer` 接线。基线 `main=2f3fac9301c7c3484df85e99091e8f63dddc0a48`，分支 `ao/xlsx-preview/xlsx-native-preview`，未引入第三方 XLSX 库，不依赖 LibreOffice/外部 App。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin --console=plain` → BUILD SUCCESSFUL。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.Xlsx*' --tests 'com.tanuki.WorkspaceFileKindTest'` → BUILD SUCCESSFUL，30 tests / 0 failures。
  - `./gradlew :app:testModernDebugUnitTest --console=plain` → BUILD SUCCESSFUL，233 tests / 0 failures / 0 errors / 0 skipped。
  - `./gradlew :app:lintModernDebug` → BUILD SUCCESSFUL。
- 新增回归（28 项）：`XlsxWorkbookParserTest` 18 项（多 sheet 顺序；共享/内联/布尔/错误/数字/公式缓存值；字体/填充/边框/对齐；列宽/行高/合并/冻结；行列与单元格预算截断；非 zip、缺 workbook、坏 XML 中文错误；条目数/总解压/单条目上限；谎报解压大小的 zip bomb 实际读取上限；共享字符串数量与总文本预算；路径穿越与外部链接拒绝；包内绝对路径；DOCTYPE/深层 XML/未定义实体；1904 日期与默认样式索引；空表；多表合并区域共享单元格预算；共享/内联/公式缓存字符串中的标准实体与数字引用）；`XlsxValueFormatterTest` 4 项（通用数字、千分位/小数/百分比、1900 闰年与 1904 日期时间、布尔）；`XlsxPreviewPolicyTest` 5 项（列字母、缩放 clamp/步进、列宽行高边界、按视口/缩放收缩冻结区、单元格字号换算）；`WorkspaceFileKindTest` 增补 `.xlsx` 与 `.xls`/`.xlsm` 边界。
- 保真边界：支持多工作表、行号/列标表头、冻结行/列、列宽/行高、合并单元格、基础字体/填充/四边边框、水平/垂直对齐、数字/百分比/日期/时间/布尔/错误值与公式缓存值、1904 日期系统。明确不支持图表、宏、透视表、外部链接、图片、复杂条件格式、隐藏行列、主题色、富文本多字体和公式重算；长文本单行省略；跨冻结列的合并按边界裁剪，跨行边框为近似。不宣称完整 Excel 兼容。
- 安全上限：归档 64 MiB、条目 4096、总解压 256 MiB、单条目 32 MiB（并按实际解压字节复核）、sheet 32、行 2000、列 128、单表 40000 单元格、全簿 120000 单元格、共享字符串 50000 条/400 万字符、单元格文本 2000 字/全簿 800 万字、XML 深度 64、合并区域 4096、合并数量 4096，合并生成的起点/covered 占位也计入单表/全簿单元格预算；标准实体/数字引用保留；冻结区按实际视口与缩放收缩，无法容纳的冻结行列回到滚动体；单元格字号按样式磅值与缩放显示；拒绝 DOCDECL、未定义实体、`..`/绝对越界路径与外部工作表链接。
- 未执行：lint、assemble、Android 仪器/真实设备、真实 Excel/WPS 文件、真机大表滚动/冻结/缩放与深色主题、性能与内存实测。编译与 JVM 不能替代设备验收。

## 后台更新检查验证（2026-11-09，android_agent-24，非设备）

- 范围：Tanuki APK 每 30 分钟检查 GitHub `app-update.json`；DSH 每 24 小时检查 npmmirror（失败回退官方 npm）；两份状态独立持久化；同版本通知去重；前台徽标与手动检查保留。未改 DSH 下载/安装逻辑。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin --stacktrace` → BUILD SUCCESSFUL（3m36s，19 tasks）。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.BackgroundUpdateChecksTest'` → BUILD SUCCESSFUL，21 tests / 0 failures。
  - `./gradlew :app:testModernDebugUnitTest --stacktrace` → BUILD SUCCESSFUL，174 tests / 0 failures / 0 errors / 0 skipped（27 个结果文件）。
- 新增回归：`BackgroundUpdateChecksTest` 23 项，覆盖 30 分钟/24 小时间隔与唯一任务名、12 秒超时范围、APK 版本选择与同/低版本不误报、APK/DSH 状态不可串读、镜像成功不访问官方、镜像损坏/网络失败回退、双源失败保留最近结果并记录错误、成功清除错误、SemVer 预发布比较、同版本只通知一次、最小查询间隔、CHECKING 不持久化、损坏状态回退、手动旧结果不覆盖较新后台快照（APK/DSH 两条链路）。
- P2 复审修复 1：手动检查同步从 Activity `LaunchedEffect` 移到检查完成事件（`ApplicationUpdateManager`/`UpdateManager` 回调），并携带检查开始时间；`applyManualApk`/`applyManualDsh` 拒绝早于后台 `lastCheckedAt` 的旧结果。新增“手动旧结果 → 后台新结果 → Activity 重建”APK/DSH 两条链路回归。
- P2 复审修复 2：APK 的 `evaluateApk`、`decodeApk`、`apkFailure` 全部只按 `versionCode` 判定，允许同 `versionName`、更高 code 的覆盖更新；新增成功 round-trip 与失败保留回归。
- P2 复审修复 3：`ApkUpdateCheckRepository` 初始化时用当前 `BuildConfig.VERSION_NAME/VERSION_CODE` 重算 `available`，保留远端 latest 与 `notifiedVersion`；新增“旧快照 → 同包覆盖升级 → 离线启动不误报”回归。
- P2 复审修复 4：新增 `rebaseDshSnapshot`；`DshUpdateCheckRepository` 初始化及 `RuntimeManager.state.dsh` 变化时只按当前安装身份重算 `installedVersion/available`，保留 latest、lastCheckedAt、source 与 notifiedVersion，不联网、不回放手动候选。新增“发现新版→安装该版→离线重启”和“远端仍有更高版时徽标保留”回归。
- Rebase：2026-11-09 rebase 到 `origin/main=9b32051`（PR #18 DSH 已安装版本管理），解决 `AGENT-STATE`/`CURRENT.json` 冲突；rebase 后 `compileModernDebugKotlin` 与完整 JVM 复跑通过，174 tests / 0 failures（既有 151 + 新增 23）。
- 未执行：lint、assemble、Android 仪器/真实设备、真实 GitHub/npmmirror/npm 请求、WorkManager 实际触发/重启恢复、Android 13 通知权限与展示、深色/大字体 UI。编译与 JVM 不能替代设备与真实网络验收。

## DSH 安装提速与国内镜像验证（2026-11-09，android_agent-25 收尾，非设备）

- 范围：PR #20 的 DSH 锁快速路径、npmmirror 优先生成/官方核验锁、镜像归档映射、404/429/5xx 换源与退避、Range/206 续传、8–16 自适应并发、降目标后 worker 退休；rebase 到 `main=6136451`，同时保留 #19 后台更新检查。
- 实际执行：rebase 后 `:app:compileModernDebugKotlin` 与完整 `:app:testModernDebugUnitTest` → BUILD SUCCESSFUL，205 tests / 0 failures / 0 errors / 0 skipped。`NpmAdaptiveWorkerPoolTest` 升降档 2/2；目标 Npm/Download 回归 61 项通过。
- 未执行：真实 Android/PRoot DSH 首次安装、弱网/镜像 404/429 注入、4000 包端到端吞吐、lint/assemble/仪器/真机；独立 Review 未触发。

## DSH 聊天通知验证（2026-11-09，android_agent-29，非设备）

- 范围：官方 `/api/remote.mux` `$events` 旁路（`api-session/status`、`api-session/error`、`approval/request`、`user-questions/request`）；回合完成/等待确认/错误/权限请求分类；session + DSH 版本 + event 去重；前台且对应会话可见时抑制；Android 13 权限、`dsh-chat` 渠道、group/summary、设置入口、点击打开会话；通知正文固定最小文案。基线 `main=2f3fac9`。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle :app:compileModernDebugKotlin` → BUILD SUCCESSFUL（首次约 4m29s）。
  - `:app:testModernDebugUnitTest --tests 'com.tanuki.ChatNotificationPolicyTest' --tests 'com.tanuki.ChatNotificationRoutingTest' --tests 'com.tanuki.DshChatProtocolTest'` → BUILD SUCCESSFUL，18 tests / 0 failures。
  - `:app:testModernDebugUnitTest` → BUILD SUCCESSFUL，223 tests / 0 failures / 0 errors / 0 skipped（39 个 XML 结果文件；既有 205 + 新增 18）。
  - `:app:lintModernDebug` → BUILD SUCCESSFUL（约 4m44s）。
  - 抽取注入脚本后 `node --check` → OK；用合成 Fake WebSocket 发送 status true/false、error、approval、question 五帧 → `JS_BRIDGE_TEST_OK 5`，原生消息未包含合成的 `secret` 工具名/错误文本/消息内容，脚本未读取 `innerText`/`textContent`/localStorage。
- 新增回归：`ChatNotificationPolicyTest` 10 项（首次 false 基线、true→false、重复 false、同/异会话前台抑制、后台、版本/会话/事件去重、旧通知未清除时新事件仍提醒、权限/渠道/用户开关、Android<33、非法 id、状态文案）；`ChatNotificationRoutingTest` 4 项（同会话跨进程稳定 tag/id、不同会话 Identity、子通知可再次提醒/摘要静默、非法 id）；`DshChatProtocolTest` 4 项（四类事件、running 补种、非法载荷、脚本只读边界与打开会话函数）。
- Review 修复回归：`node scripts/test-chat-session-open.mjs` → `CHAT_SESSION_OPEN_TEST_OK`，覆盖侧栏初始收起、保留非空搜索且当前为其他会话、通过官方清除入口解除搜索过滤、只展开一次、异步选中前不谎报成功、已选中目标与非法 id；Host CI 已新增该步骤。假 DOM 只有在搜索清除且分组展开后才为目标 id 返回会话行。
- PR #22 GitHub Actions `verify`：Host checks 与 Android build+JVM+lint 均 pass。首轮 Android 唯一失败为既有 `NpmAdaptiveWorkerPoolTest` 并发时序（非本轮代码），重跑通过；Review 修复提交 `21cc811` 与搜索过滤修复提交 `462d266` 的 Host/Android 两 job 均全绿，未修改该并发测试。
- rebase 到 `main=5fd1ab4`（含安全模式 PR #25 与 XLSX PR #23）后，在 `/tmp/tanuki-chat-notify` 复跑 `:app:compileModernDebugKotlin`、完整 `:app:testModernDebugUnitTest` 与 `:app:lintModernDebug` → BUILD SUCCESSFUL，283 tests / 0 failures / 0 errors / 0 skipped；聊天通知 18 项与安全模式 32 项、XLSX 28 项共存。
- 未执行：assemble、Android 仪器/真实设备、Android 13 权限弹窗与通知展示、group/summary/渠道设置、点击通知切会话、同会话新事件再次提醒的设备声音/振动、真实 DSH WebSocket、后台/息屏送达、MIUI/其他 ROM、DSH 升级后事件表/页面属性复核。编译/JVM/lint 不能替代设备与 ROM 验收。

## DOCX 应用内原生预览验证（2026-11-09，android_agent-31，非设备）

- 范围：把 DOCX 纯文本提取替换为 Compose 原生只读分页预览；新增 OOXML 解析（document/styles/numbering/rels/media）、样式/列表/表格/图片/页面设置、安全上限、纯 Kotlin 分页与图片策略、JVM 回归。基线 `main=2f3fac9301c7c3484df85e99091e8f63dddc0a48`，已 merge 到 `main=f5f3bf3`（含温控 PR #21、XLSX 预览 PR #23、运行时安全模式 PR #25、聊天通知 PR #22、冷启动 PR #27、PDF 阅读 PR #24 与原生界面 PR #26），分支 `ao/docx-preview/root`，PR [#28](https://github.com/leezzou/tanuki/pull/28)；不改官方 DSH UI、不引入运行时文档库。
- 实际执行：
  - `source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin --console=plain` → BUILD SUCCESSFUL。
  - `./gradlew :app:testModernDebugUnitTest --tests 'com.tanuki.Docx*'` → BUILD SUCCESSFUL，80 tests / 0 failures / 0 errors / 0 skipped（`DocxDocumentReaderTest` 25、`DocxSecurityTest` 22、`DocxPaginatorTest` 8、`DocxLayoutPolicyTest` 25）。
  - `./gradlew :app:testModernDebugUnitTest`（rebase 前）→ BUILD SUCCESSFUL，260 tests / 0 failures / 0 errors / 0 skipped。
  - merge `main=f5f3bf3` 后 `./gradlew :app:compileModernDebugKotlin :app:testModernDebugUnitTest` → BUILD SUCCESSFUL，494 tests / 0 failures / 0 errors / 0 skipped（main 424 - 旧 DOCX 文本测试 10 + 新增 80；测试 XML 位于 `app/build/test-results/testModernDebugUnitTest/`，不提交）；`lintModernDebug` BUILD SUCCESSFUL。
- 新增回归覆盖：样式 basedOn/docDefaults/标题回退/直接格式覆盖与 `w:b w:val="0"`、字符样式、多级编号与 `%1.%2`/bullet/样式级 numPr、表格 grid/跨列/底纹/表头/单元格多段、DrawingML 与 VML 图片、外部/缺失/穿越关系、纸张尺寸与边距、page break/pageBreakBefore、损坏/截断 zip、缺少正文、坏 XML、DOCTYPE、未定义实体、路径穿越条目、条目数/归档大小/单条目/总解压/实际解压上限、XML 深度/元素上限、文字截断、宏/页眉/脚注/嵌入对象提示，以及分页装箱、页面几何/字号比例、图片采样/显示/像素预算、单元格预算/分段、超高表格行限制。
- 本轮失败与修复：XML 本地名被统一小写导致 `pPr/sectPr/gridCol` 等失配（已改为保留 OOXML 大小写）；分页 gap 测试期望错误（已修正）；`DocxParagraph`/`DocxTable` 作为顶层类型引用错误（实际为 `DocxBlock` 嵌套类型）；早期对文本切片使用 `wrapContentHeight(unbounded = true)`，现已由“复用 `TextLayoutResult` + 按页合并绘制”替代，避免每行重新排版整段；表格单元格渲染 padding 与测量宽度统一；rebase 冲突保留 DOCX 与 XLSX 两个查看器分支，并合并 runtime 安全模式、聊天通知、冷启动与 PDF 文档，重新生成交接印章。Review P1/P2 修复：Bitmap 清理捕获 effect 快照；文本切片改为复用已测量布局并逐页合并、长段落按 8,000 字有界分段；表格列宽用 Long 求和并限制正文宽度；页首 gap 清零；渲染预算在行循环内生效并反馈截断；单元格段落共享原子预算并按 8,000 字分段，单元格内容高度限制在页面内容高度内，表格行高在创建 Compose 尺寸约束前 clamp；宽屏居中留白移到纸张宽度约束之外，页面按完整测量宽度绘制；超高单元格按已测量行边界保留可见文本前缀；极小视口框架至少容纳最小纸张宽度。
- 未执行：assemble、Android 仪器/真实设备、真实 Word 复杂样本、双指/横向滚动与深色主题、超大文档性能、低 API/真机。lint 与 JVM/编译不能替代设备与真实样本验收。

## F1 文件查看器内置预览验证（2026-11-06，非设备）

- 范围：`FileKind` PDF/DOCX/DOC 映射；PDF `PdfRenderer` 分页/缩放；DOCX `ZipFile`+`XmlPullParser` 文本提取与上限；图片/PDF 共享 `Zoomable` 的手势策略。基线 `main=cff09a3`，分支 `ao/tanuki-android-dsh/workspace-file-preview`，PR [#16](https://github.com/leezzou/tanuki/pull/16)。
- 实际执行：`source scripts/ao-worktree-env.sh && ./gradlew :app:compileModernDebugKotlin :app:testModernDebugUnitTest` → BUILD SUCCESSFUL，126 tests、0 failures、0 errors、0 skipped。新增 `WorkspaceFileKindTest` 2 项、`ZoomPolicyTest` 6 项、`DocxTextExtractorTest` 10 项、`PdfRenderPolicyTest` 4 项；DOCX 测试用合成 zip 覆盖多段/空段/换行/制表/标准实体/数字字符引用/CDATA、DOCTYPE 拒绝、未定义实体拒绝、文本截断、单条目与总解压超限、缺正文、损坏 zip 和坏 XML。PR #16 两轮 P2 将读取改为 `nextToken()`，使 `DOCDECL` 可被观察并拒绝，并让 replacement text 为 null 的 `ENTITY_REF` 返回中文格式错误；两项回归均通过。
- 未执行：lint、assemble、Android 仪器/真实设备、真实加密或损坏 PDF、真实复杂 DOCX、深色主题与手势实机验证。编译通过和 JVM 策略测试不能替代设备验收。

## 本轮研发治理验证（2026-11-06，W7，非产品测试）

- 用户要求治理研发规范与合并前门禁，不开发产品功能：最小修改 `AGENTS.md`，新增编排/QA/经验/代码规范文档和只读 `check-development-gates.py`，接入 Host CI，并更新状态/交接。
- 实际执行与结果：
  - `python3 scripts/test-development-gates.py` → 24 tests OK；覆盖旧 SHA、缺 review、空/排队/失败/跳过 checks、QA 漏项/错 SHA/同 session/未知 session/失败步骤/无 Android 步骤、跨仓库 PR、head 变化、纯文档豁免和有效 QA 证据。
  - `python3 scripts/check-development-gates.py --pr 12 --session android_agent-6` → exit 1（`PR 不是打开状态`）；用真实 `gh`/`ao` 只读 CLI 验证已合并 PR 被保守拒绝。
  - `python3 scripts/check-handoff.py --record …`、`python3 scripts/check-handoff.py`、`python3 scripts/check-publication.py --git` → 见 W7 交接/PR 的最终输出。
- 本轮没有构建 APK、没有运行 Gradle/JVM/lint/Android 仪器或设备测试；没有真实 open PR 的完整门禁通过样例。历史数字只作范围参考。
- W8 的只读核查与 host mock 结果记录在 [W8 报告](DEVELOPMENT-HISTORY.md#20261106-1357-android-qa-readiness-audit)；其 `device-preflight.py` 已随 PR #13 合并为 `b2a018d`，但未在真实设备执行，不能算 Android 验收。

## W1 文档门禁验证（2026-11-06，历史记录，未在本轮复跑）

- 用户要求恢复 `docs/AGENT-STATE.md`、`docs/TEST-REPORT.md`、`docs/handoffs/CURRENT.json`，修复 `check-publication.py --git` 的 20 个断链，并新增 `docs/INTERFACES.md`；只改 docs，不改产品代码。
- 实际执行与结果：
  - `python3 scripts/check-handoff.py --record <W1记录>` → 通过，刷新 `CURRENT.json`。
  - `python3 scripts/check-handoff.py` → 退出 0（`Handoff current`）。
  - `python3 scripts/check-publication.py --git` → 0 findings；证据：修复前 20 findings，修复后 0。
  - `git diff --stat` → 只包含 `docs/` 文件。
- W1 当时没有构建 APK、没有运行 JVM/设备/lint，也没有复跑下列任何历史测试；历史数字只作范围参考。

## PR #8 浏览器输入线程修复（2026-11-05，历史记录，未在本轮复跑）

- 修复 InputConnection 在输入法后台线程回调时直接触发 WebView 输入导致的主线程断言闪退；六种被拦截输入先同步转投主线程做授权判断，主线程直接调用不排队，后台最多等待 500ms，超时/中断拒绝本次输入并取消排队判断。
- 历史记录：97 JVM 通过（0 失败/错误/跳过），lint 0 错误/71 警告/1 Hint；新增 6 项及 16 项关联设备用例通过，最终设备共 22 项（含 `AgentBrowserControlTest` 14 项与 `BrowserTabLifecycleTest` 2 项，70.441 秒），环境为 Pixel_7_API_34_arm64/emulator-5554、API34/ARM64/WebView159。
- 上述均为历史记录，未在本轮复跑；0.1.8 合并了该修复，但没有随 0.1.8 的独立设备测试报告。实现边界见[浏览器工作区](BROWSER-WORKSPACE.md)。

以下章节均为历史记录，未在 2026-11-06 本轮复跑。

## 历史：视频控制与DSH手机文件独立写许可（2026-11-05，当时debug）

- 用户最终更正为“默认给读权限，写权限需要专门给”。实现与范围见[项目存储](WORKSPACE-STORAGE.md)：真实共享卷不直接绑定Ubuntu，DSH通过受管手机文件Skill/原生RPC默认读取；原生本次写许可可撤销，停止或重启恢复只读，旧请求及异步权限回调不能借用新运行期许可。官方DSH审批/沙箱设置未变。
- 最终串行modern debug/app-test/JVM/lint构建1分53秒、86任务通过；**104 JVM，0失败/错误/跳过；lint0错误/79警告/1Hint**。另客户端13项宿主HTTP/CLI回归通过（1.041秒，零失败/取消/跳过），包含分块、版本冲突不重试覆盖、20/120秒有界超时及不输出能力凭据。
- 最终验证APK为workspacecheck、debuggable=true、0.1.7/code9、min26/target34、ARM64，14,813,669字节，SHA256 `6d2a91ff4ae1e075446c07836a61790fe982b77d220fcc4ff5cf54417fe5bf3e`，沿用开发证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`；配套test APK实际target独立核验后install-r。不把它当新release，已交付0.1.7六附件保持原样。
- 按方法去重，**48个不同目标设备用例最终通过，无跳过**。复用Pixel_7_API_34_arm64/emulator-5572、ARM64/API34；最终47项授权组44过/3败（137.269秒），原样3项复查2过/1败（26.135秒），无权限单项通过（0.143秒）。仅修正视频测试的滑块动作节点等待/定位及不同目标选择，app-test/lint重建1分10秒通过，产品APK SHA保持不变；视频整类3项通过（12.688秒）。两项旧UI原样复查通过，首败原因未定位；不能称首组全绿。
- 实测默认只读、独立原生确认/取消/撤销、重启失效及旧runId拒绝、提交中撤销、真实Socket延迟旧请求体、文件版本冲突保护及无系统权限拒绝；视频核对封面中心真实像素、0.5/1.5原生播放速度、真实进度跳转/边界、暂停与播放全屏的同View/同MediaPlayer及系统栏恢复、暗色窄屏大字。浏览器/DSH WebView全屏关联回归通过；DSH页面和RUNNING状态仍为合成，不是实际模型任务。安装前无node/proot/apt/dpkg/仪器或真实任务；仅用UUID共享目录/工作区与合成媒体，宿主在仪器结束后恢复MANAGE AppOp default，无卸载/清数据/wipe/快照恢复。
- 首轮测试编译因ACTION_SET_PROGRESS引用位置错误失败，修正为AccessibilityAction常量后成功。设备首轮权限11项和无权限单项通过；关联UI34项33通过/1失败：暂停后MediaPlayer返回native speed=0。修复为独立保存所选倍速、恢复播放重设参数；测试暂停时断言未播及UI选择，真实播放再核对原生速度，不改造原生getter伪造结果。随后静态发现延迟请求体跨重启可能借用新写许可，补逐请求/逐操作有效性检查与真实Socket回归。最终进度测试先前只按可见标签提交动作并稳定返回false，改为等待启用且承载SetProgress的局部节点、选择不同目标后，保留真实原生跳转断言并通过；不能据此确定原false是标签层、时序还是目标等值。未将此前测试改写成全绿。
- 本机Ubuntu和Node均不存在，`PhoneFileGuestClientTest#existingUbuntuNodeClientReadsAndRequiresNativeWriteGrant`只新增/编译，**未运行**；不自动下载环境，不计跳过为通过。未验真实Ubuntu/DSH/模型任务、真机/MIUI、低API权限弹窗、SD/USB实物、更多媒体编码及长期压力。API Key保存继续用户暂停。旧系统异步回调仅静态核对与通用runId回归，不能称API29设备验收。

实际构建与宿主命令：

```bash
./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug
node scripts/test-phone-client.mjs
```

最终目标设备集合（完整类名前缀`com.tanuki.`）为：PhoneFileAccessTest整类5、PhoneStorageAccessTest整类4、PhoneFileServiceTest除noSystemStorageGrantMeansNoPhoneReadOrWrite的4项；WorkspaceVideoPresentationTest整类3、WorkspaceFileManagerTest整类12、WorkspaceStorageTest整类8；FilesBrowserPresentationTest的fileEditingCopyPickerAndSelectionWorkThroughActualActivity、fileControlsRemainReachableInDarkThemeAtTwoHundredPercent、runningFilePageKeepsBrowsingTextAndTransferActionsAvailable、textViewerCanReadPastEditorLimitAndUnknownFilesOfferOpenWith、phoneLocationExplainsPermissionAndLoadsGrantedVolume、audioFileOpensWithNativePlaybackControls、largeDirectoryUsesLatestFilterAndNeverShowsPreviousDirectoryResults；BrowserWorkspacePresentationTest的fullscreenRoundTripsRestoreChromePositionWithoutReload、newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument、emptyBrowserCanExitFullscreenWithoutFocusingAMissingAddressField；SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload。无系统授权方法在宿主恢复MANAGE AppOp default后单独运行，不在仪器中改AppOp中断自身。

## 历史：0.1.7文件管理发布候选验证（2026-11-05）

- 用户明确确认0.1.7，并要求push新分支后由用户合PR/发布。已fetch main/1024eeb（用户合入PR #6），其完整树等于原016发布分支，保留本地改动创建feature/live-file-manager-017。公开Atom/016更新清单、设备及本地最高code8，本次9；同workspacecheck开发证书，non-debuggable、ARM64、min26/target34。不是生产签名。
- 候选10,424,304字节，SHA256 `aaf92f12bdd407bfa7a9b27be6634d6308a1cc594d43e0accfc63cb0f5ab34ca`，证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。实际APK/测试target、版本/SDK/非debug/签名独立核验，固定副本用于测试与最终verified封装；不因推送后的AGP提交号元数据重编另一份APK。
- 独立release/app-test、release JVM/lint单次Gradle3分2秒、95任务成功；**100 JVM，0失败/错误/跳过；release lint0错误/75警告/1Hint**。另49宿主项（发布18、工作流12、公开19）全通过，分别0.576/12.011/2.416秒；不混算下节debug结果或前轮release97项。
- 复用Pixel_7_API_34_arm64/emulator-5572，旧debug code8先种合成私有标记单项通过（0.007秒），核身份后仅install-r覆盖同证书code9/app-test。宿主在仪器外暂时allow共享存储，运行下节44个文件目标，再加ApplicationUpdateNative3与ApkInstallAccess5，带verifyUpgradeMarker=true；**OK (52 tests)，66.258秒，无失败/跳过/中断**。原标记读回后清理，实际系统安装器预读/只读授权回收与provider隔离通过，没有点击系统安装器最终安装确认。结束后宿主恢复原MANAGE AppOp default，无真实任务被停止。
- 本轮release这52项首跑全过；下节debug曾失败的路径/夹具与旧环境下载失败记录均保留，不改写历史。手机卷使用自有UUID Downloads文件，SAF真实往返、视频真实播放时钟推进；RUNNING场景仍为合成状态/并发文件回调，不冒充真实DSH/模型任务。
- 本次无新增依赖，原生对应源码按固定构建来源封装。旧0.1.6六附件及其RELEASE/native清单只读复核匹配、不改写。未验真机/MIUI/低API、SD/USB实物、真实账号/模型/完整环境升级及更多媒体编码；API Key保存继续暂停。由用户自行合并与发布，不直推main/tag/上传Release。

实际release命令：

```bash
./gradlew -PtestBuildType=release -PdevelopmentReleaseSigning=true \
  -PtanukiVersionName=0.1.7 -PtanukiVersionCode=9 \
  -I scripts/workspace-verification.init.gradle \
  :app:assembleModernRelease :app:assembleModernReleaseAndroidTest \
  :app:testModernReleaseUnitTest :app:lintModernRelease
```

## 历史：运行中浏览、手机存储与多格式文件查看（2026-11-05，当时debug）

- 产品改动及实际命令归于本节与[项目存储](WORKSPACE-STORAGE.md)。独立workspacecheck、debug 0.1.6/8、min26/target34、ARM64；本次不是发布。APK 14,916,433字节，SHA256 `c386a91a682c1797f32a47235ff9301d9e51732087b4c3770f088db09a622100`。
- 本轮新跑modern debug/app-test构建、100项JVM（0失败/错误/跳过）、lint0错误/75警告/1Hint。初次provider可空返回编译失败，修正后构建通过；末次产品构建2分45秒，测试夹具收尾编译/lint1分2秒。无新增依赖；专用只读provider、权限maxSdk/legacy在实际APK核验。
- 复用Pixel_7_API_34_arm64/emulator-5572，API34，明确无真实任务。按最终方法集合去重 **44个目标设备方法最终通过**：WorkspaceFileManager12、WorkspaceStorage8、FilesystemSemantics前2个合成方法、LiveProjectTransfer10、PhoneStorageAccess3；FilesBrowserPresentation的2个原文件方法和5个新增方法、WorkspaceVideoPresentation1、FileTransferPresentation1。不含浏览器无关方法和完整guest环境安装用例；不是前轮release57项或首轮全绿。
- 首批36项有24过/9败后权限恢复导致仪器中断。8败与新增导出路径未统一Android `/data/user/0` / `/data/data`别名及派生断言有关，已修正；旧完整环境原子发布方法触发下载中断，未修/未重试、不计本轮通过。权限授予/恢复改宿主在仪器外执行后，目标35项29.905秒为34过/1项manifest夹具失败；UI9项45.710秒为7过/2项断言失败。修正目标/测试manifest混合资产解析、实际控件disabled语义及视频固定250ms假设，保持产品字节不变，仅复查3项 **OK (3 tests)，6.945秒**。视频实际isPlaying、duration、非零尺寸及播放时钟推进均断言；未确定首轮短等待未推进的根因。
- 实测5051目录读取、5001工作区ZIP、6000项UI筛选切目录、UTF8/UTF16/GB18030/Big5分页、256KiB以上文本查看、音频播放暂停、3秒合成H264原生播放、真实DocumentsUI单文件导出和导入新项目，以及授权后自建Downloads目录读/只读URI字节。导出并发追加/改写/删除/同大小同mtime替换拒绝、取消和导入失败回滚均通过。SAF运行场景使用合成service=RUNNING、无真实子进程；并发写由测试合成回调执行，不能称真实DSH模型任务验收。
- 临时MANAGE AppOp由宿主在全部仪器结束后恢复原default；合成文件由夹具清理。无卸载/清数据/快照/wipe，不碰真机或真实账号。未验低API、SD/USB、MIUI真机、更多媒体编码、长期压力/真实DSH/完整环境升级。文本搜索仅当前段，外部文档与媒体能力仍依系统/已装应用；API Key保存暂停。正式0.1.6 release附件未改写。

0.1.7旧交接1503已在后续提交前清理，必要实现/验证与首败过程归本节和上一节，边界归WORKSPACE-STORAGE/SECURITY，发布流程归RELEASE。合成3秒H.264素材随源码分发（3056字节，SHA256 `a57bbcbe20e0a9bf80b6b1912ffdc075978d51742d96a10a53ff328172431735`），不依赖.build生成器；开发并发中曾印章刷新后立即过期，冻结源文件后重新刷新，不作产品测试结果。无独有未完成事项遗留于已删除记录。

## 历史：0.1.6 合并后发布候选验证（2026-11-05）


0.1.6收尾已完成：release/0.1.6已推送b3e5d46876f15fe791f9eb60e7bd94bb07f52f41，六附件按下述已测字节封装；本轮只读复核六文件、RELEASE五项及原生清单全部匹配，旧目录未改写。2026-11-05再次fetch确认用户通过PR #6合入origin/main `1024eeb`，完整树与该发布分支HEAD相同；新功能分支从此main建立，未重复合入产品。此前1632/1009/1134/1118记录的误代合流程、015封装、PR4/5失败/复跑、宽屏和未验边界均已归本报告及发布/产物专题；1204旧发布交接在本轮提交前据此清理。
- 用户自行合入PR #5后，主目录main快进到 `f1fb10296df72cda6fc728d218774ddad6dfcbd4`；其完整tree `74ba29a9c227913097a3af3a9efa718599687b31` 与已测head `862e510` 相同。本轮仅更新0.1.6/code8、应用下节已验证的外链QA宿主夹具并整理文档，没有新增产品逻辑或依赖。用户授权全部适用验证收尾后统一一次push，再封装同一已测APK；无需重建PR5功能分支。
- 本轮新跑：modern release与配套release AndroidTest、compat debug编译、release JVM/lint单次Gradle **4分38秒、134任务成功**；**JVM97，0失败/错误/跳过；release lint0错误、71警告、1Hint**。宿主发布18项、交接工作流12项、公开边界19项均通过（分别1.236/11.894/3.046秒），共49个不同宿主用例。不得混算为设备测试。
- 复用 `Pixel_7_API_34_arm64/emulator-5572`，ARM64/API34/WebView159，已确认专用合成数据且无node/proot/apt/dpkg/真实任务。核实app/test身份、target和证书后仅同包覆盖；不卸载、清数据、wipe或恢复快照。已安装及公开可发现清单最高code7，旧011/010无清单，结合既有实际code3/1与tag核查，选择递增code8。
- 实际候选为 `com.tanuki.modern.workspacecheck`、**0.1.6/code8**、开发证书、**non-debuggable release**、ARM64、minSdk26/targetSdk34；**10,375,252字节**，SHA-256 **`802d1f49db4f56d2cc737cf95242fcd86ab6abebe7f0a5acf1a559d97147138e`**，证书SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。后续verified模式只封装这些字节，不因Git提交元数据重编另一份包。
- release核心6项全部通过（124.278秒），选择与下节PR5 focused完全一致，含真实30秒临时交回、再等31秒显式撤销保持、普通当前页撤权可读、私有页阻断、4页中央控制、真实手势/取消及RTL200%。关联51项首轮 **49通过、2失败**：`SetupPresentationTest#filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh` 与 `#fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation` 均为合成HTML marker载入超时；保持产品APK和测试源码/测试APK原样，仅选这两项独立复跑，**2项通过**（JUnit23.34秒，宿主24.313秒）。未找到可证明的产品或夹具根因，不能宣称修复了超时。首轮JUnit3266.997秒与宿主344.843秒存在时钟差异，仅作观察，不据此确定归因。按方法集合去重，**57个不同release设备用例最终通过，无跳过**，不是首组全部通过，也没有把旧debug通过冒充本次结果。
- 关联51的完整选择为下节PR5 related43项，再加 `ApplicationUpdateNativeTest` 3项及 `ApkInstallAccessTest` 5项（如下）。旧code7先显式种入一个私有合成升级标记（1项通过、1.584秒），随后同证书覆盖code8；关联组以 `-e verifyUpgradeMarker true` 验证原标记仍在并清理，不能把单纯新包内写读当覆盖升级。实际系统安装器预读、URI授权/回收、两provider隔离、文件选择ClipData及系统SAF回传均通过；没有点击系统安装器最终确认来重装或卸载。
- 同一release再以 **2400x1800/420dpi** 跑4页中央控制单项，14.673秒通过；两张实际截图尺寸均为2400x1800，真实宽屏侧栏布局。`finally`已核实还原 **1080x2400/420dpi**。此重复配置不增加57个不同方法计数。
- APK独立核验通过：实际签名、版本/SDK/ABI、4个AArch64 ELF、更新与浏览器两个非导出FileProvider的不同组件/authority/路径及DEX继承；62份许可资产与源码逐字节一致，79依赖记录/78坐标、Kyant2 NOTICE与共享Apache内容齐全。固定APK公开扫描403成员、0发现。最终源码及实际index须在文档冻结后重新扫描、重打包并核外部散列。
- 未验：MIUI和其他真机/低API、真实账号OAuth/模型/DSH任务、完整运行环境升级、长期复杂页压力及private/notice全状态矩阵。原始用户图标滞后未全面重现；旧RTL200%轻微折射现象不能称视觉无瑕。API Key保存继续用户暂停。compat仅编译，不称旧Android设备通过。

本轮实际构建命令（同一目录串行，JDK17/SDK36）：

```bash
./gradlew -PtestBuildType=release -PdevelopmentReleaseSigning=true \
  -PtanukiVersionName=0.1.6 -PtanukiVersionCode=8 \
  -I scripts/workspace-verification.init.gradle \
  :app:assembleModernRelease :app:assembleCompatDebug :app:assembleModernReleaseAndroidTest \
  :app:testModernReleaseUnitTest :app:lintModernRelease
python3 scripts/test-app-release.py
python3 scripts/test-agent-workflow.py
python3 scripts/test-publication.py
adb -s emulator-5572 install -r <核对身份后的release APK>
adb -s emulator-5572 install -r <配套release AndroidTest APK>
adb -s emulator-5572 shell am instrument -w -r -e class <上述方法选择> \
  -e verifyUpgradeMarker true \
  com.tanuki.modern.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner
```

补充的8项完整类名前缀为 `com.tanuki.`：

```text
ApplicationUpdateNativeTest#androidArchiveAndInstalledSignerMatchActualPublishedFields
ApplicationUpdateNativeTest#privateSyntheticFileSurvivesCoverInstall
ApplicationUpdateNativeTest#androidCacheRootIsAcceptedButOwnUpdateLinkIsNotNeeded
ApkInstallAccessTest#installerCanReadBeforeActivityStartsButMatchingUserAppCannot
ApkInstallAccessTest#plainViewFlagAloneDoesNotGrantInstallerPreRead
ApkInstallAccessTest#nextApkRevokesThePreviousFileAndExpiryRevokesTheCurrentFile
ApkInstallAccessTest#foreignAndBrowserProviderUrisAreRejected
ApkInstallAccessTest#actualInstallerReadsApkMetadataBeforeUserConfirmation
```

## 历史：PR #5 中央控制导航独立验证（2026-11-05，验证时尚未合并）

- 用户本次明确要求测试PR5，上一轮“不动PR5”的范围限制由新请求解除；仍只测试并告知，**由用户合并，不提交/推送/发版**。固定[PR #5](https://github.com/leezzou/tanuki/pull/5) head `862e510c87e5334f58b96778a9d8483d5bd3fa7f`；merge-base最新main `8b5776adcd8a4043398ac9271e1b6ce384c7c31a`，ahead6/behind0。用户已squash合PR4为8b5776a，其完整tree与已测4a7bc31相同；独立detached工作树测试，主目录local main4509972及未提交文档保留，不整合产品。
- PR改动：共享中央人/AI按钮，点击明确切换操作权；拖动不切权、镜片按住连续跟手，松手才跳过中央吸附，取消回原页；移除重复常态控制条，待处理/登录/临时接管提示、小窗本地入口保留。原生当前连接可跨页面显式授权，RPC仍不能授权；普通当前页无操作权可读、读取不切页、OAuth/private屏蔽保持。旧30秒已交回提示只在当前权限失效时清除，其他通知保留。
- PR产品/测试原样构建 **5分9秒、125任务成功**，modern/compat debug及modern AndroidTest；**JVM97，0失败/错误/跳过；modern debug lint0错误/71警告/1Hint**。原生固定源码/补丁在测试树由构建脚本准备/编译，未改第三方源码来消除其警告。主构建/核心组/关联首跑均为原样产品和测试；随后仅修正旧外链测试宿主，产品未改，不混算作者API36结果、PR4的34项或旧0.1.5的57项。
- 确认既有Pixel_7_API_34_arm64/emulator-5572、ARM64/API34/WebView159，无node/proot/apt/dpkg/仪器或真实任务；核app/test身份、target与开发证书后仅覆盖安装，不清数据/卸载/快照。候选 `com.tanuki.modern.workspacecheck`、0.1.5/code7、debuggable=true、min26/target34，**14,112,591字节**，SHA-256 `2e6bd70c773540bcb0081b663a280d78d647e0e47ce361846edaad4f56a132c9`，开发证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。这是测试debug包，不是新release。
- 核心 **6项全部通过，132.802秒**：真实触摸点击与拖动、松手吸附/取消、RTL/200%、跨4页不切页不重载、真实30秒交回图标和31秒显式撤销不恢复、旧提示失效及其他提示保留、私有登录页禁用。关联43项首跑42通过/1失败365.577秒。唯一外链真实点击超时在同PR5原样单例再现27.225秒，已合PR4等价基线同点失败24.818秒；不是只凭旧记录排除回归。实拍/诊断显示裸WebView旧触点y=96.84位于系统栏top=136之内。仅给测试FrameLayout补systemBars insets、可见/焦点/首帧与正确真触摸，保留全部原跳转/隔离/epoch断言；测试包/lint重编57秒，认证整类2项通过23.082秒，产品APK SHA不变。修正后触点y=232.83位于安全区，DOM pointerdown/up/click均trusted，forwarded=1，后续5跳转及Cookie恢复/有界失败全部通过。按方法集合去重 **49个不同用例最终全部通过**，无跳过/host timeout/断线；原始失败不抹去。另同方法宽屏2400x1800/420复测通过15.847秒，截图确认为真实左侧栏，显示已finally还原1080x2400/420。
- 13张合成图复核：正常布局8图、宽屏2图、全屏/恢复/键盘3图；人/机器人与中央镜片实际绘制，侧栏确实是>=840dp布局，IME/全屏隐藏主导航后退出恢复。RTL/320dp/200%选中DSH文字两侧有轻微窄竖折射重影，未见功能遮挡、无同配置基线对照，未定为新增回归，不宣称视觉完全无瑕。原图不公开。
- QA修补保存在[外链测试夹具](https://github.com/leezzou/tanuki/blob/f3081e7d8cba9e99c5658eb8029cb2428e0e1cc4/app/src/androidTest/kotlin/com/tanuki/WebAuthenticationTest.kt)，仅测试宿主，不修改产品来源/手势/隐私校验；验证当时只存在于独立测试树。用户已于12:04确认合并，main f1fb102完整tree与862e510相同；本轮已同步并将该夹具应用到主目录，后续0.1.6另跑release验证后一次push再封装。版本已确认，不再询问。
- 静态未见权限边界阻塞；仍须以真实30+31秒的图标像素/语义/权限/提示回归判断本机表现，不将作者记录的原始图标滞后未复现自动称作全面修复。private前已有AI权的mask、notice在private/关闭/渲染失败分支、中央撤销后重建同链未独立新增用例，不能扩称全部状态矩阵已测。
- 真机/低API/真实模型与DSH任务、长期复杂页面压力、完整运行环境升级未验，API Key保存继续暂停。

实际命令（独立目录、JDK17/SDK36）：

```bash
./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleCompatDebug :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug
adb -s emulator-5572 install -r <身份核对后的app.apk>
adb -s emulator-5572 install -r <配套AndroidTest.apk>
adb -s emulator-5572 shell am instrument -w -r -e class <以下逗号分隔选择> \
  com.tanuki.modern.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner
```

以下完整类名前缀为 `com.tanuki.`，整类覆盖与单方法选择均按实际运行去重计数：

### focused（6项）

```text
SetupPresentationTest#browserControlWithoutGlassRejectsDragButAcceptsClick
SetupPresentationTest#glassCenterOnlyClicksAndDragsSnapPastTheAction
SetupPresentationTest#glassCenterSkipsRtlGapAtLargeFontsAndCancelsVerticalPress
BrowserWorkspacePresentationTest#navigationControlTogglesFromEveryPageWithoutSwitchingOrReloading
BrowserWorkspacePresentationTest#navigationControlTracksRealIdleReturnAndExplicitRevoke
BrowserWorkspacePresentationTest#navigationControlCannotGrantOnPrivateLoginPage
```

### related（43项）

```text
AgentBrowserControlTest（整类14项）
BrowserWorkspacePresentationTest#fullscreenRoundTripsRestoreChromePositionWithoutReload
BrowserWorkspacePresentationTest#newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument
BrowserWorkspacePresentationTest#emptyBrowserCanExitFullscreenWithoutFocusingAMissingAddressField
BrowserWorkspacePresentationTest#optionalBottomAvoidanceKeepsFixedControlsClickableWithoutReload
BrowserWorkspacePresentationTest#compactChromeSharesTitleRowAndWebPixelsShowBehindNavigation
BrowserWorkspacePresentationTest#revokedAiKeepsDshBrowserEntryAndUserPageVisible
BrowserWorkspacePresentationTest#defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation
SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload
SetupPresentationTest#fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation
SetupPresentationTest#filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh
SetupPresentationTest#glassNavigationBlursPixelsAndKeepsTabsClickable
SetupPresentationTest#glassNavigationDragPreviewsThenCommitsOnceAndCancels
SetupPresentationTest#glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable
SetupPresentationTest#setupGuideFirstStepSourceVersionAndLocalThemeScreenshots
FilesBrowserPresentationTest（整类5项）
BrowserOverlayPresentationTest#fullDocumentAndAiZoomAreIndependentOfSmallWindow
BrowserOverlayPresentationTest#revokedAiCanStillOpenAndViewBrowserOverlay
BrowserOverlayPresentationTest#keyboardTouchTakeoverAndSystemRevocationRemainUsable
BrowserOverlayPresentationTest#windowSurvivesHomeMovesAndResizesWithoutReloadAndReturnsToBrowser
DshFileUploadTest#clipDataOnlyResultDeliversAllFilesThroughMainActivity
DshFileUploadTest#systemDocumentPickerReturnsChosenBytesThroughMainActivity
WebAuthenticationTest（整类2项）
DshViewportTest#logicalWidthMakesTheWholeDshPageCompactWithoutReloadOrSystemChanges
ApplicationUpdatePresentationTest#checkActionIsReachableAt320dpWithLargeFontsInBothThemes
```

## 历史：PR #4 fix 独立验证（2026-11-05，验证时尚未合并）

- 用户只要求测fix PR，正常后由用户亲自合并，**不合并、不推送、不动PR #5、不发版**。固定[PR #4](https://github.com/leezzou/tanuki/pull/4) head `4a7bc3133f664272b16f66023a00f1dd126e8cf3`；merge-base为最新main `4509972ff34d1a2c2da9b0469dca8760c71c5233`，ahead2/behind0。列表页面缓存仍返回PR #3，独立PR页面与实时Git refs确认目标；仅fetch main/PR4，独立detached工作树测试，主目录产品代码不整合。
- PR产品只改MainActivity、DshWindowMode、BrowserLibrary、AgentBrowserPage。主窗口统一edge-to-edge，Compose消费insets，全屏只切系统栏和刘海策略；浏览器默认恢复网页透显，用户可在「浏览器设置→通用→避让网页底部控件」开启安全视口，设置持久保存；DSH原有底部保护保持。默认透显不承诺网页fixed底栏可点击，不能把开启后的真实触摸结果用于宣称默认模式也避让。
- 原样PR构建 **5分47秒成功（125任务）**：modern/compat debug、modern AndroidTest、**97 JVM（0失败/错误/跳过）**，modern debug lint **0错误/71警告/1Hint**。本轮未改产品/测试代码；作者API36/15项与旧0.1.5/57项均是历史，不能算本轮。
- 实际检查app/test包名与instrumentation target、证书后，同包同证书覆盖专用 **Pixel_7_API_34_arm64 / emulator-5572**，API34/ARM64/WebView159；安装前无node/proot/apt/dpkg/仪器或真实任务，不清数据/卸载/恢复快照。候选 `com.tanuki.modern.workspacecheck`、0.1.5/code7、**debuggable=true**、min26/target34，**14,104,579字节**，SHA-256 `1fc1b905f18402b2a76b6a1e7dc4cc8734274fe6e3ff5913dfa5fa9731127171`；开发证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。这是验证debug包，不是新release，不覆盖历史发布附件。
- 设备重点 **11项全部通过，126.301秒**：三次全屏往返（按钮/系统返回）后地址栏顶/网页顶/高度严格恢复，WebView/timeOrigin/草稿保持；旧全屏方法改为真实status/nav分别隐藏并完整恢复初始栏状态，本机通过，没有继续排除旧方法。caption/combined逻辑纠正与产品顶部留白修复是两个问题，未把修改断言冒充产品修复。默认透显实际像素、开关后底部真实点击/同文档、DSH全屏/底部控件、地址/暗色200%及整页尾部/AI缩放/小窗均通过。
- 关联 **23项全部通过，175.755秒**，与重点组合计 **34个不同设备用例全部通过**；无失败/跳过/host timeout/ADB断线/仪器中断。包括上传5、AI只读/不切页/私有页3、接管/重建与撤权后可见2、原生glass3/文件尾部/工作台5、文件3、悬浮窗3、viewport1、更新页1。
- 8张本轮合成截图独立视觉复核通过：默认网页透显、避让后底部控件完整露出、全屏满幅及退出无重复留白、DSH前后边界相同、键盘时导航收起且无残留空白、暗色200%控件可见；只支持本机这些帧，原图留忽略目录，不公开设备原始资料。
- 环境准备首次误假设主目录有local.properties，复制中断，测试树缺当前STATE链接导致交接拒绝；日志目录也未建立，首次Gradle未启动。显式写测试树SDK配置、复制记录/STATE并刷新守卫后重启成功，不将该准备失败计产品失败/通过。
- 未验：MIUI真机、低API/桌面caption/宽屏旋转、真实账号/模型/DSH任务键盘、长期后台/复杂页面压力与完整Ubuntu/Node/DSH跨APK升级。API Key保存继续暂停。偏好旧JSON缺字段与AI状态保持本轮静态核对，设备只测现有默认false/true重开及UI开关，不能扩称整个迁移矩阵通过。

实际命令（设置JDK17/SDK36后）：

```bash
./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleCompatDebug :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug
adb -s emulator-5572 install -r <核对身份的app.apk>
adb -s emulator-5572 install -r <配套AndroidTest.apk>
adb -s emulator-5572 shell am instrument -w -r -e class <下列逗号分隔选择> \
  com.tanuki.modern.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner
```

以下方法完整类名前缀为 `com.tanuki.`，分11与23两组，单一设备串行执行：

### focused（11项）

```text
BrowserLibraryTest#nativeLibraryAndPagePreferencesPersistWithoutAnyPermission
BrowserWorkspacePresentationTest#compactChromeSharesTitleRowAndWebPixelsShowBehindNavigation
BrowserWorkspacePresentationTest#optionalBottomAvoidanceKeepsFixedControlsClickableWithoutReload
BrowserWorkspacePresentationTest#fullscreenRoundTripsRestoreChromePositionWithoutReload
BrowserWorkspacePresentationTest#newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument
BrowserWorkspacePresentationTest#emptyBrowserCanExitFullscreenWithoutFocusingAMissingAddressField
SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload
SetupPresentationTest#fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation
FilesBrowserPresentationTest#addressBarIsActuallyPaintedAndRealTouchCanNavigateBeforeAndAfterPageLoad
FilesBrowserPresentationTest#browserAddressRemainsVisibleAndTouchableInDarkThemeAtTwoHundredPercent
BrowserOverlayPresentationTest#fullDocumentAndAiZoomAreIndependentOfSmallWindow
```

### related（23项）

```text
AgentBrowserControlTest#canonicalReadSurvivesHumanControlWhileMutationsStayDenied
AgentBrowserControlTest#readWithTabIdCannotSwitchTheUsersPage
AgentBrowserControlTest#privateLoginIsHiddenFromReadAndControlEvenWhenGranted
BrowserWorkspacePresentationTest#defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation
BrowserWorkspacePresentationTest#revokedAiKeepsDshBrowserEntryAndUserPageVisible
SetupPresentationTest#glassNavigationBlursPixelsAndKeepsTabsClickable
SetupPresentationTest#glassNavigationDragPreviewsThenCommitsOnceAndCancels
SetupPresentationTest#glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable
SetupPresentationTest#filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh
SetupPresentationTest#setupGuideFirstStepSourceVersionAndLocalThemeScreenshots
FilesBrowserPresentationTest#fileControlsRemainReachableInDarkThemeAtTwoHundredPercent
FilesBrowserPresentationTest#fileEditingCopyPickerAndSelectionWorkThroughActualActivity
FilesBrowserPresentationTest#canonicalGrantAndTabExitKeepControlUntilExplicitTakeback
BrowserOverlayPresentationTest#windowSurvivesHomeMovesAndResizesWithoutReloadAndReturnsToBrowser
BrowserOverlayPresentationTest#revokedAiCanStillOpenAndViewBrowserOverlay
BrowserOverlayPresentationTest#displayDensityKeepsCollapsedControlsReachableAndNotificationStopIsFinal
DshViewportTest#logicalWidthMakesTheWholeDshPageCompactWithoutReloadOrSystemChanges
DshFileUploadTest#selectedContentFilesReachDomAndWorkerUpload
DshFileUploadTest#clipDataOnlyResultDeliversAllFilesThroughMainActivity
DshFileUploadTest#systemDocumentPickerReturnsChosenBytesThroughMainActivity
DshFileUploadTest#cancelledAndNavigatedRequestsCannotDeliverStaleFiles
DshFileUploadTest#foreignPagesAndPrivateFileUrisAreRejected
ApplicationUpdatePresentationTest#checkActionIsReachableAt320dpWithLargeFontsInBothThemes
```


## 历史：合入PR #4后的main（2026-11-05）

- 将main/8b5776a正常合入feat/navigation-browser-control/452aab1；main完整源码树与本分支祖先4a7bc31相同，但squash后共同祖先仍4509972，造成一份设备测试与AGENT-STATE/TEST-REPORT/CURRENT.json共4处冲突。
- 基于完整树相等证据保留现有功能/回归，核对所有产品、测试、构建脚本、依赖与许可逐字节等于452aab1，未丢松手吸附或提示修正。清理合并自动重引入的1911旧交接及已完成1113记录，必要历史与未验范围仍在本报告和当前状态。
- 本轮宿主工作流12项、公开边界19项通过；交接/源码SHA/候选与索引检查另做。只有合并及文档变化，没有重跑Android构建、JVM或设备测试；下列97/11仍属上一实现轮，不冒充本轮验证。

## 历史：30秒交回与状态提示一致性（2026-11-05，独立debug）

- 先按用户要求独立本地提交松手吸附为4ad6661。随后新回归真实等待临时接管30秒：旧版实际授权、按钮语义和机器人像素均恢复，**未复现自动交回后图标仍为人**；复现的是再次点击收回后仍显示旧“30秒未操作，浏览器权限已交回AI”提示，和当前人工状态矛盾。
- AgentBrowserController集中更新状态时，仅清除失效的自动交回提示；无操作权、私有页、关闭或渲染失败均不展示该结论。保留有效交回提示、其他通知与原授权策略，不新增UI轮询/强刷或提前授权。
- `BrowserWorkspacePresentationTest#navigationControlTracksRealIdleReturnAndExplicitRevoke`先失败于过期提示断言；修改后真实30秒交回及另等31秒确认显式撤权不恢复均通过，同时对照图标像素和语义、验证下载类通知不被误清。补夹具通知恢复后重跑通过；再将等待阶段切至工作台原生玻璃页，授权/语义/图标也正确，返回浏览器继续撤权断言通过，重复不累计。额外测试只安装固定已测APK，未用切回隔离构建后字节不同的重编译包替换附件。
- 本轮双debug/modern AndroidTest、**97 JVM无失败/跳过，modern lint0错误/71警告/1提示**；Tanuki_UI_API36/emulator-5554、ARM64/API36/WebView133、独立uipolish.workspacecheck：**11个不同设备用例最终通过**。实际包/版本/签名/target核对后覆盖，不清数据或安装正常包。新用例约70秒，不缩短安全计时。
- 其余10项：BrowserWorkspacePresentationTest的`navigationControlTogglesFromEveryPageWithoutSwitchingOrReloading`、`navigationControlCannotGrantOnPrivateLoginPage`、`defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation`；AgentBrowserControlTest的`idleThirtySecondsReturnsTemporaryControlButNeverExplicitRevoke`、`canonicalReadSurvivesHumanControlWhileMutationsStayDenied`、`privateLoginIsHiddenFromReadAndControlEvenWhenGranted`、`proactiveNativeGrantIsForKnownConnectionAndCannotBeInvokedByRpc`；SetupPresentationTest的`glassCenterOnlyClicksAndDragsSnapPastTheAction`、`glassCenterSkipsRtlGapAtLargeFontsAndCancelsVerticalPress`；BrowserOverlayPresentationTest的`revokedAiCanStillOpenAndViewBrowserOverlay`（以上类前缀com.tanuki.）。
- 小窗回归首跑误找已移除的主页面撤权按钮/DSH状态条，修改为中央按钮且保留撤权断言后通过；测试适配及清理重跑时产品APK字节未变。不把该测试失败算新产品缺陷。
- 副本在artifacts/builds/navigation-control-sync，包含松手吸附；后续提交/推送状态见AGENT-STATE。真机/低API/完整宽屏及用户原始图标滞后场景仍未确认，不能将已复现的提示矛盾说成重现了所有图标问题；API Key保存暂停。

## 历史：中央镜片仅松手吸附（2026-11-05，独立debug）

- 用户指出此前理解错误：按住时应能停在中央，松手才避让。GlassNavigationBar移除拖动中的吸附状态，预览保持原始指针位置；沿用释放时最近侧判定及弹簧，不改按钮、权限或WebView。
- SetupPresentationTest在同一按压中对照侧栏位/中央区域实际像素，验证按住时不提前吸附，同时保留松手位置、取消、精确回调/控制点击次数。旧版LTR先失败`changed=0`；首轮RTL通过，随后统一将像素差阈值强化为中央区域5%，不把此前未触发的RTL计为缺陷复现。
- 本轮双debug/modern AndroidTest、**97 JVM无失败/跳过，lint0错误/71警告/1提示**。复用Tanuki_UI_API36/emulator-5554、ARM64/API36/WebView133及独立uipolish.workspacecheck包，核对版本/签名/target后覆盖；**11项设备专项通过，162.2秒**，无跳过/超时。
- 实际选择（类前缀com.tanuki.）：SetupPresentationTest的`glassCenterOnlyClicksAndDragsSnapPastTheAction`、`glassCenterSkipsRtlGapAtLargeFontsAndCancelsVerticalPress`、`browserControlWithoutGlassRejectsDragButAcceptsClick`、`glassNavigationDragPreviewsThenCommitsOnceAndCancels`、`glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable`、`glassNavigationBlursPixelsAndKeepsTabsClickable`、`actualDshWebViewSurvivesFullscreenWithoutReload`；BrowserWorkspacePresentationTest的`navigationControlTogglesFromEveryPageWithoutSwitchingOrReloading`、`navigationControlCannotGrantOnPrivateLoginPage`、`fullscreenRoundTripsRestoreChromePositionWithoutReload`、`optionalBottomAvoidanceKeepsFixedControlsClickableWithoutReload`。
- 独立debug副本在artifacts/builds/navigation-release-snap，不覆盖旧d1a6989验证包或正式release。未重跑前轮全部25项，不宣称真机/低API/完整宽屏或真实模型验收；本轮未提交/推送。

## 历史：导航中央控制（2026-11-04，独立debug）

- `feat/navigation-browser-control`基于修复分支4a7bc31，保留悬浮与全屏修复。主导航中央/侧栏中部人、机器人按钮统一操作权状态；普通状态条移除，登录保护、请求/下载、接管询问及独立小窗入口保留。
- 新回归先复现：后台原生授权仍受可见性限制、工作区无中央控制入口。改为显式原生点击使用已有当前连接授权，不开放RPC授权、不改变普通页只读/私有页阻断。拖动采用真实DOWN区分中央起点，镜片吸附最近有效页签，不触发控制动作。
- 审阅发现侧栏直接按钮缺少底栏父级的拖动取消保护；独立按钮真实MotionEvent先失败（应0次、实际1次）。将取消保护移到共用按钮后通过，未复制另一套侧栏逻辑。后续补按键测试曾缺KeyEvent导入，已补齐，不把编译失败计为通过。
- 最终双debug/modern AndroidTest构建、**97 JVM无失败/跳过，modern lint0错误/71警告/1提示**。Tanuki_UI_API36/emulator-5554、ARM64/API36/WebView133，独立`com.tanuki.modern.uipolish.workspacecheck`：最终APK按下列方法去重，**25项通过**；包含像素定位/真实触摸、中央起拖/跨越/取消/左右吸附、RTL/320dp/200%字体、合成Tab/Enter与无障碍点击、四页实际授权切换、私有页禁用、文档/草稿保留及旧全屏/避让回归。
- 最终APK先跑新增/强化5项通过；关联20项首跑19通过，旧独立控制器只读用例的首次截图缺少result。失败定位于截图读取而非授权断言；测试增加WebView可视帧同步及错误码断言，随后连续3次通过，产品APK字节未变。不以缺少result日志推断具体RPC错误码，重复次数不累计为新增用例。
- 核对版本0.1.5/code7、包名、instrumentation target及与前一独立包相同开发签名后覆盖测试包，无清数据/正常安装覆盖。副本在`artifacts/builds/navigation-control`；本轮没有正式签名发布、提交或推送。真机/低API、完整宽屏Activity、真实账号/模型未验；独立按钮手势测试不冒充宽屏整页验收，API Key保存仍暂停。

公开源码中的实际选择如下（前缀`com.tanuki.`），可用`adb -s <已确认的合成设备> shell am instrument -w -r -e class <类#方法> <实际test包>/androidx.test.runner.AndroidJUnitRunner`逐项执行。独立init与公开`workspace-verification.init.gradle`仅debug后缀不同；构建目标为`assembleModernDebug assembleCompatDebug assembleModernDebugAndroidTest testModernDebugUnitTest lintModernDebug`。

```text
SetupPresentationTest#browserControlWithoutGlassRejectsDragButAcceptsClick
SetupPresentationTest#glassCenterOnlyClicksAndDragsSnapPastTheAction
SetupPresentationTest#glassCenterSkipsRtlGapAtLargeFontsAndCancelsVerticalPress
BrowserWorkspacePresentationTest#navigationControlTogglesFromEveryPageWithoutSwitchingOrReloading
BrowserWorkspacePresentationTest#navigationControlCannotGrantOnPrivateLoginPage
AgentBrowserControlTest#proactiveNativeGrantIsForKnownConnectionAndCannotBeInvokedByRpc
AgentBrowserControlTest#visibilityAndTouchNeitherGrantNorRevokeExplicitPermission
AgentBrowserControlTest#canonicalReadSurvivesHumanControlWhileMutationsStayDenied
AgentBrowserControlTest#privateLoginIsHiddenFromReadAndControlEvenWhenGranted
AgentBrowserControlTest#idleThirtySecondsReturnsTemporaryControlButNeverExplicitRevoke
BrowserWorkspacePresentationTest#revokedAiKeepsDshBrowserEntryAndUserPageVisible
BrowserWorkspacePresentationTest#defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation
BrowserWorkspacePresentationTest#compactChromeSharesTitleRowAndWebPixelsShowBehindNavigation
BrowserWorkspacePresentationTest#optionalBottomAvoidanceKeepsFixedControlsClickableWithoutReload
BrowserWorkspacePresentationTest#fullscreenRoundTripsRestoreChromePositionWithoutReload
BrowserWorkspacePresentationTest#newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument
FilesBrowserPresentationTest#canonicalGrantAndTabExitKeepControlUntilExplicitTakeback
FilesBrowserPresentationTest#addressBarIsActuallyPaintedAndRealTouchCanNavigateBeforeAndAfterPageLoad
FilesBrowserPresentationTest#browserAddressRemainsVisibleAndTouchableInDarkThemeAtTwoHundredPercent
SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload
SetupPresentationTest#fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation
SetupPresentationTest#filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh
SetupPresentationTest#glassNavigationDragPreviewsThenCommitsOnceAndCancels
SetupPresentationTest#glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable
BrowserOverlayPresentationTest#fullDocumentAndAiZoomAreIndependentOfSmallWindow
```

## 历史：全屏往返与悬浮修复（2026-11-04，独立debug）

- 悬浮修复cbe9e9c：浏览器默认恢复透显，可在通用设置主动开启/保存网页底部控件避让，DSH保护不变。此前双debug/AndroidTest、97 JVM、12项API36专项通过（97.5秒），lint0/71/1；避让项补网页可视帧同步另过，不重复计数。原生宿主不裁切实验仍无法透显，已撤回；不存在的图标编译错误改为复用已有图标。旧过程交接归档删除。
- 新增全屏往返坐标回归先失败：地址/网页顶部由139/528变为267/656，重复128px状态栏占位。MainActivity在创建时统一edge-to-edge，DshWindowMode不再来回切换decorFits，占位只由Compose处理；不使用负padding、不重建WebView。
- 旧systemBars断言在API36另有误判：初始和退出均为 `[status=true, navigation=true, caption=false, combined=false]`。手机没有窗口caption，不能要求组合systemBars全部可见；现明确要求状态/导航栏进入全屏都隐藏，退出恢复完整初始可见性。新坐标断言独立验证产品缺陷，没有用测试修改掩盖重复占位。
- 本轮新跑双debug/AndroidTest、**97 JVM无失败/跳过，modern lint0错误/71警告/1提示**；Tanuki_UI_API36/emulator-5554、WebView133、独立uipolish.workspacecheck包：**13项UI专项全过137.4秒，2项ClipData/系统SAF上传全过8.3秒，共15个不同用例**。往返用例增加原生栏可见等待，避免通用查找器在过渡帧滚动网页，随后2项复跑通过，不累计。
- 覆盖3次按钮/系统返回往返、地址/网页坐标及高度、状态栏/导航栏、同WebView/草稿/timeOrigin，DSH边界与退出绘制、空页、透明像素、可选避让、文件列表/玻璃、地址栏/暗色200%、后台重建、完整截图/AI缩放/小窗和上传。正常开发安装未覆盖；真机/低API与真实DSH任务未验，不将API36结果扩大为所有平台。实现决策见[浏览器工作区](BROWSER-WORKSPACE.md)。

## 历史：v0.1.5/7 PR #3 release 验证（2026-11-04）

- 流程回顾：Agent当时误把push理解为直推main4509972，越过用户手动合并PR3步骤，已告知/致歉，没有擅自回退/强推。PR4/5随后均由用户自行合并；本轮0.1.6的同步/一次push是在用户确认合并后按新授权执行。015当时最终工作树/索引各400、源码402项公开检查0发现，SOURCE-SHA和旧014清单通过，push后verified封装六附件（原生19.6秒、源码0.6秒）；后续仅改流程文档/源码副本，不重编APK。

- 用户明确测试正常后push并打包0.1.5。固定[PR #3](https://github.com/leezzou/tanuki/pull/3) head `c95fa9fcc80a78489a1bc2d7fc5710dfbe30857a`，merge-base为最新main `a2a591331100e94b8425d7b7c9d31019f459827c`，ahead6/behind0；远端Git引用复核一致。列表缓存曾返回旧PR #2，匿名API失败，改用独立PR页面与Git refs确认。保持0.1.4的上传/AI只读修复，默认版本改0.1.5/code7，高于公开清单与已安装最高6。
- 新增真实触摸回归先复现 **浏览器与DSH底部按钮均被原生浮动导航拦截、误切页（2失败，23.891秒）**。修复仅给两个AndroidView预留bottomInset，含导航、间隙与系统区域；键盘/全屏/宽屏无浮动导航时为零。保留同一WebView，不改官方DSH、完整截图开关或权限；旧网页透显断言改为安全视口实际绘制，两项真实触摸断言保持。
- 原候选release/AndroidTest、compat debug、release JVM/lint构建4分39秒成功；修复后同命令再构建 **3分12秒成功**。最终 **release JVM97项，0失败/错误/跳过；release lint0错误/71警告/1Hint**。宿主发布18项（5.679秒）、工作流12项（28.474秒）、公开边界19项（14.171秒）通过，49项不与JVM或设备混计。
- 最终实际APK `com.tanuki.modern.workspacecheck`，0.1.5/code7、ARM64、min26/target34、non-debuggable，**10,370,132字节**；SHA-256 `a21a8ae304c08857b1881f17668f442cab461d14c3c283208ecd5e4aa12dbdf2`，开发证书 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。app/test包名与instrumentation target一致，同证书覆盖；两provider独立/非导出，DEX父类与各自路径资源核对。依赖相对main无变化；APK内62项许可资产逐字节一致、79条记录/78个坐标、Kyant两NOTICE及共享Apache全文匹配。
- 复用 `Pixel_7_API_34_arm64 / emulator-5572`、ARM64/API34/WebView159，确认无安装/真实任务，仅合成数据。旧0.1.4/6覆盖前种私有标记 **1项通过，4.938秒**，没有在覆盖后重种。原失败候选上15个真实HTTP页面的草稿/文档保留、只读RPC、关闭13页恢复与按需加载 **生命周期2项通过8.521秒**；该数字不代替最终APK结果。
- 最终APK重点 **4项通过，48.044秒**：浏览器/DSH的fixed-bottom输入焦点和两个按钮接受真实屏幕触摸且不误切页、紧凑标题/地址同行/安全视口实际像素、DSH全屏同文档/真实像素。关联53项首跑 **51通过/2失败，318.326秒**，两项地址栏旧测试把20dp箭头仍按文字颜色数量检测，7/8色误判。仅适配测试为箭头形状/对比/留白、真实URL与按钮状态同时收敛；原真实触摸导航、首焦全选/再次点击光标断言保留。test-only编译35/42/39秒；前两次复测因子节点未合并disabled语义（2失败，12.292秒）及祖先缓存未刷新（1通过/1失败，11.617秒），改为有界新树/祖先refresh轮询后，最终 **2项通过20.282秒**。产品APK字节始终不变，按方法集合去重 **57个不同用例最终全部通过**，无跳过/host timeout/仪器中断；覆盖前私有标记读回原值后清理，不重种。
- 独立APK检查最初误把apkanalyzer数值资源ID当作XML名称，改读APK资源表后通过；一次source误用zsh改bash，未改APK。交接初次刷新因PR压缩STATE标题后未插入当前记录链接失败，补链接后通过；不计作产品失败/成功。候选APK公开扫描0发现，旧0.1.4六附件SHA全部通过且不改写。8张专用合成截图视觉检查：底部控件完整露出、紧凑工具实际绘制、全屏页面满幅无空白、普通/暗色200%地址栏可达；键盘截图导航在IME上方，输入可用，不宣称导航必定收起；不据截图宣称旧系统栏边界已修复。公开边界19项在交接清理后复跑通过（1.332秒），不重复累计49项宿主数量。
- 未验：MIUI真机、真实账号/模型、完整Ubuntu/Node/DSH运行环境跨APK升级、弱网/低API、长期后台及大量复杂标签资源压力、安装授权期限进程死亡恢复。既有浏览器退出全屏systemBars断言未修复且不在本轮通过范围；API Key保存继续暂停。15个小页面回归不能证明任意数量复杂标签的资源安全。

### v0.1.5 可复现的57项选择

配置JDK17/SDK后实际构建命令：

```bash
source scripts/env.sh
./gradlew -PtestBuildType=release -PdevelopmentReleaseSigning=true \
  -PtanukiVersionName=0.1.5 -PtanukiVersionCode=7 \
  -I scripts/workspace-verification.init.gradle \
  :app:assembleModernRelease :app:assembleCompatDebug :app:assembleModernReleaseAndroidTest \
  :app:testModernReleaseUnitTest :app:lintModernRelease
```

核对APK身份后，明确serial、串行 `adb -s emulator-5572 install -r <app.apk>` 与配套AndroidTest；按下列选择拆为4项重点与53项关联：`adb -s emulator-5572 shell am instrument -w -r -e class <逗号分隔的类或类#方法> -e verifyUpgradeMarker true com.tanuki.modern.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner`。标记验证只在关联组执行；旧包先种，再覆盖、读原值并清理，不直接复跑删除后的标记。

整类：`DshFileUploadTest`（5）、`AgentBrowserControlTest`（14）、`WebAuthenticationTest`（2）、`DshViewportTest`（1）、`BlobDownloadTest`（1）、`ApkInstallAccessTest`（5）、`FilesBrowserPresentationTest`（5）、`ApplicationUpdateNativeTest`（3）、`ApplicationUpdatePresentationTest`（1）、`BrowserTabLifecycleTest`（2）。另选以下方法，完整类名前缀为 `com.tanuki.`：

```text
BrowserWorkspacePresentationTest#compactChromeSharesTitleRowAndWebViewportClearsNavigation
BrowserWorkspacePresentationTest#fixedBottomHttpControlsAcceptRealTouchesWithoutChangingNavigation
BrowserWorkspacePresentationTest#revokedAiKeepsDshBrowserEntryAndUserPageVisible
BrowserWorkspacePresentationTest#defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation
BrowserWorkspacePresentationTest#tabOverviewCanCreateBeyondTwelveWithAnAccessibleBadge
BrowserWorkspacePresentationTest#multiPageOverviewBookmarksAndHistoryUseNativeControls
BrowserWorkspacePresentationTest#emptyBrowserCanExitFullscreenWithoutFocusingAMissingAddressField
BrowserWorkspacePresentationTest#displayModesSearchFindZoomCaptureAndDownloadAreUsable
BrowserOverlayPresentationTest#revokedAiCanStillOpenAndViewBrowserOverlay
BrowserOverlayPresentationTest#fullDocumentAndAiZoomAreIndependentOfSmallWindow
BrowserOverlayPresentationTest#displayDensityKeepsCollapsedControlsReachableAndNotificationStopIsFinal
SetupPresentationTest#glassNavigationBlursPixelsAndKeepsTabsClickable
SetupPresentationTest#glassNavigationDragPreviewsThenCommitsOnceAndCancels
SetupPresentationTest#glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable
SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload
SetupPresentationTest#fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation
SetupPresentationTest#filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh
SetupPresentationTest#setupGuideFirstStepSourceVersionAndLocalThemeScreenshots
```

## 历史：PR #3 合并验证（2026-11-04，debug）

- 将main/a2a5913合入浏览器分支，保留上传、AI查看/操作分离和浏览器布局/浮动导航/标签改动。双debug、AndroidTest、97 JVM通过；modern lint0错误/71警告/1提示。
- `Tanuki_UI_API36` / `emulator-5554`，独立 `com.tanuki.modern.uipolish.workspacecheck`、0.1.4/6，**22项全过，256.2秒**：查看/操作/私有页/30秒/15页恢复5，上传5，完整浏览器4，小窗/整页2，地址栏2，DSH/文件列表/导航拖动4；无失败、跳过或超时。正常开发包未覆盖；本节为作者历史验证，不计作0.1.5本轮结果。
- 作者独立init只将debug后缀改为 `.uipolish.workspacecheck`，WebView133；工作流12项、公开边界19项通过。删交接后曾因记录文字未变而印章拒绝，补实际删除说明后通过；Studio普通包仅编译/核验，未安装。
- 合并前浏览器分支d3aedc6保留三笔提交：e724ef5紧凑地址/首焦全选、68d9487全页浮动、d3aedc6图标角标/取消12页截断。0.1.3组合版本先有97 JVM/15项布局回归；标签调整后另有97 JVM/11项专项，lint均0/71/1，不与本轮累计。包含文件编辑复制、下载/截图、授权/重建、实际像素和文档保留，文件尾部用合成列表验证。
- 旧布局/12页限制曾被新增回归先复现；漏Column导入、实验IME接口、输入节点标签屏蔽选择范围、查找滚过目标、误点同名标题和无障碍点击不算真实弹窗手势均已修正后复测，不把中间失败或重复运行计入通过数。源码与当前设备用例保留，旧过程记录删除。
- 真机/低API/真实DSH任务/长期及大量标签压力未验；既有退出全屏系统栏断言仍排除，API Key保存继续暂停。本轮不是正式release验收。

## 历史：v0.1.4/6 release 验证（2026-11-04）

- 用户确认0.1.4并授权push；main同步用户squash合并PR #2后的dbd30f9，tree与已测PR37dcedd一致，保留上传和AI只读修复。版本code6高于当前设备/本地及公开清单最高5；公开v0.1.3/5与v0.1.2/4已核对。
- 新增已测APK固定字节封装参数，推送后不重新编译：`--verified-apk`与`--verified-apk-sha256`成对验证，临时固定副本、实际APK身份/签名与发布副本均复验。默认构建和production重新签名路径保留；18项宿主回归通过，含错误hash/身份拒绝、原路径被覆盖仍保留已测字节。工作流12、公开边界19也通过，共49项宿主测试。
- 重新采集实际79个运行归档（78唯一坐标），SHA全部匹配，新增60 POM/42上游许可文本；原有5项缺POM许可声明范围保留。最终APK内79项Markdown清单、Kyant两NOTICE与共享Apache全文逐字节核对；JSON仅在源码归档，未把不存在的APK JSON条目当成实际内容。
- 0.1.4/6 release与AndroidTest、release JVM/lint单一Gradle构建 **4分17秒成功**。**release JVM97项通过，0失败/错误/跳过；release lint0错误/71警告/1Hint**。本节是本轮新跑，与下方0.1.3 debug结果分开。
- 实际候选为com.tanuki.modern.workspacecheck、ARM64、min26/target34、non-debuggable、开发证书371dc301…不变；**10,361,052字节**，SHA-256 `97c738c68e6f3ecf96a106db2edc8f5423f0a73ef90a12532c572d809bd989a6`。更新/浏览器provider组件独立且非导出。独立检查最初错误假设APK含JSON清单，按Gradle实际MD资产路径核对后通过，没有修改APK。
- 同一Pixel_7_API_34_arm64/emulator-5572、API34/WebView159，确认无真实任务后同包同证书覆盖。覆盖前旧debug包种合成文件1项通过（2.951秒）；实际release带 `verifyUpgradeMarker=true` 跑 **44项全部通过，249.955秒**，包含下节41项选择与ApplicationUpdateNativeTest整类3项。原值读回并删除标记，不重新创建冒充保留；无失败/跳过/超时/仪器中断。
- 这是开发签名release，不是正式密钥或真机验收；真实MIUI/模型/账号、完整Ubuntu环境升级及既有全屏退出断言仍未全面验。API Key保存暂停。最终封装复用上述已测SHA，输出0.1.4六附件；旧发布目录不改写。封装入口见[发布流程](RELEASE.md)。候选APK公开扫描0发现；测试HTML尾随空格已清理，不改已测APK。上游POM的CRLF/许可末空行保留，格式例外仅限原始许可资料，不豁免公开边界扫描。

## 历史：PR #2、上传与 AI 只读组合验证（2026-11-04）

- 固定PR #2 head `37dcedd38766745e226b5133e2a1556a32990963`，基于f02d60b，两个提交本地整合于 `codex/pr2-upload-browser`。main/origin/main未推送；用户先等本地结果，再自行在GitHub合并。组合包包含本轮未提交的上传与浏览器修复，不等于原PR已经包含这两项修复。
- 用户明确“选文件确定后无附件”：旧WebView `parseResult` 在真实159内核对ClipData-only结果返回0个，新解析保留2个；经MainActivity、真实DOM、Blob Worker XHR上传后服务器收到两份完整UTF-8原字节。真实系统SAF单选、取消/重载/销毁、来源及私有URI拒绝共5项通过。content/file直接访问仍关闭，没有改官方DSH包。
- 用户进一步明确AI查看不需要操作权。合法当前连接可读普通当前页的tabs/snapshot/screenshot，人接管时也可读；所有点击/输入/滚动/导航/标签变更仍需操作权，读取不偷偷切页。OAuth临时页读写拒绝，元数据不泄漏；新增3项控制回归和2项原生可见回归均通过。
- 最后组合Gradle构建 **2分23秒成功**：modern/compat debug、modern AndroidTest、**JVM97项，0失败/错误/跳过**；modern lint **0错误/71警告/1Hint**。Gradle8.13、AGP8.13.2、Kotlin2.3.10、compileSdk36，target34/min26；前一组合构建9分59秒和实际79项依赖解析属于中间结果，未替代最后版本。
- 同一专用 `Pixel_7_API_34_arm64 / emulator-5572`、API34/WebView159，核对包名/target/证书后覆盖安装实际debug APK。**两组41项全过**：核心23项139.877秒，关联18项133.720秒；无失败/跳过/host timeout/仪器中断。含上传5、控制13、原生撤权可读2、玻璃导航3、认证2、viewport1、Blob1、安装器5、文件5、DSH全屏1、整页/缩放/小窗1、通知/density1、接管/后台/重建1。
- 第一轮原上传3项失败（7.309秒）仅证明MIME/非法URI/重复回调缺口，直接文件字节本身成功，因此撤回初始contentAccess根因判断。SDK缺失4分33秒及Maven DNS1分53秒失败已补环境/重试解决，不计产品通过。最初组合上传5项均失败（56.671秒），定位为loadDataWithBaseURL无历史URL的测试页与新原生origin校验不符；只改夹具为真实HTTP/loadUrl、焦点首帧与触屏坐标，最终5项通过，未放宽产品校验。
- 宿主工作流12、发布12、公开边界19项本轮通过。测试APK为 `com.tanuki.modern.workspacecheck`、0.1.3/5 debug，开发证书不变；**14,110,161字节**，SHA-256 `fa2765471e57bcc9b1889d9b7f85afc6f2d04a8fede773d810b506460cf01b5b`，副本在builds/workspacecheck/pr2-upload-browser。既有releases/0.1.3六附件校验通过，未改写。
- 真实MIUI/账号/模型、完整Ubuntu/Node/DSH会话及低API渲染未本轮验收；Compat仅编译。既有退出全屏systemBars断言未修复、未计入41项。API Key保存继续暂停。可复现选择见下节，数据边界见[SECURITY](SECURITY.md)。

### PR #2 组合41项的可复现选择

整类：`DshFileUploadTest`、`AgentBrowserControlTest`、`WebAuthenticationTest`、`DshViewportTest`、`BlobDownloadTest`、`ApkInstallAccessTest`、`FilesBrowserPresentationTest`。另选如下方法（完整类名前缀为 `com.tanuki.`）：

```text
BrowserWorkspacePresentationTest#revokedAiKeepsDshBrowserEntryAndUserPageVisible
BrowserWorkspacePresentationTest#defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation
BrowserOverlayPresentationTest#revokedAiCanStillOpenAndViewBrowserOverlay
BrowserOverlayPresentationTest#fullDocumentAndAiZoomAreIndependentOfSmallWindow
BrowserOverlayPresentationTest#displayDensityKeepsCollapsedControlsReachableAndNotificationStopIsFinal
SetupPresentationTest#glassNavigationBlursPixelsAndKeepsTabsClickable
SetupPresentationTest#glassNavigationDragPreviewsThenCommitsOnceAndCancels
SetupPresentationTest#glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable
SetupPresentationTest#actualDshWebViewSurvivesFullscreenWithoutReload
```

官方固定0.2.1-rc.5上传/UI公开包经仓库锁SHA-512核对：File/Blob走Blob Worker XHR原字节上传；只有显式ReadableStream走stream fetch，勿为普通附件引入HTTP流兼容改写。上述用例是合成HTTP页面、MediaStore文件和RPC，不是实际模型任务。

## 历史：PR #2 作者的同步后验证（2026-11-04，独立历史）

作者在隔离包/API36 `Tanuki_UI_API36 / emulator-5554` 跑97项JVM、modern lint0错误/71警告/1提示，双debug/AndroidTest编译及8项仪器回归通过：Setup的三个glassNavigation和actualDshWebView全屏，以及ApkInstallAccess的预读授权、旧VIEW无预授权、旧URI/到期回收、外部URI拒绝四项。SDK36可空applicationInfo按flags=0拒绝处理，syncNotices使用Sync防旧资产残留；曾因重复Apache资产构建失败，改为共享全文/保留NOTICE后通过。不是本机API34或本轮0.1.4的新跑结果；低API、真机/真实环境仍未验。

## 历史：液态玻璃分支验证（2026-11-03，整合 main 前）

- Kotlin2.3.10/Compose1.10.3/Backdrop1.0.6 下，双debug/AndroidTest、97项JVM通过；双lint各0错误/70警告/1提示，31项宿主回归通过。API36隔离包的10项E2E通过，覆盖真实拖动/取消/RTL/键盘、大字体、原生采样对齐、WebView切页/全屏及设置/文件/更新界面。
- 当时版本0.1.1/3，不代表本轮0.1.3/5重测；低API/真机/真实环境未验收。归档必要结论后移除重复过程交接，后续结果见[测试现状](TEST-REPORT.md)。

## 历史：v0.1.3/5 安装器URI修复与发布包验证（2026-11-03）

- 用户在「设置→应用更新」安装时报MIUI FileProvider未导出拒绝，要求修复推送后生成0.1.3。0.1.2/code4中间包已归档，最终版本0.1.3/code5，保持原workspacecheck包名/开发证书。
- 先补安装器回归，再实现ClipData与系统处理器单文件只读授权、最多10分钟及下次操作/失败回收、进程重建按原期限恢复计时。实际系统确认页仍复现Permission Denial，定位原两个authority共用同一provider组件；改为独立更新/浏览器子类后通过，未开放provider或扩大目录。
- 新类尚未实现时编译29秒失败；实现后有一处ActivityInfo空值编译问题，修正后debug构建/JVM/lint通过（2分35秒）。首次设备5项中4通过，实际安装器确认页等待失败，单例重跑同样失败；系统日志证明获取provider被拒绝。拆分provider后debug构建2分20秒通过，**5项安装器回归全过，4.723秒**。实际系统安装器已读出APK标签并显示确认页，随后取消，没有自动安装。
- 权限回归核对Android真实安装器UID与普通匹配App UID、ClipData/单文件只读、拒绝写入/持久/前缀授权标记、旧文件与到期回收、非更新URI拒绝、不同provider组件及非导出状态。修复后97项JVM全过，debug lint0错误/53警告/1提示；发布12/公开边界19项宿主复跑通过。
- 修复先推送为6cfda3e，再构建最终0.1.3/code5候选release：构建102.7秒、原生对应源码17.4秒，实际APK为com.tanuki.modern.workspacecheck、ARM64、min26/target34、non-debuggable，开发证书不变。APK **7,926,865字节**，SHA-256 `dbbb4cf2647ed00f6a44423c61a4cdaef76bad730a61a3aaced48f1f8d18b6df`；两个文件provider组件独立、均非导出且仅允许URI授权，清单/签名/字节/源码与原生附件校验和公开边界扫描通过。
- 最终release AndroidTest、release JVM及release lint单一Gradle构建1分52秒成功；**release JVM97项全过、0失败/错误/跳过，release lint0错误/53警告/1提示**。同一AVD实际覆盖发布APK及配套test，携带 `verifyUpgradeMarker=true` 运行11类选定 **34项全过，171.826秒**，包含新增5项、真实系统确认页、浏览器/文件/进度相关既有范围与覆盖前合成文件原值；无跳过、host timeout、ADB断线或仪器中断。
- 独立APK核对最初误把合并manifest的provider总数断言为2，忽略AndroidX Startup，改成按updates/browserfiles两个authority筛选后通过；这是核验脚本误判，未修改APK或放宽两者独立/非导出/只读边界。最终收尾文档统一提交后刷新源码与6附件清单，APK必须维持上述已测SHA。
- 这些为AOSP ARM64 API34合成回归；MIUI真机、完整Linux环境、真实账号/模型仍未测，进程死亡后的期限恢复未实际杀进程验证。既有全屏退出断言未在本轮修复或纳入34项通过。完整步骤见[应用更新说明](APP-UPDATES.md)。

## 历史：v0.1.2/4 中间包验证（2026-11-03，已归档不交付）

- 用户确认0.1.2并要求先推送本地源码、再打包。主目录已从67216c9快进至用户合并PR后的ece5c82，合并代码树与已测PR 5e08178一致；仅将版本默认值/源码包名更新至0.1.2/4，补齐实际58项依赖及上游许可、同步交接/发布文档，无业务行为修复。
- 公开v0.1.1/v0.1.0附件的GitHub SHA-256与本地旧APK一致，apkanalyzer实际code为3/1，设备与撤回候选均为3；新版code4单调递增，沿用原workspacecheck开发证书。
- 本轮主目录新跑：发布12项、工作流12项、公开边界19项宿主回归通过；97项JVM无失败/错误/跳过，debug lint 0错误/53警告/1提示，Gradle 1分57秒成功。112个本地Markdown链接与diff格式检查通过。
- 准备提交681f55a先推送后，release构建109.1秒、原生对应源码12.8秒成功，实际0.1.2/4、non-debuggable、ARM64、SDK26/34、同开发证书与6附件校验通过；release AndroidTest构建43秒。实际APK覆盖后29项选定回归全部通过（153.118秒），包含覆盖前私有合成标记读回；这组此前未覆盖实际系统安装器读文件，因此不能代替后续URI修复验证。6附件原字节归档到archive/0.1.2-code4-before-uri-fix，旧16归档文件不改，归档索引共22文件。

## 历史：PR #1 界面改版隔离验证（2026-11-03，验证时尚未合并）

- 固定 [PR #1](https://github.com/leezzou/tanuki/pull/1) head `5e081784707352f35564890ad139b50580190661`，共同祖先为用户最新 main `67216c9561294e196d5e678c381b09888bc61e30`，ahead2/behind0；收尾远端引用仍一致。两个独立 worktree 的产品代码均保持各自提交原样，主工作区只记验证文档，不自动合并。
- PR 的 `verify-workspace.sh` 构建阶段通过（3分37秒）：Modern debug app/test、97项 JVM（0失败/错误/跳过）、lint 0错误/53 warnings/1 information。另顺序编译 Compat debug 通过（1分9秒），未安装不同包名或在旧 Android 上运行。
- 复用 `Pixel_7_API_34_arm64` / `emulator-5572`，ARM64 API34、WebView159.0.8133.0、专用合成数据，无安装/真实任务。实际 APK 包名、test target、开发证书一致后同包覆盖；覆盖前、PR安装后及main/PR相互覆盖后的合成文件读回均通过。最终保留 PR debug v0.1.1/3，不是前轮发布 APK 或正式签名包。
- PR 首轮受影响 UI 组22项：21通过/1失败（177.584秒）；文件/浏览器安全扩展组40项：39通过/1失败（160.375秒）。覆盖玻璃背景像素模糊/点击/RTL/200%字体、安装步骤与进度、文件编辑复制多选、设置与更新入口、浏览器多页/收藏/历史/搜索/下载、触摸暂停/30秒归还/显式撤销、整页尾部截图/AI缩放/小窗、WebView保留、合成外链/认证与Blob等；未运行依赖已装运行环境的两个用例，不把未选择算通过。
- 失败对照：`BrowserWorkspacePresentationTest#newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument` 在第227行退出全屏后的 `systemBars()` 可见性等待失败，PR 单独复跑仍失败（23.799秒），main 同点失败；根因未修复，不宣称该功能已通过。`BrowserOverlayPresentationTest#displayDensityKeepsCollapsedControlsReachableAndNotificationStopIsFinal` 第303行通知动作缺失，main也同点失败（两项对照共30.540秒）。设备通知权限原为关闭，正常点击原生入口和系统「允许」后，此通知用例 main 1项通过（11.635秒）、PR与合成文件复测2项通过（11.619秒）。通知授权保留，density恢复420。
- 因此本次62个不同设备用例累计61通过、1项既有全屏断言失败；复跑不重复计数，首轮失败不抹掉，无host timeout/仪器中断/跳过。未发现本 PR 新增功能回归；真机、真实账号/模型、完整 Ubuntu/Node/DSH、旧 Android 渲染与正式签名未验收，API Key保存仍暂停。
- 流程缺口：PR原样 `check-handoff.py` 会报 Stale handoff；本地测试副本按规则新增本会话交接并刷新后才执行构建，未关闭检查。合并后须同步测试记录、刷新内容指纹；本次没有提交/推送这些文档。当时交接280指纹文件、源码283条目（含原生源码），公开扫描0发现、SHA通过；源码只含main及验证文档，不交付未合并PR APK，0.1.1发布附件未改。
- 后续用户已在 GitHub squash 合并为 `ece5c82`，0.1.2打包轮快进到该提交；其代码树与上述固定PR一致。同步与新包结果另见[测试现状](TEST-REPORT.md)，不将本节结果冒充新release重跑。

## 历史：产物分类验证（2026-11-03，非产品重测）

- `scripts/test-app-release.py` 12项、`test-agent-workflow.py` 12项、`test-publication.py` 19项均通过；源码分类、原生附件白名单、发布收集、模拟正式签名分类输出和清单相对路径有回归覆盖。两个签名/原生打包 shell 语法检查通过。
- 迁移前记录22个产物文件的SHA-256，分类后逐一确认所有原始内容仍存在，未删除旧APK/源码；当前发布只保留0.1.1，旧0.1.2移入撤回归档。归档清单含16个文件。
- 新增路径回归初始1失败/3错误；实现后通过。首次工作流回归有1项合成fixture缺少新说明文件，补fixture及实际分类输出断言后12项通过，未放宽签名路径保护。
- 本次只改宿主脚本/文档和移动产物，未重编APK、未运行Gradle/JVM/lint/模拟器、未操作正式密钥或重新执行原生源码打包；下述97项JVM与20项设备是前轮结果，不计为本轮新跑。原交接在0.1.2提交前清理，本节保留实际验证与失败，分类和归档校验入口见[取包说明](ARTIFACTS.md)。

## 历史：v0.1.1 产品验证：登录、空闲权限与应用更新（2026-11-03）

目标 `com.tanuki.modern.workspacecheck`、`versionName=0.1.1` / `versionCode=3`，开发证书。代码改动先加回归再实现；不是生产证书/真实登录/模型任务的正式验收。

| 范围 | 本轮实际结果 | 限制 |
|---|---|---|
| JVM | **97 项通过，失败/错误/跳过 0** | OAuth 入口/一次票据、空闲/显式撤销、Feed/清单/数字与 URL、字节/文件链接/哈希/APK 身份等；不是设备系统安装链 |
| modern debug 与 AndroidTest 构建 | 成功；明确核对包名、versionName/code、ARM64 和实际开发证书 | `-I scripts/workspace-verification.init.gradle -PtestBuildType=debug -PdevelopmentReleaseSigning=true`，无并行 flavor 构建 |
| debug lint | **0 error，53 warnings，1 information** | 包含 UsableSpace25、RequiresFeature9、GradleDependency7、交互/可访问性等提示；未宣称全部既有或清零 |
| 宿主脚本 | 发布准备 9、工作流12、公开边界回归19，均通过；签名 shell 语法通过 | 合成 badging/证书数据，不读取正式密钥 |
| 复用模拟器 debug | `Pixel_7_API_34_arm64` / `emulator-5572`、ARM64 API34/WebView159，**6 类19 项最终全套通过** | `AgentBrowserControlTest`、`AppBrandingTest`、`ApplicationUpdateNativeTest`、`ApplicationUpdatePresentationTest`、`BrowserIntegrationTest`、`WebAuthenticationTest`；不是前轮14类54项全部重跑 |
| 官方登录合成路径 | 官方平台授权、预开空白异步弹窗/主框架导航、一次性精确 callback、来源/端口/重放拒绝通过 | 未使用真实 DeepSeek 账号；管理 token/Cookie 不复制至网页或日志 |
| 浏览器30秒 | 设备真实等待验证临时接管归还；交互复位/显式撤销不恢复等通过 | 后台本身不撤销；不改变进程级整页绘制设置 |
| 实际点击更新检查 | 原生设置显示「暂无可用于应用内更新的 Release；发布时需附带 app-update.json」 | 公开 Atom/附件，**不调用 GitHub API/不需要 token**；无本版清单时不假装有更新 |
| 原生覆盖文件基线 | 单独 Native 3 项通过，种合成私有文件；发布 APK 覆盖后加 `verifyUpgradeMarker=true` 读回原值并清理合成文件 | 未重新创建冒充保留；不是完整 Linux/真实用户数据覆盖测试 |
| 版本更正前 0.1.2 non-debuggable 包/覆盖后回归 | 一键准备脚本成功，实际 APK 包名/0.1.2/3/SDK26/34/ARM64/开发证书核对；同一 AVD `adb install -r` 后 **6 类20项通过，104.346秒** | 发布目录真实 APK 被测试；没有生产签名/Release 上传，AndroidTest 与 debug 同证书 |

最终用户更正为 v0.1.1 后重新执行 release/AndroidTest 构建、97 项 JVM 与 debug lint，结果仍如上表；`prepare-app-release.py --version 0.1.1 --version-code 3 --channel workspacecheck` 成功。覆盖前重新种合成私有文件，安装最终 0.1.1 APK 后加 `verifyUpgradeMarker=true` 跑同6类，**OK (20 tests)，113.154秒**，无失败/跳过/ADB断线，开发证书不变。发布打包另修正 ZIP 版本根目录与扁平目录原生 SHA 清单各一项，9 项宿主回归通过。

首轮18项中合成 WebView 等待超时1项，及 UI fixture 未等异步回调/小窗遮挡，均保留为失败尝试；补阶段诊断、正确等待/关测试小窗后最终19项通过。原生测试曾引用错误字段/参数次序导致编译失败，修正后完整构建通过。没有把跳过或主机超时计为通过。当前真实账号、真机、完整 Linux 环境覆盖/弱网首次安装、未来更高 Release 系统授权安装链仍待验；API Key 保存继续暂停。

v0.1.1收尾98个本地链接、Git候选/索引各278文件、源码/实际APK公开扫描0发现；外部SHA及独立解压交接通过（277指纹文件、ZIP280条目）。曾遇package service未就绪、SDK环境/检查参数与SHA工作目录误用，等服务就绪并修正调用后通过；合成userinfo等价改写消除误报，没有放宽校验。OAuth辅助调查仅为公开协议静态核对，Node路径失败不计独立通过。产物和数据边界见[应用内更新](APP-UPDATES.md)、[发布说明](RELEASE.md)。以下全部是前轮/历史范围，不计为本轮新跑。

## 历史：文档维护验证：提交前清理交接（2026-11-03，历史）

- 仅修改工作规则、发布/接手文档和交接引用，清理 4 份已被替代的过程记录；未修改产品代码。
- 新跑 `python3 scripts/test-publication.py` 19 项、`python3 scripts/test-agent-workflow.py` 12 项，均通过；本地 Markdown 链接检查通过。该检查不自动判定自然语言交接是否过期。
- 没有重跑 JVM、lint、AndroidTest 或设备任务；此前发布咨询已成功构建标准 modern unsigned APK（`com.tanuki.modern`、仅 ARM64、非 debuggable、未签名），不是本次清理的新构建，也不是可直接安装的正式包。
- 保留以下修复轮与前轮的原始验证范围；交接印章/源码包最新校验结果见[当前状态](AGENT-STATE.md)。没有新的 Git 提交/推送、tag 或 Release。

## 历史：产品修复验证：DSH 解析与弱网恢复（2026-11-03）

| 范围 | 实际结果 | 边界 |
|---|---|---|
| 预置官方依赖锁 | 686 个非根记录均为官方 HTTPS/SHA-512，文件摘要与 APK 固定值一致 | 从官方 registry 新生成的公开元数据，不含依赖实现，不等于发布者签名 |
| 产品依赖图脚本宿主验证 | 模拟 Linux/ARM64/glibc、Node 24.22.2/26.13.0/22.23.4，各选中 560 个归档且不改锁；3 个错误来源/入口校验/缺失必需依赖样本被拒绝 | 使用宿主 npm 11.19.0；不是 Android、PRoot、下载或实际安装测试 |
| JVM | 64 项通过，失败/错误/跳过均 0 | 新增锁缓存、默认预置锁、隔离/损坏/符号链接/失败重试与命令到期/外部取消回归；不代表手机性能 |
| Android 编译/组装 | modern debug、开发签名 release、debug AndroidTest 均成功 | 单一 init/flavor 串行 Gradle，完整构建/JVM/双 lint 4m7s；更新声明后再次组装，不安装 |
| lint | debug/release 各 0 错误、49 警告、1 提示 | 非零警告，不能当全量产品验收 |
| APK 身份与签名 | debug/release 均为 `com.tanuki.modern.workspacecheck`、Tanuki、仅 ARM64；debug=true/release=false；AndroidTest target 同目标；apksigner verify 成功 | 继续使用原开发证书，不是正式签名；未覆盖安装 |
| 公开边界与宿主回归 | Git 工作树/索引扫描 0 发现；19 项上传脱敏、12 项交接/保护回归均通过；两 APK 与重建原生对应源码归档各 0 发现 | 规则有范围限制，不扫描用户数据、真实凭据或设备 |
| 源码/迁移 | 258 个参与交接指纹的公开文件；源码 ZIP 261 个文件（含两份原生附件），0 发现；源码/双 APK/原生外部清单全部匹配；独立目录交接/边界/宿主锁/19+12 项回归通过 | 不依赖原工程路径/Git/私有缓存；结果回填后再次打包核对，不计为 Android 设备通过 |

```bash
python3 scripts/test-dsh-lock.py
source scripts/env.sh
export ANDROID_SDK_ROOT="$TANUKI_SDK"
./gradlew --no-daemon -PtestBuildType=debug -PdevelopmentReleaseSigning=true \
  -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleModernRelease :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug :app:lintModernRelease
python3 scripts/test-publication.py
python3 scripts/test-agent-workflow.py
python3 scripts/check-publication.py --git
```

- 最终 debug APK SHA-256：`f98d770eb3d0ad51b302e0deab8c456a22fd5f1d92beb0371b26c03cf551c0c5`。
- 最终 release APK SHA-256：`360f4b2408ccc31712e72cc291153f6b2150adee2ab1d38112ee562f7e211d77`。
- 开发证书 SHA-256 继续为 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。
- 初次 JVM 执行 64 项中有 1 项测试断言失败：协程栈恢复可复制 `CancellationException`，不能要求对象引用相同；已改为检查取消消息与只调用一次，随后 64 项全部通过。没有将首次失败计为通过。
- 仪器回归已补「已安装/缓存锁复用、无元数据解析、现有程序不变」断言，但本次**仅编译**。默认版确实可跳过元数据解析已由产品逻辑/宿主依赖图和 JVM 回归核对；手机弱网提速幅度、完整候选安装、超时后重试和覆盖升级尚未设备验证。
- 没有延长原请求/总命令超时、绕过完整性、删除已安装组件或用户数据，也没有安装、签名迁移、发布、提交或推送。设备待验还包括实际npm缓存写入、同版本修复/其他版本更新、归档中断重试、清缓存后预置锁恢复、实际Node/npm切换重检及无可信锁版本解析回退；不承诺弱网提速倍数。

## 历史：前一轮构建/迁移记录（2026-11-02，非本轮重跑）

以下保留前轮的实际范围与散列供对照，**旧 APK 散列不能用于本轮修复包**。

| 范围 | 实际结果 | 边界 |
|---|---|---|
| 上传与脱敏宿主回归 | 19项通过 | 工作树/索引、凭据/身份、品牌/路径、归档预算/元数据、Kotlin字符串与必要署名等合成样本 |
| 工程宿主回归 | 12项通过 | 交接/迁移、模拟设备保护、debug/release包名隔离、正式密钥相对路径/符号链接边界；不调用真实ADB/Gradle或密钥 |
| Android编译/组装 | modern debug、release、debug AndroidTest均成功 | 单一Gradle流程，4m7s；没有执行设备instrumentation |
| JVM | 45项通过，失败/错误/跳过均0 | `testModernDebugUnitTest`；不代表Android/guest/模型实测 |
| lint debug及release | 各0错误、49警告、1提示 | 存量警告保留，非零警告，不是全量产品验收 |
| APK | 两包标签Tanuki、目标均`com.tanuki.modern.workspacecheck`、仅ARM64；debug=true、release=false | `aapt dump badging`核验；test target同目标；不安装 |
| 签名/公开边界 | 两包apksigner verify成功，使用同一开发证书；各自递归扫描0发现 | 不是正式证书；自动规则有范围限制 |
| 原生源码 | 对应源码归档生成成功，公开边界/归档扫描0发现 | 固定PRoot提交与talloc SHA256；不等于设备运行通过 |
| 默认release签名 | signingReport：modern/compat的Config/Store均null | 未传开发签名属性，默认unsigned；compat未编译 |
| 源码/迁移 | 251个源码文件（含2个对应源码附件），ZIP递归扫描0发现，外部散列均匹配；独立目录交接/边界及19+12项宿主回归通过 | 不依赖原工程路径/Git/私有缓存；TAR元数据已归一化 |

```bash
python3 scripts/test-agent-workflow.py
python3 scripts/test-publication.py
source scripts/env.sh
./gradlew -PtestBuildType=debug -PdevelopmentReleaseSigning=true \
  -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleModernRelease :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug :app:lintModernRelease
```

`AppBrandingTest.applicationAndLauncherAreNamedTanuki`检查应用标识、应用类、资源和Launcher标签；本轮仅编译，不在设备执行。release开发签名仅由显式属性启用，默认release留给维护者正式签名；[RELEASE](RELEASE.md)列明方式。

开发证书SHA256：`371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。

- debug APK SHA256：`bb9184a657b94f3718353a68c3c68a189639ca2637be3ddc082045584829c7e8`
- release APK SHA256：`df929e811749c10dd0274c4f2485a710d6eccf61a8a20b6a2cc63d18c453ad9c`

Git与源码边界扫描通过，249个Git候选、0索引、0发现；公开归档/迁移范围保留于本节表格，原已完成交接在0.1.2提交前清理。原生依赖官网首次下载HTTP504，使用官方FTP镜像且SHA256完全匹配后重试成功；未放宽TLS/哈希。

发布扫描不覆盖所有自定义秘密、姓名、图片像素或Git历史，第三方必要许可署名保留。原始日志不上传，不以本机缓存作为交接依据。

## 历史：参考范围（不是本轮设备结果）

既有版本曾通过14类54项API34 ARM64/WebView159设备回归，覆盖浏览器权限、多页、整页尾部截图、缩放/小窗、文件/容量、安装/基础工具和rootfs恢复；使用合成页面，不调用模型或真实微信登录。本轮受影响范围未设备重跑，不能将参考数字算作当前APK通过。

原生运行路线曾验证普通UID、non-debuggable环境下的Ubuntu/Node/PTY/HTTP/DNS/HTTPS及官方DSH；不是跨设备、完整模型任务或安全沙箱证明。

## 历史：未测与限制

- 本轮未执行长期生命周期、真实guest文件/进程所有权与真实Skill/模型任务；桌面标识、通知停止和浏览器/文件的合成范围以本版首节为准。
- 本轮已做合成整页尾部像素、AI缩放和小窗回归；跨机型/旋转、既有退出全屏断言仍须单独验收，不能只查DOM。
- 真实模型/微信登录、HyperOS、长期后台、跨WebView/Android、16KB page-size、全部更新/恢复和正式签名未全面验收。
- 快照仍拒绝超出既有白名单的绝对软链接，包括只读工具/下载挂载；未扩展该安全范围或实测相应场景。
- 当前登录跳转仅合成回归已验证，真实账号仍未验收；API Key 保存继续暂停。跳过、超时、失败或 ADB 断开不计通过。

设备测试先确认专用数据、无apt/dpkg/真实任务并明确选择设备；本轮对同包同证书APK覆盖安装，不卸载、清数据或恢复快照。依赖完整运行环境的用例仍需另满足前置条件，见[上手指南](AGENT-QUICKSTART.md)。
