package com.tanuki.relay

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class DesktopAgentResumeTest {
    private val who = DesktopAgent.CLAUDE
    private val computer = "desktop:" + "a".repeat(64)
    private val revision = UUID.randomUUID().toString()
    private val key = UUID.randomUUID().toString()
    private val instance = UUID.randomUUID().toString()
    private val cwd = "/workspace/test"
    private val chosen = "claude-sonnet-4-6"
    private val messageId = UUID.randomUUID().toString()
    private fun transcript() = DesktopAgentTranscript(who,cwd)

    private fun caps(model: String?) = JSONObject().put("permissions",true)
        .put("modes",JSONObject().put("current","default"))
        .put("models",JSONObject().put("current",model ?: JSONObject.NULL))
    private fun view(model: String?) = JSONObject()
        .put("key","claude/$key").put("backendId","claude").put("sessionId",key)
        .put("instanceId",instance).put("activeTurn",JSONObject.NULL).put("status","idle").put("cwd",cwd)
        .put("events",JSONArray()).put("submissions",JSONArray()).put("capabilities",caps(model))

    private fun open(model: String? = "default") = transcript().apply { assertNull(open(view(model))) }
    private fun bookmark(model: String? = "default") = open(model).bookmark(computer,revision)
    private fun ready(model: String = chosen) = JSONObject().put("type","session.ready")
        .put("sessionId",key).put("cwd",cwd).put("model",model).put("permissionMode","default")
    private fun frame(vararg events: JSONObject) = JSONObject()
        .put("op","events").put("key","claude/$key").put("instanceId",instance)
        .put("activeTurn",JSONObject.NULL).put("events",JSONArray(events.toList()))

    private fun events(id: String) = listOf(
        JSONObject().put("type","turn.start").put("turn",1).put("origin","user").put("userMessageId",id),
        JSONObject().put("type","user.message").put("turn",1).put("id",id)
            .put("source","user").put("text","hello"),
        ready(),
        JSONObject().put("type","assistant.message").put("turn",1).put("canonical",true)
            .put("blocks",JSONArray("""[{"type":"reasoning","text":"hidden"},{"type":"text","text":"reply"}]""")),
        JSONObject().put("type","turn.end").put("turn",1).put("reason",JSONObject().put("kind","completed"))
    )
    private fun receipt(id: String) = JSONObject().put("type","input.delivery")
        .put("clientMessageId",id).put("state","accepted").put("placement","turn")
        .put("result",JSONObject().put("accepted",true))
    private fun history() = view(chosen).put("submissions",JSONArray().put(receipt(messageId)))
        .put("events",JSONArray(events(messageId)))

    @Test fun lateAcknowledgementClearsOnlyTheMatchingUneditedDraft() {
        val owner = bookmark()
        val record = owner.next(messageId)
        val recovered = transcript()
        recovered.restore(record,history())
        val confirmed = recovered.restoredMessage()
        assertEquals(messageId to "hello",confirmed)
        assertNull(recovered.restoredMessage())
        fun retry(before: DesktopAgentBookmark?, draft: String = "hello", receipt: Pair<String,String>? = confirmed): String? {
            val r = DesktopRetry()
            r.request(record,draft,before)
            assertTrue(r.consumeRequest(record))
            return r.restored(record,receipt)
        }
        assertNull(retry(owner))
        assertEquals("hello",retry(null))
        assertEquals("hello",retry(record))
        assertEquals("hello",retry(owner,receipt=null))
        assertEquals("hello",retry(owner,receipt=UUID.randomUUID().toString() to "hello"))
        assertEquals("hello!",retry(owner,"hello!"))
        val unverified = transcript()
        unverified.restore(record,view("default"))
        assertNull(unverified.restoredMessage())
    }

    @Test fun strictlyValidatesStoredIdentityAndMessagesAndPersistsNoTextOrTicket() {
        val saved = bookmark().next(messageId)
        val obj = saved.toJson()
        assertEquals(listOf(messageId),DesktopAgentBookmark.fromJson(PairJson.parse(obj.toString())).submissions)
        assertThrows(PairProblem::class.java) { saved.requirePair(computer,UUID.randomUUID().toString()) }
        assertThrows(PairProblem::class.java) { saved.requirePair("desktop:" + "b".repeat(64),revision) }
        for ((key,value) in listOf(
            "agent" to "acp:claude","v" to "1","pairingId" to "not-a-pair","pairingRevision" to "expired",
            "key" to "codex/$key","instance" to "other","cwd" to "~","cwd" to "/project/../files",
            "mode" to "read-only","mode" to "bypassPermissions","model" to "secret\ntext",
            "submissions" to JSONArray().put(messageId).put(messageId),
            "submissions" to JSONArray().put(JSONObject.NULL),"submissions" to JSONArray().put("long".repeat(80)),
            "submissions" to JSONArray(List(251) { UUID.randomUUID().toString() }),
            "prompt" to "hidden","pending" to JSONObject(),"allowOnce" to true
        )) assertThrows(key,PairProblem::class.java) { DesktopAgentBookmark.fromJson(saved.toJson().put(key,value)) }
        for (field in obj.keys().asSequence()) {
            assertThrows(field,PairProblem::class.java) { DesktopAgentBookmark.fromJson(saved.toJson().apply { remove(field) }) }
        }
    }

    @Test fun firstClaudeInitResolvingAliasAllowsNextTurnButNeverSwitchesProviderOrConcreteModel() {
        for (initial in listOf(null,"default","unknown","sonnet")) {
            val chat = open(initial)
            val input = chat.begin("hello")
            chat.receive(frame(*events(input.id).toTypedArray()))
            chat.submitted(input,JSONObject().put("accepted",true))
            val state = chat.state.value
            assertEquals(chosen,state.model)
            assertTrue(state.notice.orEmpty().contains(chosen))
            assertEquals(listOf("hello","reply"),state.messages.map { it.text })
            assertFalse(state.busy)
            chat.verify(caps(chosen))
            chat.preflight("hello")
            assertEquals(initial,chat.bookmark(computer,revision).model)
            assertThrows(PairProblem::class.java) { chat.verify(caps(initial)) }
            assertThrows(PairProblem::class.java) { chat.receive(frame(ready())) }
            assertThrows(PairProblem::class.java) { chat.receive(frame(JSONObject().put("type","session.reset"))) }
        }
        for (initial in listOf("opus","claude-sonnet-4-5","vendor/sonnet","haiku","claude-3-7-sonnet","other")) {
            assertThrows(initial,PairProblem::class.java) { open(initial).receive(frame(ready())) }
        }
        for (actual in listOf("gpt","other-provider/claude-sonnet-4-6","claude-sonnet","sonnet","unknown")) {
            assertThrows(actual,PairProblem::class.java) { open().receive(frame(ready(actual))) }
        }
        assertFalse(DesktopAgentPolicy.resolves(DesktopAgent.CODEX,null,chosen))
    }

    @Test fun initMustBeFromSameSessionDirectoryAndConfirmedPermissionMode() {
        for (event in listOf(
            ready().put("sessionId",instance),ready().put("cwd","/other"),ready().apply { remove("permissionMode") },
            ready().put("permissionMode","bypassPermissions"),ready().put("mode","plan"),
            ready().put("synthetic",true),ready().put("provider","other"),ready().put("source","settings"),
            JSONObject().put("type","model.changed").put("model",chosen).put("source","settings"),
            JSONObject().put("type","session.reset").put("parentCallId","ignored")
        )) assertThrows(PairProblem::class.java) { open().receive(frame(event)) }
        val fresh = view("default").put("events",JSONArray().put(ready().put("cwd","/elsewhere")))
        assertThrows(PairProblem::class.java) { transcript().open(fresh) }
    }

    @Test fun restartOnlyRestoresOurConfirmedCompleteTurnsWithoutApprovalAndWithoutPrivateReasoning() {
        val owner = bookmark().next(messageId)
        val chat = transcript()
        chat.restore(owner,history())
        assertEquals(chosen,chat.state.value.model)
        assertNull(chat.state.value.pending)
        assertFalse(chat.state.value.canCancel)
        assertFalse(chat.state.value.busy)
        assertEquals(listOf("hello","reply"),chat.state.value.messages.map { it.text })
        assertThrows(PairProblem::class.java) { chat.cancellation() }
        chat.verify(caps(chosen))
        chat.preflight("hello")
        assertThrows(PairProblem::class.java) { chat.preflight("a".repeat(65537)) }
        // 本机写入消息号后连接丢失，主机从未收到。恢复时显式提醒，绝不伪造回音。
        val unknown = transcript()
        unknown.restore(owner.next(UUID.randomUUID().toString()),history())
        assertEquals(2,unknown.state.value.messages.size)
        assertTrue(unknown.state.value.notice.orEmpty().contains("未补发"))
    }

    @Test fun rejectChangedSessionHistoryPermissionsOrReceiptWithoutPublishingPartialHistory() {
        val owner = bookmark().next(messageId)
        fun mutated(change: (JSONArray) -> Unit) = history().apply { change(getJSONArray("events")) }
        for (invalid in listOf(
            history().put("instanceId",UUID.randomUUID().toString()),history().put("cwd","/other"),
            history().put("status","running"),history().put("activeTurn",JSONObject()),
            history().put("syntheticBypass",true),history().put("capabilities",caps("other")),
            history().put("capabilities",caps(chosen).put("permissions",false)),
            history().put("submissions",JSONArray().put(receipt(key))),
            history().put("submissions",JSONArray().put(receipt(messageId).put("state","unknown"))),
            history().put("submissions",JSONArray().put(receipt(messageId).apply {
                getJSONObject("result").put("dropped","false")
            })),
            history().put("submissions",JSONArray().put(receipt(messageId).put("placement","steer"))),
            mutated { it.getJSONObject(1).put("source","peer") },
            mutated { it.getJSONObject(1).put("id",key) },
            mutated { it.getJSONObject(2).put("cwd","/elsewhere") },
            mutated { it.put(JSONObject().put("type","session.reset")) },
            mutated { it.put(JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray().put("live"))) },
            mutated { it.put(JSONObject().put("type","pending.changed").put("items",JSONArray().put("other"))) },
            mutated { it.put(JSONObject().put("type","mode.changed").put("modeId","plan")) },
            mutated { it.put(ready()) },mutated { it.remove(4) },
            mutated { it.put(3,JSONObject().put("type","permission.request")
                .put("request",JSONObject().put("requestId",key).put("toolName","Read"))) }
        )) {
            val chat = transcript()
            assertThrows(Exception::class.java) { chat.restore(owner,invalid) }
            assertTrue(chat.state.value.messages.isEmpty())
            assertNull(chat.state.value.pending)
        }
    }

    @Test fun onlyExactLiveKeyWithKnownClientCountMatchesAndOtherSessionsCannotBeSelected() {
        val owner = bookmark().identity
        fun row() = view("default").put("clients",0)
        fun snapshot(vararg active: JSONObject) = DesktopHttp.Reply(200,emptyList(),
            JSONObject().put("v",1).put("live",JSONArray(active.toList())).toString())
        fun check(vararg active: JSONObject) = DesktopAgents.owner(snapshot(*active),owner,false,true)
        val other = JSONObject().put("key","private").put("title","private")
        check(other,row())
        DesktopAgents.owner(snapshot(other,row().put("clients",1)),owner,true,true)
        for (invalid in listOf(other,row().put("clients",true),row().put("clients","0"),
            row().put("clients",1),row().put("clients",-1),row().put("clients",JSONObject.NULL),
            row().put("instanceId",key),row().put("activeTurn",JSONObject()),row().put("backendId","other"))) {
            val refusal = assertThrows(PairProblem::class.java) { check(invalid) }
            assertFalse(refusal.message.orEmpty().contains("private"))
        }
        assertThrows(PairProblem::class.java) { check(row(),row()) }
        assertThrows(PairProblem::class.java) { DesktopAgents.owner(snapshot(row().put("clients",2)),owner,true,true) }
    }

    private fun DesktopAgentTranscript.started(): List<JSONObject> {
        val own = begin("hello")
        val events = events(own.id)
        submitted(own,JSONObject().put("accepted",true))
        receive(frame(events[0],events[1],events[2]).put("activeTurn",JSONObject().put("turn",1).put("turnToken",5)))
        return events
    }

    @Test fun unknownStopDisablesSendingAcrossTurnEndAndReconnectButDoesNotPreventFinish() {
        val result = JSONObject().put("type","turn.cancel.receipt").put("outcome","unknown")
            .put("target",JSONObject().put("instanceId",instance).put("turnToken",5))
        for (endFirst in listOf(false,true)) {
            val chat = open()
            val events = chat.started()
            val target = chat.cancellation()
            if (endFirst) chat.receive(frame(events.last()))
            chat.cancelled(target,result)
            if (!endFirst) chat.receive(frame(events.last()))
            assertFalse(chat.state.value.busy)
            assertTrue(chat.state.value.sendBlocked)
            assertTrue(chat.state.value.notice.orEmpty().contains("未确认停止"))
            assertThrows(PairProblem::class.java) { chat.begin("again") }
            assertEquals("claude/$key",chat.finish().text("key"))
        }
        val restored = transcript()
        restored.restore(bookmark().next(messageId),history().apply { getJSONArray("events").put(result) })
        assertTrue(restored.state.value.sendBlocked)
        assertThrows(PairProblem::class.java) { restored.preflight("retry") }
        assertEquals("claude/$key",restored.finish().text("key"))
    }

    @Test fun incorrectTurnOrTokenCannotCreateAnApproval() {
        for ((keyName,badValue) in listOf("turn" to 0,"turnToken" to 7)) {
            val chat = open()
            chat.started()
            val req = JSONObject().put("requestId",key).put("callId",instance).put("toolName","Read")
                .put("input",JSONObject().put("file_path","/workspace/test/file.txt"))
                .put("options",JSONArray("""[{"kind":"allow-once"},{"kind":"reject"}]"""))
            val permission = JSONObject().put("type","permission.request").put(keyName,badValue).put("request",req)
            val rejection = if (keyName == "turn") PairProblem::class.java else IllegalArgumentException::class.java
            assertThrows(rejection) {
                chat.receive(frame(permission).put("activeTurn",JSONObject().put("turn",1).put("turnToken",5)))
            }
            assertNull(chat.state.value.pending)
        }
    }

    @Test fun refusedAndDroppedInputsNeverCreateATurnOrPreventResumingAcceptedHistory() {
        val droppedId = UUID.randomUUID().toString()
        val owner = bookmark().next(messageId).next(droppedId)
        fun discarded(id: String = droppedId) = receipt(id).put("state","refused")
            .put("result",JSONObject().put("accepted",false).put("dropped",true).put("reason","untrusted"))
        fun snapshot(last: JSONObject = discarded()) = history().apply {
            getJSONArray("submissions").put(last)
            getJSONArray("events").put(receipt(droppedId).apply { put("state","received"); remove("result") })
                .put(discarded())
        }
        val chat = transcript()
        chat.restore(owner,snapshot())
        assertEquals(listOf("hello","reply"),chat.state.value.messages.map { it.text })
        assertTrue(chat.state.value.notice.orEmpty().contains("未补发"))
        assertFalse(chat.state.value.notice.orEmpty().contains("untrusted"))
        assertEquals("claude/$key",chat.finish().text("key"))
        for (bad in listOf(discarded(key),discarded(messageId),discarded().put("state","unknown"),
            discarded().apply { getJSONObject("result").remove("dropped") },
            discarded().apply { getJSONObject("result").put("dropped","true") },
            discarded().apply { getJSONObject("result").put("accepted",true) },
            discarded().put("error",JSONObject()), discarded().put("placement","steer"))) {
            assertThrows(PairProblem::class.java) { transcript().restore(owner,snapshot(bad)) }
        }
        for (event in listOf(receipt(droppedId),discarded(),events(droppedId)[0],events(droppedId)[1])) {
            val conflict = snapshot().apply { getJSONArray("events").put(event) }
            assertThrows(PairProblem::class.java) { transcript().restore(owner,conflict) }
        }
    }

    @Test fun runningJobsAndNestedAgentsBlockCloseWithoutNeedingAnInitialSnapshot() {
        for ((kind,id) in listOf("task" to "taskId","subagent" to "agentId")) {
            val chat = open()
            val events = chat.started()
            val begin = JSONObject().put("type","$kind.start").put(id,"work").put("background",true)
            if (kind == "subagent") begin.put("parentCallId","parent")
            val end = JSONObject().put("type","$kind.end").put(id,"work").put("status","completed")
            chat.receive(frame(begin,events.last()))
            assertTrue(chat.state.value.busy)
            assertThrows(PairProblem::class.java) { chat.finish() }
            assertThrows(PairProblem::class.java) { chat.begin("another") }
            chat.receive(frame(JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray()).put("parentCallId","nested")))
            assertTrue(chat.state.value.busy)
            chat.receive(frame(end))
            assertFalse(chat.state.value.busy)
            assertEquals("claude/$key",chat.finish().text("key"))
            val replay = history().apply { getJSONArray("events").put(begin) }
            assertThrows(PairProblem::class.java) { transcript().restore(bookmark().next(messageId),replay) }
            replay.getJSONArray("events").put(JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray()))
            val restored = transcript()
            restored.restore(bookmark().next(messageId),replay)
            assertFalse(restored.state.value.busy)
        }
    }

    @Test fun activeTerminalTaskIdsBlockOpeningAndClosingWithoutChangingWindowsApproval() {
        val active = JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray().put("live"))
        assertThrows(PairProblem::class.java) {
            transcript().open(view("default").put("events",JSONArray().put(active)))
        }
        val chat = open()
        chat.receive(frame(active))
        assertTrue(chat.state.value.busy)
        assertFalse(chat.state.value.canCancel)
        assertTrue(chat.state.value.notice.orEmpty().contains("后台任务"))
        assertThrows(PairProblem::class.java) { chat.finish() }
        chat.receive(frame(JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray())))
        assertFalse(chat.state.value.busy)
        assertNull(chat.state.value.notice)
        assertEquals("claude/$key",chat.finish().text("key"))
        val read = JSONObject().put("requestId",key).put("callId",instance).put("toolName","Read")
            .put("input",JSONObject().put("file_path","C:\\workspace\\demo.kt"))
            .put("options",JSONArray("""[{"kind":"allow-once"},{"kind":"reject"}]"""))
        assertFalse(DesktopAgentPolicy.prompt(who,"C:\\workspace",read,false).canAllow)
    }

    @Test fun workAppearingDuringOwnershipCheckCancelsOnlyTheUnsentOperation() {
        val tasks = listOf(
            JSONObject().put("type","task.start").put("taskId","fixture").put("background",true),
            JSONObject().put("type","subagent.start").put("agentId","fixture").put("background",true).put("parentCallId","nested"),
            JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray().put("fixture"))
        )
        val cleared = JSONObject().put("type","tasks.snapshot").put("taskIds",JSONArray())
        for (task in tasks) {
            for (closing in listOf(true,false)) {
                val chat = open()
                val pending = if (closing) { chat.finish(); null } else chat.begin("pending")
                // 电脑可以处于 idle 且没有 activeTurn，同时在后台执行任务。
                chat.receive(frame(task))
                chat.verify(caps("default"))
                if (pending == null) assertFalse(chat.mayFinish()) else assertFalse(chat.maySubmit(pending))
                assertTrue(chat.state.value.busy)
                assertTrue(chat.state.value.messages.isEmpty())
                assertFalse(chat.state.value.closed)
                chat.receive(frame(cleared))
                assertFalse(chat.state.value.busy)
                if (closing) {
                    chat.finish()
                    assertTrue(chat.mayFinish())
                } else {
                    val retry = chat.begin("retry")
                    assertNotEquals(pending!!.id,retry.id)
                    assertTrue(chat.maySubmit(retry))
                }
            }
        }
    }

    @Test fun lateUncertainCancellationRefusesTheUnsentMessageButAllowsExplicitFinish() {
        val chat = open()
        val current = chat.begin("pending")
        val target = JSONObject().put("instanceId",instance).put("turnToken",5)
        chat.receive(frame(JSONObject().put("type","turn.cancel.receipt").put("target",target).put("outcome","unknown")))
        assertFalse(chat.maySubmit(current))
        assertTrue(chat.state.value.sendBlocked)
        assertFalse(chat.state.value.busy)
        assertThrows(PairProblem::class.java) { chat.begin("retry") }
        chat.finish()
        assertTrue(chat.mayFinish())
    }

    @Test fun alreadyProcessedPermissionAndEndedTurnCannotReceiveLateControlWrites() {
        val chat = open()
        val rows = chat.started()
        val active = JSONObject().put("turn",1).put("turnToken",5)
        val read = JSONObject().put("requestId",key).put("callId",instance).put("toolName","Read")
            .put("input",JSONObject().put("file_path","$cwd/demo.kt"))
            .put("options",JSONArray("""[{"kind":"allow-once"},{"kind":"reject"}]"""))
        chat.receive(frame(JSONObject().put("type","permission.request").put("request",read)).put("activeTurn",active))
        val prompt = checkNotNull(chat.state.value.pending)
        chat.decision(prompt,true)
        assertTrue(chat.mayAnswer(prompt,true))
        chat.receive(frame(JSONObject().put("type","permission.settled").put("requestId",key)).put("activeTurn",active))
        assertFalse(chat.mayAnswer(prompt,true))
        assertNull(chat.state.value.pending)
        val target = chat.cancellation()
        assertTrue(chat.mayCancel(target))
        chat.receive(frame(rows.last()))
        assertFalse(chat.mayCancel(target))
        assertFalse(chat.state.value.busy)
        assertTrue(chat.maySubmit(chat.begin("next")))
    }

    private fun delta(text: String, attempt: String = "a", kind: String = "text") =
        JSONObject().put("type","assistant.delta").put("attemptId",attempt)
            .put("delta",JSONObject().put("kind",kind).put("text",text))
    private fun canonical(attempt: String = "a", text: String? = null) =
        JSONObject().put("type","assistant.message").put("attemptId",attempt).put("canonical",true)
            .put("turn",1).put("blocks",JSONArray().also { blocks ->
                if (text != null) blocks.put(JSONObject().put("type","text").put("text",text))
            })
    private fun end(kind: String) = JSONObject().put("type","turn.end").put("turn",1)
        .put("reason",JSONObject().put("kind",kind))
    private fun DesktopAgentTranscript.live(vararg rows: JSONObject) {
        receive(frame(*rows).put("activeTurn",JSONObject().put("turn",1).put("turnToken",5)))
    }

    @Test fun interruptedCanonicalTextKeepsItsStatusAcrossNextTurnAndReplay() {
        val partial = canonical(text = "半句").put("interrupted",true)
        val current = open()
        current.started()
        current.receive(frame(delta("无关流片段"),partial,end("aborted")))
        assertEquals("半句",current.state.value.messages.last().text)
        assertTrue(current.state.value.messages.last().interrupted)
        val next = current.begin("hello")
        current.submitted(next,JSONObject().put("accepted",true))
        val retry = events(next.id)
        current.receive(frame(retry.first().put("turn",2),retry[1].put("turn",2),
            retry[3].put("turn",2),retry.last().put("turn",2)))
        assertEquals(listOf("hello","半句","hello","reply"),current.state.value.messages.map { it.text })
        assertEquals(listOf(false,true,false,false),current.state.value.messages.map { it.interrupted })

        val view = history().put("events",JSONArray(events(messageId).take(3) +
            listOf(partial,end("aborted"))))
        val replay = transcript()
        replay.restore(bookmark().next(messageId),view)
        assertEquals(listOf("hello","半句"),replay.state.value.messages.map { it.text })
        assertEquals(listOf(false,true),replay.state.value.messages.map { it.interrupted })
    }

    @Test fun interruptedTextStaysTemporaryForThisWindowOnly() {
        for (reason in listOf("interrupted","aborted","error")) {
            val chat = open()
            chat.started()
            chat.live(JSONObject().put("type","assistant.attempt.start").put("attemptId","a"),
                delta("仅半句"),delta("不显示",kind = "reasoning"),delta("不显示",kind = "tool-args"))
            assertEquals("仅半句",chat.state.value.messages.last().text)
            val stop = if (reason == "aborted") chat.cancellation() else null
            // Claude 可能只返回空正文，随后单独通知本轮被打断。
            val finish = JSONObject().put("type","assistant.attempt.end").put("attemptId","a").put("outcome","committed")
            if (reason == "aborted") chat.live(canonical(),finish) else chat.live(canonical())
            chat.receive(frame(end(reason)))
            if (stop != null) chat.cancelled(stop,JSONObject().put("target",stop).put("outcome","confirmed"))
            val state = chat.state.value
            assertFalse(state.busy || state.canCancel)
            assertNull(state.pending)
            assertEquals(2,state.messages.size)
            assertTrue(state.messages.last().text.contains("未完成"))
            assertTrue(state.messages.last().text.endsWith("仅半句"))
            assertFalse(state.messages.last().text.contains("不显示"))
            assertFalse(chat.request().toString().contains("仅半句"))
            assertFalse(chat.bookmark(computer,revision).toJson().toString().contains("仅半句"))
            val next = chat.begin("hello")
            chat.submitted(next,JSONObject().put("accepted",true))
            val retry = events(next.id)
            chat.receive(frame(retry.first().put("turn",2),retry[1].put("turn",2),
                retry[3].put("turn",2),retry.last().put("turn",2)))
            assertEquals(listOf("hello","hello","reply"),chat.state.value.messages.map { it.text })
        }
    }

    @Test fun partialNeverAppearsFromReplayAndNeverOverridesACompletedAnswer() {
        val view = history().put("events",JSONArray(events(messageId).take(3) +
            listOf(delta("之前的流片段"),canonical(),end("aborted"))))
        val chat = transcript()
        chat.restore(bookmark().next(messageId),view)
        assertEquals(listOf("hello"),chat.state.value.messages.map { it.text })
        for (kind in listOf("aborted","completed","error")) {
            val current = open()
            current.started()
            current.receive(frame(delta("草稿"),canonical(),canonical("a","正式正文"),end(kind)))
            assertEquals(listOf("hello","正式正文"),current.state.value.messages.map { it.text })
        }
    }

    @Test fun failedFollowupShowsOnlyCurrentAttemptAfterCompletedMessages() {
        val chat = open()
        chat.started()
        val newer = JSONObject().put("type","assistant.attempt.start").put("attemptId","c").put("turn",1)
        chat.live(delta("先前流"),canonical("a","正式第一条"),delta("旧尝试","b"),newer)
        assertEquals(listOf("hello","正式第一条"),chat.state.value.messages.map { it.text })
        val other = delta("其他任务","child").put("parentCallId","other")
        chat.receive(frame(delta("新片段","c"),other,delta("上次尝试的迟到文字","b"),canonical("c"),end("error")))
        val text = chat.state.value.messages.map { it.text }
        assertEquals(listOf("hello","正式第一条"),text.take(2))
        assertEquals(3,text.size)
        assertTrue(text.last().contains("未完成") && text.last().endsWith("新片段"))
        assertFalse(text.last().contains("其他任务"))
    }

    @Test fun withdrawalExplicitEmptySuccessfulAndBlockedRepliesDoNotResurfaceText() {
        val withdrawn = JSONObject().put("type","assistant.attempt.end").put("attemptId","a").put("outcome","discarded")
        val next = JSONObject().put("type","assistant.attempt.start").put("attemptId","b")
        for (tail in listOf(
            listOf(withdrawn,delta("迟到的文字"),end("aborted")),
            listOf(canonical(),withdrawn,end("error")),
            listOf(canonical("a",""),end("error")),
            listOf(canonical("other"),end("error")),
            listOf(next,end("error")),
            listOf(delta("工具","b","tool-args"),end("error")),
            listOf(canonical(),end("completed")),
            listOf(canonical(),end("blocked")),
            listOf(end("error"),withdrawn)
        )) {
            val chat = open()
            chat.started()
            chat.receive(frame(delta("不可保留"),*tail.toTypedArray()))
            assertEquals(listOf("hello"),chat.state.value.messages.map { it.text })
        }
    }

    @Test fun disconnectMarksOnlyLastPublishedTextNeverPartiallyValidatedFrame() {
        val chat = open()
        chat.started()
        chat.live(JSONObject().put("type","assistant.attempt.start").put("attemptId","a"),delta("已展示"))
        assertThrows(IllegalStateException::class.java) {
            chat.live(delta("不应泄漏"),delta("另一轮").put("turn",3))
        }
        chat.stop("断开")
        val state = chat.state.value
        assertTrue(state.closed)
        assertEquals(2,state.messages.size)
        assertTrue(state.messages.last().text.contains("未完成"))
        assertTrue(state.messages.last().text.endsWith("已展示"))
        assertFalse(state.messages.last().text.contains("泄漏"))
    }
}
