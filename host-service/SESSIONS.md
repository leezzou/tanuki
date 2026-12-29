# 电脑端会话接口

电脑端的 `sessions.cjs` 管理任务、审批、事件和重试回执。需要 Node.js 22.13 或更高版本，使用内置的 `node:sqlite`。本模块不监听端口、不自动连接模型，也不在启动时恢复执行。

## 接入

入口服务负责配对、TLS、设备认证、权限变更、工作区检查与 CLI 选择。每次调用前，从电脑端最新的有效授权中获取 `deviceId` 和 `grant`。手机请求不携带命令行、工作目录、环境变量、API Key 或原生会话号。

```js
const { createSessions } = require('./sessions.cjs')
const sessions = createSessions({ root, hostId, launch })
const response = await sessions.dispatch(deviceId, request, grant, signal)
```

- `root` 是此服务独占的**私有绝对目录**，应放在已授权项目目录之外。`hostId` 和 `deviceId` 使用 UUID。测试可选传入返回毫秒数的 `now`。
- `grant` 包含 `revision`、`workspaceId`、`cwd`、`agents` 和 `permissions`。前两者是非空字符串，`cwd` 是电脑已核准的绝对路径。`agents` 是允许的 Agent 标识数组。`permissions` 必须包含 `chat`，其他可识别项为 `files.read`、`files.write`、`terminal`、`install`。实际可用能力仍由适配器限制。
- `signal` 是可选的 `AbortSignal`。取消等待、断网或关闭手机页面不会停止已受理的任务。
- `await sessions.revoke(deviceId)` 撤销该设备，终止其活动会话，唤醒等待者，并持久拒绝其旧 ID。变更或撤销配对时，入口服务也要同步撤销旧授权。重新配对生成新的设备 ID。
- `sessions.stats()` 同步返回 `{sessions,active,waiting,adapters,waiters}`，包含所有设备的计数，供电脑本地诊断使用。`sessions` 包含归档会话。`active` 含等待审批和取消中的任务，`adapters` 是已登记的适配器数量。
- `await sessions.close()` 释放整个实例。没有收到终态的任务标为中断。单独关闭一段对话请用 `session.close`。

## 请求和回复

请求必填 `{v:1,hostId,agentId,sessionId,taskId,id,seq,method,params}`。不适用的目标字段填空字符串，`seq` 是非负安全整数。操作号 `id` 不能留空。标识长度最多 128 个字符，支持 ASCII 字母、数字和 `._-`。响应保留目标和操作号，以 `result` 取代 `method`、`params`。创建会话时，响应带电脑生成的 `sessionId`。

| 方法 | 目标 | 参数与结果 |
| --- | --- | --- |
| `sessions.list` | 空 | `{cursor?,waitMs?}` 返回 `{sessions:[摘要],cursor}`，列出当前设备在当前授权下可见的全部未归档会话 |
| `sessions.page` | 空 | `{archived,after?,limit?}` 返回 `{sessions:[含 archived 的摘要],more,next}`。每页默认 32 条，可选 1–64 条 |
| `session.archive` | Agent、会话 | `{expectedSeq}` 将已结束或已关闭会话移入归档，返回含 `archived:true` 的摘要 |
| `session.restore` | Agent、会话 | `{expectedSeq}` 恢复到常用列表，返回含 `archived:false` 的摘要 |
| `session.create` | Agent | `{workspaceId}` 返回新会话摘要。此时不启动进程、不发送消息 |
| `task.send` | Agent、会话、新任务 | `{text,expectedSeq?}` 返回受理摘要，非空 UTF-8 文本最多 64 KiB。每个会话同时只允许一项任务 |
| `task.cancel` | Agent、会话、活动任务 | `{}` 返回取消请求摘要。15 秒没有可信终态会标为中断 |
| `session.close` | Agent、会话 | `{}` 保留历史并永久关闭输入。活动中必须带精确任务号，空闲时任务号留空 |
| `session.events` | Agent、会话 | `{waitMs?,limit?}` 返回 `{events,more,latest}`。默认立即读取 128 条，可设置等待 0–20000 毫秒、数量 1–256 |
| `approval.respond` | Agent、会话、待批任务 | `{approvalId,decision}`，`decision` 只能为 `allow` 或 `deny`。同一申请只消费一次 |

