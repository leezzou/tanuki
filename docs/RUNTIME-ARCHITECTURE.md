# 运行环境、程序与模型

## 0.1.62 远程交互式终端

手机的 RuntimeBackend 负责 Android 上的本地命令。电脑终端使用 DesktopHost 的既有配对和独立的终端授权，在目标设备上由受控的普通用户原生进程执行。连接到另一台电脑不会复用旧设备的终端号或输入缓冲区。

## 0.1.61 协作

[TeamPlan](../app/src/main/kotlin/com/tanuki/chat/TeamPlan.kt)管理分工和用户核准的共享范围。[TeamPorts](../app/src/main/kotlin/com/tanuki/chat/TeamPorts.kt)分别连接每台设备的 AgentPool 和电脑端会话。成员的执行、认证与取消都由原设备处理，RuntimeBackend 不承担跨设备通信。

## 0.1.60 任务状态

HostManager 从各设备汇集真实任务与审批状态，TaskCenter 处理提醒与定位。只有用户主动开启后台接收才保持电脑订阅，通知和阅读状态按归属隔离。手机停止接收不会发送取消。电脑端维护专用 CLI 副本，与本机 RuntimeBackend 生命周期分开。

## 0.1.58 远程执行

[DesktopHost](../app/src/main/kotlin/com/tanuki/host/net/DesktopHost.kt) 按配对身份管理目录、事件和文件。电脑端通过[独立适配器](../host-service/adapters.cjs)在普通用户权限下使用已安装的 CLI。手机的 Ubuntu、DSH 和本机账号均可未初始化。

## 0.1.57 设备与手机执行环境

[主机层](HOSTS.md)在手机 RuntimeBackend 之外管理设备。选择电脑不切换手机的 Ubuntu、装载方式或工作区，也不会释放手机任务持有的运行租约。AndroidHost 复用 RuntimeManager，SshHost 按已验证的连接身份打开电脑进程。账号和命令不随当前页面搬到其他设备。

## 0.1.56 基础清单与恢复顺序

[基础清单](../app/src/main/kotlin/com/tanuki/runtime/InstalledBase.kt)在后台读取组件目录、安装标记、Node 版本和 npm 入口。设置完整读取、主动检查和停机后启动原运行方式时，都在组件锁内复核 npm 入口。定时采样不反复扫描文件。单独区分没有安装、安装中断、需要补齐工具和目录异常。遗留版本信息只能用于没有版本文件的旧布局。已存在却无效或被重定向的记录，不能回退到猜测的版本。已有目录不会因刷新状态被删除。

[停机确认](../app/src/main/kotlin/com/tanuki/chat/RuntimeStopPlan.kt)记录原选择、当前工作批次和结束后预期的运行方式。自动模式的一批免 Root 客户端因兼容性改用 PRoot 后，最后一份使用权释放会恢复通常选择。仅允许已知的这种状态变化。原偏好、授权、环境、工作区、活动进程与占用均需复核。仅缺 npm 的环境可由原后端检查已安装的客户端，成功后开放原有能力。完整安装、重启和 DSH 服务仍按原条件判断。

[基础依赖进度](../app/src/main/kotlin/com/tanuki/runtime/AptProgress.kt)按单次命令解析 apt 与 dpkg 回执。下载计数和安装计数互相独立，包名可带架构标识。只显示固定阶段和有效计数。等待命令退出、阶段切换或没有可靠总量时用不定进度。收到最后一条包管理回执后仍需运行开发工具自检。

[组件维护](../app/src/main/kotlin/com/tanuki/runtime/RuntimeComponents.kt)允许在可选 DSH 记录损坏时单独恢复 Ubuntu。安装基础工具不安装或启动 DSH。用户显式启动 DSH 时，在准备前后复核依赖锁。失效时刷新已安装状态并引导用户打开维护，不执行损坏程序，不消耗启动失败恢复次数。

## 0.1.55 按命令种类选择装载方式

[LinuxRoutes](../app/src/main/kotlin/com/tanuki/runtime/GuestRouting.kt) 要求每个 Linux 后端声明全部命令的装载方式。会话、Bridge、探测和诊断使用当前后端。安装与登录只能走授权的兼容装载器或明确拒绝，不能因为有 Root 权限就把这些操作转为 Android 宿主特权命令。终端探针按终端实际装载路径执行。后端不支持维护时保留探测所需的只读状态。

[MCP 列表](../app/src/main/kotlin/com/tanuki/agents/LocalCatalog.kt) 与手动检测通过同一入口选择本机运行方式。检测前发现手选方式失效时显示原因，保留设置入口。点击和执行之间还会复核，避免误用另一种运行方式。自动选择可以重新检测，不把自动降级应用到已明确指定的后端。

