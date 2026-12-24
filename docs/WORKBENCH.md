# 豆芽对话工作台

完成首次引导或点「稍后设置」后进入聊天。点左上角「对话列表」或从左侧滑入，打开会话抽屉。宽屏会同时显示会话列表和聊天。抽屉顶部可直接进入工作台、文件、浏览器和设置。子页面点左上角返回，系统返回键优先关闭弹层、预览和浏览记录。

- 首次启动先选「使用本机」或「连接远程主机」。本机经用户确认后下载运行组件，远程直接打开主机配置。在准备页按返回键可以重选。点「稍后设置」会关闭引导，设置中可以重新打开。
- 工作台显示当前主机与常用工具。账号、Agent 安装、MCP 与技能从设置进入。两页都能搜索「API Key」「SSH」「Skills」「Shizuku」等关键词。
- 聊天使用原生界面。普通浏览器、小窗和文件管理器保留，聊天中的普通外链在浏览器打开。独立浏览器需要支持多配置隔离的 Android System WebView。内核不支持时，请从提示页更新内核。

若服务在第一条问题入库前报错，点「取回提问」把原文放回输入框。已有新草稿会保留，不自动重发。恢复只在当前页面短暂保留最后一条未确认的普通文字，不包含命令、插话、附件和队列。切换对话、切换主机或收到新消息后即释放。重新发送前请先确认历史，避免重复执行。

## 运行架构

豆芽目前发布 Android ARM64 应用。Flutter 工作台嵌入 Kotlin 宿主，设备权限、执行环境、凭据和连接生命周期由宿主管理。下面的箭头表示调用关系。

```mermaid
flowchart TD
    F["Flutter 引导、账号、设置、扩展、对话与协作"] -->|平台通道| K["Android Kotlin 宿主"]
    C["Compose 高级设置、文件和浏览器"] --> K
    K --> L["本机运行管理器"]
    K --> R["SSH 直连或自建中继"]
    K --> N["DSH Remote 配对与端到端加密的对话"]
    K --> V["用户选择的实时语音渠道"]
    L --> P["tawcroot 默认 / Direct 可选 / PRoot 回退"]
    P --> U["Ubuntu ARM64"]
    U --> D["Node.js + DSH"]
    U --> A["官方 CLI 与豆芽 Bridge"]
    R --> H["已有或托管 DSH / 仅 SSH 运行 CLI"]
    D --> B["DSH 会话、终端、插件与团队"]
    D --> M["本机手机工具"]
    M --> S["无障碍服务与逐次授权"]
    T["Shizuku rish / ADB shell"] --> S
```

- [宿主入口](../app/src/main/kotlin/com/tanuki/MainActivity.kt)创建会话控制器和 Agent 进程池。[ChatSurface](../app/src/main/kotlin/com/tanuki/chat/ChatSurface.kt)管理 Flutter 引擎、消息增量、录音权限和附件选择。退出聊天会卸载视图，切换主机时销毁旧连接。
- [ToolsBridge](../app/src/main/kotlin/com/tanuki/tools/ToolsBridge.kt)将终端和团队绑定到打开页面时的主机与会话。[CliSession](../app/src/main/kotlin/com/tanuki/agents/CliSession.kt)为每个 CLI 创建私有标准输入输出通道。仅 SSH 可直接使用远程 CLI，无需启动 DSH。
- [设备协助](WORKBENCH-TOOLS.md)单独授权。Shizuku 通过 rish 接入，和 ADB 一样受 shell 身份与无障碍授权限制。用户未启用时，这部分不会参与聊天。

## 开始对话

- 还没有运行环境时，可以准备本机环境，也可以直接连接电脑。使用电脑上的 Agent 无需在手机安装 Ubuntu。
- 点顶部会话名称切换 Agent，右上角可新建对话。精简模式下点右上角「⋯ → 终端」。工作台的「管理对话」提供会话、模型与权限操作。
- 输入框的加号可以选择图片、上传文件、引用文件或会话、输入快捷命令。生成中可以停止回复、排队补充或立即插话。点折叠的步骤查看工具命令、结果和改动。待审批项目沿用原来的 DSH 审批面板。
- 本机 DSH 文字草稿按会话在应用内保存。远程 DSH 草稿仅保留在当前连接。超长输入会提示分段，只在当前聊天页面保留，离开前请复制。应用不会把之前主机的草稿自动带到下一台主机。