摘要字段为 `{agentId,sessionId,workspaceId,model,title,state,taskId,seq,updatedAt,floor,closed,requiresNewSession,approval?}`。无法确认模型时 `model` 留空。`state` 可取 `idle`、`running`、`waiting`、`cancelling`、`completed`、`failed`、`interrupted`、`cancelled`。等待审批时 `approval` 为 `{type,approvalId,title,detail?}`，`type` 为 `approval` 或 `question`。

- `closed` 表示已永久关闭该会话。`requiresNewSession` 为真时保留历史，禁用输入并提示新建。没有可复用进程且缺少可信原生号、原生号冲突、未确认旧进程已释放时也会要求新建。
- `running`、`waiting`、`cancelling` 期间不能再发送一轮。可继续时，只在用户明确发送下一条消息后复用进程或原生会话。
- 写操作先持久化受理结果，再调用适配器。相同操作号重试返回原受理摘要。`task.send` 换操作号但保留相同设备、任务、目标和正文也不重投。网络中断时请保留原始操作号和任务号，切勿自动另发新任务。
- 受理回执记录当时的决定。最新状态以 `sessions.list` 及后续事件为准。进程在提交后崩溃时，可能无法确认 CLI 是否已执行。本服务不自动重放，不承诺外部 CLI 或供应商只执行或计费一次。

## 查看归档与恢复

电脑返回 `host.info.sessionArchive === true` 时可使用这三种新操作。请求的 `seq` 固定为 0，`taskId` 留空，翻页时 `agentId` 与 `sessionId` 也留空。老版本手机仍用 `sessions.list`，其返回值不增加 `archived` 字段。

1. 常用列表用 `sessions.list`。传上次得到的 `cursor` 和 `waitMs` 可等待变更，最长 20000 毫秒。归档和恢复会唤醒观察者。`cursor` 是整个列表的指纹，不能作为分页位置。
2. 分页读取用 `sessions.page`。`archived` 必须是布尔值，`true` 查归档，`false` 查常用。第一页省略 `after`。当 `more` 为真时，把 `next` 原样赋给下一页的 `after`。末页 `next` 是空串，此时停止。列表按 `updatedAt`、`sessionId` 依次倒序排列，每次请求重新检查授权。更新期间目录会变化，合并时按会话号去重。定位项已移动或不再可见时返回 `stale`，从第一页刷新。
3. 仅在用户明确操作后发送 `session.archive` 或 `session.restore`，`expectedSeq` 取用户已看到的当前会话事件号，允许 0。任务仍在运行、等待审批、取消或回收时返回 `busy`，序号过期返回 `stale`，不可自动重试变更。仍开放的空会话不能归档。如需放弃空会话，由用户先单独确认永久关闭。
4. 归档后仍可用 `session.events` 翻页阅读，不继续等待新事件。归档与恢复不产生事件，不更改原任务状态、事件号、审批回执、更新时间或永久关闭标记。已归档时禁止继续发送或关闭。恢复只改变列表归属，即使 `closed` 或 `requiresNewSession` 为真也可恢复历史，输入仍受原限制。
5. 有可信原生号时，先入库，再等待该会话的空闲进程回收后返回归档回执。其他会话可继续。收回期间独立提交的恢复申请仍会收到 busy，收到归档回执后可以立即恢复。回收失败或未确认回收就异常退出时，历史可读但不能重新附着。没有原生号时保留唯一的空闲进程，继续占用一个适配器名额。服务退出后若无法续聊，显示需要新建会话。恢复不会自动启动 Agent、审批或发送消息。

## 事件和断线恢复

每条事件包含 `{v:1,hostId,agentId,sessionId,taskId,id,seq,type,at,data}`。事件号独立生成，`seq` 在单个会话内严格递增。`at` 和 `updatedAt` 为毫秒时间戳。

客户端以最后一条**已保存**事件的 `seq` 发起下一次读取，首次为 0。每页含完整事件，最多约 512 KiB。`more` 为真时继续翻页。响应顶层 `seq` 和 `latest` 都是电脑端最新位置，不能据此跳过尚未接收的事件。历史已裁剪或位置超前时会返回 `stale`，应提示历史有缺口并刷新会话清单，不能因此重发用户输入。

`launch({agentId,sessionId,cwd,workspaceId,permissions,resumeId,emit})` 返回支持 `send({taskId,text})`、`cancel(taskId)`、`close()` 的适配器。需要审批时还须提供 `answer({taskId,approvalId,decision})`。`send` 返回只表示已投递。适配器按顺序调用 `await emit({taskId,type,data})`，每条绑定发起该工作的任务号。迟到、错代或格式不符的事件不生效。

