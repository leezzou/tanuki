package com.tanuki.runtime

internal val UpdateState.protectsData: Boolean
    get() = this == UpdateState.RECOVERY_REQUIRED || this == UpdateState.RESTORED_PENDING_CHECK

/** 查询版本和准备备用程序不拥有数据恢复事务。始终读取发布当下的保护状态，
 * 包括请求等待环境锁、进程刚完成冷启动或查询被取消的情况。
 */
internal fun Snapshot.versionStep(step: UpdateState): Snapshot {
    val active = step == UpdateState.CHECKING || step == UpdateState.STAGING || step == UpdateState.TESTING
    return copy(update = if (update.protectsData) update else step, versionActivity = step.takeIf { active })
}
