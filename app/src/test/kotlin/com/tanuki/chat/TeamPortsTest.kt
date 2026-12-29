// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.host.net.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TeamPortsTest {
    /** 原生发送只排队，电脑可能在用户操作之后才返回任务号。 */
    private fun pendingTurn(mode: String) = runBlocking {
        withTimeout(8_000) {
            val sample = HostWireFixture
            val identity = sample.credential(agents = listOf("CODEX"))
            val received = CompletableDeferred<HostCall>()
            val receipt = CompletableDeferred<JSONObject>()
            var latest = sample.summary()
            val calls = mutableListOf<HostCall>()
            val wire = object : HostWire {
                override suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential =
                    error("不允许改配对")

                override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
                    check(device === identity)
                    return when (call.method) {
                        "host.info" -> sample.paired()
                        "host.agents" -> JSONObject().put("agents",JSONArray().put(JSONObject()
                            .put("id","CODEX").put("name","Codex").put("version","1.0").put("available",true)))
                        "sessions.list" -> {
                            if (call.params.has("cursor")) awaitCancellation()
                            JSONObject().put("sessions",JSONArray().put(latest)).put("cursor","a".repeat(64))
                        }
                        "task.send" -> {
                            calls.add(call)
                            check(received.complete(call))
                            receipt.await()
                        }
                        "task.cancel" -> {
                            calls.add(call)
                            check(call.taskId == received.await().taskId && call.sessionId == sample.SESSION)
                            latest = sample.summary(2,call.taskId).put("state","cancelled")
                            latest
                        }
                        "session.events" -> JSONObject().put("events",JSONArray()).put("latest",0).put("more",false)
                        else -> error("未授权操作")
                    }
                }
            }
            lateinit var team: TeamControl
            val host = DesktopHost(this,identity,wire,{ true },{ team.refresh() })
            team = TeamControl(this,{ host.sessions.map { host.teamPort(it) } },{})
            host.teamBusy = { team.occupied(host.teamPeer(it)) }
            suspend fun action(op: String, vararg args: Pair<String,Any?>) {
                team.action(mapOf("op" to op,"revision" to team.frame()["revision"],*args)) {}
            }
            suspend fun tick() { repeat(12) { yield() } }
            try {
                host.resume()
                while (!host.connected()) { check(host.phase != "blocked"); yield() }
                val peer = host.teamPeer(host.sessions.single())
                action("preview","goal" to "一个问题","phase" to "work","picks" to listOf(mapOf("id" to peer.id)))
                val preview = team.frame()["preview"] as Map<*,*>
                action("confirm","token" to preview["token"],"independent" to emptyList<Any>())
                val sent = received.await()
                val phase = (team.frame()["phases"] as List<*>).single() as Map<*,*>
                val run = ((phase["entries"] as List<*>).single() as Map<*,*>)["runId"]
                if (mode == "cancel" || mode == "other") {
                    action("leave","id" to peer.id)
                    tick()
                    assertEquals(listOf("task.send"),calls.map { it.method })
                    latest = sample.summary(1,if (mode == "other") java.util.UUID.randomUUID().toString() else sent.taskId)
                    receipt.complete(latest)
                    tick()
                    if (mode == "other") {
                        assertEquals(listOf("task.send"),calls.map { it.method })
                        assertTrue(team.active)
                    } else {
                        assertEquals(listOf("task.send","task.cancel"),calls.map { it.method })
                        assertFalse(team.active)
                    }
                } else {
                    receipt.completeExceptionally(HostFailure("offline"))
                    tick()
                    host.focus(sample.SESSION,false)
                    tick()
                    assertEquals(true,host.panel()["uncertain"])
                    assertEquals(emptyList<String>(),team.frame()["releasable"])
                    host.act(host.panel() + ("op" to "acknowledge"))
                    tick()
                    assertTrue(team.active && team.occupied(peer))
                    assertEquals(listOf(run),team.frame()["releasable"])
                    assertTrue(runCatching { action("release","id" to peer.id,"runId" to run) }.isFailure)
                    suspend fun release() = action("release","id" to peer.id,"runId" to run,"verified" to true)
                    if (mode == "late") {
                        host.focus(null,true)
                        latest = sample.summary(1,sent.taskId)
                        host.act(host.panel() + ("op" to "refresh"))
                        while (host.sessions.singleOrNull()?.task != sent.taskId) { check(host.phase != "blocked"); yield() }
                        tick()
                        assertTrue(runCatching { release() }.isFailure)
                        assertEquals(emptyList<String>(),team.frame()["releasable"])
                        assertTrue(team.active)
                    } else {
                        release()
                        assertFalse(team.active)
                    }
                    assertEquals(listOf("task.send"),calls.map { it.method })
                }
            } finally { host.close() }
        }
    }

    @Test fun leavingBeforeDeliveryReceiptCancelsExactlyThatTurn() = pendingTurn("cancel")
    @Test fun anUnrelatedReceiptNeverReceivesCancellation() = pendingTurn("other")
    @Test fun reviewedMissingDeliveryStillNeedsExplicitRelease() = pendingTurn("missing")
    @Test fun aLateMatchingTaskBlocksManualRelease() = pendingTurn("late")

    /** 电脑重启后保留上轮任务，但 CLI 尚未报告模型。所有请求只走内存夹具。 */
    @Test fun restartedDesktopPinsOnlyTheAcknowledgedTaskAndReadsItsLastReply() = runBlocking {
        withTimeout(8_000) {
            val sample = HostWireFixture
            val identity = sample.credential(agents = listOf("CODEX"))
            val previousTask = "16161616-3456-4111-8111-161616161616"
            val previous = sample.summary(3,previousTask).put("state","completed")
            val send = CompletableDeferred<HostCall>()
            val receipt = CompletableDeferred<JSONObject>()
            val wire = object : HostWire {
                override suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential =
                    error("不得重新配对")

                override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
                    check(device === identity)
                    return when (call.method) {
                        "host.info" -> sample.paired()
                        "host.agents" -> JSONObject().put("agents",JSONArray().put(JSONObject()
                            .put("id","CODEX").put("name","Codex").put("version","1.0").put("available",true)))
                        "sessions.list" -> {
                            if (call.params.has("cursor")) awaitCancellation()
                            val row = if (receipt.isCompleted) receipt.await() else previous
                            JSONObject().put("sessions",JSONArray().put(row)).put("cursor","a".repeat(64))
                        }
                        "task.send" -> {
                            assertEquals(3,call.params.getInt("expectedSeq"))
                            check(send.complete(call))
                            receipt.await()
                        }
                        "session.events" -> {
                            assertEquals(3L,call.seq)
                            val rows = JSONArray()
                            listOf("user","delta","complete").forEachIndexed { i,type ->
                                val seq = 4+i
                                val data = JSONObject()
                                if (type != "complete") data.put("text",if (i == 0) "问题" else "第二轮汇总")
                                val event = sample.reply(call).apply { remove("result") }
                                rows.put(event.put("taskId",send.await().taskId).put("id","row-$seq")
                                    .put("at",seq).put("seq",seq).put("type",type).put("data",data))
                            }
                            JSONObject().put("events",rows).put("latest",6).put("more",false)
                        }
                        else -> error("超出本轮范围")
                    }
                }
            }
            lateinit var team: TeamControl
            val host = DesktopHost(this,identity,wire,{ false },{ team.refresh() })
            fun port() = host.teamPort(host.sessions.single())
            team = TeamControl(this,{ host.sessions.map { host.teamPort(it) } },{})
            try {
                host.resume()
                while (!host.connected()) { check(host.phase != "blocked"); yield() }
                val peer = port().peer
                assertTrue(peer.followsDesktopModel)
                assertEquals("跟随电脑设置",peer.model)
                team.action(mapOf("op" to "preview","revision" to 0L,"goal" to "问题","phase" to "work",
                    "picks" to listOf(mapOf("id" to peer.id)))) {}
                val preview = team.frame()["preview"] as Map<*,*>
                team.action(mapOf("op" to "confirm","token" to preview["token"],"independent" to emptyList<Any>())) {}
                val turn = send.await().taskId
                assertEquals(turn,port().peer.turn)
                assertEquals(previousTask,port().desktopTask)
                receipt.complete(sample.summary(6,turn).put("state","completed").put("model","desktop-model"))
                while (team.active) { check(host.phase != "blocked"); yield() }
                assertEquals(turn,port().desktopTask)
                assertFalse(port().peer.followsDesktopModel)
                val phase = (team.frame()["phases"] as List<*>).single() as Map<*,*>
                val entry = (phase["entries"] as List<*>).single() as Map<*,*>
                assertEquals("done",entry["state"])
                assertEquals("desktop-model",entry["model"])
                assertEquals("第二轮汇总",entry["answer"])
                assertEquals(true,entry["shareable"])
                sample.checkRedacted(team.frame().toString())
            } finally { host.close() }
        }
    }
}
