# 豆芽

豆芽是一个 Android AI 编程工作台。可以在手机上运行 Ubuntu ARM64、Node.js 和 DSH，也可以连接自己的电脑。无需 Root 或单独安装 Termux。

首次打开可选择在手机上准备环境或连接远程主机。环境准备期间也能填入 Key 并选择模型。完成后点「开始对话」就能输入。点左上角切换对话、打开文件管理器或浏览器。右上角「⋯ → 会话详情」可以看执行轨迹、文件改动和进度。「工作台」集中放终端、通话、团队和主机工具。「设置」可管理账号、安装 Agent、配置 MCP 和技能。两页都能搜索功能。

打开豆芽会自动启动已装好的本机 DSH。输入框里的钥匙打开「账号与模型」，旁边的模型名可直接切换。点「填写 API Key → 获取模型」可以同时选多个模型。点「按渠道」可暂停渠道，或限制每个助手能看到的模型。点「按 Agent」为助手指定渠道和默认模型。

要让多个助手共用同一个账号，在「账号登录」里选 DeepSeek，或点「Continue with ChatGPT」单独授权方案用量。只想在手机上使用 Codex 的设备码登录，选「仅登录 Codex」。

豆芽跟踪 npm 官方 latest 版本的 DSH，也支持 Codex、Claude Code、Gemini CLI、OpenCode、Antigravity、Qwen Code、Goose、Pi 和自定义命令行程序。

连接自己的电脑时，可以用 DSH Remote 配对码、SSH 或自建中继。SSH 托管支持在装好 Node.js 和 npm 的电脑上自动安装最新版 DSH。

下载 Android ARM64 开发签名预发布版，请前往 [Releases](https://github.com/leezzou/tanuki/releases)。

[聊天与 Agent](docs/WORKBENCH.md) · [设置和外观](docs/SETTINGS.md) · [远程连接](docs/REMOTE-CONNECT.md) · [本机运行方式](docs/RUNTIME-LAUNCH.md) · [使用与构建](docs/AGENT-QUICKSTART.md) · [许可](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES)
