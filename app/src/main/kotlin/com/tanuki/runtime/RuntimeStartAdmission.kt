package com.tanuki.runtime

import com.tanuki.storage.SnapshotFormat
import java.io.File

internal const val START_REQUEST_GENERATION = "runtime-start-generation"

/** 安全模式和试用状态属于本机 DSH。安装、停用、损坏或残留的 DSH 版本不代表服务仍在使用环境。
 * DSH 尚有进程、启动或重试时保留原保护。组件标记、并发操作和租约仍在环境锁内复核。
 */
internal fun Snapshot.permitsLocalClient(inventory: ComponentInventory, dshClaimed: Boolean): Boolean {
    if (!remote.usingPhone || update.protectsData) return false
    // npm 仅用于部分安装任务。DSH 的历史恢复记录不能把可运行的独立客户端挡在修复页。
    val npmRepair = environment == EnvironmentState.REPAIR && inventory.npmMissing && inventory.ubuntuInstalled &&
        inventory.nodeInstalled && !inventory.incompleteNode && !operationActive
    if (recovery.mode == RecoveryMode.NORMAL)
        return environment in setOf(EnvironmentState.READY, EnvironmentState.ABSENT) || npmRepair
    return !dshClaimed && service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED) &&
        (environment == EnvironmentState.READY || npmRepair) && inventory.ubuntuInstalled && inventory.nodeInstalled &&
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

internal const val DSH_ENVIRONMENT_STOPPED = "运行环境已停止，请先在「设置 → 运行环境」启动"

/** 用户已停机时没有发生启动尝试。只有取得环境锁并再次确认后，才能提交恢复模式或重置计数。 */
internal enum class DshStartKind {
    MANUAL, AUTOMATIC, TRIAL, SAFE;

    fun prepare(
        policy: RuntimeFailurePolicy, previous: RuntimeRecoveryState, stopped: Boolean, nowMillis: Long
    ): RuntimeRecoveryState? {
        if (stopped) return null
        return when (this) {
            MANUAL -> policy.prepareManualStart(previous, nowMillis)
            AUTOMATIC -> policy.prepareAutomaticStart(previous, nowMillis)
            TRIAL -> policy.toProbation(previous, nowMillis)
            SAFE -> policy.toSafeByUser(previous, nowMillis)
        }
    }
}

/** 先确认两个原子文件均已提交，再发布就绪。写入失败时不允许消费中断更新的切换记录。 */
internal fun commitDshReady(paths: Paths, trace: StartupTrace, publish: () -> Unit) {
    paths.atomic("last-error", "")
    val cleared = File(paths.state, "last-error")
    check(SnapshotFormat.regular(cleared) && cleared.length() == 0L &&
        SnapshotFormat.absent(File(paths.state, "last-error.new")) &&
        SnapshotFormat.absent(File(paths.state, "last-error.bak"))) { "未能提交服务启动记录" }
    paths.atomic("service", "running")
    check(SnapshotFormat.stateText(paths.state, "service") == "running") { "未能提交服务启动记录" }
    trace.finish(StartupOutcome.READY)
    publish()
}

/** 进程已响应 HTTP 不等于本次切换检查已完成。只接受本次启动的最终就绪回执。 */
internal fun Snapshot.verifiesDshSwitch(attempt: Long): Boolean =
    update in setOf(UpdateState.SWITCHING, UpdateState.TESTING) && service == ServiceState.RUNNING &&
        webHealthy && startup?.attemptId == attempt && startup.outcome == StartupOutcome.READY
