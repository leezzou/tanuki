package com.tanuki.notify

import android.content.Context
import com.tanuki.web.ChatSignal
import com.tanuki.web.ChatSignalKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * DSH 会话通知的运行时编排。
 *
 * 原生事件流只送来最小事件。这里维护“是否在前台”“对应会话是否可见”“回合是否曾运行”以及
 * 去重/权限判断。所有状态都在应用进程内，不写入日志、会话或通知正文。
 */
class ChatNotificationCenter(
    context: Context,
    private val versionProvider: () -> String,
) {
    private val notifier = ChatNotifier(context.applicationContext)
    private val policy = ChatNotificationPolicy()
    private var turns = ChatTurnState()
    private var sourceId: String? = null
    private var appForeground = false
    private var lastSuppression: ChatSuppression? = null
    private var delivered = 0
    private val _status = MutableStateFlow(notifier.status())
    val status: StateFlow<ChatNotificationStatus> = _status.asStateFlow()

    fun ensureChannel() {
        notifier.ensureChannel()
        refresh()
    }

    fun setAppForeground(value: Boolean) {
        if (appForeground == value) return
        appForeground = value
        refresh()
    }

    fun onSignal(signal: ChatSignal, hostId: String) {
        if (!ChatNotificationRouting.validSessionId(signal.sessionId) || !ChatNotificationRouting.validHostId(hostId)) return
        // 不同主机可能使用同名会话，上一条连接的运行状态不能触发当前主机的完成通知。
        if (sourceId != signal.sourceId) {
            sourceId = signal.sourceId
            turns = ChatTurnState()
        }
        val version = safeVersion(versionProvider())
        val sessionId = signal.sessionId
        when (signal.kind) {
            ChatSignalKind.STATUS -> {
                val running = signal.running ?: return
                if (!turns.observeStatus(sessionId, running)) return
                emit(
                    ChatEvent(ChatEventType.TURN_COMPLETED, sessionId,
                        java.util.UUID.randomUUID().toString(), version, hostId),
                    signal.visibleSessionId,
                )
            }
            ChatSignalKind.ERROR -> emit(
                ChatEvent(ChatEventType.ERROR, sessionId,
                    java.util.UUID.randomUUID().toString(), version, hostId),
                signal.visibleSessionId,
            )
            ChatSignalKind.APPROVAL -> emit(
                ChatEvent(ChatEventType.PERMISSION_REQUEST, sessionId,
                    signal.eventId ?: return, version, hostId),
                signal.visibleSessionId,
            )
            ChatSignalKind.QUESTION -> emit(
                ChatEvent(ChatEventType.WAITING_CONFIRMATION, sessionId,
                    signal.eventId ?: return, version, hostId),
                signal.visibleSessionId,
            )
        }
    }

    fun refresh() {
        _status.value = ChatNotificationStatus(
            permission = notifier.permissionState(),
            lastSuppression = lastSuppression,
            delivered = delivered,
        )
    }

    private fun emit(event: ChatEvent, visibleSessionId: String?) {
        val decision = policy.decide(
            event = event,
            appForeground = appForeground,
            visibleSessionId = visibleSessionId.orEmpty(),
            permission = notifier.permissionState(),
        )
        if (decision.notify) {
            try {
                notifier.post(event)
                delivered += 1
                lastSuppression = null
            } catch (_: SecurityException) {
                // 系统授权可能在检查之后、实际投递之前被收回。
                lastSuppression = notifier.permissionState().blockedReason() ?: ChatSuppression.RUNTIME_PERMISSION_MISSING
            }
        } else {
            lastSuppression = decision.suppression
        }
        refresh()
    }

    private fun safeVersion(value: String): String =
        value.takeIf { it.isNotBlank() && it.length <= 64 && it.all { c -> c.code in 0x21..0x7e } }
            ?: "unknown"
}
