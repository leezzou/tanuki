package com.tanuki.relay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DesktopAgentActionsTest {
    private val user = DesktopChatMessage(true,"问题")
    private val request = DesktopAgentPrompt("读取电脑文件","/project/src/demo.kt",true)

    private fun state(
        prompt: DesktopAgentPrompt? = null, busy: Boolean = prompt != null,
        row: DesktopChatMessage = user, text: String = "回复", closed: Boolean = false
    ) = DesktopChatState(listOf(row,DesktopChatMessage(false,text)),"model","default","/project",
        busy,busy,prompt,null,closed)

    private inner class Fixture(start: DesktopChatState = state()) {
        val current = MutableStateFlow(start)
        val calls = mutableListOf<String>()
        var wait: suspend () -> Unit = {}
        val actions = DesktopAgentActions(current,DesktopAgent.CLAUDE,
            { calls += "send:$it"; wait() },
            { prompt,allow -> assertSame(current.value.pending,prompt); calls += "answer:$allow"; wait() },
            { calls += "cancel"; wait() },
            { calls += "finish"; wait() })
        fun pending() = actions.snapshot()["pending"] as Map<*,*>
        fun ticket() = pending()["ticket"] as String
        fun cancelTicket() = actions.snapshot()["cancelTicket"] as String
        suspend fun run(method:String, vararg args: Pair<String,Any?>) = actions.run(method,mapOf(*args))
        suspend fun answer(ticket: String,allow: Boolean) =
            run("answer","ticket" to ticket,"allowOnce" to allow)
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue(failure is PairProblem)
        assertFalse(failure.toString().contains("private-value"))
        assertNull(failure?.cause)
    }

    @Test fun locallyRejectedPromptCanBeShortenedWithoutChangingSession() = runBlocking {
        val calls = mutableListOf<String>()
        val actions = DesktopAgentActions(MutableStateFlow(state()),DesktopAgent.CLAUDE,
            { calls += it },{ _,_ -> },{},{},{ pairRequire(it.length < 10,"请缩短提问") })
        rejected { actions.run("send", mapOf("text" to "a".repeat(15))) }
        assertTrue(calls.isEmpty())
        actions.run("send", mapOf("text" to "short"))
        assertEquals(listOf("short"),calls)
    }

    @Test fun incompleteReplyIsMarkedOnlyOnTheAffectedMessage() {
        val first = DesktopChatMessage(false,"半句",interrupted = true)
        val value = Fixture(state(row = first)).actions.snapshot()
        assertEquals(listOf(mapOf("user" to false,"text" to "半句","interrupted" to true),
            mapOf("user" to false,"text" to "回复")),value["messages"])
    }

    @Test fun snapshotUsesOnlyDeclaredFieldsAndKeepsTicketsStableWhileStreaming() {
        val f = Fixture(state(request))
        val value = f.actions.snapshot()
        assertEquals(setOf("agent","model","mode","cwd","busy","canCancel","cancelTicket",
            "messages","pending","notice","closed","sendBlocked"),value.keys)
        assertEquals("claude",value["agent"])
        assertEquals("default",value["mode"])
        assertEquals("model",value["model"])
        assertEquals("/project",value["cwd"])
        assertEquals(listOf(mapOf("user" to true,"text" to "问题"),mapOf("user" to false,"text" to "回复")),
            value["messages"])
        val ticket = f.ticket()
        val stop = f.cancelTicket()
        assertNotEquals(ticket,stop)
        assertEquals(mapOf("ticket" to ticket,"tool" to request.tool,"detail" to request.detail,
            "canAllow" to true),value["pending"])
        f.current.value = state(request,text = "更多回复")
        assertEquals(ticket,f.ticket())
        assertEquals(stop,f.cancelTicket())
    }

    @Test fun expiredPromptStaleCollectionAndOtherWindowsCannotGrant() = runBlocking {
        val first = state(request)
        val f = Fixture(first)
        val ticket = f.ticket()
        val other = Fixture(first)
        rejected { other.answer(ticket,true) }
        val newer = DesktopAgentPrompt(request.tool,request.detail,true)
        f.current.value = state(newer)
        rejected { f.answer(ticket,true) }
        val next = f.ticket()
        assertNotEquals(ticket,next)
        assertEquals(next,(f.actions.snapshot(first)["pending"] as Map<*,*>)["ticket"])
        rejected { f.answer(ticket,false) }
        rejected { f.answer(f.cancelTicket(),true) }
        f.answer(next,true)
        assertNull(f.actions.snapshot()["pending"])
        rejected { f.answer(next,true) }
        assertEquals(listOf("answer:true"),f.calls)
        assertTrue(other.calls.isEmpty())
    }

    @Test fun denyOnlyAndMalformedPayloadsNeverGrantOrLeakUnknownFields() = runBlocking {
        val f = Fixture(state(DesktopAgentPrompt("电脑权限申请",null,false)))
        val ticket = f.ticket()
        rejected { f.answer(ticket,true) }
        rejected { f.run("answer","ticket" to ticket,"allowOnce" to "false") }
        rejected { f.run("answer","ticket" to ticket,"allowOnce" to false,"path" to "private-value") }
        rejected { f.run("answer","ticket" to ticket) }
        rejected { f.run("cancel","ticket" to ticket) }
        rejected { f.run("finish") }
        rejected { f.run("send","text" to "private-value") }
        f.answer(ticket,false)
        assertEquals(listOf("answer:false"),f.calls)
    }

    @Test fun cancellationBindsTheConfirmedInputEvenIfTwoPromptsHaveTheSameText() = runBlocking {
        val f = Fixture(state(busy = true))
        val first = f.cancelTicket()
        f.current.value = state(busy = true,row = DesktopChatMessage(true,user.text))
        rejected { f.run("cancel","ticket" to first) }
        rejected { f.run("cancel") }
        val second = f.cancelTicket()
        assertNotEquals(first,second)
        f.run("cancel","ticket" to second)
        rejected { f.run("cancel","ticket" to second) }
        assertNull(f.actions.snapshot()["cancelTicket"])
        assertEquals(false,f.actions.snapshot()["canCancel"])
        assertEquals(listOf("cancel"),f.calls)
    }

    @Test fun onlyOrdinaryTextCanBeSentAndFinishingRetiresTheAdapter() = runBlocking {
        val f = Fixture()
        for (bad in listOf(null,17,"","/login"," !command","x".repeat(65537)))
            rejected { f.run("send","text" to bad) }
        rejected { f.run("send","text" to "ok","agent" to "codex") }
        rejected { f.run("install","program" to "private-value") }
        rejected { f.run("finish","key" to "private-value") }
        f.run("send","text" to "发送")
        rejected { f.run("send","text" to "发送") }
        f.current.value = state(text = "已回复")
        f.run("finish")
        rejected { f.run("finish") }
        rejected { f.run("send","text" to "重复") }
        assertEquals(listOf("send:发送","finish"),f.calls)
    }

    @Test fun rejectedFinishLeavesConnectedSessionAvailable() = runBlocking {
        val f = Fixture()
        f.wait = { throw PairProblem("后台任务正在运行") }
        rejected { f.run("finish") }
        assertEquals(false,f.actions.snapshot()["closed"])
        f.wait = {}
        f.current.value = state(busy = true)
        rejected { f.run("finish") }
        f.current.value = state()
        f.run("finish")
        assertEquals(true,f.actions.snapshot()["closed"])
        assertEquals(listOf("finish","finish"),f.calls)
    }

    @Test fun approvalIsConsumedBeforeSuspensionAndBeforeTransportFailure() = runBlocking {
        val f = Fixture(state(request))
        val ticket = f.ticket()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        f.wait = { entered.complete(Unit); resume.await(); throw PairProblem("private-value") }
        val first = async { rejected { f.answer(ticket,true) } }
        withTimeout(2000) { entered.await() }
        rejected { f.answer(ticket,false) }
        assertNull(f.actions.snapshot()["pending"])
        resume.complete(Unit)
        first.await()
        rejected { f.answer(ticket,true) }
        assertNull(f.actions.snapshot()["pending"])
        assertEquals(listOf("answer:true"),f.calls)
    }

    @Test fun cancellationCanReachAnActiveTurnWhileSubmissionWaitsForItsReceipt() = runBlocking {
        val f = Fixture()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        f.wait = { if (f.calls.last().startsWith("send:")) { entered.complete(Unit); resume.await() } }
        val sending = async { f.run("send","text" to "问题") }
        withTimeout(2000) { entered.await() }
        rejected { f.run("send","text" to "问题") }
        f.current.value = state(busy = true)
        f.run("cancel","ticket" to f.cancelTicket())
        resume.complete(Unit)
        sending.await()
        assertEquals(listOf("send:问题","cancel"),f.calls)
    }

    @Test fun closedConnectionClearsTicketsAndAllTransportErrorsAreSanitized() = runBlocking {
        val f = Fixture(state(request))
        val stop = f.cancelTicket()
        val old = f.ticket()
        f.current.value = state(request,closed = true)
        val snapshot = f.actions.snapshot()
        assertNull(snapshot["cancelTicket"])
        assertNull(snapshot["pending"])
        rejected { f.run("cancel","ticket" to stop) }
        rejected { f.answer(old,true) }
        rejected { f.run("finish") }
        val failed = Fixture()
        failed.wait = { throw IllegalStateException("private-value") }
        rejected { failed.run("send","text" to "提问") }
    }
}
