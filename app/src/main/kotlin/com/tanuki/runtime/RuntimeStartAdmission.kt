package com.tanuki.runtime

internal const val START_REQUEST_GENERATION = "runtime-start-generation"

/** 安全模式和试用状态属于本机 DSH。独立基础环境不继承已经移除的 DSH 的启动限制。
 * 这里只做内存检查。组件标记、并发操作和运行锁由 RuntimeManager 在创建本机管道前再次核对。
 */
internal fun Snapshot.permitsLocalClient(inventory: ComponentInventory): Boolean {
    if (!remote.usingPhone ||
        update in setOf(UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK)) return false
    if (recovery.mode == RecoveryMode.NORMAL)
        return environment in setOf(EnvironmentState.READY, EnvironmentState.ABSENT)
    return service == ServiceState.STOPPED && environment == EnvironmentState.READY &&
        !operationActive && update in setOf(UpdateState.UNCHECKED, UpdateState.CHECK_FAILED,
            UpdateState.AVAILABLE, UpdateState.CURRENT, UpdateState.SUCCESS, UpdateState.FAILED) &&
        inventory.ubuntuInstalled && inventory.nodeInstalled && !inventory.dshInstalled &&
        inventory.installedDshVersions.isEmpty()
}

/** 请求身份必须在真正接纳启动的同一锁内校验，不能在恢复等待结束后先检查再调用。 */
internal inline fun withStartAdmission(
    owner: Any,
    expectedGeneration: Long,
    generation: () -> Long,
    stopping: () -> Boolean,
    accepted: () -> Unit,
) {
    synchronized(owner) {
        if (generation() != expectedGeneration || stopping()) return
        accepted()
    }
}
