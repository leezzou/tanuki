package com.tanuki.relay

import org.json.JSONObject

/** 只供 UI 显示，原始任务标识、操作参数和授权信息均不暴露。票据按对象身份且仅能提交一次。 */
internal class DesktopAgentPrompt internal constructor(
    val tool: String, val detail: String?, val canAllow: Boolean
)

internal class DesktopAgentIdentity(
    val agent: DesktopAgent, val key: String, val instance: String, val cwd: String,
)

/** 仅对接 DSH Go 原生 agent-host 的新建和已知在运行实例的绑定。所有授权判定由宿主的实际应答驱动。 */
internal object DesktopAgentPolicy {
    val uuid = Regex("""[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}""")
    private val toolCall = Regex("""toolu_[a-zA-Z0-9_-]{8,160}""")
    private val model = Regex("""[a-zA-Z0-9][a-zA-Z0-9._+@:/-]{0,127}""")
    private val windows = Regex("""[A-Za-z]:\\[^/]*""")
    private val startup = setOf("session.ready","mode.changed","model.changed","tasks.snapshot",
        "effort.changed","context.usage","notice","session.status")
    private val requestFields = setOf("toolName","input","requestId","callId","options","feedback","command")
    private val file = Regex("""[a-zA-Z0-9_\-\u4e00-\u9fff][a-zA-Z0-9_.\-\u4e00-\u9fff]{0,180}""")

    fun validPath(path: String): Boolean {
        if (path.length !in 2..1024 || path != path.trim() ||
            path.any { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() ||
                it == '\u2028' || it == '\u2029' }) return false
        val components = when {
            path.startsWith('/') && '\\' !in path -> path.substring(1).split('/')
            windows.matches(path) -> path.substring(3).split('\\')
            else -> return false
        }
        return components.all { it.isNotBlank() && it == it.trim() && !it.endsWith('.') && ':' !in it }
            && String(path.toByteArray(),Charsets.UTF_8) == path
    }

    fun directory(path: String) = pairRequire(path == "~" || validPath(path),
        "请输入电脑上的完整项目目录，使用主目录时请输入 ~")

    fun input(text: String) {
        pairRequire(text.length in 1..65536 && text.isNotBlank() && text.toByteArray().size <= 65536 &&
            String(text.toByteArray(),Charsets.UTF_8) == text &&
            text.none { Character.isISOControl(it) && it !in "\t\r\n" },"请输入 64 KiB 以内的普通文本")
        // 两个官方客户端均可把前导斜杠解释为设置、登录或执行本地命令。
        val first = text.firstOrNull { !it.isWhitespace() && Character.getType(it) != Character.FORMAT.toInt() }
        pairRequire(first != null && first != '/' && first != '!',"电脑会话仅支持普通提问，请勿输入快捷命令")
    }

    fun tasks(event: JSONObject): Int {
        val names = listOf("taskIds","tasks").filter(event::has)
        pairRequire(names.isNotEmpty(),"电脑任务状态无法确认")
        return names.sumOf { event.getJSONArray(it).length() }
    }