## 0.1.54 组件维护与启动结果

[组件操作](../app/src/main/kotlin/com/tanuki/runtime/BackendMaintenance.kt)从安装引导、设置和失败重试进入同一管理入口。界面读取声明，执行时在环境锁内重新检查目标、版本、维护权限与组件依赖。Ubuntu 和 Node.js 各自允许安装、重新安装和移除，不能将未知后端当成支持写入。现有 Linux 运行方式仍共用受管文件和目录，不允许后端并发改写。健康检查、工具补齐与 DSH 切换按实际装载能力单独判断。

没有安装 DSH、DSH 留下安全模式或试用记录时，只要本机基础组件就绪且当前没有服务或操作占用，独立助手仍按自己的条件启动。手动停机和更新恢复日志的保护继续有效。已回滚且原目录仍可用时，显示原先可用的基础组件和本次维护失败原因，不把组件失败写成所有助手不可用。

已停止或启动代次过期时不启动 DSH、不消耗恢复尝试。更新服务只在真正接受启动后等待试运行。服务写入清空的错误记录与运行标志并确认成功，才发布就绪。版本切换同时要求本次运行的进程仍有效、健康检查成功以及最终启动回执匹配。最后一步失败仍保留恢复路径。

## 0.1.53 安装中断与维护占用

- [Ubuntu 组件](../app/src/main/kotlin/com/tanuki/runtime/UbuntuInstall.kt)把已校验但尚未完成链接的目录和已提交的基础目录分开。恢复前核对目录类型、发行信息和剩余空间。完成 Ubuntu 的提交不会替 Node、开发工具或任何助手写入准备完成状态。
- [下载器](../app/src/main/kotlin/com/tanuki/download/Downloader.kt)在归档大小和 SHA-256 确定时可以为备用来源保留另一份进度。同一来源继续下载前检查来源标识和范围响应。恢复完整归档时重验摘要。只有校验成功才提交并清理其他断点。
- 本机维护冲突和失效的运行方式分开处理。进程还未启动且没有清理问题时，可在占用结束后重试启动。未完成清理时不能直接重试写入。文件映射失效时需要重新确认。本机 MCP 检查和助手启动都要遵守本机占用边界，不使用远端身份作为替代。

## 0.1.52 后端注册与写入互斥

[后端注册](../app/src/main/kotlin/com/tanuki/runtime/BackendSelection.kt)提供唯一标识、监管方式和候选顺序。[RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt)分别提供命令、终端和维护能力。[协调器](../app/src/main/kotlin/com/tanuki/runtime/RuntimeCoordinator.kt)根据注册项决定探测与展示，并核对注册声明和实际监管方式。新增后端不能凭标识直接取得特权。

一个后端可以委托兼容装载器执行部分工作。特权会话和普通身份的维护命令不能同时写入同一套文件。占用冲突要和命令不存在、账号过期、设备不支持分开处理。[程序访问](../app/src/main/kotlin/com/tanuki/runtime/AgentAccess.kt)在启动失败时释放临时占用。如仍有阻挡维护的本地会话，助手管理保留已有安装事实，提示用户先处理占用。普通环境的并发约束不变。

现有五种方式共用 Ubuntu 文件布局、组件安装事务与本机目录权限。扩展到不同的镜像格式或工作区布局仍需提供对应的文件管理、安装和进程适配。

## 0.1.51 运行探测与会话分工