Gemini CLI 还收到会话引擎从当前配对授权中取得的 `deviceId`，手机协议不增加参数。电脑端按配对、工作区、服务会话、原生会话、模型及计费来源核验历史。仅在官方 CLI 成功退出且模型返回完整文字后确认本轮。取消后续接上一次已确认的轮次。首轮被取消且没有可恢复记录时，需要新建对话。拒绝工具、重定向或截断的输出，不转向其他模型或账号。

| 事件 | 数据约束 |
| --- | --- |
| `user`、`approval.result` | 引擎写入 `{text}` 或 `{approvalId,decision}`，不接受适配器伪造 |
| `native.model` | `{name}` 只反映当前进程报告的模型名，不发布为前台事件。同一进程可沿用已报告的标识，释放进程或重启后留空。最多 128 个 ASCII 字母、数字和 `._:/+-`，首位为字母或数字，拒绝网址 |
| `native.session` | `{id}` 来自官方 CLI，首位为字母或数字。仅供原设备、授权和项目的后续恢复，不发布为前台事件 |
| `delta` | `{text}` 每次最多 64 KiB，适配器负责按完整字符分片 |
| `tool`、`tool.result` | `{name,status}`，名称最多 128 字节，开始为 `started`，结束为 `completed`、`failed` 或 `declined` |
| `progress` | `{label}` 最多 256 字节 |
| `file` | `{path,action}`，只接受最多 1024 字节的工作区相对路径与 `add`、`update`、`delete` |
| `approval`、`question` | `{approvalId,title,detail?}`，标题最多 256 字节，说明最多 2048 字节。一次一项，适配器负责串行提交 |
| `complete`、`cancelled`、`error` | 完成和取消传 `{}`，失败传 `{code}`。错误使用固定代码，未知错误归为 `internal` |

只有来自当前原生适配器的结构化请求能创建审批。审批结果表示用户作出的决定，工具是否执行成功仍需看后续事件。适配器应在来源处去掉敏感文本、工具参数和原始协议，不得把这些内容拼进可见标签。

## 数据与容量

会话写入 `sessions.sqlite` 及 SQLite 的临时配套文件。POSIX 系统的私有目录按 `0700` 创建，数据库按 `0600` 创建。Windows 由入口服务和系统账户权限保护目录。消息与事件保存在本机，未另作数据库加密，切勿上传数据库或把数据库目录加入公开项目。

同一目录只允许一个服务实例。第二个实例得到 `busy`，主机标识不同得到 `forbidden`。无法核对数据时返回 `unavailable`，不重置现有历史。第一次用新版打开版本 1 的会话库时，在独占事务内验证电脑身份并升级到版本 2，所有旧会话默认未归档。旧版电脑服务无法打开新版库，请勿删库或自行回退版本号。关闭适配器等待上限为 5 秒，超时只说明未确认退出，不能推断底层进程已终止。

| 范围 | 限制 |
| --- | --- |
| 单会话历史 | 保留最近至多 4096 条、2 MiB 的序列化事件，先到的限制生效 |
| 等待读取 | 每会话 12 个，全局 128 个 |
| 进程 | 全局最多 16 个适配器，启动及回收期间占用名额 |
| 常用会话 | 每台设备的每个授权范围最多 128 条未归档会话，含已关闭的历史。归档不占此名额 |
| 目录响应 | 常用列表和单页序列化内容均不超过约 512 KiB。常用列表不截断 |
| 操作回执 | 全库最多 32768 条，末尾 256 条留给取消和关闭，其中最后 128 条只留给活动任务 |

达到容量时返回 `capacity`，不删旧回执或自动归档。常用列表已满时无法新建和恢复，用户可在当前授权范围内手动归档已结束的会话。归档保留磁盘上的历史，也会写入一条操作回执，不能用来解除全库回执上限。调用错误仅按 `error.code` 处理，可能值包括 `invalid_request`、`forbidden`、`not_found`、`conflict`、`capacity`、`unavailable`、`stale`、`cancelled`、`unsupported`、`busy`、`internal`。入口不要透传内部错误或堆栈。

## 隔离复测

在 `host-service` 目录执行下列命令。测试用临时目录、合成设备与内存适配器，另起独立 Node 进程模拟异常退出和独占竞争。无需真实登录、模型或网络。

```sh
node --check sessions.cjs
node --check session-store.cjs
node --test --test-concurrency=1 test/sessions.test.cjs test/session-history.test.cjs
```
