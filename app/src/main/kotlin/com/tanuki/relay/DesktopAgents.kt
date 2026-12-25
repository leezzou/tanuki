package com.tanuki.relay

import org.json.JSONObject

/** 仅采用桌面主机已有的两种原生适配器，名称完全来自本机。 */
internal enum class DesktopAgent(val id: String, val label: String) {
    CODEX("codex","Codex"), CLAUDE("claude","Claude Code")
}

internal enum class DesktopAgentState {
    NOT_INSTALLED, NEEDS_COMPONENT, NEEDS_CHECK, READY, BROKEN, STALE, UNKNOWN
}

/** DETECTED 只表示电脑报告已有认证配置，不保证账号在线、模型权限或可用余额。 */
internal enum class DesktopAgentAuth { DETECTED, MISSING, UNKNOWN }

internal data class DesktopAgentStatus(
    val agent: DesktopAgent,
    val state: DesktopAgentState,
    val auth: DesktopAgentAuth,
    val cliFound: Boolean,
    val version: String?,
    val versionMismatch: Boolean,
    val configuredChannel: Boolean,
    val installOffered: Boolean,
)

/**
 * 独立对接 DSH Go v1 只读协议。来源 https://github.com/ccch1mneyyy/dsh-Go
 * runtime/agent-host/lib/agents/{routes,hub}.js 和 docs/design/bridge-contract.md。
 * only 限定检测范围，服务端仍会发送 live 和其他适配器。只把白名单枚举、布尔值和版本传出。
 */
internal object DesktopAgents {
    const val MAX_SNAPSHOT_BYTES = 512 * 1024
    private val version = Regex("""[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,5}(?:-(?:alpha|beta|rc)\.[0-9]{1,4})?""")
    private const val ROOT = "/dsh-go/v1/agent-backends?lang=zh&wsl=0&only="
    fun path(full: Boolean, only: DesktopAgent? = null): String {
        val ids = only?.id ?: "codex%22%2C%22claude"
        return ROOT + "%5B%22" + ids + "%22%5D" + if (full) "&mode=full&refresh=1" else "&mode=fast"
    }

    /** 上游创建新会话可能为腾出位置而结束其他会话。只在最近快照无活动会话时发起。 */
    fun beforeOpen(reply: DesktopHttp.Reply, agent: DesktopAgent) {
        val (rows,idle) = decode(reply,true)
        pairRequire(idle,"电脑上已有会话，请先在电脑上结束后再新建")
        val status = rows.single { it.agent == agent }
        pairRequire(status.state == DesktopAgentState.READY,"电脑程序尚未就绪，请先在电脑上完成安装或更新")
        pairRequire(status.auth == DesktopAgentAuth.DETECTED,"请先在电脑上为所选程序配置账号或渠道")
    }

    /**
     * 协议没有按 key 查询客户端数的端点。只匹配本机保存的精确身份，
     * 不建立会话目录，也不把其他行传递给页面、日志或存储。
     */
    fun owner(reply: DesktopHttp.Reply, target: DesktopAgentIdentity, attached: Boolean, idle: Boolean) {
        val unavailable = "无法核实原电脑会话，请在电脑上确认"
        pairRequire(reply.code == 200,unavailable)
        try {
            val root = PairJson.parse(reply.body,MAX_SNAPSHOT_BYTES,24)
            require(root.number("v") == 1L)
            val live = root.getJSONArray("live")
            require(live.length() <= 256)
            val matches = (0 until live.length()).filter { live.getJSONObject(it).opt("key") == target.key }
            pairRequire(matches.size == 1,"原会话已不在线或身份不唯一，未重新启动")
            val row = live.getJSONObject(matches.single())
            DesktopAgentPolicy.same(target,row,idle)
            val expected = if (attached) 1 else 0
            val clients = row.opt("clients")
            pairRequire(clients == expected || clients == expected.toLong(),"电脑会话正在其他窗口使用，请先断开")
        } catch (error: PairProblem) {
            throw error
        } catch (_: Exception) {
            throw PairProblem(unavailable)
        }
    }

