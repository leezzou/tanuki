# 豆芽对话工作台

完成首次引导或点「稍后设置」后进入聊天。点左上角「对话列表」或从左侧滑入，打开会话抽屉。宽屏会同时显示会话列表和聊天。抽屉顶部可直接进入工作台、文件、浏览器和设置。子页面点左上角返回，系统返回键优先关闭弹层、预览和浏览记录。

- 首次启动先选「这台手机」或「远程主机」。本机经用户确认后下载运行组件，远程直接打开主机配置。在准备页按返回键可以重选。点「稍后设置」会关闭引导，设置中可以重新打开。
- 工作台集中管理本机服务、远程主机、会话和组件。设置支持搜索，输入「夜间」「自动启动」或「备份」可定位对应分类。搜索结果只负责导航。
- 聊天使用原生界面。普通浏览器、小窗和文件管理器保留，聊天中的普通外链在浏览器打开。

## 运行架构

豆芽目前发布 Android ARM64 应用。Flutter 工作台嵌入 Kotlin 宿主，设备权限、执行环境、凭据和连接生命周期由宿主管理。下面的箭头表示调用关系。

```mermaid
flowchart TD
    F["Flutter 对话、语音、终端和协作"] -->|平台通道| K["Android Kotlin 宿主"]
    C["Compose 设置、文件和浏览器"] --> K
    K --> L["本机运行管理器"]
    K --> R["SSH 直连或自建中继"]
    L --> P["PRoot 默认 / tawcroot / Direct"]
    P --> U["Ubuntu ARM64"]
    U --> D["Node.js + DSH"]
    U --> A["其他 ACP 适配器"]
    R --> H["已有或托管 DSH / 仅 SSH 运行 ACP"]
    D --> B["DSH 会话、终端、插件与团队"]
    D --> M["本机手机工具"]
    M --> S["无障碍服务与逐次授权"]
    T["Shizuku rish / ADB shell"] --> S
```

- [宿主入口](../app/src/main/kotlin/com/tanuki/MainActivity.kt)创建会话控制器和 Agent 进程池。[ChatSurface](../app/src/main/kotlin/com/tanuki/chat/ChatSurface.kt)管理 Flutter 引擎、消息增量、录音权限和附件选择。退出聊天会卸载视图，切换主机时销毁旧连接。
- [ToolsBridge](../app/src/main/kotlin/com/tanuki/tools/ToolsBridge.kt)将终端和团队绑定到打开页面时的主机与会话。[AcpSession](../app/src/main/kotlin/com/tanuki/agents/AcpSession.kt)为独立适配器提供 JSON-RPC 通道。仅 SSH 可直接使用适配器，无需启动 DSH。
- [设备协助](WORKBENCH-TOOLS.md)单独授权。Shizuku 通过 rish 接入，和 ADB 一样受 shell 身份与无障碍授权限制。用户未启用时，这部分不会参与聊天。

## 开始对话

- 还没有运行环境时，可以准备本机环境，也可以直接连接电脑。使用电脑上的 Agent 无需在手机安装 Ubuntu。
- 点顶部会话名称切换 Agent，右上角可新建对话或打开终端。工作台的「管理对话」提供会话、模型与权限操作。
- 输入框的加号可以选择图片、上传文件、引用文件或会话、输入快捷命令。生成中可以停止回复、排队补充或立即插话。点折叠的步骤查看工具命令、结果和改动。待审批项目沿用原来的 DSH 审批面板。
- 本机 DSH 文字草稿按会话在应用内保存。远程 DSH 草稿仅保留在当前连接。超长输入会提示分段，只在当前聊天页面保留，离开前请复制。应用不会把之前主机的草稿自动带到下一台主机。

## 选择其他 Agent