- [RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 与 [Launcher](../app/src/main/kotlin/com/tanuki/runtime/Launcher.kt) 以本次选定的后端运行诊断。[后台自检](../app/src/main/kotlin/com/tanuki/runtime/GuestDiagnostics.kt) 按进程文件系统能力准备命令，核对退出状态、计时写入和报告落盘。开始检查后若进程中止，不能继续展示上次通过的结果。未获准开始的检查不覆盖原报告。
- [RuntimeManager](../app/src/main/kotlin/com/tanuki/runtime/RuntimeManager.kt) 负责启动协调。[DshStartup](../app/src/main/kotlin/com/tanuki/runtime/DshStartup.kt) 只提供本次会话需要的校验和启动资源。首次打开普通聊天无需创建浏览器。启动本机 DSH 时检查当前请求，准备工具后再次核对，浏览器不可用时保留其他功能。
- [客体 PTY](../app/src/main/assets/cli/guest_pty.py) 将分帧输出改为可以暂停的写入。收到部分写入时保留剩余字节，继续处理键盘、窗口大小和退出事件。子进程退出时先送完已读到的输出再报告状态。Direct 运行普通命令，交互式终端仍用 PRoot。
- [独立授权](../app/src/main/kotlin/com/tanuki/chat/DeepSeekBroker.kt) 对发起请求的账号和版本复核。共享同一授权的窗口只同步过期结果，不停止其他账号、不改默认模型、不重发工具操作。

## 0.1.50 设备、安装、登录与进程

| 用户操作 | 核对范围 | 授权与状态 |
| --- | --- | --- |
| 启动豆芽 | 恢复安装、数据与项目事务，读取与当前组件相符的工具回执 | 只在本次仍需修复、服务失败或中断时复用相应故障记录。上次临时错误留存在本机，不会重复盖住正常页面 |
| 主动重新检测 | 先测后端，再按停止状态、使用权和权限检查工具。在可以执行时复核已有成功回执 | 检测不安装、不启动助手。授权不再有效时，需用户明确重选或重新授权 |
| 单独替换 Ubuntu 或 Node | 在安装事务独占期间清除旧探测结果、失败项、PTY 结果和磁盘占用统计缓存 | 重新安装同版本也生效。保留用户选择、停止状态和项目。单独换 DSH 不删除后端成绩 |
| 打开 Agent 管理 | 本机不可用时保留上次清单，可前往运行环境，仍可管理账号和关闭会话 | 回到选择器后重新检测。旧的确认不能继续执行安装。SSH 与已连接的电脑继续使用电脑自己的运行状态 |
| 终端中运行已安装助手 | 核对受管程序的入口、版本与实际文件，保留当前目录 | 命令行的交互式配置按程序独立，互不复制。终端登录不会变成聊天默认账号，手机密钥不会自动导出到 Shell |
| 从旧对话切换模型 | 保留原授权修订和完整纯文字记录的回执 | 新建的、可证明完整的本机 CLI 纯文字对话可在同一授权下确认换模。更换账号、记录截断、含工具调用或旧归档无法证明时需另开对话 |

[RuntimeCoordinator](../app/src/main/kotlin/com/tanuki/runtime/RuntimeCoordinator.kt) 登记后端、检查能力、维护选择与占用关系。[RuntimeControl](../app/src/main/kotlin/com/tanuki/runtime/RuntimeControl.kt) 区分普通读取、主动检查和切换。[BaseVerification](../app/src/main/kotlin/com/tanuki/runtime/BaseVerification.kt) 核对有效回执。[RootBaseReview](../app/src/main/kotlin/com/tanuki/runtime/RootBaseReview.kt) 在特权管理器选择的环境里检查工具。所有活跃程序继续受原运行方式和生命周期约束。

[命令收集器](../app/src/main/kotlin/com/tanuki/runtime/Launcher.kt)只读取管道中已有的字节。若上次查询管道为空且子进程已退出，再检查一次可读字节，避免错过最后的工具检查结果。进程退出码、身份和成功标志仍需全部符合要求。

[本机终端](../app/src/main/assets/cli/guest_pty.py) 在打开 Shell 时建立本窗口可用命令。安装或更新后请新建终端。终端的个人设置位于 `~/.local/share/douya-terminal/<助手标识>`，不自动继承旧工具的登录。独立配置用于防止串用账号，不构成安全沙箱。本机 CLI 对话里的模型和额度仍由[账号与模型](WORKBENCH.md)管理。

[浏览器准备](../app/src/main/kotlin/com/tanuki/browser/BrowserStartup.kt) 由主界面启动时在后台加载元数据，读取已保存的操作授权后才发布控制器。任务取消、主机切换和页面失效时丢弃旧请求。普通页面的查看和操作仍分开处理，授权专页不提供给助手。

[浏览器文件管理](../app/src/main/kotlin/com/tanuki/browser/BrowserLibrary.kt) 在写入下载与截图之前登记索引，传输完成后再提交最终状态。索引损坏、太大或仅有临时文件时保留原件，在临时模式禁止新增私有文件。写入失败时任务不能显示完成。文件写入与普通浏览分开，内存截图仍按原查看权限检查。

## 0.1.49 主目录和登录状态

选择助手、指定本轮模型、改变新对话默认值是三个独立操作。已开始的对话继续使用当时的授权。新对话若要改用其他默认渠道或模型，先展示名称和模型。用户同意后重新核对主机、会话、程序、当前轮、渠道版本和可见性。取消或任一项失效都不会切换。

手机独立登录、API Key 和 CLI 自有授权不需要 DSH。仅旧版保存在本机 DSH 中的登录需要其服务。允许启动时，授权只传给当次连接，绑定 Agent、渠道、模型、配置版本及启动代次。历史重连、队列与换模不继承这个授权。模型切换在关闭原会话前检查服务是否可用。

### 本机快照

- [DataSnapshots](../app/src/main/kotlin/com/tanuki/storage/DataSnapshots.kt) 在独占期间复制 Linux 主目录和本机数据，最后才发布完成标记及最近快照指针。主目录里可能包含 CLI 安装和登录。项目目录、手机独立渠道、外部助手对话列表、Ubuntu 与 Node 安装本体不在覆盖范围。
- 尚未安装 DSH 时使用独立的 `base.json` 清单。只在仍未安装 DSH、Ubuntu 与 Node 的组件记录一致时恢复。清单中的哈希来自核定组件目录，用来识别版本，不代表重新计算全部已安装文件。旧版空对象、目录重定向、缺失元数据或混合状态会阻止恢复，不能假定它们来自独立环境。
- 已装 DSH 的快照保留 `installed.json` 和所需的引擎版本。恢复后须按原流程启动检查。已有版本切换记录时，不能拿另一份快照替换。
- 恢复前检查被拒且没有未完成事务时，保持本机入口可用。开始切换后，进度不明或记录损坏时留存副本并阻止冲突写入。独立环境恢复成功不启动 DSH。被替换的目录会保留，重复恢复需要额外空间，快照随卸载应用一同丢失。
- 每次成功恢复都改变项目映射代次和 CLI 个人登录的识别信息。旧登录上下文不能自动在替换后的主目录里继续。手机端账号和自定义渠道仍各自校验授权。

### 恢复和版本检查

[FirstDshSwitch](../app/src/main/kotlin/com/tanuki/storage/FirstDshSwitch.kt) 在启动时核对版本切换记录。[SnapshotFormat](../app/src/main/kotlin/com/tanuki/storage/SnapshotFormat.kt) 独占处理未完成的原子写入。常规查询不修补文件。[早期 Android](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-8.0.0_r1/core/java/android/util/AtomicFile.java) 可能留下作为上次提交的 .bak。[较新 Android](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android14-release/core/java/android/util/AtomicFile.java) 写入的 .new 在改名之前没有提交。遇到未提交的新内容时将其移入隔离文件，不据此选择主目录或安装版本。

| 已确认状态 | 行为 |
| --- | --- |
| 只有准备记录 | 保留原安装与数据，可以重试 |
| 首装意图已提交，尚无安装清单 | 仅在有显式首装标记、候选程序完整、DSH 目录为空且无其他未完成的恢复时，保留为备用程序。未标明身份的旧记录不能自动撤销 |
| 已切换到新版本 | 核对当前清单后检查启动，或恢复该次切换保存的匹配快照。损坏记录保留 |
| 快照准备完成，主目录还在切换 | 按提交的编号、目录身份与恢复标识续接。不得自动换用其他快照 |
| 数据已恢复，等待启动检查 | 仅允许正常的同版本启动验收。安全模式不会解除保护。验收前后均校验标识和版本，写回后再读取核对 |

恢复前检查实际程序入口。缺失时保留原主目录。恢复期间可查询版本列表、下载备用程序或单独修复匹配的程序。先在隔离目录检查候选，失败保留原程序。以上操作无权切换用户数据或解除启动保护。更新状态和版本查询进度分别记录。

## 0.1.48 运行方式与权限

打开豆芽、连接电脑、管理手机账号以及检查应用更新均不启动 Linux。安装基础环境仅准备 Ubuntu ARM64、Node.js、npm、Python、pip、venv、Git、curl、编译工具、依赖和 Bridge。安装与升级 Agent 由用户单独发起。DSH 只在被选用且按启动偏好允许时运行。基础环境的就绪条件不含 DSH。

| 范围 | 上一版的缺口 | 当前实现 |
| --- | --- | --- |
| 新增后端 | 进程监护和互斥仍有按名称分支的路径 | [RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 定义安装、生命周期、命令、PTY、挂载、能力和指标。[BackendSelection](../app/src/main/kotlin/com/tanuki/runtime/BackendSelection.kt) 把监护方式和锁位作为注册信息，加载兼容程序时仍保留实际运行方式 |
| 文件与进程 | 写入可能跨过切换，主进程退出时难以判断孤儿进程 | [RuntimeLock](../app/src/main/kotlin/com/tanuki/runtime/RuntimeLock.kt) 配合本机监护进程持锁至子进程退出。安装和修复共用基础环境维护流程。停止前核对终端和会话，项目映射重新检查目录身份 |
| 账号与选模 | 陈旧表单可能恢复旧权限，选模操作与实际下一轮目标可能不一致 | 表单版本与授权版本分开。账号、Key、默认模型、可见范围都可以独立管理。变更不借用其他渠道。DSH 用 [DshModelAck](../app/src/main/kotlin/com/tanuki/chat/DshModelAck.kt) 对照会话、渠道、模型、序号与授权 |
| 电脑 | 地址变更影响上次会话，SSH 检测失败时难进入终端 | SSH 终端可单独打开。原电脑换地址先核对身份并验证连接，再更新原记录。手机账号和设备授权不交给远程助手 |

新后端需提供真实探测和执行方法，注册唯一标识及兼容加载策略。普通装载使用应用监护者。特权后端还需提供独立的正整数锁位、最小权限入口和对应的设备回归。新内核能力涉及挂载或进程隔离时仍需实现并审查原生部分。Agent 与项目工具只使用宿主授予的运行能力。

免 Root 的三种启动方式是不同的实际执行路径。tawcroot 是装载器与系统调用适配组件。豆芽为它实现独立的启动策略，部分操作仍使用 PRoot。Direct 并不依赖已运行的 DSH。具体能力见下文的[运行后端](#0141-本机后端)。用户主动授权后，内置管理组件才能执行特权探测。对应后端通过探测后方可启用。助手仍以普通用户运行。实测方法与数据见[运行基准](RUNTIME-BENCHMARK.md)。

运行时区分 Node 的基本可用性和完整的基础环境检查。启动时复核组件与检查记录，安装中断不把只有 Node 的环境报告成所有工具均已通过。完整就绪记录绑定当前 Ubuntu、Node、npm、工具清单和 Bridge，更新旧环境后，免 Root 方式会在空闲时离线复核。特权方式需要用户在本次有效授权期间主动发起检查。没有安装任何 Agent 的用户仍可打开终端。未验证的本机功能和可用的电脑连接互不阻塞。

各后端单独报告终端装载器与实测状态。手动执行诊断才额外验证 PTY。Node 得分不因终端耗时重新排序。特权后端的命名空间设置取自容器的实际启动要求。DroidSpaces 要求 mnt、pid、ipc、uts。chroot 要求 mnt，具备私有 proc 时也使用 pid。内核即使支持 net，默认连接仍和手机共享网络。

DSH 的选择和发送是两次 RPC。豆芽在本地发送前重新核对，无法排除另一客户端在最后一次核对后抢改同一会话。跨设备使用不同计费渠道时请分开会话。

## 0.1.47 后端选择与会话边界

[RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 定义安装、生命周期、能力、进程、PTY、工作区与诊断。[RuntimeCoordinator](../app/src/main/kotlin/com/tanuki/runtime/RuntimeCoordinator.kt) 负责注册、选择和排他操作。[SelectedLaunch](../app/src/main/kotlin/com/tanuki/runtime/SelectedLaunch.kt) 绑定本次任务的手动选择和工作区代次。独立终端和 MCP 均在打开管道时复核。只有免 Root 自动选择可以在首个用户请求前换用兼容装载器。

安全恢复模式随本机 DSH 运行。独立 CLI 无须等一个已停用或损坏的 DSH 恢复。用户数据恢复、活动进程、未结束的组件事务、切换和文件传输仍会阻止冲突操作。Node 修复只按原可信标记重装。自动换版时，先用旧版官方包的固定哈希核验清单，避免把同名的用户文件误认为新版组件。发现额外全局包、设置、未知文件、重定向目录或版本不明时保留原件，提示手动处理。清单比对只检查路径、文件类型和链接，不检测原有普通文件的正文改动。

电脑上打开的会话不需要手机 Ubuntu，不会把手机账户和权限传给电脑。使用 SSH 时通过登录用户的 CLI 和 PTY 工作。使用 DSH Go 桌面网关时，配对后按见到的电脑能力分别选择 Codex、Claude Code 或 DSH。电脑端身份、任务和计费账户均由电脑管理。普通 SSH 桌面地址助手的二维码编码器来自 [Project Nayuki](https://www.nayuki.io/page/qr-code-generator-library)，独立脚本内保留完整 MIT 声明。

## 0.1.46 连接、工作区与模型回传

本机运行方式仍由 RuntimeBackend 提供，SSH 连接是另一台电脑的身份和传输。普通 SSH 不需要本机后端、DSH 端口或手机模型账号。RemoteHostController 先建立待选连接，指纹、取消、凭据和成功回执按本次连接核对，提交前再确认候选存活。工作台将电脑端 PTY 与本机终端、DSH 会话终端分开，电脑页面不能把过期请求路由到本机。DSH Go 和 DSH Remote 的原生聊天由独立连接管理，见[手机连接电脑](REMOTE-HOST.md)。

本机项目修改由确认页领取当前草稿。RuntimeCoordinator 在同一排他区核对工作区、使用者、文件版本和活动进程。进程监督器在支持的环境回收脱离原进程组的后代。无法核对时拒绝修改。恢复入口只能另存副本，不能直接重放旧的修改操作。

本机 CLI 启动桥由 APK 内固定资产构成，按需要缓存并在内存解压。远程不发送本机账户桥。浏览器及本机文件由宿主逐次授权。网关在下一次模型请求核对助手、账号修订号和模型，区分模型失败和设备动作结果。截图转换、工具完结和限制见[模型网关](MODEL-GATEWAY-IMAGES.md)。

## 0.1.45 运行时、文件和账号

本机每个 RuntimeBackend 公开稳定的 RuntimeWorkspace，统一本地项目、家目录、只读系统视图和映射。WorkspaceTicket 绑定开始时的工作区与用途，WorkspaceRootPin 再核对目录身份。浏览、预览与导出不要求环境先运行。任一后端繁忙时普通修改会被挡下，新项目导入和逐项授权的新建使用各自的不覆盖事务。手机外部存储选择器、临时媒体 URI 和浏览器仍由 Android 负责。特权后端不给文件操作额外权限。

账号渠道与安装状态独立。AccountProfiles.saveFromEditor 区分 visible（允许访问的助手）、modelAccess（每个助手可选的模型）、agents 和 choices（默认选择）。普通编辑要求原修订号，不能把可见范围扩展给其他助手。新增的共享账号从空范围开始。已有助手可继续使用明确指定的原授权。添加支持的 CLI 时须检查旧的默认列表与协议能力，新增 Antigravity 在账号与设备工具层都要单独同意。

开机广播只在启用后提交一次本地 WorkManager 任务，单独授权后才会启动指定免 Root 环境并复核开发工具。关闭或重新设置后旧代任务失效。系统启动检查限已安装、空闲、已开启的免 Root 环境，不下载、不自动安装助手、也不申请 Root。应用内后台保活只覆盖已经运行的工作，不保证系统杀进程后仍然存活。

## 0.1.44 本机项目、扩展与兼容模式

本机 AgentPool 通过 LocalExtensions 获取当轮工具，批准请求绑定会话、请求和当前授权。RuntimeManager 管理进程和工作区，McpLink 通过后端启动单轮连接。技能为按需读取的指令。Android 文件工具访问各运行方式共用的工作区，不使用 su。CLI 自有沙箱仍受系统限制。独立工具适用于七款本机程序，见[操作说明](WORKBENCH-TOOLS.md)。远程、任意自定义命令与 Antigravity 还不接入本机权限。

无 DSH 的基础环境可独立通过启动检查。历史 DSH 恢复状态只在确有相关运行文件或任务时影响准入。旧版兼容 chroot 缺少 /proc/self 时，Claude Code 可能在进入模型前就退出。能创建独立 PID 空间并通过实际挂载与访问测试的设备改用私有 proc。其余设备会在识别到对应故障时提示切换到免 Root 模式，保留用户选择和原始任务。详见 [Root 运行方式](ROOT-RUNTIME.md)。

## 0.1.43 本机工具与助手分离

`RuntimeManager.deviceTools` 持有按程序保存的策略，`AgentPool` 给本机会话提供受控接口，`CliSession` 和 `cli/local-tools.cjs` 只建立本轮使用的临时连接。浏览器由 Android 宿主管理，DSH 的配置文件和进程不参与外部 CLI 的浏览器启动与调用。`assets/tools/douya-mcp.mjs` 由 DSH 和 CLI 共用工具定义。

Claude Code 使用逐轮 MCP 配置和工具清单，Codex 使用命令行 MCP 配置和命名空间，OpenCode 使用本轮工具配置。接入手册见[工作台工具](WORKBENCH-TOOLS.md)。后续接入见上文。

核对资料包括 [Claude Code MCP](https://code.claude.com/docs/en/mcp#tool-search)、[Codex MCP](https://developers.openai.com/codex/mcp/) 和 [Codex 的工具类型](https://github.com/openai/codex/blob/main/codex-rs/protocol/src/models.rs)。

## 0.1.42 内置特权后端

在相同的运行接口上加入 [DroidSpacesBackend 与 ChrootBackend](../app/src/main/kotlin/com/tanuki/runtime/PrivilegedBackend.kt)。用户主动授权后才启用特权探测。综合操作系统能力和实际命令结果优先选择完整容器，缺少能力时降到兼容 chroot 或免 Root。读写挂载增加进程外租约，终端和普通对话进程在普通用户下工作。工具安装、更新与授权适配继续由兼容装载器承担。免 Root 后端改为三轮轮换测量，单独切换时不会用一次冷启动替换整轮测量结果。

[运行原理与复测方法](ROOT-RUNTIME.md)列出了特权范围、功能取舍和验证边界。Claude Code 和其他外部 CLI 的浏览器、共享文件、手机工具与独立扩展接入尚需打通。现有应用浏览器可以单独打开，外部 CLI 不应使用 DSH 的连接文件。

## 0.1.41 本机后端

[RuntimeBackend](../app/src/main/kotlin/com/tanuki/runtime/RuntimeBackend.kt) 是 Linux 相关操作的契约。RuntimeCoordinator 注册后端，RuntimeControl 暴露固定设置操作。安装流程继续使用原有可取消事务。宿主把进程参数整理为 GuestCommand，具体后端按用途构造执行计划。Agent 不接收底层挂载参数。文件管理复用宿主的受控文件接口，直接访问持久目录，文件传输占用会阻止切换。现有 DSH 插件和主机会话仍有自己的接口。扩展管理与统一文件适配尚需继续。

| 后端 | 对话桥和主程序 | 本机 PTY | 安装维护与登录 |
| --- | --- | --- | --- |
| tawcroot | 原生 ELF 装载器与系统调用适配 | tawcroot | PRoot |
| Direct | 直接运行 Node.js，外部 Linux 命令仍可能经 PRoot | PRoot | PRoot |
| PRoot | PRoot | PRoot | PRoot |

同一个后端可用兼容装载器运行部分命令。租约始终属于选中的后端，进程退出或明确解除连接前保留。严禁不同后端争用同一根目录。切换、重新探测、启停和映射前都检查前台任务、文件操作与进程。探测只使用合成文件和固定命令，不读取账号、不连接模型。自动推荐以通过检查的冷启动耗时为准，负载会影响结果。手动设置只在新方式验证成功后写入。每次检查不代表 npm 或长任务性能，后者单列在[实测记录](TEST-REPORT.md)。

终端独立于具体 Agent。Linux 侧使用 Python PTY，Android 侧限制会话数、缓存大小、输入所有权与输出合并，Flutter 保留终端的键盘、尺寸同步、文本选择和标签交互。无 Agent 时可从工作台直接创建 Bash 标签。DSH 会话及远程主机标签保持原来的归属。

开机检查默认关闭。用户还可以单独开启[指定免 Root 环境的开机启动](RUNTIME-LAUNCH.md)。系统回收进程、重启、耗电和 Root 机型仍需独立验收。

## 起点与目标

本次对照起点为 `aff73c3451c226c45f23fa466cfa686981514cbd`（0.1.39 合入后）。下表记录审查时的差异，逐项结论以后文和测试报告为准。

| 层 | 起点 | 需要改变 |
| --- | --- | --- |
| Flutter 工作台 | 原生聊天集成在 Kotlin 宿主内，已有 CLI 会话、浏览器和文件管理。空会话、终端和初次操作多处假定 DSH | 保留原生交互，无底栏。首屏可直接登录、检查设备、选择性安装和跳过。终端独立进入 |
| 安装 | RuntimeManager.initialize 从 Ubuntu 一直运行到 DSH，installed.json 兼作就绪标志。已有 baseReady 只用于 CLI | 基础开发工具独立校验。DSH 的版本、启动、故障和更新只影响它自己 |
| 进程 | Launcher 组装绑定、进程组、环境和三种启动命令。安装器固定用兼容路径。部分组件共享租约 | RuntimeBackend 统一进程、挂载与生命周期。按实际能力选择路径，切换时发现未关闭任务即拒绝 |
| Root | 没有可用的容器或 chroot 后端 | 应用内受限特权组件。用户主动授权、子进程功能探测、普通用户运行、只读工具和显式目录映射 |
| 账号 | ChatGPT 和 API 渠道已独立，原 DeepSeek 账号经 DSH 同步，未绑定的 CLI 使用本身的登录 | 手机管理独立授权和多模型，启动时显式选用。旧渠道仅在明确选择时使用，不复制登录凭据 |
| 网关 | 已有 CLI 回环网关、共享渠道、逐次授权和历史，模型能力和工具链路仍需验证 | 统一处理协议与错误，固定账号、版本和模型，跨渠道选择由用户确认 |
| 更新 | 多个检查入口重复查询，候选未直接呈现在聊天入口 | 同一查询状态与缓存，入口红点，显示下载、安装进度和可恢复状态 |

## 源码核对

- [DroidSpaces 2ac9f5a](https://github.com/KDJCPM/Droidspaces-OSS/tree/2ac9f5af650ae20149d9d46606526d5b003ca626/src)，GPL-3.0-or-later。check.c 用独立子进程验证 unshare，启动检查要求 Mount、PID、UTS、IPC 及可切换根。monitor.c 创建命名空间，boot.c 私有化挂载后切根、准备 devpts、收紧能力并按 init 类型设置参数。network namespace 与网络模式相关。cgroup.c 分别管理 v1/v2，container.c、pid.c 处理锁、存活性和清理，terminal.c 负责 PTY 与窗口大小。Android 的 ContainerCommandBuilder 通过配置启动，服务维护下载和终端。豆芽不请求修改 SELinux，不继承整套硬件、存储或特权挂载。基础开发环境不要求 systemd 或 OpenRC。
- [Trierarch b2a4c56](https://github.com/Beauty114514/trierarch-app/tree/b2a4c564d1217475d7900e378f7ba02615ce8b0f/app/src/main/java/app/trierarch) 与[原生实现 a0015e4](https://github.com/Beauty114514/trierarch-packages/tree/a0015e42529727170ed69387de105ff9d759c5c6/native/src)，GPL-3.0，组件另见其 THIRD_PARTY。ProfileService、SessionService 和 RuntimeBootstrap 区分环境、会话和图形服务。rootfs.rs 在暂存目录解包，session.rs 复用 PTY，chroot.rs 跟踪本次创建的挂载，droidspaces.rs 依赖外部安装的可执行文件。豆芽要内置实际能力，同一棵目录以规范路径和占用状态互斥。VirGL、AdrenoTools 和桌面并非 CLI 的必要能力。
- [DSH Go 9a2c6fe](https://github.com/ccch1mneyyy/dsh-Go/tree/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime)，AGPL-3.0。对比本机 3ceb5a9，DshProcess、RuntimeController、RuntimeInstaller、TawcrootLaunch、DirectLaunch、runtime/direct/processes.mjs、runtime_setup_page.dart、stream_motion.dart 内容一致。**tawcroot 确实有独立的可执行入口**，将相同客体命令转为 libtawcroot.so 参数，由 seccomp 和 SIGSYS 处理路径。Direct 通过 glibc 加载器和 Node 预加载层运行主进程，外部命令按兼容路径处理。PRoot 是另一条兼容路径。三者共用 Ubuntu，不能视为三份系统。启动要检查硬链接及设备映射，失败只在尚未处理用户任务时降级。引导按阶段切换，流式内容做短距离的分段入场。仅参考行为，未引入其应用实现。
- [Magpie 9d2bd3e](https://github.com/yetone/magpie/tree/9d2bd3e48971c5f344dbc9b024cd1a2e0f5a6014/internal)，MIT，© 2026 yetone。access/provider_keys.go 区分可见范围与模型，gateway/agent_accounts.go 对各协议应用同一身份约束，DeepSeek 协议测试涵盖工具轮次的思考块。豆芽只接受用户在应用内授权的账号或主动配置的密钥，不扫描其他应用的登录，不自动跨计费渠道重试。

## 约定

1. 运行时以经校验的本机文件树为单位。probe 和 getCapabilities 区分推测、实测、拒绝与不可用。install、initialize、repair、uninstall 由持有维护锁的安装器执行。start、attach、stop、restart 追踪同一实例。spawn、execute、openPty 共享命令向量与独立进程所有权。mount 接受受限目录。healthCheck 与 getMetrics 区分未采集和实际零值。
2. 基础环境就绪、某个 Agent 已安装、正在运行、账号已授权和已选模型分开表示。选择程序时不隐式登录。前端仅持投影，携带主机作用域、渠道 ID、版本和模型 ID 请求连接。宿主在受控的存储线程校验，在每次推理前再次校验。取消、暂停、移除、额度不足或登录失效都不能自动切换计费身份。
3. Root 探测以授权结果及实际系统调用为准。只有管理代码可以使用特权。特权路径禁止来自模型的宿主命令、动态挂载目标和任意 Android 路径。不得把 PRoot 或兼容 chroot 当作恶意代码沙箱。不能确认进程或挂载已清理时不交给其他后端写入。
4. 交付分为账号和基础环境、通用运行时、特权后端与设备回归。每个 APK 单独列出验证证据，设计目标不作为通过记录。模拟器 shell 能执行 su 不代表 APK 获得授权，也不代表具备完整命名空间。
