# 电脑端的助手安装与更新

电脑服务只维护自己的副本。已有 CLI、系统 PATH、用户的 npm 配置、登录和项目文件均不改动。新版本提交后供新适配器使用，运行中的会话继续使用原程序。没有自动更新，也不自动安装登录工具或更改计费渠道。

## 使用流程

- 电脑还没有可用助手时，可在电脑上选一个助手，确认安装服务私有副本。这个流程不需要先配对手机。
- 已配对手机只能向电脑提交申请。电脑需要事先开放 `install` 权限，且所选助手在该设备的授权清单中。电脑端展示设备、助手、操作类型和原私有版本，逐项询问是否使用 npm 官方仓库的最新稳定版。未回答时不执行。
- 如果电脑已有系统安装，首次使用此功能仍应选择「安装私有副本」。批准会让本机服务后续新会话优先使用此副本。「更新」只适用于已安装的私有副本。安装和更新不扩大聊天、插件、文件或模型权限。
- 在手机或电脑取消、撤销设备、停止服务时，尚未提交的安装停止。普通断网不代表取消。可用原申请编号查看结果，重复提交相同操作号不会再次执行。等待电脑确认的申请五分钟后失效。

| 助手 | 固定 npm 包 | 入口 |
|---|---|---|
| Codex | `@openai/codex` | 官方 JS 启动器及对应系统的原生包 |
| Claude Code | `@anthropic-ai/claude-code` | 对应系统的原生包，也兼容官方旧版 JS 入口 |
| Pi | `@earendil-works/pi-coding-agent` | `dist/bundle/cli.js` 或 `dist/cli.js` |

服务要求 Node.js 22.13 或更新版本，安装还需要随本机 Node 提供的 npm。当前 Pi 版本要求 Node.js 22.19 或更高。支持检测 macOS、Windows 和 Linux 上的 x64、ARM64 平台。具体可用性取决于官方是否提供相应系统的包，以及本机能否通过版本检测。发现版本不匹配或平台缺包时停止，不运行安装脚本补救。

## 接线

`maintenance.cjs` 导出 `createMaintenance` 和 `managedBin`。服务端先按既有流程核准普通用户、私有目录、设备及工作区。`root` 是服务专用绝对目录。请勿将项目目录或用户主目录作为 `root`。

```js
const {createMaintenance,managedBin} = require('./maintenance.cjs');
const maintenance = createMaintenance({
  root, hostId,
  authorized(deviceId, revision, agentId) {
    // 用电脑上的当前授权记录同步复核配对、版本、工作区、助手和安装权限。
    return stillGranted(deviceId, revision, agentId);
  },
  change(job) {
    // 仅刷新电脑界面。禁止在进度回调中自动批准。
    showProgress(job);
  },
});
```

`authorized` 必须同步返回 `true`，缺失、抛错或返回其他值一律拒绝远端申请。收到申请、查询、取消、批准、安装阶段切换和提交前都需合法授权。`change` 收到本地视图快照，阶段变更及执行期间每五秒推送一次。`elapsedMs` 在启动后按本次安装的实际耗时计算。下载总量无法可靠获取时显示阶段、耗时和不定进度。`now` 可注入毫秒时钟，默认 `Date.now`。

只在电脑上操作时可用 `createMaintenance({root, hostId:'', change})`，禁用远端入口。主程序应在 `finally` 中等待 `maintenance.close()`。下例中的 `confirmOnComputer` 必须由电脑操作者主动选择并默认拒绝，不能用手机消息或模型回答代替。

```js
const pending = maintenance.requestLocal('CODEX','install');
// 远端申请直接从 maintenance.list() 中选取原记录，不能重新发起为本地申请。
if (await confirmOnComputer(pending)) {
  maintenance.approve(pending.jobId);
  const final = await maintenance.wait(pending.jobId);
  showResult(final);
} else {
  maintenance.deny(pending.jobId);
}
```

| 电脑内部方法 | 约定 |
|---|---|
| `requestLocal(agentId, action)` | 创建本地待确认记录，`deviceId` 为空串 |
| `list()` | 当前服务进程最近的申请和结果，最多 128 条 |
| `approve(jobId)` | 仅接受有效且仍在等待的原记录，立即返回安装中状态。另一项执行中时抛出 `busy`，不排队执行 |
| `deny(jobId)` | 拒绝待确认的记录 |
| `cancel(jobId)` | 取消未提交操作，已提交的结果保持不变 |
| `await wait(jobId)` | 已批准时等待安装和清理结束，返回最终视图。尚未作决定时抛出 `busy` |
| `await revoke(deviceId)` | 设备撤权后立即调用，取消该设备尚未完成的操作并等待清理 |
| `await close()` | 拒绝新操作，取消未提交任务并等待清理 |

