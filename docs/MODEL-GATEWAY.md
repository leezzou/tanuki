# 账号、模型和 Agent

## 把 DeepSeek 分给 Codex

1. 从欢迎页或新对话顶端点「登录 / API Key」。在「账号登录」点「登录 DeepSeek」，或点「填写 API Key」保存渠道。可以先配置，稍后再准备运行环境。
2. 在已登录的账号或「按渠道」的密钥旁点「分配给助手」，选 Codex，再选具体模型。在确认框核对渠道与计费来源，点「确认分配」。也可以先点「测试」单独验证模型。
3. 在「按 Agent」核对 Codex 下方的渠道和模型。如果手机还没准备好，回到「使用本机」安装基础环境，只安装 Codex 就够了。新建 Codex 对话时使用刚刚选好的模型。无需为这个渠道登录 ChatGPT 或安装 DSH。
4. 希望 Claude Code 也使用这把 Key 时，再为它明确选择模型。第一次开放渠道只授予选中的模型。原本已经可见的渠道保留原授权范围。需要增加可选模型时，编辑渠道的「可见范围」。只想临时换模型，在聊天里点「切换模型」。

快捷分配支持本机已登录的独立 DeepSeek 账号和保存了密钥的兼容渠道。按实际协议列出可用的 Codex、Claude Code、Gemini CLI、OpenCode、Qwen Code、Goose、Pi。原来隐藏或暂停的模型不会因修改默认项自动开放给其他助手。账号过期、目录为空或渠道停用时，请先重新授权、刷新模型或启用渠道。新默认只影响之后创建的对话。已有任务继续使用原来的选择，原渠道被停用时会停止调用。

## 兼容服务的返回格式

兼容服务有时会把流式回复标为普通文本或 JSON。经过手机密钥渠道时，豆芽在开始处检查少量响应数据，按实际格式读取。如果工具已经运行、但下一轮推理失败，请先核对渠道给出的错误类别。权限、额度、认证和中断需要分别排查。浏览器成功打开网页只说明这次工具操作已执行。重试前请先确认网页或文件的操作是否已生效。

