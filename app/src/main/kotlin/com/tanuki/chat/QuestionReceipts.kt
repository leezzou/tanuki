package com.tanuki.chat

import com.tanuki.web.DshToolItem
import com.tanuki.web.DshToolStatus
import com.tanuki.web.DshUserQuestions
import com.tanuki.web.SettledQuestions
import org.json.JSONArray
import org.json.JSONObject

/** 仅从官方问答工具的成功记录恢复回执。角色文本、审批和任意 JSON 输出都不能生成回执。 */
internal fun DshToolItem.questionReceipts(
    session: String?,
    settled: SettledQuestions,
): List<Frame> {
    if (
        name != "ask_user_question" ||
            status != DshToolStatus.SUCCESS ||
            outputTruncated ||
            arguments == null ||
            output == null
    )
        return emptyList()
    return try {
        ModelChannel.checkDepth(arguments)
        ModelChannel.checkDepth(output)
        val items = DshUserQuestions.history(JSONObject(arguments)) ?: return emptyList()
        val result = JSONObject(output)
        val entries =
            when {
                result.has("answers") -> result.getJSONArray("answers")
                result.opt("pending") == true -> {
                    val late = settled.forCall(session, callId) ?: return emptyList()
                    ModelChannel.checkDepth(late)
                    JSONArray(late)
                }
                else -> return emptyList()
            }
        require(entries.length() == items.size)
        val byId = entries.objects().associateBy { it.get("id") as String }
        require(byId.size == items.size)
        items.mapNotNull { item ->
            val row = byId.getValue(item.id)
            val selected = row.getJSONArray("selected")
            require(selected.length() <= item.choices.size)
            val parts = (0 until selected.length()).map { selected.get(it) as String }
            require(
                parts.distinct().size == parts.size &&
                    parts.all { label -> item.choices.any { it.label == label } }
            )
            val custom = if (row.has("custom")) (row.get("custom") as String).trim() else ""
            require(
                custom.length <= 8192 &&
                    custom.none {
                        it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' || it == '\u0000'
                    }
            )
            val all = if (custom.isEmpty()) parts else parts + custom
            require(item.multiple || all.size <= 1)
            if (all.isEmpty()) null
            else mapOf("title" to item.title, "answer" to all.joinToString("、"), "step" to callSeq)
        }
    } catch (_: Exception) {
        // 旧主机、缺页或损坏的记录仍可通过原工具卡查看。
        emptyList()
    }
}
