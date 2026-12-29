# 豆芽

豆芽是 Android 上的 AI 编程工作台。可以在手机上准备 Ubuntu ARM64 和常用开发工具，也可以[同时连接多台电脑](docs/HOSTS.md)，用[豆芽电脑端](docs/DESKTOP-HOST.md)扫码配对、申请电脑终端，在左侧栏切换会话，在[任务中心](docs/HOSTS.md)查看各设备的进度与审批。侧栏的「协作」可以把任务分给不同设备的会话。无需 Root 或单独安装 Termux。

打开豆芽，点「登录账号」或「添加 API Key」，再点渠道下的「分配给助手」选择模型。已有对话时点「登录 / API Key」。先安装基础开发工具，再选择要用的 Agent，也可以跳过。点「设置 → 运行环境」可检查组件和恢复中断的安装。只有一个可用的本机助手且已指定账号与模型时，可以直接点「开始对话」。点左上角可切换对话，打开文件管理器或浏览器。右上角「⋯ → 会话详情」可以看执行轨迹、文件改动和进度。上翻对话时可以停在原处阅读，点回到最新消息继续跟随回复。

登录 DeepSeek 后可以先点账号旁的「测试」确认模型能否回答。想用 DeepSeek 模型搭配 Codex，在「登录 / API Key」里登录 DeepSeek 或添加 API Key，把渠道开放给 Codex 并安装、选用它。点输入框下方的模型名，选择 DeepSeek 渠道和模型。无需安装 DSH 或登录 ChatGPT。按渠道可以选择多个模型、独立开关和设置可见范围，按 Agent 可以分配默认模型。

打开「工作台 → 交互式终端」就能用 Bash，不必先装 Agent。点「设置 → 运行环境」可以检测性能、切换运行方式、查看占用和映射项目。安装 DSH 后，可选打开豆芽时启动它。设置中可管理账号、安装 Agent、配置 MCP 和技能，有应用更新时会显示红点。

豆芽跟踪 npm 官方 latest 版本的 DSH，也支持 Codex、Claude Code、Gemini CLI、OpenCode、Antigravity、Qwen Code、Goose、Pi 和自定义命令行程序。Claude Code 和 Gemini CLI 需要选择可用的模型渠道，不提供订阅登录。本机可从项目导入 Python、Node.js 或 Shell 脚本。

点「[连接电脑](docs/REMOTE-HOST.md)」，第一次连接可选「电脑怎么准备？」按系统与处理器下载[豆芽电脑端](docs/DESKTOP-HOST.md)。Windows、Mac 和 Linux 都有自带 Node.js 的版本。电脑端拖入项目，核对助手和地址后输入 p 显示二维码。已有配对码或 SSH 命令可以直接扫码或粘贴。也可以先填地址，点「检查连接」，确认电脑能响应后再输入登录信息。要换账号，点电脑卡片上的「修改登录」。通过 SSH 连上后，在空白对话点「电脑终端」或「选择 Agent」。豆芽电脑端独立运行，不要求安装 DSH 或 DSH Go。

下载 Android ARM64 开发签名预发布版，请前往 [Releases](https://github.com/leezzou/tanuki/releases)。

[聊天与 Agent](docs/WORKBENCH.md) · [测试模型](docs/MODEL-GATEWAY.md) · [设置和外观](docs/SETTINGS.md) · [远程连接](docs/REMOTE-CONNECT.md) · [本机运行方式](docs/RUNTIME-LAUNCH.md) · [使用与构建](docs/AGENT-QUICKSTART.md) · [许可](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES)
