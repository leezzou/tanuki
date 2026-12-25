package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentDeliveryTest {
    private val binding = ChannelBinding("qa","v1","test",AgentProgram.QWEN,false)
    private fun thread() = AgentThread(AgentProgram.QWEN).apply {
        connection = "fixture"
        channel = binding
        update(mapOf("type" to "ready"))
        draft = "  保留原文  "
        edit = 7
    }

    @Test fun rejectionBeforeDispatchNeverCreatesTitleOrMessage() {
        val t = thread()
        t.continuation = "before"
        t.stageSend(t.draft)
        assertTrue(t.running)
        assertTrue(t.checkingAccess)
        assertTrue(t.history.isEmpty())
        assertEquals(t.program.title,t.title)
        t.failSend("渠道已暂停")
        assertEquals("before",t.continuation)
        assertEquals("  保留原文  ",t.frame()["draft"])
        assertFalse(t.running)
        assertEquals(0,t.history.size)
        assertTrue(t.frame()["agentChannelBlocked"] == true)
        assertEquals("渠道已暂停",t.frame()["modelStatus"])
        assertEquals("",t.frame()["currentModel"])
    }

    @Test fun provisionalRowNeverEntersHistoryUntilChannelIsAuthorized() {
        val t = thread()
        t.continuation = "before"
        t.stageSend(t.draft)
        t.dispatchPrompt()
        assertTrue(t.history.isEmpty())
        assertEquals("",t.frame()["draft"])
        val preview = (t.frame()["history"] as List<*>).single() as Map<*,*>
        assertEquals("保留原文",preview["text"])
        assertEquals("",t.archiveSession)
        t.update(mapOf("type" to "authorized"))
        t.update(mapOf("type" to "authorized"))
        assertEquals(t.history.single()["seq"],preview["seq"])
        assertEquals("保留原文",t.history.single()["text"])
        assertEquals("保留原文",t.title)
        assertEquals("",t.draft)
        assertEquals("before",t.archiveSession)
        t.update(mapOf("type" to "chunk","text" to "已送到"))
        t.update(mapOf("type" to "error","reason" to "channel"))
        assertEquals(2,t.history.size)
        assertTrue(t.history.last()["interrupted"] == true)
    }

    @Test fun noPromptOrSessionReplayAfterDenialDuringStartup() {
        val t = thread()
        t.begin("旧问题")
        t.update(mapOf("type" to "chunk","text" to "旧回复"))
        t.update(mapOf("type" to "done"))
        t.continuation = "old-session"
        t.stageSend(t.draft)
        t.dispatchPrompt()
        t.update(mapOf("type" to "error","reason" to "channel"))
        assertEquals(listOf("旧问题","旧回复"),t.history.map { it["text"] })
        assertEquals("  保留原文  ",t.frame()["draft"])
        assertEquals("",t.continuation)
        assertFalse(t.running)
        assertEquals("旧问题",t.title)
    }

    @Test fun newerDraftAndParallelComposersAreNotCleared() {
        for (granted in listOf(true,false)) {
            val t = thread()
            t.stageSend(t.draft)
            t.dispatchPrompt()
            t.edit++
            t.draft="新输入"
            if (granted) t.update(mapOf("type" to "authorized"))
            t.endConnection()
            assertEquals("新输入",t.draft)
            assertEquals(if (granted) 1 else 0,t.history.size)
        }
        val t = thread()
        t.stageSend("协作问题",false)
        t.dispatchPrompt()
        t.update(mapOf("type" to "authorized"))
        assertEquals("  保留原文  ",t.draft)
        assertEquals("协作问题",t.history.single()["text"])
    }

    @Test fun closeWhileCheckingLeavesARealDraftOnly() {
        val t = thread()
        t.stageSend(t.draft)
        val marker=t.marker
        t.endConnection()
        assertFalse(t.running)
        assertFalse(t.checkingAccess)
        assertNotEquals(marker,t.marker)
        assertTrue(t.history.isEmpty())
        assertEquals("保留原文",t.draftHint)
        assertEquals("",t.continuation)
    }

    @Test fun disconnectDoesNotConfuseCheckingDispatchAndAuthorizedPrompts() {
        for (phase in listOf("checking", "dispatched", "authorized")) {
            val t = thread()
            val owner = kotlinx.coroutines.Job()
            t.job = owner
            t.continuation = "before"
            t.stageSend(t.draft)
            if (phase != "checking") t.dispatchPrompt()
            if (phase == "authorized") t.update(mapOf("type" to "authorized"))
            assertTrue(t.finishConnection(owner, null))
            assertFalse(t.running || t.live || t.checkingAccess)
            assertEquals(0, t.response)
            assertEquals(if (phase == "checking") "before" else "", t.archiveSession)
            if (phase == "authorized") {
                assertEquals("保留原文", t.history.single()["text"])
                assertEquals("", t.draft)
            } else {
                assertTrue(t.history.isEmpty())
                assertEquals("  保留原文  ", t.draft)
            }
            owner.complete()
        }
    }

    @Test fun idleDisconnectRetainsSuccessfulContinuationAndNeverChangesCompletedText() {
        val t = thread()
        val owner = kotlinx.coroutines.Job()
        t.job = owner
        t.begin("已完成")
        t.update(mapOf("type" to "session", "id" to "previous"))
        t.update(mapOf("type" to "chunk", "text" to "完整回答"))
        t.update(mapOf("type" to "done"))
        val expected = t.history.toList()
        assertTrue(t.finishConnection(owner, null))
        assertEquals(expected, t.history)
        assertEquals("previous", t.archiveSession)
        assertEquals(1, t.response)
        owner.complete()
    }

    @Test fun closingThePoolSealsVisibleOutputBeforeTheDelayedReaderExits() {
        val t = thread()
        val owner = kotlinx.coroutines.Job()
        t.job = owner
        t.continuation = "incomplete"
        t.stageSend(t.draft)
        t.dispatchPrompt()
        t.update(mapOf("type" to "authorized"))
        t.update(mapOf("type" to "chunk", "text" to "已显示"))
        t.edit++
        t.draft = "新输入"
        t.endConnection()
        assertEquals("", t.archiveSession)
        assertEquals("新输入", t.draft)
        val before = AgentArchive.transcript(t.history, 65536, archive = true)
        assertEquals(true, before.getJSONObject(1).getBoolean("interrupted"))
        assertTrue(t.finishConnection(owner, null) { fail("已关闭的进程不能重复写盘") })
        assertEquals(before.toString(), AgentArchive.transcript(t.history, 65536, archive = true).toString())
    }

    @Test fun earlyStopKeepsConnectionAndDoesNotConsumeNewAttempt() {
        val t=thread()
        t.stageSend(t.draft)
        val attempt=t.attempt
        assertTrue(t.stopChecking())
        assertFalse(t.running)
        assertTrue(t.live)
        assertTrue(t.history.isEmpty())
        t.stageSend(t.draft)
        assertEquals(attempt+1,t.attempt)
        t.dispatchPrompt()
        assertFalse(t.stopChecking())
        t.update(mapOf("type" to "done","reason" to "cancelled"))
        assertTrue(t.history.isEmpty())
        assertEquals("  保留原文  ",t.draft)
    }

    @Test fun unmanagedProgramAndTrustPromptKeepExistingBehavior() {
        val t = thread()
        t.channel=null
        t.stageSend(t.draft)
        assertEquals("保留原文",t.history.single()["text"])
        assertEquals("",t.draft)
        assertFalse(t.checkingAccess)
        val g=AgentThread(AgentProgram.GEMINI)
        g.connection="fresh"
        g.channel=binding.copy(agent=AgentProgram.GEMINI)
        g.update(mapOf("type" to "ready"))
        g.stageSend("检查项目")
        g.dispatchPrompt()
        g.update(mapOf("type" to "error","reason" to "workspaceTrust"))
        assertEquals("检查项目",g.trustRetry(g.marker))
        assertEquals(1,g.history.size)
    }

    @Test fun directPipeFailureRestoresTheOriginalOnlyIfTheComposerIsUntouched() {
        for (edited in listOf(false, true)) {
            val t = thread()
            t.channel = null
            val message = t.draft
            val revision = t.edit
            t.stageSend(message)
            if (edited) t.edit++
            t.failSend("", message, revision)
            assertEquals(if (edited) "" else message, t.draft)
            assertFalse(t.running)
        }
    }

    @Test fun oldArchiveKeepsDraftAndDropsOnlyAnExactUnansweredDuplicate() {
        val thread = thread()
        thread.route="managed|v1|test"
        thread.begin("有回答")
        thread.update(mapOf("type" to "chunk","text" to "已回答"))
        thread.update(mapOf("type" to "done"))
        repeat(2) { thread.begin(thread.draft.trim()) }
        val rows=AgentArchive.transcript(thread.history,65536,archive=true)
        val obj=JSONObject().put("route",thread.route).put("draft",thread.draft).put("title",thread.title)
            .put("history",rows).put("sessionId","old-session")
        fun load() = AgentThread(AgentProgram.QWEN).also { AgentArchive.restoreHistory(it,obj) }
        assertEquals(listOf("有回答","已回答"),load().history.map { it["text"] })
        assertEquals("  保留原文  ",load().draft)
        assertEquals("",load().continuation)
        obj.put("draft","其他输入")
        assertEquals("old-session",load().continuation)
        assertEquals(4,load().history.size)
        obj.put("draft",thread.draft).put("deliveryVersion",1)
        assertEquals("old-session",load().continuation)
        assertEquals(4,load().history.size)
        obj.remove("deliveryVersion")
        obj.put("route","ssh")
        assertEquals(4,load().history.size)
        obj.put("route",thread.route).put("title","保留原文")
        rows.remove(0)
        rows.remove(0)
        assertEquals("保留原文",load().draftHint)
        obj.put("title","手动命名")
        assertEquals("手动命名",load().title)
    }

    @Test fun liveChannelStatusIncludesDirectionModelAndRevision() {
        val row=JSONObject().put("revision","v1").put("model","test").put("models",org.json.JSONArray(listOf("test")))
        assertEquals("",binding.issue(row))
        row.put("enabled",false)
        assertEquals("渠道已暂停",binding.issue(row))
        row.put("enabled",true).put("visible",org.json.JSONArray(listOf("CODEX")))
        assertTrue(binding.issue(row).contains("未开放"))
        row.put("visible",org.json.JSONArray(listOf("QWEN")))
        assertEquals("",binding.issue(row))
        row.put("revision","v2")
        assertTrue(binding.issue(row).isNotBlank())
        assertTrue(binding.issue(null).isNotBlank())
    }
}
