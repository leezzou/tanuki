package com.tanuki.web

enum class ChatNotificationDecision { REQUEST_NATIVE, WAIT_FOR_NATIVE, CONSUMED, FAILED }

/** 通知只发起一次强制刷新。失败后交还手动重试，避免状态更新反复打开会话。 */
object ChatNotificationTargetPolicy {
    fun decide(
        target: String,
        nativeSelectedId: String?,
        nativeLoading: Boolean,
        nativeUnavailable: Boolean,
        nativeRequestIssued: Boolean
    ): ChatNotificationDecision = when {
        // 即使收到通知前已选中目标，也需重新拉取新增的历史。
        !nativeRequestIssued -> ChatNotificationDecision.REQUEST_NATIVE
        nativeLoading -> ChatNotificationDecision.WAIT_FOR_NATIVE
        nativeUnavailable || nativeSelectedId != target -> ChatNotificationDecision.FAILED
        else -> ChatNotificationDecision.CONSUMED
    }
}
