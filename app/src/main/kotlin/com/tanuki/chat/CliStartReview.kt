package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.ServiceState
import java.util.UUID

/** 启动授权只随用户确认的本次连接传递，不进入归档、换模队列或重连流程。 */
internal data class DshStartPermission(val program: AgentProgram, val choice: AgentModelChoice, val generation: Long)

internal val ChannelBinding.needsLocalDsh get() = account && !hosted
internal const val DSH_SIGN_IN_NEEDED = "这个账号需要本机 DSH。请在「选择 Agent」确认启动，或在「登录 / API Key」独立登录"

internal data class BoundDshState(
    val service: ServiceState, val mode: RecoveryMode, val installed: Boolean, val generation: Long
) {
    val usable get() = installed && mode != RecoveryMode.SAFE &&
        (service == ServiceState.RUNNING || service == ServiceState.STARTING)
    val canStart get() = installed && mode == RecoveryMode.NORMAL &&
        service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)

    fun permits(channel: ChannelBinding, request: DshStartPermission?) =
        canStart && channel.needsLocalDsh && channel.id == "account-${ChannelAccess.DEEPSEEK}" &&
            request?.generation == generation && request.program == channel.agent &&
            request.choice == AgentModelChoice(channel.id, channel.revision, channel.model)
}

internal fun RuntimeManager.boundDshState(): BoundDshState {
    val snapshot = state.value
    return BoundDshState(snapshot.service, snapshot.recovery.mode, components.state.value.dshInstalled, startRequestGeneration())
}

internal data class NewCliRoute(
    val session: String, val scope: String, val turn: String, val program: AgentProgram,
    val previous: AgentModelChoice?, val target: AgentModelChoice?, val label: String, val startGeneration: Long?
)

internal class CliStartRequired(val prompt: Frame) : IllegalStateException()
internal class CliServiceUnavailable : IllegalStateException()

/** 每个主机只保留最近一次提示。通过确认后仍按本次读取的账号版本创建对话。 */
internal class CliStartReview {
    private var pending: Pair<String, NewCliRoute>? = null

    fun invalidate() { pending = null }

    fun authorize(route: NewCliRoute, answer: String?): DshStartPermission? {
        val offered = pending
        invalidate()
        if (answer != null) {
            if (offered == null || answer != offered.first || route != offered.second) throw CliSelectionChanged()
            return route.startGeneration?.let { DshStartPermission(route.program, checkNotNull(route.target), it) }
        }
        val pick = route.target ?: return null
        if (route.previous == pick && route.startGeneration == null) return null
        val review = UUID.randomUUID().toString()
        pending = review to route
        throw CliStartRequired(mapOf("review" to review, "label" to route.label, "model" to pick.model,
            "startDsh" to (route.startGeneration != null)))
    }
}
