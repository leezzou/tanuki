# 豆芽架构

手机端的引导、账号、运行环境、工作台、对话、协作和终端由 Flutter 绘制。Android Kotlin 宿主处理运行、连接、文件、浏览器、系统权限与审批。电脑连接表单、文件管理器、浏览器和部分系统设置使用原生 Android 组件。产品名为豆芽，源码命名空间沿用 `com.tanuki`。

```mermaid
flowchart TD
    UI[Flutter 工作台与对话] --> BR[Kotlin 宿主与原生桥接]
    BR --> ACC[账号、渠道与模型授权]
    ACC --> G[本机模型网关]
    BR --> CLI[会话与助手管理]
    CLI --> LOCAL[本机官方 CLI、自定义 CLI、可选 DSH]
    LOCAL -->|获授权的模型请求| G
    CLI --> REMOTE[电脑上的助手与终端]
    REMOTE --> SSH[SSH 直连、中继或桌面配对]
    BR --> TOOLS[终端、项目、MCP 与 Skills]
    TOOLS --> RM[RuntimeManager]
    LOCAL --> RM
    RM --> B[RuntimeCoordinator 与 RuntimeBackend]
    B --> SEC[受限的特权管理组件]
    B --> NR[tawcroot、Direct、PRoot]
    SEC --> R[DroidSpaces 或 chroot]
    NR --> ENV[Ubuntu ARM64 与基础工具]
    R --> ENV
    BR --> DEV[普通浏览器、文件、语音及手机协助]
    DEV --> PERM[无障碍、Shizuku 或 ADB]
```

### 各自独立的选择

- 手机账号可以先于 Linux 和助手建立。模型可见范围、授权状态、当前对话与下次默认模型分别检查。SSH 电脑使用电脑自己的凭据。
- 安装基础环境时准备 Ubuntu ARM64、Node、Python、Git、编译工具和桥接脚本。安装助手是后续可跳过的选择。只有用户选择 DSH 后，DSH 服务的版本、启动和审批才进入对应工作流。
- 本机操作通过运行后端持有环境使用权。项目和账号不随装载方式迁移。绑定目的地改变、挂载目录失效或授权撤回时停止当前启动，避免在另一环境执行已确认的任务。
- 三种免 Root 路径共用 Ubuntu。tawcroot 有自己的可执行入口。Direct 的 Node 主进程与需要兼容装载的外部命令分别处理，交互式 PTY 由 PRoot 装载。DroidSpaces 和 chroot 使用随 APK 发布的原生组件，执行时降低权限。PRoot 和普通 chroot 均不提供可靠的恶意代码隔离。
- 工作台无固定底栏。本机终端不需要 DSH，电脑连接按连接类型提供终端和助手入口。手机工作台的账号、文件和浏览器授权独立于电脑主机。

[对话工作台](WORKBENCH.md) · [运行环境设计和源码对照](RUNTIME-ARCHITECTURE.md) · [启动与回退](RUNTIME-LAUNCH.md) · [手机连接电脑](REMOTE-HOST.md) · [接口](INTERFACES.md)

## 原生导航与设计

当前工作台从左上角进入文件、浏览器和设置。从会话标题选择助手，在输入框旁选择当前模型，或从新对话进入「登录 / API Key」。电脑入口同时支持填地址、扫码和主动粘贴。指纹、账号及会话的确认各自独立。没有连接时不把读取失败显示为“暂无终端”。

### 参考实现与历史设计

