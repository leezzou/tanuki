package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolArchiveTest {
    private val privateValue = "synthetic-not-for-archive"

    private fun AgentThread.tool(name: String, status: String, id: String = privateValue) {
        update(mapOf("type" to "tool", "name" to name, "status" to status, "callId" to id,
            "command" to privateValue, "input" to privateValue, "args" to privateValue,
            "path" to privateValue, "sessionId" to privateValue, "output" to privateValue,
            "request" to privateValue, "error" to privateValue, "url" to privateValue))
    }

    private fun archive(source: AgentThread, budget: Int = 262144) =
        AgentArchive.transcript(source.history, budget, archive = true)

    private fun restore(rows: JSONArray) = AgentThread(AgentProgram.CLAUDE).also {
        val file = JSONObject().put("history", JSONArray(rows.toString())).put("title", "问题")
            .put("route", "test").put("deliveryVersion", 1)
        AgentArchive.restoreHistory(it, file)
    }

    private fun step(row: Frame): Map<*, *> {
        assertEquals(setOf("seq", "steps"), row.keys)
        return (row.getValue("steps") as List<*>).single() as Map<*, *>
    }

    @Test fun 命令开始和结束更新同一行且归档不夹带命令和输出() {
        val source = AgentThread(AgentProgram.CODEX).apply {
            begin("合成输入")
            for ((index,status) in listOf("NONZERO","SUCCESS","DENIED","UNCONFIRMED","FAILED","CANCELLED").withIndex()) {
                tool("Codex 命令", "RUNNING", index.toString())
                tool("Codex 命令", status, index.toString())
            }
            tool("Codex 命令", "RUNNING", "pending")
            update(mapOf("type" to "done", "reason" to "cancelled"))
        }
        assertEquals(8, source.history.size)
        val closed = listOf("NONZERO","SUCCESS","DENIED","UNCONFIRMED","FAILED","CANCELLED","CANCELLED")
        val live = source.history.drop(1).map { (it["steps"] as List<*>).single() as Map<*,*> }
        assertEquals(closed, live.map { it["status"] })
        assertFalse(live.toString().contains(privateValue))
        val reopened = restore(archive(source))
        val saved = reopened.history.drop(1).map(::step)
        assertEquals(closed, saved.map { it["status"] })
        assertTrue(saved.all { it["name"] == "Codex 命令" })
        assertEquals(1,AgentArchive.transcript(reopened.history, 30000).length())
    }

    @Test fun versionChecksOnlyPersistTheFixedActionLabel() {
        val names = listOf("查询 Node.js 版本","查询 Python 版本","查询 Git 版本")
        val source = AgentThread(AgentProgram.CODEX).apply {
            begin("查看版本")
            for ((index,label) in names.withIndex()) {
                tool(label,"RUNNING",index.toString())
                tool(label,"SUCCESS",index.toString())
            }
            update(mapOf("type" to "done"))
        }
        val rows = archive(source)
        assertFalse(rows.toString().contains(privateValue))
        assertEquals(names,restore(rows).history.drop(1).map { step(it)["name"] })
    }

    @Test fun readingHistoryAndCreatingBranchesNeverSubmitsATask() {
        val original = AgentThread(AgentProgram.CLAUDE).apply {
            begin("问题")
            update(mapOf("type" to "chunk", "text" to "答复"))
            update(mapOf("type" to "done"))
        }
        val completed = requireNotNull(original.pulse)
        assertEquals("completed", completed.state)
        val saved = archive(original)
        repeat(2) {
            val reopened = restore(saved)
            assertNull(reopened.pulse)
            assertEquals(original.history, reopened.history)
            val branch = AgentThread(AgentProgram.CLAUDE)
            for (i in 0 until saved.length()) branch.restoreMessage(saved.getJSONObject(i))
            assertNull(branch.pulse)
            assertEquals(0, branch.response)
            assertEquals("答复", branch.preview)
            assertFalse(branch.running)
            assertEquals(original.history, branch.history)
            reopened.begin("接着做")
            assertEquals("running", reopened.pulse?.state)
            assertNotEquals(completed.id, reopened.pulse?.id)
        }
        original.begin("未完成")
        val partial = restore(archive(original))
        assertNull(partial.pulse)
        assertFalse(partial.running)
        assertEquals(original.history, partial.history)
    }

    @Test fun adjacentStepsSurviveWithoutChangingBranchModelOrRetry() {
        val original = AgentThread(AgentProgram.CLAUDE).apply {
            route = "test"
            begin("问题")
            update(mapOf("type" to "chunk", "text" to "先查看"))
            tool("读取页面", "running")
            tool("读取页面", "completed")
            tool("点击页面控件", "failed", "second-$privateValue")
            update(mapOf("type" to "chunk", "text" to "完成"))
            update(mapOf("type" to "done"))
        }
        val model = AgentArchive.transcript(original.history, 30000).toString()
        val saved = archive(original)
        assertFalse(saved.toString().contains(privateValue))
        assertEquals(5, saved.length())
        assertEquals(setOf("step", "status"), saved.getJSONObject(2).keys().asSequence().toSet())
        val opened = restore(saved)
        assertTrue(opened.archived)
        assertEquals(5, opened.history.size)
        assertEquals((1..5).toList(), opened.history.map { it["seq"] })
        assertEquals(true, opened.history[1]["partial"])
        assertEquals(mapOf("name" to "读取页面", "status" to "SUCCESS"), step(opened.history[2]))
        assertEquals(mapOf("name" to "点击页面控件", "status" to "FAILED"), step(opened.history[3]))
        assertEquals("完成", opened.preview)
        assertEquals("问题", opened.history.retryPrompt(5))
        assertEquals(model, AgentArchive.transcript(opened.history, 30000).toString())
        assertEquals(archive(original).toString(), archive(opened).toString())
        val branch = opened.forkReply(5)
        assertEquals(listOf("问题", "先查看", "完成"), branch.history.map { it["text"] })
        assertTrue(branch.history.none { "steps" in it || "call" in it })
        assertEquals(model, AgentArchive.transcript(branch.history, 30000).toString())
        assertTrue(runCatching { opened.forkReply(3) }.isFailure)
    }

    @Test fun onlyExactNamesAndTerminalStatusesAreStored() {
        val source = AgentThread(AgentProgram.CODEX).apply {
            begin("开始")
            tool("读取页面$privateValue", "running")
            tool("$privateValue/读取页面", "bogus", "id2")
            tool("自定义 MCP 名称", "SUCCESS", "id3")
            tool("查看 MCP 工具", "FAILED", "id4")
            tool("读取技能", "RUNNING", "id5")
            tool("新建项目文件", "completed", "id6")
            tool("新建项目文件", "denied", "id7")
        }
        val data = archive(source)
        assertFalse(data.toString().contains(privateValue))
        assertFalse(data.toString().contains("自定义 MCP 名称"))
        val steps = restore(data).history.drop(1).map(::step)
        assertEquals(listOf("工具", "工具", "工具", "查看 MCP 工具", "读取技能", "新建项目文件", "新建项目文件"),
            steps.map { it["name"] })
        assertEquals(listOf("CANCELLED", "CANCELLED", "SUCCESS", "FAILED", "CANCELLED", "SUCCESS", "DENIED"),
            steps.map { it["status"] })
        assertTrue(steps.all { it.keys == setOf("name", "status") })
        assertEquals(1, AgentArchive.transcript(source.history, 30000).length())
    }

    @Test fun interruptedArchiveKeepsOnlySafeToolStatusAndNeverForwardsApprovalFields() {
        val owner = kotlinx.coroutines.Job()
        val source = AgentThread(AgentProgram.CLAUDE).apply {
            job = owner
            route = "test"
            update(mapOf("type" to "ready"))
            begin("查看项目")
            tool("提议修改项目文件", "running")
            update(mapOf("type" to "chunk", "text" to "收到部分结果"))
        }
        assertTrue(source.finishConnection(owner, privateValue))
        val saved = archive(source)
        assertFalse(saved.toString().contains(privateValue))
        val opened = restore(saved)
        assertEquals(mapOf("name" to "提议修改项目文件", "status" to "CANCELLED"), step(opened.history[1]))
        assertEquals("收到部分结果", opened.history.last()["text"])
        assertEquals(true, opened.history.last()["interrupted"])
        assertTrue(runCatching { opened.forkReply(opened.history.last()["seq"] as Int) }.isFailure)
        val model = AgentArchive.transcript(opened.history, 30000)
        assertFalse(model.toString().contains(privateValue))
        assertFalse(model.toString().contains("提议修改项目文件"))
        assertEquals(2, model.length())
        owner.complete()
    }

    @Test fun toolRowsWithExtraTextCannotBecomeModelOrArchiveText() {
        val fields = mapOf("call" to privateValue, "text" to privateValue, "request" to privateValue,
            "original" to privateValue, "preview" to privateValue, "approval" to privateValue)
        val rows = listOf(fields, fields + ("steps" to listOf(mapOf(
            "name" to "提议修改项目文件", "status" to "running", "output" to privateValue))))
        val saved = AgentArchive.transcript(rows, 30000, archive = true)
        assertFalse(saved.toString().contains(privateValue))
        assertEquals(1, saved.length())
        assertEquals("CANCELLED", saved.getJSONObject(0).getString("status"))
        assertEquals(0, AgentArchive.transcript(rows, 30000).length())
    }

    @Test fun storageBoundaryRejectsInjectedStepFieldsAndReusedCallIds() {
        val forged = JSONObject().put("step", privateValue).put("status", privateValue)
            .put("call", privateValue).put("seq", 999).put("output", privateValue)
            .put("text", privateValue).put("user", true)
        val restored = restore(JSONArray().put(forged))
        val fallback = mapOf("name" to "工具", "status" to "CANCELLED")
        assertEquals(fallback, step(restored.history.single()))
        assertEquals(1, restored.history.single()["seq"])
        assertFalse(restored.frame().toString().contains(privateValue))
        assertEquals(0, AgentArchive.transcript(restored.history, 30000).length())
        restored.begin("下一轮")
        restored.tool("读取项目文件", "completed")
        assertEquals(fallback, step(restored.history.first()))
        assertEquals(3, restored.history.size)
        assertFalse(archive(restored).toString().contains(privateValue))
    }

    @Test fun budgetAndTextRetentionDoNotPayForLocalSteps() {
        val source = AgentThread(AgentProgram.OPENCODE).apply {
            begin("很早的提问")
            tool("读取页面", "completed", "zero")
            begin("新")
            tool("滚动页面", "completed")
            update(mapOf("type" to "chunk", "text" to "答"))
            update(mapOf("type" to "done"))
        }
        val opened = restore(archive(source, 2))
        assertEquals(AgentArchive.transcript(source.history, 2).toString(),
            AgentArchive.transcript(opened.history, 2).toString())
        assertEquals(listOf("新", "答"), opened.history.mapNotNull { it["text"] })
        val full = AgentThread(AgentProgram.PI).apply {
            repeat(248) { begin("问题 $it") }
            tool("浏览项目", "completed", "a")
            tool("读取项目文件", "completed", "b")
        }
        val resumed = restore(archive(full))
        resumed.begin("下一问")
        resumed.update(mapOf("type" to "chunk", "text" to "下一答"))
        resumed.update(mapOf("type" to "done"))
        assertEquals(250, resumed.history.size)
        assertEquals("问题 0", resumed.history.first()["text"])
        assertEquals(250, AgentArchive.transcript(resumed.history, 30000).length())
    }
}