点「⋯ → 会话详情」查看已加载的提问、回复、工具步骤和每条回复的实际用量。DSH 还可切换到「改动」展开每次文件修改，或到「进度」查看目标、受阻原因和待办。点输入框上方的待办条也会直达进度。空闲 DSH 对话可从新对话欢迎区或会话详情进入权限选择，修改只作用在当前会话。完全权限需要再次确认，DSH Remote 不提供此入口。

回复下方可复制、引用、朗读和选择文字。引用插入可编辑的草稿，可在提示消失前撤销。朗读使用手机当前的文字转语音服务，切换对话、进入通话或应用退到后台时会停止。没有配置语音包时，请先检查系统语音设置。

## 账号与模型

欢迎页、准备页、空白聊天的顶部和聊天输入框上方均可点「登录 / API Key」。也可从「设置 → 账号与模型」进入。

点「填写 API Key」。选择供应商或自定义 API 地址，填入密钥，点「获取模型」或手动填写模型 ID。勾选希望共享此渠道的 CLI，保存后在本机新建对应对话。可添加多条渠道，每个 CLI 同一时间使用一条。编辑时密钥留空会保留原值，更换地址或供应商时须重新提供密钥。无需认证的本地服务可选「无鉴权网关」。手机上的 127.0.0.1 指向手机自身。

- Codex 使用 Responses 协议，Qwen Code 使用 OpenAI 兼容接口。Claude Code 和 Gemini CLI 分别使用 Anthropic 和 Google 协议。Pi 与 OpenCode 支持自定义地址和带斜线的模型 ID。Goose 的自定义地址限 OpenAI、Anthropic 和 Magpie。Antigravity 使用官方登录。实际兼容性还取决于供应商支持的 API 和模型。
- 点「登录 DeepSeek」优先打开应用内系统授权标签页。登录密码留在官方授权页。在 DSH 会话中，登录后可从同一位置选模型。在其他 Agent 会话中，点「已登录 DeepSeek」切回 DSH。只有发起授权的窗口能在提交前取消。授权流程不向其他 CLI 或主机分发登录信息。
- 勾选「用于本机 DSH」后点「保存并使用」，通过 DSH 的配置与凭据接口同步，当前对话切换模型。还没有启动本机 DSH 时，首次连接后应用。删除已同步渠道、更换地址或协议前，先点「从本机 DSH 移除」。如需保留旧对话使用的服务，请另建渠道。Google 原生协议不在此同步范围。
- 点「切换模型」或当前模型名。DSH 已连接但没有对话时，可以先浏览主机目录。选定模型后会自动创建首个对话。可搜索主机模型，对支持的模型选择推理强度。已保存渠道下的「获取更多模型」使用已有凭据，只切换当前 Agent，其他 Agent 保留原有选择。同一渠道支持为不同 DSH 对话选择不同模型。切换 CLI 会新建对话，旧对话归档。多家供应商提供同名模型时，按渠道确认。
- 点「登录 ChatGPT / Codex」会检查本机安装状态。未准备本机环境时先准备，缺少内置命令时点击「安装」，完成后点「用 ChatGPT 登录」。在官方设备授权页输入手机显示的设备码。如已有 Codex 进程，请先在会话列表选择「结束并保留历史」。CLI 在手机上完成登录与保管凭据。切换主机会取消未结束的授权。
- 「其他 CLI 登录」在专用本机终端中打开受管程序的登录流程，需要本机 DSH 的 node-pty 组件。按厂商提示操作并在完成后退出。登录终端的内容不进入豆芽对话历史。
- 远程程序使用目标账号的配置。不会把手机密钥自动发到 SSH 主机。