本轮以 [DSH Go 对照版本](https://github.com/ccch1mneyyy/dsh-Go/tree/3ceb5a92500a3d6f7888b100c023e9b7eacccabf/app/lib/ui) 的 `onboarding/runtime_choice.dart`、`onboarding/onboarding_scaffold.dart`、`shell/sessions_drawer.dart`、`settings/settings_widgets.dart` 和 `theme/motion.dart` 为参考。豆芽首启保留主机选择和准备两步，配置入口按任务归组。主界面使用原生对话和会话抽屉，文件、浏览器与设置作为子页面。返回先处理内部导航，退出子页面回到聊天。

Flutter 的 `style.dart` 和 Compose 的 `ui/design` 共用浅深色基准、绿色强调、边距和控件层级。设置页由搜索、分组列表和二级页面组成。选项点击时即时反馈，页面轻移渐显，弹层按系统减少动效设置处理。聊天和终端只消费一次键盘避让，工具进度覆盖在内容上方。

引导进度由 `OnboardingStore` 保存，只记录当前步骤和进行、稍后、隐藏提示或完成状态。首次安装不依赖安装时间或应用版本，不读取旧引导记录。下载源读取带模式的当前配置。切换 DSH 引擎版本的快照和兼容检查仍然有效。

### 0.1.27 对话工作流

在主界面保持 Flutter 纹理的大小不随输入法逐帧伸缩。Compose 把输入法超过导航栏的高度通过独立通道传给 Flutter，Flutter 用一次布局调整可见区域。输入法开合不应触发重投会话、草稿和终端输出。Compose 的文件与浏览器页仍自行避让，独立远程页面保留窗口自带的输入法处理。

同一模型在本机渠道与主机目录均出现时，按供应商标识和模型 ID 精确去重。已同步模型的推理强度保留在对应渠道下方。换供应商、同名模型以及尚未同步的模型各自独立。新对话首轮结束后仅读回当前会话的官方标题，列表暂缺时不切走对话。

「登录 / API Key」和「切换模型」保留在首屏。新对话中，当前 Agent、会话权限、主机直接可见。侧栏支持搜索模型，并仅在有对应记录时显示运行中、待确认、已归档的筛选。待确认来自真实审批队列。

回答菜单处理单次重答、分支、分享与用量。右上「⋯ → 会话详情」整合已加载消息、工具轨迹和变更。变更与聊天共用逐项展开的差异组件。进度来自目标和待办投影，不按耗时估算。详情、账号分配共用分段切换动画。CLI 没有文件和待办事件时不展示这些分段。终端控件保留当前连接与历史位置，切换输入权时丢弃旧输入。顶部系统图标随明暗主题切换。

### 0.1.26 的导航和交互

聊天是入口。顶部显示当前会话和主机。左侧抽屉负责会话切换、文件、浏览器、工作台和设置。工作台展示当前主机以及可用工具，设置负责配置。两处搜索共用别名。手机不放固定底栏。

引导的底部动作在常规高度下固定，窄屏或软键盘占用较多空间时优先保证登录和切换模型可点。安装中可以先填 Key。聊天标题、空白对话、快捷任务、回复操作和输入区复用同一套轻触反馈与颜色。流式消息完成后才显示回复动作。渠道按渠道或按 Agent 配置，关联图从单独的详情入口打开。普通 WebView 与授权标签分离。

对照 DSH Go 的 onboarding_flow、empty_state、model_sheet、chat/dock、account_state 和渠道表单。交互按豆芽现有的 Flutter 和 Kotlin 数据流实现。短模型名和流式光标复用带 MIT 文件头的 PiPilot 组件，声明与全文随包提供。保留 Magpie 的 MIT 许可和豆芽自己的品牌。没有把 DSH Go 的 AGPL 主应用或专有品牌素材并入分发包。

### 0.1.25 实机对照与取舍

在独立 ARM64 Android 14 模拟器 emulator-5590 实装 [DSH Go 2.3.3](https://dl.chimneys.ai/update.json)，核对官方清单与签名。源码参考先前检出的 3ceb5a92500a3d6f7888b100c023e9b7eacccabf，源码版本字段为 2.3.2+1，未确认与 APK 同一提交。

| 用户操作 | 参考应用中的体验 | 豆芽的处理 |
|---|---|---|
| 首次进入 | 欢迎和官方渠道后选择本机，解包与后续外观、精简模式、授权、登录并行。见 ui/onboarding/connect_page.dart、onboarding_flow.dart | 保留本机和远程两条入口。准备前就能填 Key，不需要先进入设置 |
| 添加模型 | 其他渠道选择协议，获取模型并保存，实测还需要在聊天中选择渠道才能使用。见 ui/providers/provider_form_page.dart、ui/chat/model_sheet.dart | 提供「保存并使用」和常驻模型入口，显示当前模型。未就绪时保存待应用的渠道 |
| 对话 | 合成请求得到 GO_LOCAL_OK，轨迹可展开，引用可移除，重新回答和分叉分开。通话缺少识别组件时退出 | 对话卡片、语音入口、引用和工具消息留在对话页，未声称完整移植所有轨迹与分叉 |
| 工作台 | 抽屉可筛选，终端运行 echo GO_OK 并创建第二标签。技能页列出命令和来源，蜂巢逐成员配权限和目录。MCP 在插件子页，SSH 有多种托管方式 | 抽屉和设置搜索直接提供常用功能，终端、MCP、技能单独可达。未对外新建 SSH 或完成真实多人协作 |
| 跨 Agent | 引导保存的 DSH 渠道没有自动出现在外部 Agent 共享列表 | 同一条渠道按助手分别选模型，明确哪些程序可用，允许恢复 CLI 自带设置 |

参考 [Magpie v0.1.7100](https://github.com/yetone/magpie/tree/v0.1.7100)，移植 internal/gui/assets/app.css 的中性色、圆角、分段控件与曲线，按 app.js、plugins/routing/client.js 和 routing.css 实现按 Agent 分配和关联图。保留豆芽绿与手机单列导航。未添加桌面主导航。图示来自用户配置，不代表实时路由。未访问用户的订阅和凭据。完整 MIT 许可随包分发。

## 服务边界

Android ARM64 最低 SDK 26，编译 SDK 36，当前侧载渠道 targetSdk 28。启动端口由 `--port 0` 分配。DSH 的 `web --no-open` 进程继续提供原生客户端使用的 HTTP 和 WebSocket 服务。应用不创建 DSH 管理 WebView，不在协议失败时打开网页。连接就绪与会话成功分别判断。独立浏览器保留自己的 WebView 和授权，网页内核能力不参与聊天启动判定。

以下目录位于应用私有的 files 目录。

| 路径 | 职责 / 客体映射 |
|---|---|
| runtime/ubuntu | Ubuntu 根目录，系统工具与 apt 状态 |
| runtime/ubuntu.staging | 校验、解包、启动实验暂存目录 |
| runtime/node | 独立 Node.js 组件，映射至 /opt/node |
| runtime/pnpm | 独立 pnpm 工具，映射至 /opt/pnpm |
| runtime/node-cache | Node 编译缓存，映射至 /opt/node-cache，可重建 |
| engines/版本 | npm 安装的固定 DSH 入口及其 lockfile，映射至 /opt/engines |
| userdata/home | /home/tanuki，HOME；包含官方 ~/.agents/skills 等扩展目录 |
| userdata/dsh | /dsh-data，所选版本实际存在的 DSH_HOME，配置、profiles、会话、插件等由官方管理 |
| workspaces | /workspaces，用户项目；独立于 DSH 程序与数据快照 |
| downloads | 经校验的压缩包、.part 与 ETag；不包含模型凭据 |
| backups | 含私有凭据的内部数据快照，不直接公开导出 |
| logs | 有上限的脱敏运行日志 |
| state | AtomicFile 元数据、安装与更新 journal、固定诊断结果 |

组件管理区分别显示 Ubuntu、Node.js 和可选的 DSH。Node、pnpm 使用各自的独立目录。Ubuntu 的 `/opt/node`、`/opt/pnpm` 仅作挂载点，不从中识别或迁移程序。组件重装保留事务日志与原目录，候选成功后提交，中断可恢复。Ubuntu 卸载保留 Node / pnpm / 编译缓存，Node 卸载清理这些工具目录，DSH 卸载只移除所选程序版本。项目、HOME 与 DSH 数据不作为组件删除目标。

Ubuntu 与 Node 可各自选择已验证的下载源；所有源下载同一固定版本，使用相同 SHA-256 校验。下载状态包含来源、字节进度、速度；未知总大小不显示伪百分比。DSH 版本来自官方 npm 元数据，备用程序安装不切换正式数据，降级需匹配数据快照。

Node 恢复默认四线程 I/O 池，并将 V8 编译缓存放在私有可重建目录；编译缓存不包含会话快照。

设备文件与进程视图按后端和已核实的内核能力准备。默认开发环境不运行 systemd、桌面或 VNC。本机 Shell 通过所选后端的 openPty 启动，SSH 终端使用对应连接的独立通道，DSH 会话终端使用已连接的 DSH 服务。

附加工具：apt 安装保存在 Ubuntu 系统；项目 npm 依赖保存在工作区；插件和 Skills 沿用官方机制。当前项目导出只覆盖工作区文件，不覆盖系统工具、会话和账号。私有数据快照覆盖 userdata 及匹配版本元数据，Ubuntu 与 Node 不在其中，因此不能宣称可跨任意依赖组合回退。卸载 App 会删除所有这些私有目录。

项目维护脚本只使用项目 JDK 和 Gradle Wrapper，不修改全局 shell、Java 或 SDK。环境前置和资源条件见 [上手指南](AGENT-QUICKSTART.md)。
