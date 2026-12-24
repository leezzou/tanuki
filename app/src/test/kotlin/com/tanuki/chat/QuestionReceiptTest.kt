package com.tanuki.chat

import com.tanuki.ui.DshNativeState
import com.tanuki.web.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuestionReceiptTest {
    private val questions =
        """{"questions":[
        {"id":"theme","question":"主题","options":[{"label":"明"},{"label":"暗"}]},
        {"id":"devices","question":"设备","multi_select":true,"options":[{"label":"手机"},{"label":"电脑"}]},
        {"id":"note","question":"备注"}]}"""
    private val answers =
        """[{"id":"theme","selected":["暗"]},
        {"id":"devices","selected":["手机","电脑"],"custom":"平板"},{"id":"note","selected":[]}]"""

    private fun tool(): DshToolItem {
        val call =
            JSONObject()
                .put("type", "tool/call")
                .put("seq", 1)
                .put(
                    "data",
                    JSONObject()
                        .put("callId", "ask-1")
                        .put("name", "ask_user_question")
                        .put("arguments", questions),
                )
        val result =
            JSONObject()
                .put("type", "tool/result")
                .put("seq", 2)
                .put(
                    "data",
                    JSONObject()
                        .put(
                            "message",
                            JSONObject()
                                .put("toolCallId", "ask-1")
                                .put(
                                    "content",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put("type", "text")
                                                .put("text", """{"answers":$answers}""")
                                        ),
                                ),
                        ),
                )
        val rows =
            DshToolTimeline.parse(
                JSONArray()
                    .put(JSONObject().put("event", call))
                    .put(JSONObject().put("event", result))
            )
        return (rows.single() as DshTimelineItem.Tool).tool
    }

    private fun row(item: DshToolItem, settled: SettledQuestions = SettledQuestions()) =
        chatHistory(DshNativeState(selectedId = "s", tools = listOf(item)), settled).single()

    @Test
    fun onlyCompletedAnswersFromTheCorrespondingCallAreVisible() {
        val item = tool()
        assertEquals(2, row(item)["seq"])
        assertEquals(1, row(item)["stepKey"])
        assertEquals(
            listOf(
                mapOf("title" to "主题", "answer" to "暗", "step" to 1),
                mapOf("title" to "设备", "answer" to "手机、电脑、平板", "step" to 1),
            ),
            row(item)["receipts"],
        )
        val output = item.output!!
        for (other in
            listOf(
                item.copy(status = DshToolStatus.FAILED),
                item.copy(outputTruncated = true),
                item.copy(name = "bash"),
                item.copy(arguments = null),
                item.copy(output = output.dropLast(2)),
                item.copy(output = output.replace("暗", "未知")),
                item.copy(output = output.replace("theme", "note")),
                item.copy(output = output.replace("暗", "明\",\"暗")),
                item.copy(output = "[".repeat(2500)),
            )) assertNull(row(other)["receipts"])
    }

    @Test
    fun lateReceiptsRequireExactSessionAndCallAndCannotOverrideAnExistingAnswer() {
        val record = """{"callId":"ask-1","answers":$answers}"""
        fun parsed(session: String, items: String = record) =
            SettledQuestions.from(
                session,
                JSONObject(
                    """{"kind":"sequenced","values":{"userQuestions":{"active":[],"settled":[$items]}}}"""
                ),
            )
        val timed = tool().copy(output = """{"pending":true}""")
        assertEquals(row(tool())["receipts"], row(timed, parsed("s"))["receipts"])
        assertNull(row(timed, parsed("other"))["receipts"])
        assertNull(row(timed.copy(callId = "ask-2"), parsed("s"))["receipts"])
        assertNull(row(timed, parsed("s", "$record,$record"))["receipts"])
        assertEquals(
            row(tool())["receipts"],
            row(tool(), parsed("s", record.replace("暗", "明")))["receipts"],
        )
    }
}
