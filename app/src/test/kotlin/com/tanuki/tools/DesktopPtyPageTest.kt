// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tools

import com.tanuki.host.net.*
import java.util.Base64
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 受控电脑按任意顺序回执，确认旧显示、旧写入和旧窗口不能影响新连接。 */
class DesktopPtyPageTest {
    private val tid = HostWireFixture.SESSION
    private val attachment = "surface-first"
    private fun row(state: String = "running", e: Int = 1, a: Int = 0, width: Int = 80) =
        JSONObject().put("terminalId",tid).put("state",state).put("epoch",e)
            .put("code","").put("cols",width).put("rows",24).put("floor",0).put("latest",0)
            .put("ack",a).put("createdAt",42).put("updatedAt",50)
    private fun frame(value: String, i: Int, a: Int = 0, e: Int = 1) = row(a=a,e=e).put("latest",i)
        .put("lost",false).put("next",i).put("more",false)
        .put("data",Base64.getEncoder().encodeToString(value.toByteArray()))
    private fun list(item: JSONObject) = JSONObject().put("terminals",JSONArray().put(item))

    private inner class Harness(
        scope: CoroutineScope, responder: suspend (HostCall) -> JSONObject,
    ) {
        var valid = true
        var visible = true
        val events = mutableListOf<Map<String,Any?>>()
        val calls = mutableListOf<HostCall>()
        private val api = DesktopPty("/synthetic",HostWireFixture.workspace,{valid}) {
            assertEquals(HostWireFixture.workspace,it.params.getString("workspaceId"))
            calls.add(it)
            responder(it)
        }
        val page = DesktopPtyPage(scope,"surface","desk",api,{visible}) {
            assertEquals("desk",it["desktopScope"])
            assertEquals("surface",it["page"])
            events.add(it)
        }
        suspend fun call(op: String, vararg more: Pair<String,Any?>, serial: String = attachment) =
            page.handle(op,mapOf("id" to tid,"attachment" to serial,*more))
        suspend fun enter() {
            call("terminals")
            call("attach")
        }
        suspend fun until(block: () -> Boolean) = withTimeout(2500) {
            while (!block()) delay(5)
        }
        suspend fun open() {
            enter()
            until { events.any { it["writable"] == true } }
        }
        suspend fun failed(block: suspend () -> Unit) {
            try { block(); fail("操作应已失效") } catch (_: HostFailure) {}
        }
    }
    private fun responsive(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(5500) { block() }
    }

    @Test fun approvalRequiresReadbackAndDisposalDoesNotKill() = responsive {
        var state = "pending"
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.request" -> row("pending",0)
                "terminal.list" -> list(row(state,0))
                "terminal.attach" -> row()
                "terminal.read" -> awaitCancellation()
                else -> error(call.method)
            }
        }
        h.call("create","cols" to 80,"rows" to 24)
        h.call("attach")
        h.until { h.events.isNotEmpty() }
        assertEquals(false,h.events.single()["writable"])
        assertEquals("pending",(h.events.single()["info"] as Map<*,*>)["state"])
        state = "running"
        h.until { h.events.any { it["writable"] == true } }
        h.page.suspendDisplay()
        h.failed { h.call("write","data" to "x") }
        h.page.close()
        assertEquals(listOf("terminal.request","terminal.list","terminal.attach","terminal.read"),
            h.calls.map { it.method })
    }

    @Test fun onlyMatchingFrameReleasesRead() = responsive {
        var reads = 0
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.list" -> list(row(e=0))
                "terminal.attach" -> row()
                "terminal.read" -> when (++reads) {
                    1 -> frame("第一帧",1)
                    2 -> frame("第二帧",2)
                    else -> awaitCancellation()
                }
                else -> error(call.method)
            }
        }
        h.open()
        h.until { h.events.last()["displaySequence"] == 1L }
        h.call("displayConsumed","displaySequence" to 1,serial="surface-old")
        h.call("displayConsumed","displaySequence" to 2)
        yield()
        assertEquals(1,reads)
        h.call("displayConsumed","displaySequence" to 1)
        h.until { h.events.last()["displaySequence"] == 2L }
        h.call("displayConsumed","displaySequence" to 1)
        yield()
        assertEquals(2,reads)
        assertEquals(listOf("第一帧","第二帧"),h.events.mapNotNull { it["data"] })
        h.page.close()
    }

    @Test fun staleReadMustNotLowerWriteAckOrTriggerRetransmission() = responsive {
        val allow = CompletableDeferred<Unit>()
        var reads = 0
        var writes = 0
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.list" -> list(row(e=0))
                "terminal.attach" -> row()
                "terminal.read" -> {
                    allow.await()
                    if (++reads != 1) awaitCancellation()
                    frame("输出",1)
                }
                "terminal.write" -> {
                    assertEquals(++writes,call.params.getInt("inputSeq"))
                    row(a=writes)
                }
                else -> error(call.method)
            }
        }
        h.open()
        h.call("write","data" to "a")
        allow.complete(Unit)
        h.until { h.events.last()["data"] == "输出" }
        h.call("write","data" to "b")
        assertEquals(2,writes)
        h.page.close()
    }

    @Test fun inputIsSerializedAndAnUncertainWriteDiscardsTheQueue() = responsive {
        val allow = CompletableDeferred<Unit>()
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.list" -> list(row(e=0))
                "terminal.attach" -> row()
                "terminal.read" -> awaitCancellation()
                "terminal.write" -> {
                    allow.await()
                    throw HostFailure("offline")
                }
                "terminal.resize" -> error("先前按键未确认，后续尺寸应丢弃")
                else -> error(call.method)
            }
        }
        h.open()
        val first = launch(start=CoroutineStart.UNDISPATCHED) { h.failed { h.call("write","data" to "a") } }
        val second = launch(start=CoroutineStart.UNDISPATCHED) { h.failed { h.call("resize","cols" to 100,"rows" to 24) } }
        allow.complete(Unit)
        joinAll(first,second)
        assertEquals("disconnected",h.events.last()["type"])
        assertEquals(1,h.calls.count { it.method == "terminal.write" })
        h.failed { h.call("write","data" to "c") }
        h.page.close()
    }

    @Test fun pendingInputIsRefusedWithoutDroppingApproval() = responsive {
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.list" -> list(row("pending",0))
                "terminal.close" -> row("closed",0)
                else -> error(call.method)
            }
        }
        h.enter()
        h.until { h.events.isNotEmpty() }
        h.failed { h.call("write","data" to "x") }
        assertEquals("snapshot",h.events.last()["type"])
        h.failed { h.call("close","pending" to false) }
        h.failed { h.call("close","pending" to true,serial="surface-old") }
        h.call("close","pending" to true)
        assertEquals(listOf("terminal.list","terminal.close"),h.calls.map { it.method })
        h.page.close()
    }

    @Test fun delayedReadCannotEmitForAnotherDeviceAfterSelectionChanged() = responsive {
        val allow = CompletableDeferred<Unit>()
        val h = Harness(this) { call ->
            when (call.method) {
                "terminal.list" -> list(row(e=0))
                "terminal.attach" -> row()
                "terminal.read" -> {
                    allow.await()
                    frame("迟到",1)
                }
                else -> error(call.method)
            }
        }
        h.open()
        h.valid = false
        allow.complete(Unit)
        yield()
        h.failed { h.call("close") }
        assertTrue(h.events.none { it["type"] == "output" })
        h.page.close()
    }
}
