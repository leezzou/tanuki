# 本机 Ubuntu 启动方式

## 使用 Root 环境

安装环境前或安装后打开「设置 → 运行环境 → 检测 Root 环境」。需要本机能执行兼容的 su，点「继续检测」才申请权限。自动模式优先选择通过实测的内置 DroidSpaces 容器，其次 chroot。已手动选择的兼容方式保持不变，可点第一行切换。选择「停用 Root 环境」停止本次使用。豆芽不会替用户修改手机的 Root 授权列表。

应用进程结束后须重新主动开启。拒绝或撤销后，后续任务使用免 Root 方式。无特权时，免 Root 方式轮换顺序分别实测三次，使用中位耗时推荐。特权路径只做一次真实命令检查，避免重复触发授权。无论哪种模式，都只应在终端和 Agent 中运行可信程序。

## 运行环境管理

「设置 → 运行环境」与工作台中的「运行环境」是同一入口。启动会检查环境并允许执行，停止会暂停新任务，重启会重新检查。免 Root 后端按需创建进程，空闲时无需常驻 Linux 服务。停止、重启、切换和映射都会检查占用，先结束对应终端、Agent 或文件传输再操作。映射只允许现有本机项目，虚拟位置 /mnt/project。

如果普通停止被本机终端或助手占用，点「结束占用并停止」可查看本次准备结束的连接。请先保存文件。确认仅对列出的连接有效，有新任务、窗口变化或确认过期时需要重新查看。正在安装、传输或有无法确认归属的写入时请等待。强制结束应用后仍不确定有无后台子进程时，按诊断提示处理。

「检查并修复环境」会检查基础工具。原环境可用时，取消或失败后会尝试恢复访问。修复已停止的环境不会擅自启动它。安装前会先检查本机能否追踪子进程，不支持时保留远程连接入口。实测范围见[运行基准](RUNTIME-BENCHMARK.md)。

在「高级与诊断」中可以检测兼容性，查看网络、内核信息、可用内存和组件占用，选择后台运行和开机检查。仅启用开机检查不会安装或启动 Agent。CPU 使用率取两次进程时间差，按单核百分比展示，内存按进程 RSS 求和，不同进程的共享页可能重复。用量按需统计运行环境、引擎和硬链接存储中的普通文件逻辑字节，排除用户项目、账号、符号链接和临时映射。

点「检测兼容性」时会独立检测终端。使用该方式真实的终端装载路径，新建临时伪终端，验证 Bash 可执行、双向收发与调整窗口。结果只保留到本次进程结束或组件、授权改变。仅显示 Node 检测时间时，终端仍可能待检测。Root 诊断单独列出内核支持和当前方式要求的命名空间。默认网络与手机共用。

如果自动模式已退到兼容方式，当前会话、终端和 MCP 继续共用同一运行方式，最后一个进程结束后恢复按原偏好选择。安装、登录、更新或扫描期间如果用户更改运行方式，先前的操作会停止。存储不足导致选择无法保存时，豆芽会尝试恢复旧值。无法确认恢复成功时请重新选择。

只有明确安装并启用 DSH 后，打开或回到豆芽才按偏好启动本机 DSH。可在「设置 → 运行环境」关闭。停留在前台主动停止时不会立即重启。远程模式、运行中、恢复和维护期间不会并行启动。仅准备基础环境时可直接安装其他 CLI。完整分层、参考源码和能力边界见[运行环境架构](RUNTIME-ARCHITECTURE.md)。

启动中的状态显示在聊天顶部。此时输入的文字留在草稿里，连上后由用户手动发送。已关联的 API Key 若在本机 DSH 关闭期间更改可见范围，重连后先同步最新范围。安装期间为 DSH 选定的渠道和模型，在首个本机会话可用后再应用。暂停、取消 DSH 可见性或移除该模型会阻止应用，直到恢复权限或手动另选。

准备页同时显示已用时间和当前阶段的实际进度。下载按校验归档和字节计数。离线解包按 npm 报告的目录完成事件与当前平台依赖清单匹配，重复事件只计一次。安装前后仍运行独立校验，不根据进度条判定成功。缺少有效计数时显示进行中。

安装完成只更新本机运行能力。Flutter 引擎按窗口和主机连接保留，切换主机后交给新的画面与连接。旧画面和平台通道分别在解绑后释放引用，外层先退出也必须等最后一个引用释放后才销毁引擎。相关代码见 WorkbenchEngine.kt、ChatSurface.kt 和 FlutterChatIntegrationTest.kt。

