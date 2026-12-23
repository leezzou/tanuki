# 豆芽对话工作台

底部点「对话」。新安装默认进入 Flutter 界面，升级保留原来的界面选择。若仍显示网页，可在设置的「网页与兼容性」开启「使用多 Agent 聊天界面」。仅 SSH 连接时自动展示 Agent 入口，断开后恢复本来的选择。应用显示名和图标已更新，安装身份、升级源、已有工作区、连接配置和协议标识保持兼容。

## 运行架构

豆芽目前发布 Android ARM64 应用。Flutter 工作台嵌入 Kotlin 宿主，设备权限、执行环境、凭据和连接生命周期由宿主管理。下面的箭头表示调用关系。

```mermaid
flowchart TD
    F["Flutter 对话、语音、终端和协作"] -->|平台通道| K["Android Kotlin 宿主"]
    C["Compose 设置、文件和浏览器"] --> K
    K --> L["本机运行管理器"]
    K --> R["SSH 直连或自建中继"]
    K --> W["DSH Remote 独立网页"]
    L --> P["PRoot 默认 / tawcroot 实验 / Direct 受限"]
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
- 在已有的 DSH 对话里，左上角可搜索、切换会话，长按标题可改名。右上角可创建会话。点标题进入 DSH 会话管理，查看模型和插件配置。需要完整功能时在「更多功能」里切换到官方网页。
- 输入框的加号可以选择图片、上传文件、引用文件或会话、输入快捷命令。生成中可以停止回复、排队补充或立即插话。点折叠的步骤查看工具命令、结果和改动。待审批项目沿用原来的 DSH 审批面板。
- 本机 DSH 文字草稿按会话在应用内保存。远程 DSH 草稿仅保留在当前连接。超长输入会提示分段，只在当前聊天页面保留，离开前请复制。应用不会把之前主机的草稿自动带到下一台主机。

## 选择其他 Agent

点击输入框下的 Agent 名，或者点「更多功能 → 选择 Agent」。每个外部会话启动独立的 [ACP v1](https://agentclientprotocol.com/protocol/initialization) 进程。当前客户端支持文本、工具状态、请求权限和中断。需要图片、DSH 会话终端与插件时切回 DSH。

| 选项 | 需要在执行主机上准备的命令 |
| --- | --- |
| Codex | `codex-acp` |
| Claude Code | `claude-agent-acp` |
| Gemini CLI | `gemini --acp` |
| OpenCode | `opencode acp` |
| 其他 ACP | `tanuki-acp`，可执行文件名为兼容旧配置沿用的协议标识 |

请自行在受信任的执行环境安装、登录并验证适配器。应用不自动下载第三方 Agent，也不代替它们保存登录凭证。命令须支持标准输入输出的逐行 JSON-RPC，不要向标准输出写欢迎语。本机启动目录是 `/workspaces`，可将适配器安装在 `/home/tanuki/.local/bin`。电脑端使用 SSH 账号的非交互环境和默认目录。未安装、未登录或协议不兼容时会显示连接失败。

- 最多同时保留五个外部会话。在对话列表里关闭不再需要的会话。进程占用本机组件时，更新、恢复或卸载相关环境会被拒绝。
- 「更多功能 → 并行协作」可将本次输入的任务分别发送给勾选的外部会话。各自保留上下文和权限请求。点击成员查看完整输出或处理权限请求。并行执行可能产生多次模型费用，也可能修改同一份文件，请主动区分写入范围。
- 外部会话的临时记录只保留在应用内存中，最近 250 条。切换执行主机、断开 SSH、关闭会话或销毁宿主会释放进程和记录。进程意外退出但主机连接仍在时，可以另开新会话。原会话可继续查看，历史不会自动发送给新进程。
- DSH 的团队和任务板通过主会话自己的接口工作，使用说明见[交互式终端、Agent 团队与手机协助](WORKBENCH-TOOLS.md)。

## 语音

从输入框的声波按钮或「更多功能 → 语音通话」进入，点击开始后再请求麦克风权限。服务使用系统语言，可能依赖网络。系统识别出完整的一句话后自动发送。收到流式回答后按完整句开始朗读，最后一段播完再继续听。可静音麦克风、打断或挂断。离开通话页、切换会话或进入后台会结束语音。

收音和朗读交替进行。弱网、缺少系统语音服务、麦克风权限被拒绝或等待回答超时都会中止当前通话并给出提示。挂断不撤销已经提交的任务，可回到对话页确认状态。

## 运行环境与远程连接

- [本机启动方式](RUNTIME-LAUNCH.md)介绍 PRoot、实验性 tawcroot 和受设备条件限制的 Direct。
- [远程连接](REMOTE-CONNECT.md)说明 DSH Remote 独立网页工作区、已有 DSH、托管 DSH、仅 SSH 和中继部署。DSH Remote 网页登录不会把账号信息或设备票据复制到原生对话。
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
