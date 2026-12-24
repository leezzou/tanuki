# 豆芽

豆芽是一个 Android AI 编程工作台。可以在手机上运行 Ubuntu ARM64、Node.js 和 DSH，也可以连接自己的电脑。无需 Root 或单独安装 Termux。

首次打开可选择在手机上准备环境或连接远程主机。点左上角切换对话、打开文件管理器或浏览器。右上角「⋯ → 会话详情」可以看执行轨迹、文件改动和进度。「工作台」集中放终端、通话、团队和主机工具。「设置」可管理账号、安装 Agent、配置 MCP 和技能。两页都能搜索功能。

欢迎页和聊天页都有「登录 / API Key」。使用官方账号，点「账号登录」选对应的服务。给一个 Agent 填 Key，选「按 Agent → 助手名称 → 添加渠道」。要共享同一个 Key，点「填写 API Key」并勾选需要的助手。点「切换模型」或当前模型名更换模型。

豆芽跟踪 npm 官方 latest 版本的 DSH，也支持 Codex、Claude Code、Gemini CLI、OpenCode、Antigravity、Qwen Code、Goose、Pi 和自定义命令行程序。

连接自己的电脑时，可以用 DSH Remote 配对码、SSH 或自建中继。SSH 托管支持在装好 Node.js 和 npm 的电脑上自动安装最新版 DSH。

下载 Android ARM64 开发签名预发布版，请前往 [Releases](https://github.com/leezzou/tanuki/releases)。

[聊天与 Agent](docs/WORKBENCH.md) · [设置和外观](docs/SETTINGS.md) · [远程连接](docs/REMOTE-CONNECT.md) · [本机运行方式](docs/RUNTIME-LAUNCH.md) · [使用与构建](docs/AGENT-QUICKSTART.md) · [许可](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES)
