// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopCareTest {
    private val sample = HostWireFixture
    private val me = sample.credential(agents = listOf("CODEX"),permissions = listOf("chat","install"))
    private val sid = sample.SESSION
    private val job = "519c29c7-a60d-4af3-8111-000000000001"
    private fun ask(action: String = "install") = HostCall("agents.request",JSONObject().put("action",action),"CODEX")

    private fun active(state: String = "pending") = JSONObject().put("jobId", job).put("agentId","CODEX")
        .put("action","install").put("createdAt",7).put("updatedAt",17).put("elapsedMs",10)
        .put("version","").put("previousVersion","").put("code","").put("state",state)

    private fun tools(pending: Any = JSONObject.NULL, installed: String = "") = JSONObject().put("agents",
        JSONArray().put(JSONObject().put("id","CODEX").put("name","Codex").put("available",true)
            .put("version","1.0.0").put("maintainable",true).put("managedVersion",installed).put("maintenance",pending)))

    @Test fun methodsRequireBothDeviceAndAgentAndRejectExtraOptions() = runBlocking {
        assertEquals("agents.request",HostProtocol.request(me,ask()).call.method)
        sample.failure("forbidden") { HostProtocol.request(sample.credential(),ask()) }
        sample.failure("forbidden") { HostProtocol.request(me,HostCall("agents.request",ask().params,"CLAUDE")) }
        sample.failure("invalid_request") { HostProtocol.request(me,ask("remove")) }
        sample.failure("invalid_request") { HostProtocol.request(me,ask().also { it.params.put("extra","x") }) }
        sample.failure("invalid_request") { HostProtocol.request(me,HostCall("agents.status",JSONObject().put("jobId","other"),"CODEX")) }
        for (name in listOf("agents.status","agents.cancel")) {
            HostProtocol.request(me,HostCall(name,JSONObject().put("jobId",job),"CODEX"))
        }
        for (name in listOf("session.archive","session.restore")) {
            val request = HostCall(name,JSONObject().put("expectedSeq",0),"CODEX",sid)
            HostProtocol.request(me,request)
            sample.failure("invalid_request") { HostProtocol.request(me,request.also { it.params.put("expectedSeq",-1) }) }
        }
        HostProtocol.request(me,HostCall("sessions.page",JSONObject().put("archived",true).put("limit",64).put("after",sid)))
        sample.failure("invalid_request") { HostProtocol.request(me,HostCall("sessions.page",JSONObject().put("archived","true"))) }
        sample.failure("invalid_request") { HostProtocol.request(me,HostCall("sessions.page",JSONObject().put("archived",true).put("limit",65))) }
    }

    @Test fun permissionLossAndOldHostCannotMakeToolsMutable() = runBlocking {
        val old = sample.credential(agents = listOf("CODEX"))
        assertFalse(old.inventory(tools(active()),true).single().maintainable)
        assertNull(old.inventory(tools(active()),true).single().install)
        assertNull(me.inventory(tools(active())).single().install)
        val readonly = me.inventory(tools(active(),"1.2.3")).single()
        assertFalse(readonly.maintainable)
        assertEquals("1.2.3",readonly.managedVersion)
        assertEquals("",old.inventory(tools(active(),"1.2.3"),true).single().managedVersion)
        assertTrue(me.inventory(tools(active()),true).single().install!!.active)
        sample.failure("protocol") { me.inventory(tools(active().put("agentId","CLAUDE")),true) }
        sample.failure("protocol") { me.inventory(tools(active("madeup")),true) }
        sample.failure("protocol") { me.inventory(tools(active(),"/other/dir"),true) }
        sample.failure("protocol") {
            val call = HostCall("agents.status",JSONObject().put("jobId",sid),"CODEX")
            HostProtocol.response(me,call,200,sample.reply(call,active()).toString().toByteArray())
        }
    }

    @Test fun unknownApprovalsAndStaleArchiveCannotPretendToComplete() = runBlocking {
        val result = sample.summary(4,"job").put("state","completed").put("archived",true)
        val edit = HostCall("session.archive",JSONObject().put("expectedSeq",4),"CODEX",sid)
        fun response(v: JSONObject) = HostProtocol.response(me,edit,200,sample.reply(edit,v).put("seq",4).toString().toByteArray())
        assertEquals(sid,response(result).get("sessionId"))
        sample.failure("protocol") { response(result.put("sessionId",job)) }
        sample.failure("protocol") { response(result.put("sessionId",sid).put("state","running")) }
        sample.failure("protocol") { response(result.put("state","completed").put("archived",false)) }
        val page = HostCall("sessions.page",JSONObject().put("archived",true))
        fun archived(rows: JSONArray) = HostProtocol.response(me,page,200,
            sample.reply(page,JSONObject().put("sessions",rows).put("next","").put("more",false)).toString().toByteArray())
        sample.failure("protocol") { archived(JSONArray().put(result)) }
        archived(JSONArray().put(result.put("archived",true)))
        sample.failure("protocol") { archived(JSONArray().put(result).put(result)) }
    }

    private class Pending(val call: HostCall,val done: CompletableDeferred<JSONObject> = CompletableDeferred())
    private val q = Channel<Pending>(Channel.UNLIMITED)

    @Test fun manualInstallRoundTripAndStaleCancel() = runBlocking {
        withTimeout(8_000L) {
            var list = me.inventory(tools(),true)
            val care = DesktopCare(this,me,{ c ->
                val p = Pending(c)
                q.send(p)
                p.done.await()
            },{list},{list = it},{emptyList()},{_,_ -> fail()},{},{})
            try {
                care.prepare(sample.paired().put("capabilities",JSONArray().put("install")))
                fun act(which: String) = mapOf("action" to which,"program" to "CODEX","nonce" to care.panel()["nonce"])
                val first = act("install")
                care.act(first)
                val pending = q.receive()
                assertEquals("agents.request",pending.call.method)
                assertTrue(runCatching { care.act(first) }.isFailure)
                pending.done.complete(active())
                while (care.panel()["busy"] == true) yield()
                assertTrue(runCatching { care.act(first) }.isFailure)
                assertTrue(runCatching { care.act(act("cancel") + ("jobId" to sid)) }.isFailure)
                care.act(act("cancel") + ("jobId" to job))
                val cancel = q.receive()
                assertEquals("agents.cancel",cancel.call.method)
                cancel.done.complete(active("cancelled"))
                val inventory = q.receive()
                assertEquals("host.agents",inventory.call.method)
                inventory.done.complete(tools(active("cancelled")))
                while (care.panel()["busy"] == true) yield()
                assertEquals("cancelled",list.single().install!!.state)
                assertTrue(q.tryReceive().isFailure)
            } finally { care.reset() }
        }
    }

    @Test fun archiveGuardPinsTheOriginalSessionUntilTheReceipt() = runBlocking {
        withTimeout(8_000L) {
            val result = sample.summary(4,"job").put("state","completed")
            val item = me.session(result)
            var candidates = emptyList<DesktopSession>()
            val care = DesktopCare(this,me,{ c ->
                val p = Pending(c)
                q.send(p)
                p.done.await()
            },{emptyList()},{},{candidates},{row,remove ->
                assertEquals(sid,row.id)
                candidates = if (remove) emptyList() else listOf(row)
            },{},{})
            try {
                care.prepare(sample.paired().put("sessionArchive",true))
                fun act(action: String) = mapOf("action" to action,"item" to sid,"program" to "CODEX",
                    "nonce" to care.panel()["nonce"],"expected" to 4)
                assertTrue(runCatching { care.act(act("archive")) }.isFailure)
                candidates = listOf(item)
                assertTrue(runCatching { care.act(act("archive") + ("expected" to 3)) }.isFailure)
                val first = act("archive")
                care.act(first)
                val pending = q.receive()
                assertEquals("session.archive",pending.call.method)
                assertFalse(care.acceptsRemoval(item.copy(id = job)))
                assertFalse(care.acceptsRemoval(item.copy(seq = 6L)))
                assertTrue(care.acceptsRemoval(item))
                assertTrue(care.writing(sid))
                pending.done.complete(result.put("archived",true))
                val list = q.receive()
                assertEquals("sessions.page",list.call.method)
                list.done.complete(JSONObject().put("sessions",JSONArray().put(result)).put("next","").put("more",false))
                while (care.panel()["busy"] == true) yield()
                assertFalse(care.writing(sid))
                assertTrue(candidates.isEmpty())
                assertEquals(1,(care.panel()["saved"] as List<*>).size)
                assertTrue(runCatching { care.act(first) }.isFailure)
                care.act(act("restore"))
                val restore = q.receive()
                assertEquals("session.restore",restore.call.method)
                restore.done.complete(result.put("archived",false))
                q.receive().done.complete(JSONObject().put("sessions",JSONArray()).put("next","").put("more",false))
                while (care.panel()["busy"] == true) yield()
                assertEquals(item,candidates.single())
                assertTrue((care.panel()["saved"] as List<*>).isEmpty())
                assertTrue(q.tryReceive().isFailure)
            } finally { care.reset() }
        }
    }
}