打开「设置 → 运行环境」点第一行可以查看、检测和切换本机运行方式。基础安装完成后对三条路径执行相同的 Node.js、文件和子进程检测。用户手动选择优先，切换前检查任务和文件传输。选择成功后影响后续本机进程，保留 Ubuntu、Agent、项目和账号。远程主机独立管理。

| 方式 | 启动路径 | 可用条件 |
| --- | --- | --- |
| PRoot | 原生 supervisor → PRoot → 客体 env → Node.js | 兼容与自动回退路径。基础安装、维护、安全模式、还原后的首次核验、CLI 安装检查与交互登录使用它 |
| tawcroot | supervisor → 静态 ARM64 tawcroot → 客体 env → Node.js | 自动选择候选之一，要求 Android 10 及以上，内核、系统策略和客体组件须通过实机自检 |
| Direct | supervisor → Android 兼容的 glibc 加载器 → Node.js + Direct 适配层 | 主进程直接运行，外部命令与终端由 PRoot 运行 |

从 0.1.23 起，GitHub 侧载包按用户选择使用 targetSdk 28。Android 10 及以上对 target 29 及以上应用[限制从应用数据目录执行文件](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission)。降低目标版本不保证所有厂商固件允许这种启动方式，也不适合按当前 Google Play 新应用要求提交。最低 Android 8.0，编译 SDK 36。不申请 Root，不修改系统策略或 Ubuntu 原有库。

[DirectEngine](../app/src/main/kotlin/com/tanuki/runtime/DirectEngine.kt) 从 APK 向私有目录准备独立的 ARM64 运行库，使用 [direct.cjs](../app/src/main/assets/direct.cjs) 映射工作目录、模块、文件、SQLite、DNS、工作线程和子进程。对于官方 DSH 从空白配置目录查找内置预设清单的请求，只有当前配置目录原本找不到清单时，才从该版本引擎查找。工作区、官方 CLI 和显式的模块路径不受影响。直接调用系统接口的第三方原生插件可能不兼容。构建脚本 [build-direct.py](../runtime/build-direct.py) 固定 glibc 2.44-0 二进制归档和八个文件的校验值。许可见 [licenses/direct](../licenses/direct)，原生附件的 `direct/` 目录含对应源码及构建材料。

## 自检和回退

1. `EngineLaunchPreferences` 记录选择及是否由用户手动指定。安装前优先尝试 tawcroot。未手动指定时，安装后选择通过检查且实测最快的运行方式。相差一成内按注册顺序选择。系统、镜像、应用或 Node 版本变化后不复用旧耗时。
2. `Launcher.probeEngine` 用所选路径启动固定 Node.js 自检，核对工作目录、数据目录、组件与受控手机文件工具入口，并运行一次 `/bin/sh` 子进程。DSH 还会在数据卷的独立空目录里提交一份临时记录，检查同名冲突时两份内容都保持不变，随后清理。12 秒超时。自检不启动 DSH、不连接模型。
3. 自检通过后使用同一方式启动本机 DSH，仍要求官方就绪信息和本机 HTTP 检查通过。首次发布端点前失败且该次启动仍有效时，先停止旧进程、等输出收集结束，再检查一次代次和端点，仅自动选择免 Root 时最多改用一次 PRoot。用户停止、启动被取代、旧进程清理失败或已发布端点时不自动重放。
4. 回退不重写偏好。设备长期不兼容时，将偏好改回 PRoot 可省去下次探测。自检只覆盖启动依赖，个别插件或系统调用仍可能在运行时失败。

首次解包 Ubuntu 或恢复未完成的基础安装要求至少 1.5 GiB 空间。复用已核验的 Ubuntu 时检查版本标记和 64 MiB 工作区保留空间。新下载与安装的组件仍执行自己的容量校验。

三条路径都由应用私有 supervisor 创建会话。宿主不把共享存储映射为工作区，不切换 DSH 审批策略。tawcroot 对工具、Node 和引擎目录使用只读绑定，由 `TawcDevices` 准备必要设备入口，`/dev/shm` 使用同一应用专用共享内存目录。PRoot、tawcroot 和 Direct 都不提供对恶意代码的安全隔离。只运行可信的组件与插件。

## 首次会话写入

Android 有时拒绝在应用私有目录建立硬链接。官方 JSONL 后端在首次写入时将同步好的临时文件链接到最终文件名，失败会使请求在到达模型之前结束。豆芽仅对本机 DSH 启用 [会话提交适配](../app/src/main/assets/dsh-startup/session-publish.cjs)。它识别 DSH_HOME 下 sessions 的同目录日志及迁移临时名，拒绝通过符号链接提交。普通文件操作、其他 Agent、SSH、DSH Remote、官方 npm 文件均不修改。

