package com.tanuki.web

import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

/** 复用同一套 DSH 请求、历史分页、消息及工具投影，传输方式在创建客户端时固定。 */
internal interface DshRemotePeer {
    suspend fun result(method: String, args: JSONObject): JSONObject
    fun live(sessionId: String): Flow<DshLiveEvent>
}

internal fun DshFollowParser.toLiveEvents(value: JSONObject): List<DshLiveEvent> = buildList {
    if (value.optString("type") == "event") {
        val tools = DshToolTimeline.parse(JSONArray().put(value))
            .filterIsInstance<DshTimelineItem.Tool>().map { it.tool }
        if (tools.isNotEmpty()) add(DshLiveEvent.Timeline(tools))
    }
    accept(value).forEach { frame ->
        add(when (frame) {
            is DshFollowFrame.Snapshot -> DshLiveEvent.Snapshot(
                frame.messages, frame.hasMore, frame.liveText, frame.tools, frame.coordination, frame.thinking
            )
            is DshFollowFrame.Message -> DshLiveEvent.Message(frame.message)
            is DshFollowFrame.Streaming -> DshLiveEvent.Streaming(frame.text, frame.thinking)
            is DshFollowFrame.Finished -> DshLiveEvent.Finished(frame.committed)
            is DshFollowFrame.Coordination -> DshLiveEvent.Coordination(frame.update)
        })
    }
}
