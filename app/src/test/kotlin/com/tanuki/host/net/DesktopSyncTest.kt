// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 用受控的先后顺序让短请求与长轮询交错，全部使用合成的回执和任务。 */
class DesktopSyncTest {
    private val sample = HostWireFixture
    private val identity = sample.credential(agents = listOf("CODEX"))

    private class Pending(val call: HostCall, val done: CompletableDeferred<JSONObject> = CompletableDeferred())
    private inner class Connection : HostWire {
        val lists = Channel<Pending>(Channel.UNLIMITED)
        val tasks = Channel<Pending>(Channel.UNLIMITED)
        val history = Channel<Pending>(Channel.UNLIMITED)
        var sends = 0
        var reads = 0
        val memory = object : DesktopObserver {
            override fun unread(host: DesktopHost,row: DesktopSession) = true
            override fun read(host: DesktopHost,row: DesktopSession) { reads++ }
        }
        override suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential = error("测试不配对")
        override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
            check(device === identity)
            val queue = when (call.method) {
                "host.info" -> return sample.paired()
                "host.agents" -> return JSONObject().put("agents", JSONArray().put(JSONObject()
                    .put("id","CODEX").put("name","Codex").put("available",true).put("version","1.0.0")))
                "sessions.list" -> lists
                "task.send" -> { sends++; tasks }
                "session.events" -> history
                "approval.respond", "session.close" -> tasks
                else -> error("没有授权")
            }
            val request = Pending(call)
            queue.send(request)
            return request.done.await()
        }
    }
    private fun index(row: JSONObject, marker: String) =
        JSONObject().put("sessions", JSONArray().put(row)).put("cursor", marker.repeat(64))

    private fun answer(call: HostCall, task: String, last: Int): JSONObject {
        val rows = JSONArray()
        for (i in (call.seq.toInt() + 1)..last) {
            val type = listOf("", "user", "delta", "complete")[i]
            val data = if (i < 3) JSONObject().put("text","合成文本") else JSONObject()
            rows.put(sample.reply(call).removeResult().put("taskId",task).put("id","row-$i")
                .put("at",i).put("seq",i).put("type",type).put("data",data))
        }
        return JSONObject().put("events",rows).put("latest",last).put("more",false)
    }

    private fun JSONObject.removeResult() = apply { remove("result") }

    private fun exercise(block: suspend Connection.(DesktopHost) -> Unit) = runBlocking {
        withTimeout(8_000L) {
            val wire = Connection()
            val host = DesktopHost(this, identity, wire, { true }, {}, wire.memory)
            try {
                host.resume()
                wire.lists.receive().done.complete(index(sample.summary(),"0"))
                while (!host.connected()) { check(host.phase != "blocked"); yield() }
                host.focus(sample.SESSION, false)
                wire.block(host)
            } finally { host.close() }
        }
    }

    private fun DesktopHost.send() {
        act(panel() + mapOf("op" to "send", "text" to "测试"))
    }

    @Test fun replyLostNeverResubmitsAndHistoryConfirmsTheSameTask() = exercise { host ->
        val initial = lists.receive()
        host.send()
        val delivery = tasks.receive()
        val task = delivery.call.taskId
        assertEquals(0, delivery.call.params.getInt("expectedSeq"))
        delivery.done.completeExceptionally(HostFailure("offline"))
        val reload = lists.receive()
        assertEquals(true, host.panel()["uncertain"])
        assertEquals("测试",host.panel()["draft"])
        assertTrue(runCatching { host.send() }.isFailure)
        initial.done.complete(index(sample.summary(),"0"))
        reload.done.complete(index(sample.summary(3,task).put("state","completed"),"3"))
        val fetch = history.receive()
        fetch.done.complete(answer(fetch.call,task,3))
        while (host.panel()["loaded"] != true) yield()
        assertEquals("completed", host.current?.status)
        assertEquals("", host.panel()["draft"])
        assertEquals(false, host.panel()["uncertain"])
        assertEquals(1,sends)
    }

    @Test fun multilinePastedTextReplaysAfterLostReply() = exercise { host ->
        val initial = lists.receive()
        val pasted = "第一行\u0085第二行"
        host.act(host.panel() + mapOf("op" to "send", "text" to pasted))
        val delivery = tasks.receive()
        val task = delivery.call.taskId
        assertEquals(0, delivery.call.params.getInt("expectedSeq"))
        delivery.done.completeExceptionally(HostFailure("offline"))
        val reload = lists.receive()
        assertEquals(true, host.panel()["uncertain"])
        assertEquals(pasted, delivery.call.params.getString("text"))
        assertEquals(pasted,host.panel()["draft"])
        assertTrue(runCatching { host.send() }.isFailure)
        initial.done.complete(index(sample.summary(),"0"))
        reload.done.complete(index(sample.summary(3,task).put("state","completed"),"3"))
        val fetch = history.receive()
        val reply = answer(fetch.call,task,3)
        reply.getJSONArray("events").getJSONObject(0).getJSONObject("data").put("text",pasted)
        fetch.done.complete(reply)
        while (host.panel()["loaded"] != true) { check(host.phase != "blocked"); yield() }
        assertTrue(host.panel()["messages"].toString().contains("第二行"))
        assertEquals("completed", host.current?.status)
        assertEquals("", host.panel()["draft"])
        assertEquals(false, host.panel()["uncertain"])
        assertEquals(1,sends)
    }

    @Test fun slowerRefreshAfterNewerDirectoryMustNotBlockAComputer() = exercise { host ->
        val pending = lists.receive()
        host.send()
        val delivery = tasks.receive()
        val task = delivery.call.taskId
        val active = sample.summary(1,task)
        delivery.done.complete(active)
        val reload = lists.receive()
        pending.done.complete(index(sample.summary(),"0"))
        val newPoll = lists.receive()
        newPoll.done.complete(index(sample.summary(3,task).put("state","completed"),"3"))
        while (host.current?.seq != 3L) yield()
        reload.done.complete(index(active,"1"))
        val fetch = history.receive()
        fetch.done.complete(answer(fetch.call,task,3))
        while (!host.connected() || host.panel()["loaded"] != true) {
            assertNotEquals("blocked",host.phase)
            yield()
        }
        assertEquals("completed",host.current?.status)
        assertEquals(1,sends)
    }

    @Test fun oldForegroundAndMismatchedConversationCannotInjectATask() = exercise { host ->
        val old = host.panel() + mapOf("op" to "send","text" to "草稿")
        host.leave()
        host.focus(sample.SESSION,false)
        assertTrue(runCatching { host.act(old) }.isFailure)
        val draft = host.panel() + mapOf("op" to "send","text" to "草稿")
        for ((key,value) in listOf("task" to "other","agent" to "CLAUDE","seq" to 1L,"session" to "other")) {
            assertTrue(runCatching { host.act(draft + (key to value)) }.isFailure)
        }
        assertEquals(0,sends)
    }

    private suspend fun Connection.longHistory(host: DesktopHost, waiting: Boolean, ended: Boolean = false) {
        val task = "reply"
        val item = sample.summary(181, task).put("state",if (waiting) "waiting" else "completed")
            .put("closed",ended).put("requiresNewSession",ended)
        if (waiting) item.put("approval",JSONObject().put("approvalId","ask-latest")
            .put("type","approval").put("title","本轮操作"))
        lists.receive().done.complete(index(item,"a"))
        val pending = history.receive()
        val events = JSONArray()
        for (seq in 1..181) {
            val type = when {
                seq == 1 -> "user"
                seq != 181 -> "delta"
                waiting -> "approval"
                else -> "complete"
            }
            val data = JSONObject().put("text","合成内容").put("title","本轮操作")
            events.put(sample.reply(pending.call).removeResult().put("taskId",task).put("id","entry-$seq")
                .put("seq",seq).put("at",seq).put("type",type).put("data",data))
        }
        pending.done.complete(JSONObject().put("events",events).put("more",false).put("latest",181))
        while (host.panel()["loaded"] != true) { assertTrue(host.connected());yield() }
        host.act(host.panel() + mapOf("op" to "older","first" to 2L))
        assertEquals(false,(host.panel()["messages"] as Map<*,*>)["latest"])
    }

    @Test fun olderWindowRejectsCurrentSendAndSessionClose() = exercise { host ->
        longHistory(host,false)
        assertTrue(runCatching { host.send() }.isFailure)
        assertTrue(runCatching { host.act(host.panel() + ("op" to "close")) }.isFailure)
        assertEquals(0,sends)
        host.act(host.panel() + ("op" to "newest"))
        host.send()
        assertEquals("task.send",tasks.receive().call.method)
    }

    @Test fun olderWindowCannotDecideANewerApprovalOrMarkTheConversationRead() = exercise { host ->
        longHistory(host,true)
        val pending = host.panel() + ("approval" to "ask-latest")
        for (decision in listOf("approve","deny")) {
            assertTrue(runCatching { host.act(pending + ("op" to decision)) }.isFailure)
        }
        host.markRead(sample.SESSION,181)
        assertEquals(0,reads)
        host.act(host.panel() + ("op" to "newest"))
        host.markRead(sample.SESSION,181)
        assertEquals(1,reads)
        val grant = host.panel() + mapOf("approval" to "ask-latest","op" to "approve")
        assertTrue(runCatching { host.act(grant + ("seq" to 179L)) }.isFailure)
        host.act(grant)
        assertEquals("approval.respond",tasks.receive().call.method)
    }

    @Test fun onlyAnExactDiscardOnTheClosedSessionCanRemoveTheDraft() = exercise { host ->
        val space = "   "
        host.act(host.panel() + mapOf("op" to "draft","text" to space))
        fun discard(text: String) = host.act(host.panel() + mapOf("op" to "discardDraft","text" to text))
        assertTrue(runCatching { discard(space) }.isFailure)
        longHistory(host,false,true)
        assertTrue(runCatching { discard(space) }.isFailure)
        host.act(host.panel() + ("op" to "newest"))
        assertTrue(runCatching { discard("") }.isFailure)
        assertEquals(space,host.panel()["draft"])
        discard(space)
        assertEquals("",host.panel()["draft"])
        assertTrue(runCatching { discard(space) }.isFailure)
        assertEquals(0,sends)
    }

    @Test fun closingAndArchivingStaySeparate() {
        val state = sample.summary(3,"completed-task").put("state","completed")
            .put("closed",true).put("requiresNewSession",true)
        val frame = identity.session(state).row("/project",false)
        assertEquals(false,frame["archived"])
        assertEquals(true,frame["closed"])
    }
}