    fun read(reply: DesktopHttp.Reply, full: Boolean): List<DesktopAgentStatus> = decode(reply,full).first

    private fun decode(reply: DesktopHttp.Reply, full: Boolean): Pair<List<DesktopAgentStatus>,Boolean> {
        when (reply.code) {
            200 -> Unit
            401,403 -> throw PairProblem("电脑授权已失效，请重新连接")
            404 -> throw PairProblem("电脑上的 DSH Go 不支持 Agent 检测，请更新桌面版")
            else -> throw PairProblem("电脑未能完成 Agent 检测")
        }
        return try {
            val root = PairJson.parse(reply.body,MAX_SNAPSHOT_BYTES,24)
            require(root.number("v") == 1L)
            val rows = root.getJSONArray("backends")
            require(rows.length() <= 256)
            val result = mutableMapOf<DesktopAgent,DesktopAgentStatus>()
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val agent = DesktopAgent.entries.firstOrNull { it.id == row.opt("id") } ?: continue
                require(agent !in result && row.opt("kind") == "native")
                result[agent] = describe(agent,row,full)
            }
            DesktopAgent.entries.map { agent ->
                result[agent] ?: DesktopAgentStatus(agent,DesktopAgentState.UNKNOWN,
                    DesktopAgentAuth.UNKNOWN,false,null,false,false,false)
            } to (root.optJSONArray("live")?.length() == 0)
        } catch (_: Exception) {
            throw PairProblem("电脑返回的 Agent 信息不完整，请更新桌面版或重试")
        }
    }

    private fun describe(agent: DesktopAgent, row: JSONObject, full: Boolean): DesktopAgentStatus {
        val installed = row.opt("installed") as? Boolean
        val found = row.opt("cliFound") as? Boolean
        val status = row.opt("status")
        val validFlags = listOf("unknown","stale","cliFound").all { !row.has(it) || row.opt(it) is Boolean }
        val phase = when {
            !validFlags || row.opt("unknown") == true || installed == null -> DesktopAgentState.UNKNOWN
            row.opt("stale") == true -> DesktopAgentState.STALE
            installed && status == "ready" && found == true -> DesktopAgentState.READY
            installed -> DesktopAgentState.UNKNOWN
            status == "not-installed" && found == false -> DesktopAgentState.NOT_INSTALLED
            status == "needs-component" && agent == DesktopAgent.CLAUDE && found == true -> DesktopAgentState.NEEDS_COMPONENT
            status == "checking" -> DesktopAgentState.NEEDS_CHECK
            status == "broken" -> DesktopAgentState.BROKEN
            else -> DesktopAgentState.UNKNOWN
        }
        // oauth 是独立的账号线索，可能与实际启用的付费渠道不一致。不能以它替代适配器的 auth。
        val auth = if (full && phase == DesktopAgentState.READY) when (row.opt("auth")) {
            "ok" -> DesktopAgentAuth.DETECTED
            "missing" -> DesktopAgentAuth.MISSING
            else -> DesktopAgentAuth.UNKNOWN
        } else DesktopAgentAuth.UNKNOWN
        val kind = if (agent == DesktopAgent.CODEX) "npm-global" else "claude-sdk"
        val offered = installed == false && phase in setOf(
            DesktopAgentState.NOT_INSTALLED,DesktopAgentState.NEEDS_COMPONENT,DesktopAgentState.STALE,
            DesktopAgentState.BROKEN
        ) && row.optJSONObject("install")?.opt("kind") == kind
        return DesktopAgentStatus(
            agent,phase,auth,found == true,
            (row.opt("version") as? String)?.takeIf { version.matches(it) },
            row.optJSONObject("drift") != null,
            row.optJSONObject("activeChannel") != null || row.optJSONObject("apiKey") != null,
            offered
        )
    }
}
