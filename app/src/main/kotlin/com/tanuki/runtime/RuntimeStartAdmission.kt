package com.tanuki.runtime

internal const val START_REQUEST_GENERATION = "runtime-start-generation"

/** 安全模式和试用状态属于本机 DSH。安装、停用、损坏或残留的 DSH 版本不代表服务仍在使用环境。
 * DSH 尚有进程、启动或重试时保留原保护。组件标记、并发操作和租约仍在环境锁内复核。
 */
internal fun Snapshot.permitsLocalClient(inventory: ComponentInventory, dshClaimed: Boolean): Boolean {
    if (!remote.usingPhone ||
        update in setOf(UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK)) return false
    if (recovery.mode == RecoveryMode.NORMAL) {
        // 缺少 npm 不能安装依赖它的程序。已核对基础组件且没有未完成事务时仍可使用终端。
        return environment in setOf(EnvironmentState.READY, EnvironmentState.ABSENT) ||
            (environment == EnvironmentState.REPAIR && inventory.npmMissing && inventory.ubuntuInstalled &&
                inventory.nodeInstalled && !inventory.incompleteNode && !operationActive)
    }
    return !dshClaimed && service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED) &&
        environment == EnvironmentState.READY && inventory.ubuntuInstalled && inventory.nodeInstalled &&
        !operationActive && update in setOf(UpdateState.UNCHECKED, UpdateState.CHECK_FAILED,
            UpdateState.AVAILABLE, UpdateState.CURRENT, UpdateState.SUCCESS, UpdateState.FAILED)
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

/** 维护失败与既有环境是否还能启动分开记录。首次安装、未回滚目录和恢复日志不能借用旧就绪状态。 */
internal fun Snapshot.afterMaintenance(
    hadNode: Boolean, hasNode: Boolean, installed: ComponentInventory, recoveryPending: Boolean
): Snapshot {
    if (environment != EnvironmentState.CANCELLED && environment != EnvironmentState.FAILED) return this
    if (!hadNode || !hasNode || recoveryPending || !installed.ubuntuInstalled ||
        !installed.nodeInstalled || installed.incompleteNode) return this
    // 错误、取消标记和重试动作由原来的操作回执保留。基础开发工具仍由其独立清单检查。
    return copy(environment = if (installed.npmMissing) EnvironmentState.REPAIR else EnvironmentState.READY,
        ubuntu = installed.ubuntuVersion, node = installed.nodeVersion)
}
