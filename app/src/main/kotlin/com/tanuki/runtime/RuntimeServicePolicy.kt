package com.tanuki.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** 设备检测、维护和设置共享同一个选择结果。暂时不可用的偏好保留至重新授权或重新检测。 */
internal data class RuntimePicker(
    val options: List<BackendProbe>,
    val requested: String?,
    val decision: BackendDecision,
) {
    val manualActive get() = requested != null && requested == decision.active
    val fallback get() = requested != null && requested != decision.active
}

internal fun runtimePicker(options: List<BackendProbe>, preferred: String?, manual: Boolean, rootAllowed: Boolean) =
    RuntimePicker(options, preferred.takeIf { manual }, decideBackend(options, preferred, rootAllowed))

internal enum class BootStatus(val label: String) {
    PASSED("检查通过"), FAILED("检查未通过"), TIMED_OUT("检查超时"),
    BUSY("环境正在使用，已跳过"), NOT_READY("等待安装基础环境"), UNAVAILABLE("暂无可用的免 Root 方式"),
    SCHEDULE_FAILED("未能安排检查"), INTERRUPTED("检查已中断")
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