电脑服务有独立的[渠道设置](../host-service/README.md#在电脑配置-claude-和-gemini)。在电脑上按 k，可添加、切换、暂停和移除专用渠道。菜单中输入的密钥只保留到本次退出。更换活动渠道会中断该助手的任务，请先等任务完成。不会从手机复制凭据或自动选其他收费渠道。

从 0.1.64 起，如果助手要求流式 Chat Completions，上游却返回一次性 JSON，网关先收齐一份回复，检查完成原因、拒绝、工具标识、参数和请求允许的函数，之后把正文、推理和工具保留在各自字段，使用 SSE 返回。只发一次用量和结束标记，不进行第二次上游调用。原生 SSE 仍走流校验，非流式请求仍返回原生 JSON。这个修正解决了 OpenCode 1.19.6 在此场景读不到首条回复并重复请求的问题。测试服务的受控 403 与个人账号的供应商拒绝需分别核对。

## 先确认模型能回答

1. 在手机的「账号与模型」里登录 DeepSeek，或点「填写 API Key」添加一个渠道。同一密钥可选多个模型。获取目录失败时核对供应商和地址，支持手填的渠道也可以直接输入模型 ID。
2. 在「按渠道」打开该行的「⋯ → 测试模型」，选好模型后点「发送测试」。测试只发送一条固定短句，可能消耗额度。测试期间可以取消，已经送到服务端的请求仍可能计费。收到非空模型文字才算成功，单独的 HTTP 200、网页、仅思考内容和未完成的流均不能通过。
3. 无需安装 Agent 就能测试密钥、免密渠道和豆芽内登录的 DeepSeek。也可以在「账号登录」点 DeepSeek 账号旁的「测试」，查看账号返回的文字模型，选好模型再点「发送测试」。只用该账号发送一次固定短句，不授予任何助手使用权，不改变默认模型。ChatGPT 方案仍沿用已分配且仍获准使用的助手和模型。本机 DSH 自己的登录不作为独立测试渠道。
4. 暂停整个渠道、收回某位助手的授权和停用某个模型是独立操作。测试通过只表明这次请求收到了答复，工具、图片、思考档位和各 CLI 的请求仍需单独验证。

Claude Code 与 Gemini CLI 保留安装和运行能力。手机上的豆芽不提供这两个产品的个人订阅登录，也不从 CLI 原有登录自动取用额度。给它们选择可用的密钥或其他明确授权的模型渠道。关闭或删除渠道不会触发换账号重发。

Claude 使用[官方 CLI 的隔离启动参数](https://code.claude.com/docs/en/cli-reference)，只把本轮允许的豆芽 MCP 工具显式传入。实测 2.1.358 在此模式提供 Bash、Edit 和 Read，浏览器工具可直接调用。不会自动加载个人命令、钩子或技能。Gemini 使用[API Key 认证](https://geminicli.com/docs/get-started/authentication/)，项目配置要求切换认证方式时，本次调用停止。请检查项目设置或选择其他项目。信任目录不代表授权项目代选账号。

连接电脑时，手机不会把本机密钥发给电脑。[豆芽电脑端](DESKTOP-HOST.md)的 Claude Code 只使用该电脑上的专用 API Key，凭据留在电脑。SSH 上的 Claude Code 与 Gemini CLI 也只接受该电脑[单独指定的 API Key 和模型](REMOTE-HOST.md#ssh-上的-claude-code-和-gemini-cli)，仅开放文字对话。终端中由用户自行运行的命令、外部服务和自定义 CLI 有各自的配置。

## 查看模型能力和设置输出上限

从首页点「登录 / API Key」，在账号或渠道右侧点「⋮ → 模型详情」。选择完整的模型名，可以查看供应商目录提供的上下文、最大输入输出、图片、工具与思考能力。首次使用旧渠道时，进入「编辑渠道 → 获取模型」，确认并保存即可同步。缺失的能力显示未知。目录声明不保证每个助手都支持。

- 适用于本机受管的 DeepSeek 账号和兼容密钥渠道。可在没有安装任何助手前配置。一个渠道的两个模型能各自保存上限，同一个模型在不同渠道也互不影响。
- 在「每次最多输出」填入正整数，点「保存上限」。下次受管请求开始生效。上限会结合已知目录限制，保留助手原本更低的值。未设置时跟随原请求，点「恢复默认」可撤销。不会延长上下文，也不能保证实际输出字数。
- 设置和目录信息按渠道身份、连接版本和完整模型 ID 隔离加密。临时目录结果最多保留 10 分钟，保存时核对来源、地址与授权。更换密钥或地址后需要重新确认。已启用的设置若损坏，暂停相关请求，避免静默丢失限制。
- 同一个 DeepSeek 登录期间，若刷新时目录暂空，旧的请求授权失效。模型重新出现后，保留原设置与本机用量。重新登录或更换凭据时分开记录，需重新确认输出上限。
- 对需要重组协议的受管请求，Gemini 和 Messages 明确指定的思考预算仅在手机内用于核对上限。预算达到或超过已设置的输出上限时，本次请求在本机结束。不会将本机校验字段发给模型服务。
- 转译前检查限制冲突，转译后核对目标协议的字段。请求与思考预算等约束冲突时提示调整，不会换渠道、关闭思考、增加预算或重复调用。原生订阅与远程电脑上的独立进程不受手机端限制。

协议字段对照 [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)、[Responses](https://developers.openai.com/api/reference/resources/responses/methods/create)、[Claude Messages](https://platform.claude.com/docs/en/api/messages/create)、[Gemini GenerateContent](https://ai.google.dev/api/generate-content) 和 [DeepSeek Chat](https://api-docs.deepseek.com/api/create-chat-completion)。模型上限只约束一次请求，不代表计费额度。

## 查看用量和最近一次结果

在「账号与模型」中，打开受管账号或密钥渠道旁的「⋮ → 用量与健康」。不必安装助手或启动 Linux。选择今天、近 7 天或近 30 天，再按模型或助手分组。日期按照 UTC 统计。可直接刷新本机记录，刷新不会发送测试请求。

- 仅统计本机经豆芽受管网关发出的推理。登录、刷新授权、查询模型、连接检查及在出站前被拒绝的请求不计入。明确发送的模型测试单列。跨设备调用、助手私有登录和直接访问其他服务的费用请在对应设备或供应商查看。
- 以供应商实际报告的分项和总量为准。缺失项单独显示。不会将之前的会话倒推成账单。最近的主动取消与最近一次有结果的推理分别展示。模型明确拒绝回答时保留已报告用量，归入拒答。工具参数同名字段不会影响判断。Messages 仅报告 5 分钟或 1 小时缓存写入量时统计已知分项，同时提供写入总量时只采用总量。遇到 403 先检查模型权限，浏览器打开页面与模型同意继续处理是两个独立结果。
- 账本在设备本机加密存储。仅保留渠道代次、模型、客户端、时间、分类、计数等统计，不保存提示词、回复、工具正文、服务地址或凭据。账本按天汇总，访问时清理过期行。超出细分上限时页面标明明细不完整。暂停后可查看，换密钥或地址后按新连接统计，永久删除渠道会清理相应记录。统计失败不会重发模型请求。

## 本机请求经过哪些组件

```text
手机上的官方 CLI
  Codex           Responses
  Claude Code     Messages
  Gemini CLI      Gemini
  兼容客户端      Chat Completions
        |
        v
每轮独立的回环桥 ── 工具范围、会话和流式回复
        |
        v
Android 宿主 ─── 复核助手、账号版本、模型、权限、当前任务
        |
        +-- API Key / 显式免密
        |     单次票据 -> Magpie Go 转换器 -> KeyTransport
        |
        +-- DeepSeek 登录
        |     单次票据 -> Messages 校验 -> Go 格式修正 -> 账号服务
        |
        +-- ChatGPT 方案
        |     单次票据 -> Responses 校验 -> 账号服务
        |
        +-- 明确选用的 DSH 账号
              已登记的本机服务 -> DSH 授权的模型
```

- [ChannelBinding](../app/src/main/kotlin/com/tanuki/chat/ChannelBinding.kt) 固定本次选择。[KeyPort](../app/src/main/kotlin/com/tanuki/chat/KeyPort.kt) 复用同 UID 抽象套接字。票据只可兑换一次，15 秒内必须交付请求。发出前再次检查同一授权，撤销会取消对应的在途请求。
- [MagpieCodec](../app/src/main/kotlin/com/tanuki/chat/MagpieCodec.kt) 启动随 APK 签名安装的进程。每个请求通过管道传递。进程没有渠道密钥、服务地址或账号发现功能，退出后不保留会话。转换器最多同时处理两个请求，联网等待不占用转换名额。
- [Go 入口](../runtime/magpie/core.go) 复用 [Magpie v0.1.7125](https://github.com/yetone/magpie/tree/350975bb6f449cb5fd44acb6f8ee1273b15bdcd0) 的供应商预设、可用协议判断、请求解析和构造、工具结构与厂商字段修正。采用 MIT 许可，保留[原文](../app/src/main/assets/licenses/Magpie-MIT.txt)。桌面账号发现、桌面服务、自动换渠道重试和插件均未启用。
- [内置桥](../app/src/main/assets/cli/model-gateway.cjs) 处理上游回复、流式事件、工具结果和本轮权限。命名空间工具、私有推理块和受限工具先在桥内按原权限整理。账号凭据或密钥不通过这条受管请求路径下发到 CLI。使用个人脚本、SSH、独立电脑服务或 DSH 自己的供应商设置时，各自的账号和运行范围仍然适用。
- [KeyTransport](../app/src/main/kotlin/com/tanuki/chat/KeyTransport.kt) 只访问用户指定的模型服务，禁用重定向和自动补发。官方 DeepSeek Key 按实际协议访问 Chat、[Responses](https://api-docs.deepseek.com/guides/responses_api/) 或 [Messages](https://api-docs.deepseek.com/guides/anthropic_api/)。DeepSeek 登录仅使用账号授权的 Messages 端点，不能把登录票据当作任意接口的 API Key。服务商返回的权限、模型和额度限制仍然有效。

## 请求失败时

- 模型列表返回 403 表示目录访问被拒绝。推理请求被拒绝和本机渠道已撤权都有独立提示。不要把浏览器已打开之后的模型拒绝当成网页打开失败。
- 401 时检查选中渠道的授权，402 或 429 时检查余额、配额和频率。404 时检查地址和模型标识，特别是代理前缀及版本段。400 或 422 时核对模型支持的协议、历史和工具格式。请勿粘贴登录凭据、完整网络日志或含令牌的链接。
- 本机受管密钥请求拒绝切换模型和备用模型列表。服务端自定义网关内部的计费和转发仍由该服务管理。

## 重建与验证

[构建脚本](../runtime/magpie/build.py) 需要 Git、tar、Python 3、Go 和模块下载能力。本轮使用 Go 1.27.5。首次构建下载固定提交并核对源码树和 MIT 原文。离线镜像可用环境变量 `DOUYA_MAGPIE_REPOSITORY` 指向包含该提交的 Git 仓库，并预先准备 Go 模块缓存。构建只读取固定提交的归档内容，不使用镜像工作区。

```sh
python3 -B runtime/magpie/build.py --host .build/mobile-core
python3 -B scripts/test-magpie-core.py .build/mobile-core/gateway-test
node --test scripts/test-model-gateway.mjs
./gradlew :app:buildMagpieCore
```

Android 产物为 `lib/arm64-v8a/libdouya-magpie.so`，属于可执行文件。除既有许可外，APK 中的 `assets/licenses/Magpie-dependencies.txt` 收录 Go 和参与构建的模块许可。