点击顶部会话或 Agent 名，或者点「更多功能 → 选择 Agent」。每个外部会话启动独立的 [ACP v1](https://agentclientprotocol.com/protocol/initialization) 进程。当前客户端支持文本、工具状态、请求权限和中断。需要图片、DSH 会话终端与插件时切回 DSH。

| 选项 | 在所选主机启动的命令 |
| --- | --- |
| Codex | `codex-acp` |
| Claude Code | `claude-agent-acp` |
| Gemini CLI | `gemini --acp` |
| OpenCode | `opencode acp` |
| 其他 ACP | `tanuki-acp`，自定义 ACP 启动命令 |

点「检测」可查找已有命令，点「安装」并核对主机后才会下载。前四项支持安装，其他 ACP 需要自行放到 PATH。本机使用已装的 Ubuntu 和 Node.js，无需先运行 DSH。远程安装使用当前 SSH 账号，需要 Linux 或 macOS、ARM64 或 x64、Node.js 20 及以上和 npm。操作期间保持连接。安装失败请检查目标主机能否访问 npm 官方源，留足磁盘空间后重试。

通过 [setup.cjs](../app/src/main/assets/acp/setup.cjs) 为各程序单独安装，位置为 `~/.local/share/douya-agents/<程序标识>/current/node_modules/.bin`，程序标识分别是 `CODEX`、`CLAUDE`、`GEMINI`、`OPENCODE`。启动时优先搜索相应目录，无需修改全局 PATH。也可继续使用自装命令，本机额外搜索 `/home/tanuki/.local/bin`，远程使用 SSH 非交互环境和账号的 `.local/bin`。

**在手机登录 Codex**　选择「这台手机」后，打开「选择 Agent」，在 Codex 行点安装。已有内置版时点检测。点「用 ChatGPT 登录」后在系统浏览器完成授权，再回到豆芽新建 Codex 对话。点击取消、切换主机或等待超时会停止本次登录。登录使用同一台手机上受管的 `codex-acp` 和它的回环回调。授权链接不写入聊天，不经过浏览器工具。本机工具共享 Ubuntu 用户主目录，只运行可信的 Agent 和项目。外部命令和 SSH 账号各自管理登录。

「已安装」表示版本和入口检查通过，「已找到命令」表示发现用户安装的可执行文件。请在同一执行主机上按对应厂商说明完成登录或模型设置，豆芽不接收第三方登录凭据。适配器须支持标准输入输出的逐行 JSON-RPC。未登录、网络异常或协议不兼容仍可能导致连接失败。

- 最多同时保留五个外部会话。在对话列表里关闭不再需要的会话。进程占用本机组件时，更新、恢复或卸载相关环境会被拒绝。
- 「更多功能 → 并行协作」可将本次输入的任务分别发送给勾选的外部会话。各自保留上下文和权限请求。点击成员查看完整输出或处理权限请求。并行执行可能产生多次模型费用，也可能修改同一份文件，请主动区分写入范围。
- 外部会话的临时记录只保留在应用内存中，最近 250 条。切换执行主机、断开 SSH、关闭会话或销毁宿主会释放进程和记录。进程意外退出但主机连接仍在时，可以另开新会话。原会话可继续查看，历史不会自动发送给新进程。
- DSH 的团队和任务板通过主会话自己的接口工作，使用说明见[交互式终端、Agent 团队与手机协助](WORKBENCH-TOOLS.md)。

## 语音

从输入框的声波按钮或「更多功能 → 语音通话」进入，开始时请求麦克风权限。在双工模式下，等待回复、朗读时也能收音，界面显示收音状态和临时字幕。检测到有效插话会停止播报并尝试中断本轮生成。只有识别服务确认整句后才会发送给当前 DSH 或外部 Agent。可以静音、打断或挂断。离开通话页、切换会话或进入后台会结束语音。

使用 Android 系统语音识别和朗读，服务可能依赖网络。Android 13 及以上优先使用持续收音和设备提供的回声消除，识别服务不接受外部音频时改用系统收音。无法同时收音与朗读时会切换到轮流说话。扬声器回声仍可能误触发，建议戴耳机。模型收到文字，暂不直接处理双向音频流。挂断不能撤销已经提交的任务。

## 运行环境与远程连接

- [本机启动方式](RUNTIME-LAUNCH.md)介绍 PRoot、tawcroot 和 Direct 的启动自检与回退。
- [远程连接](REMOTE-CONNECT.md)介绍已有 DSH、托管 DSH、仅 SSH 和中继部署。
- Android 宿主承担进程、连接、文件、系统权限和审批。Flutter 模块承担对话、语音、终端和协作界面。其他管理页与浏览器保留原生实现。当前提供 Android ARM64 构建。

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