在 `discover` 和 `launch` 创建每个适配器时各调用一次 `managedBin(root, agentId)`。返回 `{file,args,version}` 供本机启动，绝不把文件名或参数传送到手机。仅返回 `null` 时使用原有系统程序发现逻辑。私有指针、入口或平台包损坏会抛出 `unavailable`，不得静默改用另一安装。授权检查和是否允许加载电脑已有插件仍由原适配器和服务策略决定。


## 手机协议

服务先校验 v1 信封和配对，再调用 `await maintenance.dispatch(deviceId, request, grant, signal)`，结果为标准响应信封。`grant` 由电脑服务提供，需含 `revision`、`workspaceId`、`permissions` 和 `agents`。三个方法都指定 `agentId`，`sessionId` 和 `taskId` 为空串，`seq` 为 0。`id` 是设备内唯一操作号。

| 方法 | 允许的全部参数 |
|---|---|
| `agents.request` | `{action:'install'}` 或 `{action:'update'}` |
| `agents.status` | `{jobId}` |
| `agents.cancel` | `{jobId}` |

`result` 只含 `jobId, agentId, action, state, version, previousVersion, createdAt, updatedAt, elapsedMs, code`。本机视图另含 `deviceId`。同一申请只能由原设备、配对版本、工作区和目标助手查询或取消。时间值以毫秒计。`version` 仅完成后有值，`previousVersion` 只代表原私有副本的版本。两者相等表示已是最新版本，保留原目录。

| 状态 | 建议显示 |
|---|---|
| `pending` | 请在电脑上确认 |
| `installing` | 正在获取并安装官方包 |
| `verifying` | 正在检查版本 |
| `activating` | 正在切换版本 |
| `ready` | 已就绪 |
| `denied`、`cancelled`、`expired` | 电脑已拒绝、已取消、申请过期 |
| `failed` | 按 `code` 展示原因和重试入口 |

`code` 通常为空。`forbidden` 表示授权失效，`cancelled` 表示取消。`busy` 表示另一安装占用，`stale` 表示批准时的版本已改变，需重新确认。`npm_missing`、`node_version` 和 `unsupported` 分别指未找到配套 npm、Node 版本过低和系统不支持。`registry` 与 `install_failed` 分别指清单获取失败和 npm 安装失败。`invalid_package`、`invalid_version` 和 `downgrade` 表示包校验未通过、版本无法确认或版本低于已安装的版本。`storage`、`no_space` 和 `timeout` 分别对应本地存储错误、空间不足和超时。不得将子进程输出、异常栈或安装路径作为界面错误。

## 安装边界

- 服务在专用目录 `managed-cli` 内以普通用户运行，每次使用新的项目、主目录、空白 npm 用户与全局配置文件、缓存和临时目录。不继承用户的 API Key、npm 登录、代理配置、Node 注入选项和项目环境。禁止全局安装、npm 生命周期脚本和 shell 启动器。
- 使用 `https://registry.npmjs.org/` 解析最新发行标签。逐项检查临时锁文件中的官方来源和 SHA-512 完整性字段，再由 `npm ci` 根据锁文件校验并解包。只接受三段数字的稳定版本。检查包名、版本及指定入口，并在隔离环境内运行 `--version`。安装超时默认十分钟，其中版本检测最多二十秒。
- 电脑端安装写入有跨进程互斥。新版本验证通过后先把项目移入新目录，再原子替换 `active.json`。正常失败和取消不改先前版本。旧版本不在会话仍可能使用时删除。服务重启不重放申请，已提交版本保留。进程强制退出或磁盘故障可能留下未引用的临时目录，不会把它们当成有效安装。
- 该设计保护原有配置并约束安装来源。执行官方程序仍具有当前电脑用户的权限，不能当作恶意代码沙箱。安装后登录与使用已有配置需遵守电脑上的独立授权。绝不把账号材料交给手机。

## 回归

在项目根目录执行 `node --test --test-concurrency=1 host-service/test/maintenance.test.cjs`。测试使用临时目录、合成包、模拟授权及进程回执，不下载软件，不访问登录状态。真实官方包安装、操作系统兼容性与端到端交互需另行验收。
