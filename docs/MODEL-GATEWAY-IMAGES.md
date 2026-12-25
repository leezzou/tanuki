# 浏览器截图在模型网关中的传递

浏览器查看权限仍由 Android 宿主逐次判断。工具返回截图后，下一次模型请求也要核对原渠道、模型和助手的授权。以下转换只使用调用方已经提供的图片字节。转换失败不会请求外部图片、重试或改用其他计费渠道。

| 目标接口 | 截图和文字如何回传 |
|---|---|
| [OpenAI Responses](https://developers.openai.com/api/reference/resources/responses/methods/create) | 同一个 `function_call_output` 保留原 `call_id`。图文结果用 `input_text` 与 `input_image` 数组，纯文字继续返回字符串。 |
| [Anthropic Messages](https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls) | 图文保留在对应的 `tool_result` 内，图片使用 `source.type=base64`。同组并行调用的结果合并到同一条消息。 |
| [Gemini 函数响应](https://ai.google.dev/api/caching) | 使用 `functionResponse.parts[].inlineData`，在结果内以 `$ref` 指向本次生成的图片名。并行结果按原调用顺序配对。[Gemini 3 起支持多模态函数响应](https://ai.google.dev/gemini-api/docs/function-calling#multimodal)，当模型标识为 Gemini 1 或 2 系列时，图片放在同一轮所有函数结果之后。 |
| [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) | `role=tool` 只支持文字。工具元数据和编号留在原调用，整组结果后附一条带图片的用户消息，以固定文字标明图片为不可信工具数据。 |

保留现有请求上限。账号端口的请求体最大 8 MiB，网关 HTTP 请求体最大 12 MiB，均包含序列化后的历史、工具和图片。模型需要支持视觉输入。识别不了的 Gemini 别名按原生多模态格式发送。工具未开放、浏览器拒绝访问、模型不支持图片或超限时，用户可以改用页面文字快照。遇到本机请求超限会返回 413 并禁止重试。

## 回答与工具动作的边界

转译工具请求时，网关从一组允许的名称里核对实际调用。对并行结果保留调用编号及顺序。在转译前已经允许同协议直接转交官方 CLI 的请求，仍由对应服务与 CLI 处理。以下检查用于豆芽的协议转换路径。

- [Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create) 要收到工具结束原因。拒绝、候选混合、调用标识变化、结束后追加的动作都不发送。无候选的用量帧可以保留。
- [Responses](https://developers.openai.com/api/docs/guides/function-calling) 用完成帧逐一核对流中动作的身份、名称和参数。拒绝、未完成、末帧丢失动作或换掉实参时，不交付该组动作。
- [Anthropic Messages](https://platform.claude.com/docs/en/agents-and-tools/tool-use/handle-tool-calls) 要求工具块完整、索引有序且已关闭，收到明确的 tool_use 原因及 message_stop 才下发工具。拒绝、暂停、截断和流中断均不当作成功调用。多个工具结果与同一轮的用户文本保持在同一条消息。
- [Gemini](https://ai.google.dev/api/generate-content) 拒绝混合候选、明确拦截、增量参数和截断调用。动作只接受完成的参数，未声明的动作不能通过后续检查。

## 浏览器已经打开，为什么没有回答

浏览器工具接收导航指令后，助手通常还要把结果交回模型才能作答。接收导航指令仅表明浏览器已经受理，不保证网站已经加载成功。手机完成本轮授权后，模型接口拒绝、余额不足、请求不兼容、上下文过大、限流、超时会分别显示。账号入口仍拒绝无效的本地请求，不能从未经核验的错误反推供应商状态。模型返回的原始错误正文、票据和页面内容都不拼进错误提示。

以本地 Claude Code 和 DeepSeek 账号为例，账号使用受控端口和 [DeepSeek 支持的 Messages 协议](https://api-docs.deepseek.com/guides/anthropic_api/)。执行过豆芽的设备工具后，如果后续模型请求已经失败，本轮不会因为 CLI 回退自动换渠道或重新提交同一个计费请求。已执行的浏览器操作不会被失败回复撤回。请先查看已打开的页面，再决定是否重试。

## 本机 Codex 的发送时点

豆芽管理渠道时，Codex 可能先把输入写入自己的线程，再申请调用模型。渠道授权与实际允许请求分两步。CLI 可以先初始化 MCP 和列出当前工具。网关通过本地模型、历史及思考设置检查之前，不允许执行手机工具，不把任何本地回答或会话号写入聊天记录。检查失败时，保留输入草稿，清除本轮污染的线程编号，下次仅使用已确认的对话文字。这个规则对没有思考选择器的模型也生效。

## 验证

主机测试用合成请求覆盖图片的 16 种协议组合。Android ARM64 模拟器上使用实际 WebView、Claude Code 及 Codex，配合本地合成服务检查 Responses、Chat Completions 和 Gemini 共六条路径，核对图片像素、调用配对及敏感授权页拦截。另在合成 DeepSeek 账号接口注入多种后续错误。未登录真实个人账号，未证明某个模型具备视觉识别能力，未复现用户真实服务端返回的拒绝原因。具体证据见[测试记录](TEST-REPORT.md)。