DeepSeek 与 Codex 授权默认使用 Android Custom Tabs。关闭标签页会回到豆芽。没有可用的系统标签页时，豆芽先询问是否改用外部浏览器。网站登录状态、Cookie 和浏览器历史由浏览器管理。这些页面不会进入豆芽的普通浏览器标签、历史和 AI 工具。

### 给不同 Agent 分配同一个渠道

保存渠道后，「账号与模型」里可以按渠道或按 Agent 配置。选「按渠道」可编辑地址、密钥和默认模型。选「按 Agent」，点助手旁的模型名或「选择渠道」，选择一个兼容渠道，也可以点「选模型」单独指定。关闭开关后确认「恢复 CLI 自带设置」即可解除分配。正在运行的 CLI 保持原设置。要立即更换，请在当前对话的模型菜单确认切换，新建对话同时保留原对话。

点右上角「渠道关联图」查看保存的配置。点助手或供应商检查关联与模型，点修改返回渠道。DSH 可能同时配置多条可用渠道，当前模型以会话显示为准。图中不推测实时请求、用量或账号余额。

### 连接 Magpie

「登录 / API Key → 填写 API Key → 供应商 / 协议 → Magpie 多协议网关」。输入手机可以访问的网关地址。桌面端在本机运行时，手机需有对应端口转发或可信 HTTPS 入口。手机的回环地址不会自动跳到电脑。需要认证时填写网关凭据，只有无需认证的服务才选择「无鉴权网关」。点「获取模型」，选择模型后再勾选共享对象。

显式选用 Magpie 后，Codex 走 Responses，Qwen Code 走 Chat Completions，Claude Code 走 Messages，Gemini CLI 走原生 Google 协议，Goose、Pi 和 OpenCode 走 OpenAI 兼容配置。本机 DSH 也可选择此渠道。Antigravity 使用官方登录。Magpie 由用户另行运行，豆芽不导入桌面订阅、钥匙串或系统账号。

## 重答与分支

在回答下方的菜单中可以分享纯文字，查看主机实际返回的用量、耗时和工具记录。仅在最后一轮完整回答且提问为可重发的纯文字时提供「重新回答」，确认后会产生一次新请求。附件、流式中间结果和无法还原的提问不会自动重发。

「从这里继续」保留原对话及其草稿。DSH 使用官方分叉接口，核对分叉位置，并只在新会话中清理可识别的继承队列。外部 CLI 使用同一账号渠道和最近最多 30000 字符的文字，创建独立的上下文，不复制原 CLI 的继续令牌。两种方式都不回滚工作区文件。

## 选择其他 Agent

从顶部会话名或「工作台 → 安装与切换 Agent」进入。点「检测」查找已有命令。点「安装」并核对主机后才会下载。安装使用[受管安装器](../app/src/main/assets/cli/setup.cjs)，入口在目标账号的 ~/.local/share/douya-cli/程序标识/current/node_modules/.bin。每次启动都使用独立的[命令行桥](../app/src/main/assets/cli/bridge.cjs)。

| Agent | 程序 | 程序标识 |
|---|---|---|
| Codex | codex | CODEX |
| Claude Code | claude | CLAUDE |
| Gemini CLI | gemini | GEMINI |
| OpenCode | opencode | OPENCODE |
| Antigravity | agy | ANTIGRAVITY |
| Qwen Code | qwen | QWEN |
| Goose | goose | GOOSE |
| Pi | pi | PI |
| 自定义 CLI | douya-agent | CUSTOM |

自定义程序由用户预装到 PATH，从 stdin 接收文本并向 stdout 输出回答。其余八款由豆芽提供固定版本和下载校验。不同平台、系统库、厂商登录限制或工作区信任要求会影响实际可用性。检测通过只代表找到入口。