    fun identity(agent: DesktopAgent, cwd: String, snapshot: JSONObject): DesktopAgentIdentity {
        val id = snapshot.text("sessionId")
        val key = snapshot.text("key")
        val instance = snapshot.text("instanceId")
        val folder = snapshot.text("cwd")
        pairRequire(uuid.matches(id) && uuid.matches(instance) && key == "${agent.id}/$id" &&
            snapshot.opt("backendId") == agent.id && validPath(folder) && (cwd == "~" || folder == cwd) &&
            snapshot.opt("status") == "idle" && snapshot.isNull("title") && snapshot.has("activeTurn") && snapshot.isNull("activeTurn") &&
            snapshot.optJSONArray("submissions")?.length() == 0,"电脑会话或项目与本次选择不符，已断开")
        val events = snapshot.getJSONArray("events")
        pairRequire(events.length() <= 64)
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            if (event.opt("type") == "session.ready") {
                pairRequire(event.opt("sessionId") == id && event.opt("cwd") == folder,"电脑返回的会话身份已变化")
            }
            pairRequire(event.text("type") in startup &&
                (event.opt("type") != "session.status" || event.opt("status") == "idle") &&
                (event.opt("type") != "tasks.snapshot" || tasks(event) == 0),
                "电脑返回了已有任务，请在电脑上检查")
        }
        return DesktopAgentIdentity(agent,key,instance,folder)
    }

    fun allowedMode(agent: DesktopAgent, mode: String?) = when (agent) {
        DesktopAgent.CODEX -> mode == "read-only"
        DesktopAgent.CLAUDE -> mode == "default" || mode == "plan"
    }

    fun mode(agent: DesktopAgent, caps: JSONObject): String {
        val mode = caps.optJSONObject("modes")?.opt("current") as? String
        pairRequire(allowedMode(agent,mode) && caps.opt("permissions") == true &&
            (!caps.has("syntheticBypass") || caps.opt("syntheticBypass") == false),
            if (agent == DesktopAgent.CODEX) "请在电脑上将 Codex 设为只读模式后重试"
            else "请在电脑上将 Claude Code 设为默认或计划模式后重试")
        return checkNotNull(mode)
    }

    fun modelId(value: String) = model.matches(value)

    fun model(caps: JSONObject): String? {
        if (caps.isNull("models")) return null
        return modelValue(caps.objectAt("models").opt("current"))
    }

    fun modelValue(value: Any?): String? {
        if (value == null || value === JSONObject.NULL || value == "") return null
        pairRequire(value is String && modelId(value),"电脑模型标识无法核实")
        return value as String
    }

    private val claudeName = Regex("""claude-(?:[1-9][0-9]?(?:[.-]\d{1,2})?-)?(haiku|sonnet|opus)(?:[.-]\d{1,8})+""")

    /** SDK 的首个 system/init 可能把默认选择解析为正式型号。禁止借此改变已选系列或跨供应商。 */
    fun resolves(agent: DesktopAgent, previous: String?, actual: String?): Boolean {
        if (agent != DesktopAgent.CLAUDE || actual == null) return false
        val family = claudeName.matchEntire(actual)?.groupValues?.get(1) ?: return false
        return previous == null || previous == "default" || previous == "unknown" || previous == family
    }

    /** 只认本机原配对下创建并记录的 key 和这一次运行实例。已结束并重新打开的同名会话也不可用。 */
    fun same(owner: DesktopAgentIdentity, row: JSONObject, idle: Boolean) {
        pairRequire(row.opt("key") == owner.key && row.opt("sessionId") == owner.key.substringAfter('/') &&
            row.opt("instanceId") == owner.instance && row.opt("backendId") == owner.agent.id &&
            row.opt("cwd") == owner.cwd && row.has("activeTurn") &&
            row.opt("status") in setOf("idle","running","requires-action") &&
            (!row.has("syntheticBypass") || row.opt("syntheticBypass") == false),
            "电脑会话、目录或权限已变化，不能继续操作")
        if (idle) pairRequire(row.opt("status") == "idle" && row.isNull("activeTurn"),
            "电脑上仍有任务或申请，请先在电脑上处理")
    }

    fun accepted(result: JSONObject) = result.opt("accepted") == true &&
        (!result.has("dropped") || result.opt("dropped") == false)

    // 主机记录的明确丢弃不会产生用户消息或回合。未知投递、仅返回拒绝但未确认丢弃都不能继续。
    fun dropped(row: JSONObject): Boolean {
        val result = row.optJSONObject("result") ?: return false
        return row.opt("state") == "refused" && result.opt("accepted") == false &&
            result.opt("dropped") == true && !row.has("error")
    }

    class Deliveries(val accepted: List<String>, val dropped: Set<String>)

    /** 主机保留该实例全部投递回执。只允许本机提前登记、按原顺序出现的消息，缺失项永不补发。 */
    fun receipts(owner: DesktopAgentBookmark, view: JSONObject, idle: Boolean): Deliveries {
        same(owner.identity,view,idle)
        val rows = view.getJSONArray("submissions")
        val error = "电脑上有其他输入或未确认的投递，请在电脑上检查"
        pairRequire(rows.length() <= owner.submissions.size,error)
        var pos = -1
        val confirmed = mutableListOf<String>()
        val discarded = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val receipt = rows.getJSONObject(index)
            val id = receipt.text("clientMessageId")
            val next = owner.submissions.indexOf(id)
            val state = receipt.opt("state")
            pairRequire(next > pos && receipt.opt("type") == "input.delivery" &&
                receipt.opt("placement") == "turn" && !receipt.has("error"),error)
            when {
                state == "accepted" && receipt.optJSONObject("result")?.let(::accepted) == true -> confirmed += id
                dropped(receipt) -> discarded += id
                !idle && index == rows.length()-1 && state == "received" && !receipt.has("result") -> Unit
                else -> throw PairProblem(error)
            }
            pos = next
        }
        return Deliveries(confirmed,discarded)
    }

    /**
     * Codex 的命令是解包后的展示摘要，文件申请也没有完整补丁，不能据此给权限。
     * Claude 仅允许原生单文件 Read，无额外参数且要求显示完整路径。电脑上的路径解析及
     * 实际访问控制仍归电脑管理，手机不将字符串前缀判定宣传为目录隔离。
     */
    fun prompt(agent: DesktopAgent, cwd: String, req: JSONObject, question: Boolean): DesktopAgentPrompt {
        if (question) return DesktopAgentPrompt("请在电脑上回答",null,false)
        val tool = when (req.opt("toolName")) {
            "Read" -> "读取电脑文件"
            "shell","Bash" -> "运行电脑命令"
            "apply_patch","Edit","Write" -> "修改电脑文件"
            else -> "电脑权限申请"
        }
        val reject = DesktopAgentPrompt(tool,null,false)
        val call = req.opt("callId") as? String ?: return reject
        if (agent != DesktopAgent.CLAUDE || req.opt("toolName") != "Read" ||
            !uuid.matches(req.opt("requestId") as? String ?: "") ||
            (!uuid.matches(call) && !toolCall.matches(call)) ||
            req.keys().asSequence().any { it !in requestFields }) return reject
        val input = req.optJSONObject("input") ?: return reject
        val path = input.opt("file_path") as? String ?: return reject
        val options = req.optJSONArray("options") ?: return reject
        if (input.length() != 1 || options.length() !in 2..3 || !validPath(path) ||
            !path.startsWith("$cwd/") || path.substring(cwd.length+1).split('/').any { !file.matches(it) })
            return reject
        val kinds = (0 until options.length()).map { options.optJSONObject(it)?.opt("kind") }
        if (kinds.count { it == "allow-once" } != 1 || kinds.count { it == "reject" } != 1) return reject
        if (req.has("command") && req.opt("command") != path && req.opt("command") != path.removePrefix("$cwd/"))
            return reject
        return DesktopAgentPrompt(tool,path,true)
    }
}
