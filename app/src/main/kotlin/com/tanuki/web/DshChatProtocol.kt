package com.tanuki.web

import com.tanuki.notify.ChatNotificationRouting
import org.json.JSONObject

enum class ChatSignalKind { STATUS, ERROR, APPROVAL, QUESTION }

/** 只向系统通知传递会话和事件标识，绝不传递正文、工具参数、错误原文或凭据。 */
data class ChatSignal(
    val kind: ChatSignalKind,
    val sessionId: String,
    val running: Boolean? = null,
    val eventId: String? = null,
    val visibleSessionId: String? = null,
    val sourceId: String = ""
)

/** 复用常驻审批连接的官方 `$events` 流，无需额外订阅或介入审批回答。 */
internal object DshChatProtocol {
    fun parse(value: JSONObject, frame: DshEventFrame): ChatSignal? {
        return when (value.opt("type")) {
            "emit" -> {
                val args = value.optJSONArray("args") ?: return null
                val session = sessionId(args.opt(0)) ?: return null
                when (value.opt("event")) {
                    "api-session/status" -> ChatSignal(
                        ChatSignalKind.STATUS, session, running = args.opt(1) as? Boolean ?: return null
                    )
                    "api-session/error" -> ChatSignal(ChatSignalKind.ERROR, session)
                    else -> null
                }
            }
            "waterfall" -> {
                val kind = when {
                    frame is DshEventFrame.Approval -> ChatSignalKind.APPROVAL
                    frame is DshEventFrame.Question -> ChatSignalKind.QUESTION
                    frame is DshEventFrame.UnsupportedWaterfall && value.opt("event") == "user-questions/request" ->
                        ChatSignalKind.QUESTION
                    else -> return null
                }
                val eventId = value.opt("eventId") as? String ?: return null
                ChatSignal(kind, sessionId(value.opt("agentId")) ?: return null, eventId = eventId)
            }
            else -> null
        }
    }

    fun sessionId(value: Any?): String? = (value as? String)?.takeIf(ChatNotificationRouting::validSessionId)
}
