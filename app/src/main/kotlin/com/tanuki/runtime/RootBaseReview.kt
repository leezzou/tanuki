package com.tanuki.runtime

import java.io.Closeable

/** 仅对这次主动操作及其原授权有效。检测中途撤权、换选或降级，均不能借用其他后端签收。 */
internal class RootBaseReview private constructor(
    private val target: BackendRegistration,
    private val access: RootSession,
    private val grant: RootKernel?,
    private val activeRequest: () -> Boolean,
) {
    companion object {
        fun forAction(
            action: String, target: BackendRegistration, access: RootSession, activeRequest: () -> Boolean,
        ): RootBaseReview? {
            if (!target.privileged || action !in setOf("inspect", "select", "start", "restart")) return null
            // 即使操作开始前授权已经丢失，也保留原目标，不能退回免 Root 复核。
            return RootBaseReview(target, access, access.kernel.takeIf { access.allowed }, activeRequest)
        }
    }

    private fun granted() = grant != null && access.allowed && access.kernel === grant

    fun admit(
        current: BackendRegistration, stopped: Boolean, attach: () -> Closeable,
        publish: () -> Unit, inspect: suspend () -> Boolean,
    ): BaseReview? {
        if (stopped || current != target || !activeRequest() || !granted()) return null
        return BaseReview(attach(), commit = { receipt ->
            // 持有同后端租约时切换和停止均被拒绝。仅最后签收与授权撤销互斥，不在同步区内启动进程。
            synchronized(access) {
                check(granted()) { "本次授权已变化" }
                publish()
                receipt()
            }
        }) { activeRequest() && granted() && inspect() }
    }
}
