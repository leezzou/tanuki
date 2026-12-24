package com.tanuki.runtime

/** 只在用户打开前台时恢复本机服务。运行中、停止中、维护或切到远程主机时不抢占。 */
object EarlyRuntimeStart {
    /** 与 MainActivity 设置页共享的偏好键。 */
    const val PREFERENCE = "earlyRuntimeStart"

    data class Conditions(
        val enabled: Boolean,
        val environment: EnvironmentState,
        val service: ServiceState,
        val update: UpdateState,
        val operationActive: Boolean,
        val liveChild: Boolean,
        val stopping: Boolean,
    )

    fun shouldStart(conditions: Conditions): Boolean =
        conditions.enabled &&
            conditions.environment == EnvironmentState.READY &&
            conditions.service in setOf(ServiceState.STOPPED, ServiceState.INTERRUPTED, ServiceState.FAILED) &&
            conditions.update != UpdateState.RECOVERY_REQUIRED &&
            !conditions.operationActive &&
            !conditions.liveChild &&
            !conditions.stopping

    /**
     * 从真实 [Snapshot] 和独立更新任务生成判定条件。
     *
     * [Snapshot.operationActive] 已覆盖 environment/download/update/health 等状态；
     * 独立更新任务（UpdateManager/ApplicationUpdateManager）使用自己的 job，
     * 必须通过 [independentOperationActive] 单独传入，避免 STAGING/TESTING/RESTORING
     * 期间因 manager.job 为空而误启动正式 DSH。
     */
    fun conditionsFrom(
        enabled: Boolean,
        snapshot: Snapshot,
        runtimeOperationActive: Boolean,
        independentOperationActive: Boolean,
        liveChild: Boolean,
        stopping: Boolean,
    ): Conditions = Conditions(
        enabled = enabled && snapshot.remote.usingPhone && snapshot.recovery.mode == RecoveryMode.NORMAL,
        environment = snapshot.environment,
        service = snapshot.service,
        update = snapshot.update,
        operationActive = snapshot.operationActive || runtimeOperationActive || independentOperationActive,
        liveChild = liveChild,
        stopping = stopping,
    )

    /**
     * 识别从桌面打开的任务。切回最近任务时仍使用已有的启动意图。
     *
     * 仪器测试、通知和内部显式 Component 启动通常没有 MAIN/LAUNCHER，
     * 不应因为测试环境已安装 DSH 而意外启动服务。
     */
    fun launchedFromLauncher(action: String?, hasLauncherCategory: Boolean): Boolean =
        action == "android.intent.action.MAIN" && hasLauncherCategory
}

/** 同一次启动或停止之后只发一个请求。服务端还会用运行代数拒绝迟到的请求。 */
class EarlyStartGate {
    private var requested = -1L
    @Synchronized fun request(conditions: EarlyRuntimeStart.Conditions, generation: Long = 0L, start: () -> Unit): Boolean {
        if (!EarlyRuntimeStart.shouldStart(conditions) || generation <= requested) return false
        val previous = requested
        requested = generation
        return try {
            start()
            true
        } catch (_: Exception) {
            requested = previous
            false
        }
    }
}
