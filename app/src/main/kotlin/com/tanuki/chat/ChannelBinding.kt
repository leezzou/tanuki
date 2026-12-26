package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 会话固定记录渠道、版本、模型和消费方。下次修改默认值不改变旧会话的路由。 */
internal data class ChannelBinding(
    val id: String, val revision: String, val model: String, val agent: AgentProgram, val account: Boolean, val plan: Boolean=false,
    val direct: Boolean = false
) {
    val hosted: Boolean get() = plan || account && validDeepSeekId(id)

    fun config(): JSONObject {
        check(!direct)
        return JSONObject().put("model",model).put("managed",true)
            .put("profileRevision","$revision|$model")
    }

    // 状态只用于引导选模。真正向上游请求时仍按相同规则重新读账号。
    fun issue(row: JSONObject?): String = when {
        row == null || row.optString("revision") != revision ||
            row.has("id") && row.optString("id") != id -> "渠道已变更"
        !ChannelAccess.enabled(row) -> "渠道已暂停"
        !ChannelAccess.available(row) -> "渠道不可用"
        agent.name !in ChannelAccess.visible(row) -> "渠道未开放"
        !ChannelAccess.allowed(row, agent.name, model) -> "模型不可用"
        direct && (agent != AgentProgram.CUSTOM || row.has("models") || row.has("apiKey") ||
            row.optBoolean("account") || row.optBoolean("noAuth") || row.optString("baseUrl").isBlank() ||
            agent.name !in row.getJSONArray("agents").strings() ||
            ChannelAccess.selected(row,agent.name) != model) -> "渠道已变更"
        else -> ""
    }

    fun issue(store: AccountProfiles): String = try { issue(store.get(id)) }
        catch (_: Exception) { "渠道不可用" }

    fun requireAvailable(store: AccountProfiles): JSONObject {
        val row = store.get(id)
        check(issue(row).isEmpty())
        return row
    }

    // 仅把这一条请求需要的连接交给内置桥。子进程只收到回环地址和当轮临时令牌。
    suspend fun authorize(store: AccountProfiles): JSONObject = authorize(store, null)

    suspend fun authorize(
        store: AccountProfiles, firstUse: CliHistoryAccess?, task: (() -> Boolean)? = null,
    ): JSONObject = withContext(agentStorageIo) {
        check(!direct)
        val row = requireAvailable(store)
        // 换模后的首个实际请求与账号写入串行。确认后再撤回或重签，即使目标仍可选也不发原文。
        if (firstUse != null) check(CliHistoryAccess.read(this@ChannelBinding, row) == firstUse)
        val provider = row.getString("provider")
        if (hosted) { check(row.isHosted()); PlanPort.grant(this@ChannelBinding, ChannelHost.address, task) }
        else if (account) ChannelHost.grant(provider,model)
        else {
            val baseUrl = row.optString("baseUrl").ifEmpty { ModelChannel.defaults.getValue(provider) }
            val noAuth = row.optBoolean("noAuth")
            val key = if (noAuth) "" else row.getString("apiKey")
            check(noAuth || key.isNotBlank())
            JSONObject().put("provider",provider).put("baseUrl",checkedServiceUrl(baseUrl))
                .put("apiKey",key).put("noAuth",noAuth)
        }
    }

    suspend fun ensureEngine(runtime: RuntimeManager, permission: DshStartPermission? = null): Boolean {
        if (hosted) return runtime.state.value.remote.usingPhone
        if (!needsLocalDsh) return true
        if (!runtime.state.value.remote.usingPhone) return false
        // 先固定系统请求所携带的代次，手动停止后，迟到的旧授权无法启动新服务。
        val intent = runtime.startServiceIntent()
        val state = runtime.boundDshState()
        if (!state.usable) {
            if (!state.permits(this, permission)) return false
            runtime.context.startForegroundService(intent)
        }
        return ChannelHost.ready(40_000) && runtime.state.value.remote.usingPhone && runtime.boundDshState().usable
    }
}
