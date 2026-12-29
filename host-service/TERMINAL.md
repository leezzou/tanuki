# 豆芽电脑端交互式终端

该模块服务于已配对的手机。它只使用现有的豆芽 Host 连接，无额外监听端口，不依赖 SSH、WSL、DSH 或任何模型账号。需要 Node.js 22.13 及以上版本的普通用户前台进程。

**只给可信手机和可信项目启用。** 同意后，手机能以电脑当前普通用户的权限操作终端。项目目录只是启动位置。终端可以访问该用户的其他文件、程序、网络与本机登录状态，没有文件沙箱。电脑上的授权提示应显示设备身份、项目、申请编号和权限范围。不要仅凭设备显示名批准。

## 启用与关闭

在电脑前台输入 `t`，阅读项目与权限说明后选择启用。首次启动也可明确传入 `--allow-terminal` 并按屏幕提示确认。现有普通配对不会自动获得新权限。

- **已经配对的手机**可直接临时授权，保留原来的对话。打开手机上的电脑对话，点「对话操作 → 连接与权限」。在电脑前台输入 `t` 再选 `a`，输入手机显示的 8 位本机编号。核对手机和项目后确认。手机点「刷新电脑能力」，等重连完成后点「打开电脑终端」。临时申请许可只在本次服务期间有效，停用终端或退出服务即失效。
- **新手机**在电脑输入 `p` 生成新邀请时可单独授予申请权限。下一张邀请默认关闭该选项。请勿分享邀请链接。重新配对会生成新设备身份，新身份不能自动读取旧配对的对话历史。

收到申请后，在电脑输入 `t` 并选择编号。根据本机分配的设备编号区分同名手机。确认当前项目和发起申请的手机后，输入屏幕显示的八位申请码，直接回车拒绝。每次打开新终端都要重新批准。临时断开后，在原终端空闲期限内可以补读。

输入 `t` 后可按编号关闭某个终端，或输入 `off` 并确认以全部停用。停用会使未使用的终端邀请失效。重新开启时，之前仍有效的终端配对可以再次申请，但不会恢复已停止的进程。输入 `d` 可撤销指定手机的整份配对。退出服务会清理全部终端。前台指本地交互式进程，不检测操作系统的窗口焦点。离开电脑前请主动停用。`--headless` 不能与 `--allow-terminal` 合用。

## 电脑端准备

终端默认关闭。仅当电脑用户主动启用、保持前台、当前配对单独获授 `terminal` 且本机原生组件可用时，才允许提交申请。每个新终端都要电脑用户当场批准。电脑启动服务时不得使用 root、提权的管理员、系统服务或无人值守模式。手机不能指定启动程序、启动命令、参数、路径、环境、安装包或审批结果。只有经过电脑批准的终端才接收交互输入。已有配对如果缺少终端权限，应由电脑用户重新授权。

### 用电脑菜单安装

电脑端输入 `t`。缺少组件时，先核对发布来源、下载量和操作范围。选择同意后，输入电脑显示的八位随机码再次确认。直接回车即可取消。下载期间可按 Ctrl+C 取消并停止服务。手机、无界面模式和启动选项都不能发起安装。