[ARM64 扩展](../app/src/main/cpp/session_publish.c) 在同一个已打开的目录中用 [renameat2 的 RENAME_NOREPLACE](https://man7.org/linux/man-pages/man2/rename.2.html) 提交。冲突时返回 EEXIST，不复制半份内容，不覆盖既有日志。DSH 继续负责同步目录与清理冗余临时名。最终文件为普通文件，切换引擎时无需转换。原生扩展与路径缓存分别启停，启动缓存超时不影响稍后首发。只对上游当前命名规则作适配，更新 DSH 后需重跑首发与回读。

Gradle 任务 buildSessionRuntime 用 NDK Clang 构建独立的 Node-API 模块，随 APK 资源一起打包，不从网络另取二进制。运行 `node --test scripts/test-session-publish.mjs` 可检查匹配范围、同名冲突和符号链接拒绝。安卓仪器测试另行验证真正的扩展。

## 本机官方 CLI

[Launcher.spawnSelectedAgent](../app/src/main/kotlin/com/tanuki/runtime/Launcher.kt) 使用选定的后端启动聊天桥。只有自动选择的免 Root 方式在自检失败时，才允许在发送用户内容前换用 PRoot。指定的方式失效时，用户可在「设置 → 运行环境」重新选择。Direct 直接运行 Node.js 桥，外部 Linux 命令与 PTY 仍可由 PRoot 执行。安装检查、专用登录终端以及基础维护使用后端声明的兼容能力。本机终端和 MCP 不读取 DSH 安装目录。

`RuntimeManager.openLocalAgent` 只接受 `AgentProgram` 中的完整固定参数列表。可在「选择 Agent」中安装八款官方 CLI，或自行在 Ubuntu 的 PATH 中准备命令。程序通过原始 stdin/stdout 管道交换消息，不经过 shell。工作目录为 `/workspaces`，复用用户 HOME，另用独立的 `/dsh-data`，不挂载浏览器或手机文件工具。适配器仍可访问工作区与同一 HOME，仅安装可信软件。

宿主单独读取 stderr 的第一行校验 supervisor 身份，最多等待 3 秒。其余 stderr 持续排空并丢弃，启动器不记录 CLI 参数和管道内容。调用方持有 `AgentPipe`，结束时调用 `close()`。启动握手只能确认进程归属，协议初始化成功后仍需确认账号和模型配置。

本机 Agent 与 DSH 分别拥有自己的进程。运行时在环境锁内检查状态和工作区容量、登记租约，随后释放锁。启动或停止 DSH 不会等待 CLI 会话结束。若启动需要迁移目录或安装缺失工具，先关闭本机 Agent。进程仍在启动、运行或退出期间，宿主会拒绝安装、卸载、替换组件和还原快照。关闭管道只触发异步停止，进程实际退出后才释放租约。自然退出、握手失败和交接时取消均由运行时回收，详见 `LocalAgentLeasesTest`。

## 构建与验证

`runtime/build-native-runtime.sh` 使用原有 Android NDK 27.2.12479018 构建 PRoot、supervisor 和 tawcroot。首次构建需要网络。原生缓存核对四个 ELF 文件，旧的三个文件不足以复用整组产物。

`runtime/build-tawcroot.py` 固定 [wmww/tawc 的 tawcroot 源码](https://github.com/wmww/tawc/tree/dbbb0028b95c229b61c32f65f5d3138e68b210e1/tawcroot)，归档 SHA-256 为 `fd5239f7bc72e36de7cbbceee1defe556f3ef87d89bf4b710f903dcaf24102c3`。仅从已验字节中提取所需源码，不运行上游脚本。许可与署名见 `THIRD_PARTY_NOTICES`。两处行为差异为拒绝向客体谎报 seccomp 规则已安装，以及禁止创建与 PRoot 不兼容的模拟硬链接存储。系统拒绝硬链接时，相关工具须能处理 EXDEV。安装及升级组件仍走 PRoot。

主机回归可运行 `node scripts/test-direct.mjs`、`node scripts/test-cli-setup.mjs`、`python3 -B scripts/test-direct-build.py`、 `python3 -B scripts/test-tawcroot-build.py`、`python3 -B scripts/test-native-cache.py` 和 JVM 的 `EngineLaunchTest`、`AgentProcessTest`。这些检查覆盖来源、补丁、ELF、命令构造、回退条件和 CLI 管道边界。实际 Android 上仍需分别验证首次安装、旧环境启动、兼容性失败回退、启动中停止、就绪后退出、CLI 协议收发，以及所用插件。构建成功不代表特定设备可运行实验性路径。