- 可同时连接五个外部会话。选「结束并保留历史」会释放进程。豆芽在本机按主机和账号加密保存最近 40 条外部会话记录，每个会话限最近 250 条、合计 262144 字符的文字。CLI 自身的文件和会话由厂商程序管理。豆芽删除的是本地归档。
- 有可恢复的会话标识时交给原 CLI，其他情况使用限长文字上下文。切换主机不会自动向新主机重放消息。
- 「并行协作」可选 1 到 5 个空闲 CLI，共同处理同一问题或各自分工。支持单独停下一个成员、加入新成员，以及选择一位成员汇总其他回答。汇总会把每位成员最多 6000 字符的内容交给选定的助手。协作页只在内存保留最近 4 轮。多个进程可能同时修改相同文件或分别计费，需明确分工。
- 「MCP 与技能」管理当前 DSH 的 MCP 服务，可添加、探测、启停、重启及移除用户配置。可查看当前会话可用技能，在本机创建或删除由豆芽管理且未被外部修改的技能。已有用户技能不自动接管。

- DSH 的团队和任务板通过主会话自己的接口工作，使用说明见[交互式终端、Agent 团队与手机协助](WORKBENCH-TOOLS.md)。

## 语音

从输入框的声波按钮或「更多功能 → 语音通话」进入，开始时请求麦克风权限。默认选「当前助手」。在双工模式下，等待回复、朗读时也能收音，界面显示收音状态和临时字幕。检测到有效插话会停止播报并尝试中断本轮生成。只有识别服务确认整句后才会发送给当前 DSH 或外部 Agent。可以静音、打断或挂断。离开通话页、切换会话或进入后台会结束语音。

使用 Android 系统语音识别和朗读，服务可能依赖网络。Android 13 及以上优先使用持续收音和设备提供的回声消除，识别服务不接受外部音频时改用系统收音。无法同时收音与朗读时会切换到轮流说话。扬声器回声仍可能误触发，建议戴耳机。此模式下助手收到文字，挂断不能撤销已经提交的任务。

在本机对话内切换到「实时语音」，选择已保存且支持 Realtime 的 HTTPS OpenAI 或 Magpie 渠道并核对模型名，确认后才会接通。手机通过 WSS 同时发送和接收 PCM 音频，服务端检测到新一轮说话时会停止旧回复播放并发送中断。用户可随时静音或挂断。通话独立于当前 Agent，手机不会上传工作区和对话历史。服务商会收到麦克风音频，可能收取费用。当前未使用付费账号或真实麦克风进行声学验收。

## 运行环境与远程连接

- [本机启动方式](RUNTIME-LAUNCH.md)介绍 PRoot、tawcroot 和 Direct 的启动自检与回退。
- [远程连接](REMOTE-CONNECT.md)介绍 DSH Remote、已有 DSH、托管 DSH、仅 SSH 和中继部署。
- Android 宿主承担进程、连接、文件、系统权限和审批。Flutter 承担首启、设置首页、工作台、账号、扩展、对话、语音、终端和协作。主机配置、组件维护、系统偏好、文件和浏览器等页面仍在 Android 宿主内。当前提供 Android ARM64 构建。

## 在本机重建预览包

准备 [JDK、Android SDK、NDK 与 Flutter](AGENT-QUICKSTART.md)，在仓库根目录依次运行以下命令。

```sh
bash scripts/verify-flutter.sh
./gradlew -I scripts/douya-preview.init.gradle -PtestBuildType=debug :app:assembleModernDebug :app:assembleModernDebugAndroidTest :app:testModernDebugUnitTest
./gradlew -I scripts/douya-preview.init.gradle :app:assembleModernProbe
```

`probe` 使用 Flutter AOT 和开发签名，输出为 `app/build/outputs/apk/modern/probe/app-modern-probe.apk`。预览包的安装身份为 `com.tanuki.modern.rewrite.workspacecheck`，与原安装分离。调试包与预览包使用同一测试身份，请勿在其中存放正式数据。

在专用的空闲 ARM64 测试设备上安装上述两份 debug APK，先确认包名、测试目标与签名，再运行以下合成测试。它会展示固定示例消息，使用合成字符串验证本地密钥存储，打开选择器和终端入口，不会启动模型进程。

```sh
adb -s "$SERIAL" shell am instrument -w -e class com.tanuki.AppBrandingTest,com.tanuki.RemoteHostKeystoreTest,com.tanuki.FlutterChatIntegrationTest com.tanuki.modern.rewrite.workspacecheck.test/androidx.test.runner.AndroidJUnitRunner
```
