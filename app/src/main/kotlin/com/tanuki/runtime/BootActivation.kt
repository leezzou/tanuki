package com.tanuki.runtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 只读检查可以挑选可用的免 Root 方式。开机启动则必须命中用户授权的同一个后端。 */
internal fun RuntimePicker.bootCandidate(): String? {
    if (fallback || inUse) return null
    return options.singleOrNull {
        it.id == decision.active && it.available && !it.privileged
    }?.id
}

/** 开机启动票据只在原来的开机周期和偏好代次内有效。旧版检查任务没有开机编号，不能升级为启动。 */
internal data class BootActivation(val target: String, val generation: Long, val boot: Int) {
    fun current(preference: String?, serial: Long, deviceBoot: Int, stopped: Boolean) =
        target.isNotBlank() && target == preference && generation >= 0 && generation == serial &&
            boot >= 0 && deviceBoot == boot && !stopped
}

/** 只在环境事务内使用。检查、冷启动和工具复核之间均再次检查授权，最后的提交还须持有偏好锁。 */
internal suspend fun prepareBootActivation(
    target: String,
    refusal: () -> BootStatus?,
    preflight: suspend () -> Boolean,
    activate: suspend () -> Boolean,
): BootResult {
    currentCoroutineContext().ensureActive()
    refusal()?.let { return BootResult(it) }
    if (!preflight()) return BootResult(BootStatus.FAILED, target)
    currentCoroutineContext().ensureActive()
    refusal()?.let { return BootResult(it) }
    val activated = activate()
    return if (activated) BootResult(BootStatus.ACTIVATED, target)
    else BootResult(refusal() ?: BootStatus.FAILED, target)
}
