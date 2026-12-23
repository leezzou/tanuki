# 组件安装与管理

首次选择本机时，应用按以下顺序准备运行环境。组件页可手动查看版本和下载源。

1. **Ubuntu**：选择 ARM64 Ubuntu Base 镜像，保留默认的「自动择优」下载源即可。应用自动测速、下载、校验并准备基础系统。
2. **Node.js**：选择版本并安装。应用检查 DSH 声明的 Node 兼容范围，并实际启动候选程序。需要先完成 Ubuntu。
3. **基础工具**：点击「检查并补齐」，执行21项检查，覆盖Git/SSH客户端、curl、Python SSL/venv、CA、xz、xdg-user-dirs、OpenSSL、ripgrep、jq、ZIP、rsync、file、less、patch、make、pkg-config等。仅补缺失/损坏组件，不安装SSH服务端或桌面。已有工具通过时直接进入下一步，Ubuntu/Node安装也会准备其必需项。
4. **DSH**：首次安装从[官方 npm latest](https://registry.npmjs.org/@deepseek-ai%2Fdsh/latest) 读取当前版本、归档和校验值。后续回到前台时异步检查更新，只有在服务停止、没有本机 Agent、没有文件传输且无需恢复时才自动升级。详见[更新与恢复](UPDATE-RECOVERY.md)。

组件已经就绪后，概览以运行状态和启动操作为主。重装、卸载、缓存整理等维护入口仍可使用；操作前需要停止 DSH。

**设置 → 应用更新** 更新的是 Tanuki APK，不是上述组件；同包同签名覆盖不自动重装 Ubuntu/Node/DSH。流程与发布清单见 [应用内更新](APP-UPDATES.md)，正式/开发签名区别见 [发布说明](RELEASE.md)。

## 可选版本

| 组件 | 选项 |
|---|---|
| Ubuntu Base ARM64 | 24.04.5（默认）、26.04.1、22.04.5、24.04.4、24.04.3、22.04.4、26.04 |
| Node.js ARM64 | 24.24.0（默认）、26.15.1、24.22.2、26.13.0、24.10.0、22.23.4、26.12.1、26.8.2、26.0.0、25.9.0、24.22.0、24.21.0、24.18.1、24.15.0、24.11.1 |
| DSH | 跟随官方 npm 的 `latest` 标签。支持手动选择官方版本及安装备用程序 |

固定 Ubuntu / Node 清单包含官方归档长度与 SHA-256。目录中列出版本不代表所有 Ubuntu × Node × DSH 组合均已在设备实测；不兼容的候选不能覆盖当前程序。

## 自动测速与选择下载源

Ubuntu 与 Node 各提供八个下载源，DSH 归档提供五个源：

| 组件 | 下载源 |
|---|---|
| Ubuntu | 官方、华为云、华为云镜像、清华 TUNA、中科大 USTC、阿里云、南京大学 NJU、北外 BFSU |
| Node.js | 官方、npmmirror、清华 TUNA、华为云、华为云镜像、腾讯云、阿里云、南京大学 NJU |
| DSH 归档 | npm 官方、npmmirror、华为云、华为云镜像、腾讯云 |

默认自动模式下，进入安装步骤就开始测速。每个源最多采样 256 KiB，以首字节延迟和传输耗时比较，选择当次最快的可用源；安装前可复用十分钟内的结果。切换版本会清除旧版本的结果。安装失败时按候选顺序尝试其他源，取消和磁盘空间不足会立即停止。

界面直接显示正在测速、已选择的源和测得速度。「查看测速与下载源」用于查看各源结果、重新测速或手动选择。手动选择会保留，后续测速不会覆盖；选择「自动择优」可恢复自动模式。部分镜像未同步某个版本时，失败结果保持可见。

所有源必须通过相同的官方 SHA-256 校验。短时间采样用于本次选择，无法保证该源在之后的网络条件下始终最快。

## 进度与取消

安装和运行检查通过导航上方的细进度浮层显示，不占页面测量高度；点击展开底部抽屉，查看阶段、耗时、剩余时间及取消。失败时冻结本次耗时，重试仍使用刚才的操作和版本参数；开始新操作后旧重试入口失效。用户改选 Ubuntu/Node 版本时，在保存新选择前使旧重试编号失效，保留失败详情并返回组件入口；未改选时保留 main 的原命令、版本和重装路由。所有主页面由 Scaffold 统一预留底部导航与系统栏，文件页由唯一宿主合并运行时（含失败）和文件任务，按查看器实际操作栏高度避让。未知总量显示不定进度，百分比仅代表当前阶段。

- Ubuntu、Node、pnpm：显示真实字节百分比、已下载量、总大小和传输速度。完整缓存先通过校验，再显示已复用。
- DSH依赖：优先复用已验证的依赖锁，与 APK 预置版本和 SHA-512 一致时可使用官方锁；过滤当前平台后下载，不强制逐包大小预探测。没有可复用锁时才解析官方元数据，显示实际响应次数与耗时，不编造百分比。汇总真实下载字节，归档通过SHA-512后写入缓存，再进行离线安装阶段。
- 基础工具：下载与配置阶段显示 apt 自身报告的百分比。
- 校验、解包、依赖解析、安装检查分别显示阶段名称；它们没有可信总量时不编造百分比。下载达到 100% 表示数据已下载，整个安装仍需完成后续检查。

全局进度优先依据助手启动/停止、健康检查的真实状态展示“启动 / 停止 / 检查”，不把残留的“环境已安装”说明当成本次安装。准备阶段显示“准备”；启动和检查保持不定进度，不沿用旧下载量或显示下载安装提示。下载后的解压说明仅出现在下载阶段。

取消后保留可安全复用的公开下载。重试时验证续传条件、大小和哈希；没有有效续传条件的归档重新下载。

历史重开与原版本路由的 Host 证据已迁入 [测试现状](TEST-REPORT.md)。独立设备 QA 仍需在当前完整 head 验证：阶段字节/不定进度与耗时、抽屉打开/关闭、真实取消、失败详情与一次性重试、改选版本后的旧编号失效及显式新任务；检查任务入口不占页面测量高度。不能用历史31项或本轮编译代替设备安装链路。

## DSH 依赖解析与弱网重试

- APK 预置 `0.3.0-rc.4` 的官方 npm 完整依赖锁。预置版本只决定可复用的锁，首次安装仍需向官方查询最新发布。内容由 APK 中固定的 SHA-256 绑定；不必在手机上逐个联网解析全部依赖。**包归档仍需下载**，不等于完整离线安装。
- 其他版本优先复用持久依赖锁或同版本已安装程序中带有效 `.installed` 标记的锁。缓存绑定 DSH 版本、选定发布的 SHA-512、平台和官方 registry；命中后仍检查入口、必需依赖、平台、引擎与所有选中归档的完整性。
- 缺少可信锁才运行官方 npm 解析，使用 `--prefer-offline` 优先采用已取得的公开元数据。完整依赖图检查通过后立即原子保存锁到 `filesDir/downloads/npm-locks`；后面的下载或候选安装失败不会使下一次重试丢失这份解析结果。失败解析时原有隔离 npm 缓存也不清除。
- 无可信锁时仅运行一次官方元数据解析，不再预先生成一份最终不会安装的镜像候选锁。单请求超时15秒，npm内部不重试，解析命令总上限180秒；命令到期作为失败报告，不混同「用户取消」，用户主动取消及外层任务取消仍保持取消语义。失败后的公开缓存保留，下次优先复用。
- 预置锁不是发布者签名；信任边界见 [SECURITY](SECURITY.md)。本次已实现并完成宿主/构建验证，手机弱网耗时与实际安装仍待专用设备测试，不承诺特定倍数。

预置锁位于 [`app/src/main/assets/dsh-locks/0.3.0-rc.4.json`](../app/src/main/assets/dsh-locks/0.3.0-rc.4.json)，含 737 个非根包记录，Linux ARM64 glibc 选取 658 个归档。2026-12-23 使用隔离 HOME/空 npm 配置、宿主 Node 26.15.1/npm 11.21.3 从 `https://registry.npmjs.org` 生成：在全新目录写入无脚本的 `tanuki-dsh-runtime@1.0.0`、`private:true` 与精确的 `@deepseek-ai/dsh:0.3.0-rc.4` 依赖，再执行 `npm install --package-lock-only --ignore-scripts --save-exact --engine-strict --no-audit --no-fund --registry=https://registry.npmjs.org --os=linux --cpu=arm64 --libc=glibc --fetch-timeout=60000 --fetch-retries=2 --prefer-offline`。更新锁时必须重新核对官方入口 SHA-512、全部官方 HTTPS 归档/SHA-512、平台与引擎，并同步 `BundledDshLock` 的版本/入口校验/全文件 SHA-256；不可只改摘要绕过审核。

```bash
# 只做宿主模拟依赖图检查，不下载/安装、不代表 Android 实测。
python3 scripts/test-dsh-lock.py
```

实现见 [`NpmDependencyLocks.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmDependencyLocks.kt)、[`NpmPackageDownloads.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmPackageDownloads.kt)、[`CommandDeadline.kt`](../app/src/main/kotlin/com/tanuki/runtime/CommandDeadline.kt)。

## 为什么 DSH 安装可能比 Ubuntu / Node 慢

两类组件的下载工作量不同，不能只按总字节比较：

- **Ubuntu / Node** 下载一个已知大小和 SHA-256 的归档，测速对象就是该归档。**DSH** 先准备或复用依赖锁，再逐包下载；归档默认8路、连续成功后最多16路，单host最多8路，温控/省电策略可降低并发。多个请求的首字节等待和尾部慢包都会影响总耗时。见 [`RuntimeComponents.kt`](../app/src/main/kotlin/com/tanuki/runtime/RuntimeComponents.kt)、[`NpmPackageDownloads.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmPackageDownloads.kt)、[`NpmDownloadPolicy.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmDownloadPolicy.kt)。
- **并发下调在当前归档结束后生效**：下载worker的注册、退役判定/名额与退出计数共用短锁，避免活跃快照过期或提前归还名额导致多退；策略回调、下载、挂起与任务派发在锁外，剩余worker继续消费队列。仍遵守上述总并发和单host上限。见 [`NpmAdaptiveWorkerPool.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmAdaptiveWorkerPool.kt)。
- **无可信锁时，镜像没有覆盖依赖解析**：需要运行 `npm install --package-lock-only` 时，registry 固定为 `https://registry.npmjs.org`，只做一次官方解析。选择 npmmirror 等只改变归档地址；官方元数据链路慢时，换归档源不能消除这部分等待。npm请求15秒超时、不在npm内部重试；解析命令总上限180秒。弱网可能先遇到单请求失败，也可能因累积等待达到命令上限，需结合阶段与错误区分，不能仅靠延长总超时判断已经解决。见 [`NpmPackageDownloads.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmPackageDownloads.kt)、[`NpmDownloadPolicy.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmDownloadPolicy.kt)。
- **短采样不代表全部依赖**：DSH 对所选版本的入口包最多采样 256 KiB，而非对整套依赖测速；结果可复用十分钟。正式下载出错才回退，没有按持续低吞吐自动切源；30 秒读取超时也不等于最低速度要求。见 [`NpmSources.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmSources.kt)、[`SourceSpeedTester.kt`](../app/src/main/kotlin/com/tanuki/runtime/SourceSpeedTester.kt)、[`Downloader.kt`](../app/src/main/kotlin/com/tanuki/download/Downloader.kt)。
- **下载结束不等于安装结束**：归档逐包校验后，还会在 PRoot 中串行写入 npm 缓存，再运行 `npm ci --offline --ignore-scripts --engine-strict` 解包安装和检查。这些是本地 I/O 与安装耗时，不是下载带宽；保留归档可以省去再次传输，但目前仍需重新构建候选安装。见 [`NpmPackageDownloads.kt`](../app/src/main/kotlin/com/tanuki/runtime/NpmPackageDownloads.kt)、[`RuntimeManager.kt`](../app/src/main/kotlin/com/tanuki/runtime/RuntimeManager.kt)。

上述是实现中的性能边界，不是特定手机的测速结论。定位时先记录界面的阶段、来源、已校验包数、字节/速度和阶段耗时，区分「解析 DSH 依赖」「下载 DSH 依赖」「写入已验证的 npm 缓存」「离线安装 DSH 依赖」。未知总大小本身不会阻止下载，不能据此判断卡死。优化仍须保留官方校验信息、TLS 与逐包完整性检查；不能为了提速跳过校验。

## 本地检查与启动诊断

应用首帧不等待中断组件目录的递归恢复清理：后台恢复先持有环境独占锁，安装、启动和DSH更新等待同一恢复屏障。恢复中只显示真实状态，不提供取消；恢复错误保持可见并阻止后续环境写入。不会因为离开或重建页面而重复安装。

一键准备在同一独占事务内复用刚通过、且Ubuntu标记仍匹配的工具检查，避免Node安装再次执行完整工具与必要库检查；独立Node安装或标记不匹配时仍检查，候选Node实际启动与兼容性验证保留。

初始化完成后只执行本地运行检查，不再为 npm 公网 HEAD 等待最多30秒。手动运行检查仍分别检查本地能力与公网连接：断网时保留具体网络错误，并明确“本地运行检查通过；公网连接未通过”，不把本地程序误判为损坏；未执行网络检查显示未检查，不冒充通过。

每次接纳的DSH启动都记录独立代次与单调耗时，区分插件管理工具、工作区支持、Node/DSH兼容性、启动工具、进程创建、官方就绪信息、连接端点发布和HTTP检查。失败/取消冻结最后阶段与耗时；日志只记录固定阶段、代次和时间，不记录URL、token、Cookie或用户配置。官方就绪行与HTTP存活仍须同时通过；日志采集提前结束或失败时立即结束等待，不空等180秒。

这不等于已修复历史QA-03的首次180秒超时；其真实原因仍需独立Android冷/热启动采样。阶段模型和限制见[接口契约](INTERFACES.md)。

## 重装、卸载与数据

**覆盖更新 Android App 不等于重装运行环境。** 同包名、同签名且系统允许升级的 APK 覆盖安装会保留应用私有数据；Ubuntu、Node、DSH 分别位于 `filesDir/runtime/ubuntu`、`filesDir/runtime/node`、`filesDir/engines/<版本>`，启动时读取安装标记和元数据，不会仅因 APK 更新就自动下载默认组件。项目、配置与会话也保存在应用私有目录。见 [`State.kt`](../app/src/main/kotlin/com/tanuki/runtime/State.kt)、[`RuntimeManager.kt`](../app/src/main/kotlin/com/tanuki/runtime/RuntimeManager.kt)、[`TanukiApp.kt`](../app/src/main/kotlin/com/tanuki/TanukiApp.kt)。

更新前先结束下载、apt/dpkg 和真实任务，再停止 DSH；不要先卸载 App 或清除应用数据。当前开发目标是 `com.tanuki.modern.workspacecheck`，标准 `.modern` 是另一安装目标，不能混用。签名不匹配时不能通过卸载旧 App 来绕过覆盖安装限制并期待数据自动保留。尚在「解析 DSH 依赖」且未提交成功的候选不是已安装的 DSH，覆盖更新 App 不会自动补完它；已安装的 Ubuntu/Node 不需要因此重装。以上是实现与 Android 数据保留边界，本次没有执行设备覆盖升级测试。

Ubuntu、Node、DSH 程序和项目、用户数据分别保存。卸载组件需要确认，保留用户主目录、DSH 配置、会话和项目；卸载整个 Android 应用或清除应用数据则会删除这些私有文件。

DSH 的「已安装版本」列出当前使用/备用、占用空间、安装时间与校验状态；只允许卸载非当前版本。当前版本、运行中的服务或活动任务、正在进行的更新检查/安装都会拒绝卸载并给出中文原因。卸载采用“改名到隔离目录 → 提交事务日志 → 删除”的两阶段流程：删除失败且目录完整时回滚并保留原程序；已部分删除时保留隔离目录，由下次启动的 `recover()` 继续清理，不把半删程序当成已安装版本。事务只处理 `engines/<版本>` 与隔离目录，不删除 `userdata`、`workspaces`、`backups`、共享下载缓存、数据快照或其他版本；切换、卸载与安装、启动、更新检查共用版本互斥，避免并发改写 `installed.json`。见 [`DshVersions.kt`](../app/src/main/kotlin/com/tanuki/runtime/DshVersions.kt)、[`RuntimeComponents.kt`](../app/src/main/kotlin/com/tanuki/runtime/RuntimeComponents.kt)、[`DshVersionManagerDialog.kt`](../app/src/main/kotlin/com/tanuki/ui/DshVersionManagerDialog.kt)。

Ubuntu、Node 更换版本先准备候选，提交前失败时保留旧组件，中断由事务记录恢复。更换 Ubuntu 会移除原系统内自行 apt 安装的额外软件；必需工具会重新检测和补齐。

DSH 同版本重装先在独立目录安装和检查候选程序，通过后才替换；失败、取消或切换中断会保留或恢复旧程序，项目与会话不随程序回退。备用安装只准备另一个程序版本，不切换当前数据。跨版本切换先执行候选检查、保存匹配快照，再启动新版本；回退数据需要匹配的 Ubuntu、Node 和 DSH 程序。

DSH 的版本、依赖锁和 SHA-512 来自官方 npm；镜像只提供匹配校验值的归档。某个依赖未同步时只回退该包。安装后保留经过校验的依赖归档和已验证锁，便于重试和重装；「清理下载缓存」可移除它们，不删除已安装程序或 APK 预置锁。缓存并不保证完整离线安装：归档不足、版本列表更新或没有可信锁的版本仍可能需要联网。安装空间检查使用保守估算，实际解压可能需要更多空间。

## 文件与命令权限

PRoot 共享 Android 内核和 App UID，显示的 root 不是设备 Root。应用实际检测 bwrap 与 Landlock，并显示命令沙箱能力。没有可用后端时，官方 `workspace-write` 会拒绝执行 shell；安装指引会解释这一状态。

应用不自动修改 DSH 权限策略。需要运行 shell 时，用户可在官方 DSH 中明确选择 `danger-full-access`，其含义是放开该运行环境内的命令限制，仍受 Android 应用权限约束。

## 主题、全屏与项目容量

原生界面当前跟随系统的浅色、深色主题，设置页明确标注手动主题切换暂不支持；WebView 内的官方 DSH 页面主题仍由 DSH 自身设置控制。DSH 页面保留同一个 WebView，全屏只改变显示区域；悬浮退出入口和系统返回键可退出全屏。

项目容量可在「设置 → 项目空间 → 调整容量预算」中修改，详见 [项目空间说明](WORKSPACE-STORAGE.md)。
