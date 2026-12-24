package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 会话固定记录渠道、版本、模型和消费方。下次修改默认值不改变旧会话的路由。 */
internal data class ChannelBinding(
    val id: String, val revision: String, val model: String, val agent: AgentProgram, val account: Boolean, val plan: Boolean=false
) {
    fun config(): JSONObject = JSONObject().put("model",model).put("managed",true)
        .put("profileRevision","$revision|$model")

    fun requireAvailable(store: AccountProfiles): JSONObject {
        val row = store.get(id)
        check(row.getString("revision") == revision && ChannelAccess.allowed(row,agent.name,model))
        return row
    }

    // 仅把这一条请求需要的连接交给内置桥。子进程只收到回环地址和当轮临时令牌。
    suspend fun authorize(store: AccountProfiles): JSONObject = withContext(agentStorageIo) {
        val row = requireAvailable(store)
        val provider = row.getString("provider")
        if (plan) { check(row.isPlan()); PlanPort.grant(this@ChannelBinding,ChannelHost.address) }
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

    suspend fun ensureEngine(runtime: RuntimeManager): Boolean {
        if (plan) return runtime.state.value.remote.usingPhone
        if (!account) return true
        if (!runtime.state.value.remote.usingPhone) return false
        when (runtime.state.value.service) {
            ServiceState.STOPPING -> return false
            ServiceState.STARTING, ServiceState.RUNNING -> Unit
            else -> runtime.context.startForegroundService(runtime.startServiceIntent())
        }
        return ChannelHost.ready(40_000)
    }
}
