package com.tanuki

import com.tanuki.web.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DshUserQuestionsTest {
    private fun event(items: String, wait: String = "") = JSONObject("""
        {"type":"waterfall","event":"user-questions/request","agentId":"s-1","eventId":"e-1",
          "request":{"questions":[$items]$wait}}
    """)
    private val one = """{"id":"theme","question":"显示模式","header":"主题",
        "options":[{"label":"浅色","description":"白天"},{"label":"深色"}]}"""
    private val several = """{"id":"targets","question":"检查哪些","multiSelect":true,
        "options":[{"label":"手机"},{"label":"电脑"}]}"""
    private val free = """{"id":"自由回答","question":"留言"}"""
    private fun pick(vararg choices: Int, custom: String = "") =
        mapOf("checked" to choices.toList(), "custom" to custom)
    private fun request(items: String): DshUserRequest =
        (DshApprovalProtocol.parseValue(event(items)) as DshEventFrame.Question).request

    @Test fun ordinaryQuestionsPreserveLabelsIdsAndOrderWithoutLeakingTransportOrUnknownFields() {
        val value = event("$one,$several,$free", ""","wait":{"callId":"turn-2","timed":true}""")
        value.getJSONObject("request").put("unrelated", "must-not-forward")
        var signal: ChatSignal? = null
        val raw = JSONObject().put("type","item").put("value",value)
        val question = (DshApprovalProtocol.parseStreamItem(raw.toString()) { signal = it } as DshEventFrame.Question).request
        assertEquals("s-1", question.session)
        assertEquals("turn-2", question.call)
        assertTrue(question.timed)
        assertEquals(true, OpenQuestion(question).view()["timed"])
        assertEquals(ChatSignalKind.QUESTION, signal?.kind)
        assertEquals("e-1", signal?.eventId)
        assertFalse(question.view().toString().contains("must-not-forward"))
        assertFalse(question.view().toString().contains("turn-2"))
        val answer = question.answer(listOf(pick(1),pick(1,0,custom=" 平板 "),pick(custom="第一行\n第二行")), false, false)
        val wire = JSONObject(DshApprovalProtocol.questionBody("rpc","client","e-1",answer))
        val args = wire.getJSONObject("payload").getJSONObject("args")
        assertEquals("e-1",args.getString("eventId"))
        assertEquals("client",args.getString("clientId"))
        val outcome = args.getJSONObject("outcome")
        assertEquals("result",outcome.getString("kind"))
        val answers = outcome.getJSONObject("value").getJSONArray("answers")
        assertEquals(3,answers.length())
        assertEquals("深色",answers.getJSONObject(0).getJSONArray("selected").getString(0))
        assertFalse(answers.getJSONObject(0).has("custom"))
        assertEquals("""["手机","电脑"]""",answers.getJSONObject(1).getJSONArray("selected").toString())
        assertEquals("平板",answers.getJSONObject(1).getString("custom"))
        assertEquals("自由回答",answers.getJSONObject(2).getString("id"))
        assertEquals("第一行\n第二行",answers.getJSONObject(2).getString("custom"))
        assertEquals(0,answers.getJSONObject(2).getJSONArray("selected").length())
    }

    @Test fun blockingQuestionCanAlsoCarryAWaitHandleWithoutADeadline() {
        val body = event(one, ""","wait":{"callId":"task"}""")
        val question = (DshApprovalProtocol.parseValue(body) as DshEventFrame.Question).request
        assertEquals("task",question.call)
        assertFalse(question.continued)
        assertFalse(question.timed)
        body.getJSONObject("request").getJSONObject("wait").put("timed","false")
        assertTrue(DshApprovalProtocol.parseValue(body) is DshEventFrame.UnsupportedWaterfall)
    }

    @Test fun submittedAnswersMustExactlyMatchTheDisplayedQuestions() {
        val req = request(one)
        for (batch in listOf(emptyList(), listOf(pick()),listOf(pick(-1)),listOf(pick(2)),
            listOf(pick(0,1)),listOf(pick(1,1)),listOf(pick(0,custom="另选")),
            listOf(pick(custom="  ")),listOf(pick(custom="x".repeat(8193))),
            listOf(pick(0),pick(1)),listOf(mapOf("checked" to listOf("1"), "custom" to "")))) {
            assertTrue(runCatching { req.answer(batch,false,false) }.isFailure)
        }
        val custom = req.answer(listOf(pick(custom="跟随系统")),false,false).answers!!
        assertEquals(0, custom.getJSONObject(0).getJSONArray("selected").length())
        assertTrue(runCatching { request(several).answer(listOf(pick(0,0)),false,false) }.isFailure)
        assertTrue(runCatching { request(free).answer(listOf(pick(0)),false,false) }.isFailure)
    }

    @Test fun skippingOneItemMustBeExplicitAndNeverConvertsAnIntentOrASelectionToASkip() {
        val req = request("$one,$free")
        val skip = mapOf("checked" to emptyList<Int>(), "custom" to "", "skipped" to true)
        val reply = requireNotNull(req.answer(listOf(pick(1), skip), false, false).answers)
        assertEquals("深色", reply.getJSONObject(0).getJSONArray("selected").getString(0))
        assertEquals(0, reply.getJSONObject(1).getJSONArray("selected").length())
        assertFalse(reply.getJSONObject(1).has("custom"))
        assertTrue(runCatching { req.answer(listOf(pick(1), pick()), false, false) }.isFailure)
        assertTrue(runCatching { req.answer(listOf(pick(1), skip + ("custom" to "文字")), false, false) }.isFailure)
        assertTrue(runCatching { req.answer(listOf(pick(1), skip + ("skipped" to "true")), false, false) }.isFailure)
        assertTrue(runCatching { request(one).answer(listOf(skip), false, false) }.isFailure)
        val plan = """{"id":"plan","question":"计划","detail":"范围","options":[{"label":"同意"}],
            "intent":{"kind":"plan-review","approve":"同意"}}"""
        assertTrue(runCatching { request("$one,$plan").answer(listOf(pick(1), skip), false, true) }.isFailure)
    }

    @Test fun unrenderableRequestsGoToTheNextResponderIntact() {
        val twice = """{"id":"a","question":"重复","options":[{"label":"相同"},{"label":"相同"}]}"""
        val unrecognized = """{"id":"a","question":"未知","intent":{"kind":"unknown"}}"""
        val incomplete = """{"id":"a","question":"无范围","intent":{"kind":"approval"}}"""
        for (items in listOf("", "$one,$one", "$one,{}", twice, unrecognized, incomplete,
            one.replace("浅色","a".repeat(2000)), one.replace("深色",""), "$one,null",one.replace("深色","深\\u202E色"))) {
            assertTrue(DshApprovalProtocol.parseValue(event(items)) is DshEventFrame.UnsupportedWaterfall)
        }
        assertTrue(DshApprovalProtocol.parseValue(event(one).put("agentId", "bad\n")) is DshEventFrame.UnsupportedWaterfall)
        assertTrue(DshApprovalProtocol.parseValue(event(one).put("eventId", 5)) is DshEventFrame.Ignored)
    }

    @Test fun plansAndScopeDecisionsAlwaysRequireExplicitConfirmation() {
        val approval = """{"id":"x","question":"确认范围","detail":"仅示例库",
            "options":[{"label":"本次同意"},{"label":"本次拒绝"},{"label":"以后同意"},{"label":"以后拒绝"}],
            "intent":{"kind":"approval","approve":"本次同意","reject":"本次拒绝",
            "remember":{"approve":"以后同意","reject":"以后拒绝"}}}"""
        val plan = """{"id":"y","question":"确认计划","detail":"只读取说明",
            "options":[{"label":"继续"}],"intent":{"kind":"plan-review","approve":"继续"}}"""
        for (value in listOf(approval, plan)) {
            val req = request(value)
            assertTrue(runCatching { req.answer(listOf(pick(0)),false,false) }.isFailure)
            assertNotNull(req.answer(listOf(pick(0)),false,true).answers)
        }
        val req = request(approval)
        assertTrue(runCatching { req.answer(listOf(pick(custom="直接继续")),false,true) }.isFailure)
        assertTrue(req.view().toString().contains("rememberApprove"))
        assertTrue(DshApprovalProtocol.parseValue(event("$approval,$free")) is DshEventFrame.UnsupportedWaterfall)
        assertTrue(DshApprovalProtocol.parseValue(event(approval, ""","wait":{"callId":"t","timed":true}""")) is DshEventFrame.UnsupportedWaterfall)
    }

    @Test fun skipIsAnExplicitRejectionAndNeverEmptyApproval() {
        val req = request(free)
        assertTrue(runCatching { req.answer(emptyList<Any>(),true,false) }.isFailure)
        val declined = req.answer(emptyList<Any>(),true,true)
        val outcome = JSONObject(DshApprovalProtocol.questionBody("rpc","client","e",declined))
            .getJSONObject("payload").getJSONObject("args").getJSONObject("outcome")
        assertEquals("rejected",outcome.getString("kind"))
        assertEquals("UserQuestionError",outcome.getJSONObject("error").getString("name"))
        assertFalse(outcome.has("value"))
    }
}