- 组件仅从 `registry.npmjs.org` 固定的 HTTPS 路径获取。先核对压缩包长度和 SHA-512，再读取运行所需的普通文件。安装不读取 npm 配置或账号，不执行 npm、安装脚本和项目命令。窗口显示阶段、进度和耗时。
- macOS 和 Windows 使用 [node-pty 1.1.0](https://registry.npmjs.org/node-pty/-/node-pty-1.1.0.tgz) 官方预编译文件，下载 15,468,777 字节。macOS 只给专用副本的启动辅助文件设置当前用户执行权限。Windows 使用系统 ConPTY。
- Linux 另取 [node-addon-api 7.1.1](https://registry.npmjs.org/node-addon-api/-/node-addon-api-7.1.1.tgz) 的头文件和许可，共下载 15,528,808 字节。由于上游没有该系统的预编译模块，电脑会在两次确认中明确说明本机编译。编译程序固定为系统 `/usr/bin/g++`，只编译已核验的 `src/unix/pty.cc`，使用当前 Node 同版本头文件，不运行包内构建脚本。需要标准 C++17 开发工具、系统开发库和 Node 开发头文件。条件不足时不会自动提权或安装系统软件。
- 先在 Host 私有子目录创建候选副本，子进程验证原生模块可以实际加载后，再一次切换加载入口。已有目录、链接或文件一律保留。专用目录为 Linux 与 macOS 的 `~/.douya-host/terminal-runtime`，或 Windows 的 `%LOCALAPPDATA%\DouyaHost\terminal-runtime`。如需移除，退出服务，在本机文件管理器中核对归属，只移除本次新建的 `terminal-runtime` 子目录。请勿删除 Host 根目录或配对记录。

| 平台 | 运行条件 |
| --- | --- |
| macOS x64、arm64 | 官方预编译模块，固定 `/bin/bash`。 |
| Linux x64、arm64 | 固定 `/bin/bash`。只接受专用包内的 `build/Release/pty.node`。 |
| Windows x64、arm64 | 需要系统 ConPTY，构建号至少为 18309。固定系统 `cmd.exe /D`，无 WinPTY 或 WSL 回退。 |

### 手动准备与排障

缺少编译器时，可在电脑上通过可信的操作系统软件源准备 C++ 开发工具和 Node 开发头文件。确保 `node` 所在安装前缀下的 `include/node/node_version.h` 与运行版本一致，随后返回 `t` 菜单。公司网络或离线环境可由管理员核验两份固定发行包后，在同一用户的专用目录中手动准备。运行时拒绝从项目、全局模块、链接或不匹配的版本加载。

如已通过 npm 手动放入官方包但无法启动，请检查包的 `integrity` 和下方 SHA-512 是否一致。macOS 上返回 `helper` 表示辅助文件已经通过内容核验但缺少执行权限。仅对已核验的 `node_modules/node-pty/prebuilds/darwin-当前架构/spawn-helper` 设置用户执行权限。Linux 编译参数和所需清单见 `terminal-install.cjs` 的 `compile` 与 `linuxTools`。任何需要替换的已有目录均先核实用途和归属，不能直接覆盖。

## 电脑端接入

`terminal.cjs` 只导出 `createTerminal({root,hostId,enabled,foreground,authorized,change,now})`。其中 `root` 为经 `privateDir` 核验的 Host 私有目录。`enabled` 和 `foreground` 都默认关闭。前台启用时仅检查一次组件可用性，每次实际启动再校验。启动探测应在服务开始接收请求前进行。

- `available` 为当前实例是否可用。`reason` 为成功时的空串，或 `disabled`、`foreground`、`dependency`、`helper`、`invalid_package`、`forbidden`、`unsupported`、`unavailable`。失败时禁止自动安装、自动改权限或降级到管道。
- `authorized(deviceId,revision,workspaceId,cwd)` 由 Host 同步复核当前配对、签发修订号、有效终端权限、前台状态和授权项目。只有明确返回布尔值 `true` 才放行。`workspaceId` 包含物理目录身份，模块会复核真实目录。允许电脑端终端和允许 Agent 继承扩展必须独立控制。
- `dispatch(deviceId,request,grant,signal?)` 只在现有 HTTPS 入口认证并检查信封之后调用。`grant` 必须来自当前授权库。保持原来的 HTTP 响应权限复核和 `no-store` 约束，不记录终端参数、输入输出或单独凭据。返回完整 v1 响应信封。
- `list()`、`change(job)` 仅供电脑本地查看，摘要额外带 `deviceId`。`change` 只用于提示状态变化。电脑明确确认对应申请编号后才可 `await approve(terminalId)`。可用 `deny(terminalId)` 拒绝未启动的申请，或 `await stop(terminalId)` 停止尚在启动或运行的终端。不要向手机暴露这些方法。
- 撤销配对时先让授权库拒绝后续请求，再 `await revoke(deviceId)`。电脑退出、转到无人值守模式、取消前台授权、更换工作区或停用功能时立即 `await close()`，恢复后新建实例。关闭操作可重复调用，不会复用旧附加状态。
- 终端仅在本机开启且配对拥有签发权限或有效临时许可时可申请。临时许可保存在电脑内存，绑定原设备与签发修订号，不改变配对范围。旧设备不会因打开开关自动获权。`host.info` 顶层的 `terminal` 仅在本设备具备有效权限且实例可用时为 `true`，缺失时手机隐藏操作。`terminal` 和 `install` 都不得传给 Agent 会话和启动器。

## 手机端协议

沿用 `POST /v1`。所有请求的 `agentId`、`sessionId`、`taskId` 为空串，`seq` 为 0，`id` 使用唯一请求标识。所有 `params` 必须带 `workspaceId`。下表只列其他字段。`terminal.open` 不支持。

| 方法 | 其他参数 | 结果 |
| --- | --- | --- |
| `terminal.list` | 无 | `{terminals:[摘要]}`，仅当前设备与授权项目 |
| `terminal.request` | `cols, rows` | 待批准的摘要。重复使用同一请求标识和相同尺寸返回原记录 |
| `terminal.attach` | `terminalId, expectedEpoch` | 对运行中或可补读的终端附加。传当前摘要的 `epoch`，成功后加一，旧页失效 |
| `terminal.read` | `terminalId, epoch, after`，可选 `waitMs` | 摘要再加 `next, more, lost, data` |
| `terminal.write` | `terminalId, epoch, inputSeq, data` | 摘要。`ack` 表示终端已接收输入，不表示命令执行结束 |
| `terminal.resize` | `terminalId, epoch, inputSeq, cols, rows` | 摘要。尺寸与输入共用同一递增序列 |
| `terminal.close` | `terminalId, epoch` | 待批时用 0 撤回。若电脑已完成批准，撤回会被拒绝。运行中或已退出时，须先附加并核对当前代次，再由用户明确结束。 |

摘要包含 `terminalId, state, code, cols, rows, epoch, ack, floor, latest, createdAt, updatedAt`。状态为 `pending`、`running`、`denied`、`expired`、`exited`、`closed` 或 `failed`。`code` 仅作固定错误提示，时间为 Unix 毫秒。尺寸范围为 10–500 列、3–250 行。

1. 申请后用列表查看批准状态。首次附加传 `expectedEpoch=0`，后续从当前有效摘要取值。仅当前已附加页面可读取、写入或改变窗口。每个终端只允许一个待返回的长轮询。
2. 读取从 `after=0` 或内存中的上次 `next` 开始。`after` 是帧序号，`floor` 是已丢弃的最后序号。`lost=true` 时缓冲区已溢出，应告知用户并重置屏幕解析状态。`more=true` 时继续补读。`waitMs` 为 0–20000 毫秒，单次读取至多 64 KiB。终端只处理 UTF-8 文本，传输为标准 Base64。把收到的内容视为不可信终端数据，不允许自动打开链接、写剪贴板、执行本地指令或保存屏幕。
3. 发送前按完整 UTF-8 字符切分，每次最多 8192 字节。窗口变化可合并后发送。串行使用 `inputSeq=ack+1`。同一附加期间的最近 64 个变更回执，可用相同请求标识、序号和完全相同的参数核对。断线或超时后先刷新摘要核对 `ack`，不得用新序号自动重发未确认输入。
4. 手机转到后台时取消轮询、停止输入。返回时复核主机、配对、授权工作区和原终端标识，重新附加再补读。过期页面遇到 `stale` 不应自动夺回终端。退出时显式关闭，断线时不得改发其他电脑、手机本地终端或 Agent。

## 资源与清理

- 待批准申请保留 2 分钟。批准后 60 秒内需要首次附加，已附加后 45 秒无交互即失效，5 分钟无活动自动停止。列表查询和后台输出不会续期。自然退出只保留最近四个终端至多 60 秒的尾帧。失效、撤权或明确关闭立即丢弃缓存。
- 每个设备最多一个待批准、两个活动终端，每分钟最多六次新申请。整台电脑最多四个活动或清理中的终端。每台设备每秒最多 256 次请求，每个终端每 10 秒最多附加 12 次，每秒最多 128 次读取和 96 次写入或改尺寸。超过限额会返回 `capacity`。
- 每个终端的内存环最多 1 MiB、2048 帧，每帧最大 16 KiB。输出端按约 2 MiB/s 做背压。输入每秒最多 64 KiB，单次终端累计最多 4 MiB、10 万次变更。大量输出时尽快补读，超出环容量会有明确截断提示。
- 每个获批终端只启动一个独立的 PTY 工作进程。打开超时为 10 秒，写入或调尺寸确认超时为 4 秒。关闭时先通知自己的原生终端退出，POSIX 超时尝试终止该终端，最后只回收本次专属工作进程，不遍历或终止其他用户程序。已经自行脱离终端的守护进程、外部程序产生的文件和系统审计记录不在清理保证内。
- 主机不持久化终端内容。启动环境使用最少系统变量，不转发服务凭据、用户命令参数或登录脚本。Bash 忽略用户启动文件，关闭默认历史。终端仍拥有普通用户本身的权限，手动执行的程序可以读取该用户有权访问的数据或自行写日志。

## 验证与许可

在 Host 源码目录运行 `node --test --test-concurrency=1 test/terminal.test.cjs test/terminal-wire.test.cjs test/terminal-install.test.cjs`。默认使用隔离临时目录与合成设备，不发起安装。原生验证需另外显式设置 `DOUYA_TEST_PTY=isolated` 和 `DOUYA_TEST_PTY_DIR`，后者必须指向一次性合成目录，其中已单独准备 `terminal-runtime/node_modules/node-pty`。不得使用日常 Host 私有目录、真实账号或真实手机。原生测试使用独立的临时主目录与工作区，仅核验合成标记、尺寸、输出计数及清理。

自动化验收使用 `.github/workflows/host-platform.yml` 的 Native PTY 任务，在一次性 GitHub 托管 Windows、Linux、macOS 环境中以普通用户执行。测试在私有目录内锁定官方包来源、版本和 SHA-512。Linux 使用与电脑菜单相同的系统 g++、本地头文件和锁定源文件，macOS 使用官方启动辅助文件，Windows 使用系统 ConPTY 和临时标准用户。两组均要求真实原生用例执行，验证模块本身和带固定证书的 HTTPS 配对、授权、读写、撤销链路。任务配置不等于这些平台已经实测通过。

本模块第一方代码采用 GPL-3.0-or-later。可选依赖为 [Microsoft node-pty](https://github.com/microsoft/node-pty) 的 [1.1.0 发行包](https://registry.npmjs.org/node-pty/1.1.0)，遵守上游 [MIT 许可](https://github.com/microsoft/node-pty/blob/main/LICENSE)。版权归 Christopher Jeffrey（2012–2015）、Daniel Imms（2016）和 Microsoft Corporation（2018 至今）所有。豆芽不附带其源码或原生二进制。单独安装时保留包内 LICENSE 和其他第三方声明。

node-pty 1.1.0 的完整性记录为

```text
sha512-20JqtutY6JPXTUnL0ij1uad7Qe1baT46lyolh2sSENDd4sTzKZ4nmAFkeAARDKwmlLjPx6XKRlwRUxwjOy+lUg==
```

Linux 编译时使用的 [node-addon-api](https://github.com/nodejs/node-addon-api) 7.1.1 采用 [MIT 许可](https://github.com/nodejs/node-addon-api/blob/main/LICENSE.md)，单独安装时保留原始 LICENSE.md。完整性记录为

```text
sha512-5m3bsyrjFWE1xf7nz7YXdN4udnVtXK6/Yfgn5qnahL6bCkf2yKt4k3nuTKAtT4r3IG8JNR2ncsIMdZuAzJjHQQ==
```

`terminal-runtime.cjs` 中的脚本和原生指纹来自该版本。按代码列出的顺序，对每个文件拼接相对路径的 UTF-8 字节、单个零字节和文件 SHA-256 原始摘要，再对拼接结果计算 SHA-256。macOS 和 Windows 复核官方预编译文件，Linux 本地构建需要另外信任电脑用户和工具链。升级版本时须重新核实许可证、指纹和平台行为。
