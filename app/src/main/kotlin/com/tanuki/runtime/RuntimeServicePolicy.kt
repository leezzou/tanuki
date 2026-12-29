package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** 设备检测、维护和设置共享同一个选择结果。暂时不可用的偏好保留至重新授权或重新检测。 */
internal data class RuntimePicker(
    val options: List<BackendProbe>,
    val requested: String?,
    val decision: BackendDecision,
    val inUse: Boolean = false,
) {
    val manualActive get() = requested != null && requested == decision.active
    val fallback get() = requested != null && requested != decision.active
}

internal fun runtimePicker(
    options: List<BackendProbe>, preferred: String?, manual: Boolean, rootAllowed: Boolean,
    activeWork: RuntimeWriter? = null,
): RuntimePicker {
    val decision = decideBackend(options, preferred, rootAllowed)
    val normal = RuntimePicker(options, preferred.takeIf { manual }, decision)
    // 只能跟随自动模式正在使用的免 Root 环境。不得继承别的进程的特权或覆盖手动选择。
    if (manual || activeWork == null || activeWork.supervisor.privileged || activeWork.compatibilityLoader != null)
        return normal
    val pin = options.singleOrNull { it.id == activeWork.id }
    if (pin?.privileged == true) return normal
    val available = pin?.takeIf { it.available }
    return normal.copy(inUse = true, decision = decision.copy(
        active = available?.id, activeVerified = available?.elapsedMillis != null,
    ))
}

/** 停机确认同时锁定实际工作批次和排空后的选择。排空不能被当成一次新的用户选择。 */
internal data class RuntimeStopSelection(val active: String, val idle: String, val choice: LaunchChoice) {
    fun drained(current: RuntimeStopSelection?) = current == copy(active = idle)
}

internal fun LaunchChoice.stopSelection(
    options: List<BackendProbe>, rootAllowed: Boolean, work: RuntimeWriter?, compatibleId: String,
): RuntimeStopSelection? {
    val selected = picker(options, rootAllowed, work)
    val idle = picker(options, rootAllowed, null)
    if (selected.fallback || idle.fallback) return null
    val active = options.singleOrNull { it.id == selected.decision.active && it.available } ?: return null
    val next = options.singleOrNull { it.id == idle.decision.active && it.available } ?: return null
    if (work != null && (work.id != active.id || work.compatibilityLoader != null ||
            work.supervisor.privileged != active.privileged)) return null
    // 只有免 Root 自动回退到兼容装载器，才允许最后一份租约归还后恢复原方式。
    if (active.id != next.id && (!selected.inUse || active.id != compatibleId || active.privileged || next.privileged))
        return null
    return RuntimeStopSelection(active.id, next.id, this)
}

/** 仅缺 npm 的已有客户端仍可单独启停。阻断状态包含 DSH 占用、后台重试和组件恢复。 */
internal fun BackendMaintenance.clientOnly(state: Snapshot, inventory: ComponentInventory, blocked: Boolean): Boolean =
    !blocked && !state.operationActive && clientInstalled && npmMissing &&
        inventory.clientInstalled && inventory.npmMissing &&
        (state.environment == EnvironmentState.REPAIR || state.environment == EnvironmentState.READY) &&
        state.permitsLocalClient(inventory, dshClaimed = blocked) && canRunNode()

/** 显式恢复自动选择时使用本轮实测，授权中途失效也不能复用已完成的特权成绩。 */
internal fun automaticBackend(options: List<BackendProbe>, ready: Boolean, rootAllowed: Boolean): String? =
    recommendBackend(options.filter { !ready || it.elapsedMillis != null }, rootAllowed)

internal enum class BootStatus(val label: String) {
    PASSED("检查通过"), FAILED("检查未通过"), TIMED_OUT("检查超时"),
    BUSY("环境正在使用，已跳过"), NOT_READY("等待安装基础环境"), UNAVAILABLE("暂无可用的免 Root 方式"),
    SCHEDULE_FAILED("系统未能安排任务"), INTERRUPTED("任务已中断"),
    ACTIVATED("已启动，按需运行"), CHANGED("启动方式已变化，请重新选择"),
    RECOVERING("等待组件或数据恢复"), NO_BOOT_ID("无法核对本次开机，已跳过")
}
internal data class BootResult(val status: BootStatus, val backend: String? = null)

internal fun mayRunBootCheck(enabled: Boolean, stopped: Boolean, expected: Long, current: Long) =
    enabled && !stopped && expected >= 0 && expected == current

/** 开机只做免 Root 检查，即使上一次手动选择了特权后端也不申请授权或改写用户偏好。 */
internal fun bootBackend(options: List<BackendProbe>, requested: String?): String? =
    decideBackend(options, requested, rootAllowed = false).active

internal suspend fun performBootCheck(
    allowed: () -> Boolean,
    initialized: suspend () -> Boolean,
    inspect: suspend () -> BootResult,
    deadlineMs: Long = 18_000L,
): BootResult? {
    if (!allowed()) return null
    val result = try {
        withTimeoutOrNull(deadlineMs) {
            when {
                !initialized() -> BootResult(BootStatus.FAILED)
                !allowed() -> return@withTimeoutOrNull null
                else -> inspect()
            }
        } ?: BootResult(BootStatus.TIMED_OUT)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        BootResult(BootStatus.FAILED)
    }
    return result.takeIf { allowed() }
}

/** 仅在 RuntimeManager 的同一把锁内使用，防止旧服务销毁回调停止已替换的前台服务。 */
internal class ForegroundGeneration {
    private var generation = 0L
    private var attached = false

    fun attach(): Long {
        attached = true
        return ++generation
    }

    fun detach(owner: Long): Boolean {
        if (!attached || owner != generation) return false
        attached = false
        return true
    }

    fun lost(owner: Long) = owner == generation && !attached
}

internal fun acceptServiceStop(expected: Long?, current: Long, active: Boolean) =
    active && expected != null && expected >= 0L && expected == current

internal data class RuntimeRetention(val idle: Boolean, val keepAwake: Boolean)

internal fun runtimeRetention(
    service: ServiceState, busy: Boolean, clients: Boolean, restart: Boolean,
): RuntimeRetention {
    // 终端和工具保留前台通知，但等待用户输入时不持有唤醒锁。
    val awake = busy || service == ServiceState.RUNNING || restart
    val idle = !awake && !clients && service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)
    return RuntimeRetention(idle, awake)
}
