package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 全部凭据和对话均为合成值。直接经过归档写入、读取、重新授权与换模。 */
class CliHistoryArchiveTest {
    private val entries = mutableMapOf<String, String>()
    private val vault = object : SecretVault {
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val archive = AgentArchive({ prefix -> entries.keys.filter { it.startsWith(prefix) } }, vault, "phone")
    private val profiles = AccountProfiles(vault)
    private val program = AgentProgram.CODEX
    private val config = mapOf("name" to "合成渠道", "provider" to "openai",
        "model" to "a", "models" to listOf("a", "b"), "agents" to listOf("CODEX"),
        "apiKey" to "synthetic-marker")
    private val id = profiles.save(config)
    private val file get() = entries.keys.single { it.startsWith("threads_") }
    private fun choice(model: String, key: String = id) =
        CliSelection.launched(AgentModelChoice(key, profiles.get(key).getString("revision"), model))

    private fun AgentThread.attach() {
        val selected = checkNotNull(models.pinned)
        val actual = checkNotNull(profiles.conversationRoute(program, selected).binding)
        channel = actual
        activeModel = actual.model
        route = "managed|${actual.revision}|${actual.model}"
        models.connected(CliHistoryAccess.read(actual, profiles.get(actual.id)))
        connection = "fixture-$activeModel"
        update(mapOf("type" to "ready"))
    }

    private fun ready() = AgentThread(program).also { it.models.pinned = choice("a"); it.attach() }

    private fun AgentThread.text(question: String = "一问", answer: String = "一答") {
        stageSend(question)
        dispatchPrompt()
        update(mapOf("type" to "authorized"))
        update(mapOf("type" to "chunk", "text" to answer))
        update(mapOf("type" to "session", "id" to "synthetic-session"))
        update(mapOf("type" to "done", "historyKind" to "text"))
    }

    @Test fun 回复截断提示不拆开表情也不重复追加() {
        val thread = ready()
        val limit = 262144
        val notice = "\n\n［回复过长，已截断显示］"
        val before = "a".repeat(limit - notice.length - 1)
        val longText = before + "🌱" + "b".repeat(notice.length)
        thread.stageSend("大段输出")
        thread.dispatchPrompt()
        thread.update(mapOf("type" to "authorized"))
        thread.update(mapOf("type" to "chunk", "text" to before))
        thread.update(mapOf("type" to "chunk", "text" to longText.drop(before.length)))
        thread.update(mapOf("type" to "chunk", "text" to "不能再追加"))
        assertTrue(thread.stream.toString() == before + notice)
        thread.update(mapOf("type" to "done", "historyKind" to "text"))
        assertTrue(thread.latest == before + notice)
        assertTrue(thread.history.last()["partial"] == true)
        assertNull(thread.models.archiveAccess())
        thread.text(answer = "下一条")
        assertEquals("下一条", thread.latest)
        assertNull(thread.history.last()["partial"])
    }

    @Test fun 刚好达到显示上限不截断且预览保留完整表情() {
        val thread = ready()
        val answer = "a".repeat(179) + "🌱" + "b".repeat(262144 - 181)
        thread.text(answer = answer)
        assertTrue(thread.latest == answer)
        assertNull(thread.history.last()["partial"])
        assertEquals("a".repeat(179), thread.preview)
        thread.text(answer = "a".repeat(262143) + "🌱")
        assertTrue(thread.latest.endsWith("［回复过长，已截断显示］"))
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(thread.latest))
    }

    @Test fun 过长的协作成员汇总在原有限额内标注截断() {
        val thread = ready()
        val notice = "\n\n［回复过长，已截断显示］"
        val prefix = "a".repeat(64000 - notice.length - 1)
        thread.stageTeam("turn-synthetic", "概括")
        thread.dispatchPrompt()
        thread.update(mapOf("type" to "authorized"))
        val answer = prefix + "🌱" + "b".repeat(notice.length)
        thread.update(mapOf("type" to "chunk", "text" to answer))
        thread.update(mapOf("type" to "done", "historyKind" to "text"))
        assertTrue(prefix + notice == thread.teamAnswer("turn-synthetic"))
        assertTrue(answer == thread.latest)
    }

    private fun reopen(thread: AgentThread, edit: (JSONObject) -> Unit = {}): AgentThread {
        entries.keys.removeAll { it.startsWith("threads_") }
        archive.snapshot(thread)()
        val json = JSONObject(entries.getValue(file))
        edit(json)
        entries[file] = json.toString()
        return archive.load().single().apply { attach() }
    }

    private fun denied(thread: AgentThread) {
        assertEquals("", thread.frame()["carryRevision"])
        val issue = thread.frame()["carryIssue"] as String
        assertTrue(issue.isNotBlank() && "synthetic" !in issue && id !in issue)
        assertThrows(IllegalStateException::class.java) {
            thread.models.begin(thread.models.ticket, choice("b"), true)
        }
    }

    @Test fun 运行中切换再重开成功续聊后可以切回且只带可见文字() {
        val thread = ready()
        thread.text()
        thread.begin("二问")
        val queued = thread.models.begin(thread.models.ticket, choice("b"), true)
        thread.update(mapOf("type" to "chunk", "text" to "二答"))
        thread.update(mapOf("type" to "done", "historyKind" to "text"))
        assertTrue(thread.models.consume(queued))
        thread.endConnection(keepText = true)
        thread.models.pin(queued.selection)
        thread.attach()
        thread.draft = "未发送草稿"
        val after = reopen(thread)
        assertEquals("b", after.activeModel)
        assertEquals("a", profiles.binding(program)?.model)
        after.text("三问", "三答")
        assertEquals("", after.frame()["carryIssue"])
        assertEquals(profiles.get(id).getString("revision"), after.models.carryRevision)
        val switching = after.models.begin(after.models.ticket, choice("a"), true)
        assertTrue(after.models.consume(switching))
        after.endConnection(keepText = true)
        after.models.pin(switching.selection)
        val init = JSONObject().also(after.restoreCliContext())
        assertEquals(listOf("一问", "一答", "二问", "二答", "三问", "三答"),
            init.getJSONArray("history").objects().map { it.getString("text") })
        assertFalse(init.has("sessionId"))
        assertFalse(init.toString().contains("未发送草稿"))
        assertEquals("未发送草稿", after.draft)
        assertFalse(entries.getValue(file).contains("synthetic-marker"))
        assertFalse(entries.getValue(file).contains("apiKey"))
    }

    @Test fun 正常关闭再恢复与重载均可核验且迟到清理不抹掉完整性() {
        val thread = ready()
        thread.text()
        val job = Job()
        thread.job = job
        thread.endConnection()
        assertTrue(thread.finishConnection(job, null))
        thread.attach()
        assertTrue(thread.models.carryRevision.isNotBlank())
        thread.endConnection()
        val saved = reopen(thread)
        val again = reopen(saved)
        assertTrue(again.models.carryRevision.isNotBlank())
        assertEquals(saved.id, again.id)
    }

    @Test fun 已确认的换模在创建新进程前退出仍需重新核对同一授权() {
        val source = ready().apply { text(); text() }
        val request = source.models.begin(source.models.ticket, choice("b"), true)
        assertTrue(source.models.consume(request))
        source.endConnection(keepText = true)
        source.models.pin(request.selection)
        assertEquals("pending", source.route)
        val restored = reopen(source)
        assertTrue(restored.continuation.isEmpty())
        restored.text("三问", "三答")
        assertTrue(restored.models.carryRevision.isNotEmpty())
        assertTrue(restored.models.consume(restored.models.begin(restored.models.ticket, choice("a"), true)))
        denied(reopen(source) { it.remove("carryEditRevision") })
        denied(reopen(source) { it.put("sessionId", "other") })
        denied(reopen(source) { it.put("carryEditRevision", "changed") })
    }

    @Test fun 自带工具或未知旧桥不能仅凭界面文字通过验收() {
        for (kind in listOf(null, "tool", "unknown", "unexpected")) {
            val thread = ready().apply { text() }
            thread.begin("继续")
            val queued = thread.models.begin(thread.models.ticket, choice("b"), true)
            thread.update(mapOf("type" to "chunk", "text" to "表面只有文字"))
            thread.update(mapOf("type" to "done", "historyKind" to kind))
            assertFalse(thread.models.consume(queued))
            val issue = if (kind == "tool") CliCarryIssue.TOOLS else CliCarryIssue.UNVERIFIED
            assertEquals(issue.text, thread.models.carryIssue)
            thread.text()
            val old = reopen(thread)
            denied(old)
            assertEquals(issue.text, old.models.carryIssue)
        }
    }

    @Test fun 旧记录即使再次聊完或重新保存也不能升级成完整历史() {
        val old = reopen(ready().apply { text() }) {
            it.remove("plainHistory")
            it.put("deliveryVersion", 1)
        }
        assertEquals("旧版归档无法确认文字记录是否完整。", old.frame()["carryIssue"])
        old.text()
        denied(old)
        denied(reopen(old))
    }

    @Test fun 行数超限或工具被挤出界面后不能从看似完整的尾部重建证明() {
        val thread = ready()
        thread.begin("使用工具")
        thread.update(mapOf("type" to "tool", "callId" to "x", "status" to "completed"))
        thread.update(mapOf("type" to "chunk", "text" to "回答"))
        thread.update(mapOf("type" to "done"))
        repeat(125) { thread.text() }
        assertEquals(250, thread.history.size)
        assertTrue(thread.history.none { it.containsKey("steps") })
        denied(reopen(thread))
        denied(reopen(ready().apply { repeat(126) { text() } }))
        denied(reopen(ready().apply { text(answer = "答".repeat(CliModelSwitch.MAX_TEXT)) }))
    }

    @Test fun 裁剪附加字段半轮异常与归档标记不一致都不放行() {
        val edits: List<(JSONObject) -> Unit> = listOf(
            { it.remove("plainHistory") },
            { it.getJSONObject("plainHistory").put("rows", "4") },
            { it.getJSONObject("plainHistory").put("characters", 1) },
            { it.getJSONObject("plainHistory").put("editRevision", "stale") },
            { it.put("deliveryVersion", "2") },
            { it.put("modelPending", true) },
            { it.put("route", "pending") },
            { it.put("model", "b") },
            { it.getJSONArray("history").getJSONObject(0).put("user", "true") },
            { it.getJSONArray("history").getJSONObject(1).put("role", "user") },
            { it.getJSONArray("history").getJSONObject(1).put("partial", true) },
            { it.getJSONArray("history").getJSONObject(1).put("interrupted", true) },
            { it.getJSONArray("history").getJSONObject(1).put("approval", "synthetic") },
            { it.getJSONArray("history").getJSONObject(1).put("text", "短") },
            { it.put("history", JSONArray(it.getJSONArray("history").objects().takeLast(2))) }
        )
        for (edit in edits) {
            val restored = reopen(ready().apply { text(); text() }, edit)
            denied(restored)
        }
    }

    @Test fun 中断或分支或取快照时仍在发送不得补成完整归档() {
        val incomplete = ready().apply { text(); begin("尚未完成") }
        val write = archive.snapshot(incomplete)
        incomplete.update(mapOf("type" to "chunk", "text" to "下一句"))
        incomplete.update(mapOf("type" to "done"))
        write()
        denied(archive.load().single().apply { attach() })
        denied(reopen(ready().apply {
            text()
            begin("已中断")
            update(mapOf("type" to "chunk", "text" to "半句"))
            update(mapOf("type" to "done", "reason" to "cancelled"))
        }))
        denied(reopen(ready().apply { text() }.forkReply(2)))
    }

    @Test fun 归档本身不能代替真实渠道核验且错误绑定与同名模型不能续用() {
        val original = ready().apply { text() }
        archive.snapshot(original)()
        val stillLocked = archive.load().single().apply {
            channel = original.channel
            update(mapOf("type" to "ready"))
        }
        denied(stillLocked)
        val other = profiles.save(config + mapOf("name" to "另一渠道", "agents" to emptyList<String>()))
        val wrong = archive.load().single().apply { models.pinned = choice("a", other); attach() }
        denied(wrong)
        val restored = archive.load().single().apply { attach() }
        assertThrows(IllegalStateException::class.java) {
            restored.models.begin(restored.models.ticket, choice("b", other), true)
        }
        assertThrows(IllegalStateException::class.java) {
            restored.models.begin(restored.models.ticket, choice("a"), true)
        }
    }

    @Test fun 权限关闭后恢复或换默认渠道均不借用旧的归档同意() {
        val thread = ready().apply { text() }
        archive.snapshot(thread)()
        profiles.changeAccess(id, mapOf("enabled" to false))
        profiles.changeAccess(id, mapOf("enabled" to true))
        val changed = archive.load().single().apply { attach() }
        denied(changed)
        changed.text()
        denied(reopen(changed))
        val next = ready().apply { text() }
        val saved = reopen(next) { profiles.save(config + mapOf("name" to "其他默认", "apiKey" to "synthetic-other")) }
        assertNotEquals(id, profiles.binding(program)?.id)
        assertEquals(id, saved.channel?.id)
        denied(saved)
    }

    @Test fun 重新签发或换密钥后旧会话不能跨账号传递记录() {
        val thread = ready().apply { text() }
        val original = checkNotNull(thread.channel)
        val pending = thread.models.begin(thread.models.ticket, choice("b"), true)
        profiles.save(config + mapOf("id" to id, "apiKey" to "synthetic-other"))
        assertThrows(IllegalStateException::class.java) { pending.verify(original, profiles.get(id)) }
        assertThrows(IllegalStateException::class.java) {
            profiles.conversationRoute(program, checkNotNull(thread.models.pinned))
        }
        val hosted = "deepseek-" + "a".repeat(32)
        val catalog = mapOf("a" to "A", "b" to "B")
        profiles.deepSeek(hosted, catalog)
        profiles.changeAccess(hosted, mapOf("visible" to listOf("CODEX")))
        val conversation = AgentThread(program).apply { models.pinned = choice("a", hosted); attach(); text() }
        val restored = reopen(conversation)
        assertTrue(restored.models.carryRevision.isNotBlank())
        profiles.deepSeek(hosted, catalog, renewed = true)
        assertThrows(IllegalStateException::class.java) {
            profiles.conversationRoute(program, checkNotNull(restored.models.pinned))
        }
    }

    @Test fun 新进程待首发时撤回源模型不能投递且跨重启和分支仍受原限制() = runBlocking {
        val source = reopen(ready().apply { text() })
        val requested = source.models.begin(source.models.ticket, choice("b"), true)
        assertTrue(source.models.consume(requested))
        source.endConnection(keepText = true)
        source.models.pin(requested.selection)
        val expected = checkNotNull(source.models.firstUse)
        archive.snapshot(source)()
        val after = archive.load().single()
        assertEquals(expected, after.models.firstUse)
        after.attach()
        val target = checkNotNull(after.channel)
        val keys = KeyPasses({ "synthetic" })
        val route = target.authorize(profiles, after.models.firstUse, keys = keys)
        assertFalse(route.has("apiKey"))
        val grant = checkNotNull(keys.redeem(route.getString("ticket")))
        assertEquals(id, grant.checked().getString("id"))
        val child = after.forkReply(2)
        child.models.inheritFirstUse(after.models)
        val original = profiles.get(id)
        val changed = profiles.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("b"))))
        assertTrue(target.issue(changed).isEmpty())
        assertEquals(original.getString("revision"), changed.getString("revision"))
        assertTrue(runCatching { grant.checked() }.isFailure)
        assertTrue(target.authorize(profiles, null, keys = keys).has("ticket"))
        for (thread in listOf(after, child)) {
            assertEquals(expected, thread.models.firstUse)
            assertTrue(runCatching { target.authorize(profiles, thread.models.firstUse, keys = keys) }.isFailure)
        }
    }

    @Test fun 只有首条请求真正授权后才解除额外复核() {
        val thread = reopen(ready().apply { text() })
        val request = thread.models.begin(thread.models.ticket, choice("b"), true)
        assertTrue(thread.models.consume(request))
        thread.endConnection(keepText = true)
        thread.models.pin(request.selection)
        thread.attach()
        val expected = checkNotNull(thread.models.firstUse)
        thread.update(mapOf("type" to "authorized"))
        assertEquals(expected, thread.models.firstUse)
        thread.stageSend("撤回前")
        thread.dispatchPrompt()
        assertEquals(expected, thread.models.firstUse)
        thread.update(mapOf("type" to "authorized"))
        assertNull(thread.models.firstUse)
        thread.update(mapOf("type" to "chunk", "text" to "回复"))
        thread.update(mapOf("type" to "done", "historyKind" to "text"))
        assertNull(reopen(thread).models.firstUse)
    }

    @Test fun 账号与默认绑定入口每次写入后复查包括部分成功的操作() = runBlocking {
        val methods = listOf("hubBindAgent", "hubAccess", "hubSave", "hubDelete", "hubApplyDsh", "hubRemoveDsh",
            "hubDeepSeekRename", "hubDeepSeekLogout", "hubPlanRefresh", "hubPlanRename", "hubPlanLogout",
            "hubAccountState", "hubAccountStart", "hubAccountCancel", "hubProfiles", "hubLaunchOptions")
        for (method in methods) {
            val seen = mutableListOf<String>()
            val reply = withChannelRefresh(method, { seen += "refresh" }) { seen += method; "ok" }
            assertEquals("ok", reply)
            assertEquals(listOf(method, "refresh"), seen)
        }
        var refreshes = 0
        val failure = runCatching {
            withChannelRefresh("hubRemoveDsh", { refreshes++ }) { error("合成同步失败") }
        }
        assertTrue(failure.isFailure)
        withChannelRefresh("hubSelectCli", { refreshes++ }) { Unit }
        assertEquals(1, refreshes)
    }

    @Test fun 修改绑定后重新打开选择器不再显示可以带入原文() = runBlocking {
        val thread = reopen(ready().apply { text() })
        val original = checkNotNull(thread.channel)
        withChannelRefresh("hubBindAgent", {
            thread.models.checkAccess(CliHistoryAccess.read(original, profiles.get(id)))
        }) { profiles.applySelection(program, choice("b")) }
        assertFalse(thread.models.blocked)
        assertEquals("a", thread.activeModel)
        assertEquals("b", profiles.binding(program)?.model)
        denied(thread)
        denied(reopen(thread))
    }

    @Test fun 异步确认失败只撤销当前携带申请不影响后续明确新建() {
        val thread = ready().apply { text() }
        val original = checkNotNull(thread.channel)
        val pending = thread.models.begin(thread.models.ticket, choice("b"), true)
        profiles.applySelection(program, choice("b"))
        assertThrows(IllegalStateException::class.java) { pending.verify(original, profiles.get(id)) }
        thread.models.invalidateAccess(pending)
        denied(thread)
        assertEquals(CliHistoryAccess.CHANGED, thread.models.frame()?.get("issue"))
        val fresh = thread.models.begin(thread.models.ticket, choice("b"), false)
        thread.models.invalidateAccess(pending)
        assertSame(fresh, thread.models.pending)
        assertTrue(thread.models.consume(fresh))
    }

    @Test fun 修改默认绑定只变更编辑修订时立即终止携带并保留原稿() {
        val thread = reopen(ready().apply { text() })
        val original = checkNotNull(thread.channel)
        val before = profiles.get(id)
        thread.draft = "尚未发送"
        val pending = thread.models.begin(thread.models.ticket, choice("b"), true)
        pending.verify(original, before)
        profiles.applySelection(program, choice("b"))
        val changed = profiles.get(id)
        assertEquals(original.revision, changed.getString("revision"))
        assertNotEquals(ChannelAccess.editRevision(before), ChannelAccess.editRevision(changed))
        assertEquals("", original.issue(changed))
        assertThrows(IllegalStateException::class.java) { pending.verify(original, changed) }
        thread.models.checkAccess(CliHistoryAccess.read(original, changed))
        assertNull(thread.models.pending)
        assertTrue(thread.models.blocked)
        val issue = thread.models.frame()?.get("issue") as String
        assertTrue("草稿" in issue && "新建" in issue && id !in issue)
        assertEquals(CliCarryIssue.ACCESS.text, thread.frame()["carryIssue"])
        denied(thread)
        assertEquals(original, thread.channel)
        assertEquals("尚未发送", thread.draft)
        assertEquals(listOf("一问", "一答"), thread.history.map { it["text"] })
        val fresh = thread.models.begin(thread.models.ticket, choice("b"), false)
        assertTrue(thread.models.consume(fresh))
        assertEquals("尚未发送", thread.draft)
    }

    @Test fun 待切换期间撤回源模型或目标模型均不能转移() {
        val thread = reopen(ready().apply { text() })
        val original = checkNotNull(thread.channel)
        val pending = thread.models.begin(thread.models.ticket, choice("b"), true)
        pending.verify(original, profiles.get(id))
        for (allowed in listOf(listOf("b"), listOf("a"), listOf("a", "b"))) {
            val row = profiles.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to allowed)))
            assertThrows(IllegalStateException::class.java) { pending.verify(original, row) }
            thread.models.checkAccess(CliHistoryAccess.read(original, row))
        }
        assertNull(thread.models.pending)
        assertThrows(IllegalStateException::class.java) { thread.models.consume(pending) }
        assertEquals("a", thread.activeModel)
    }

    @Test fun 匿名地址脚本和远程主机从未颁发本机归档证明() {
        val thread = ready().apply { text() }
        val channel = checkNotNull(thread.channel)
        val row = profiles.get(id)
        denied(ready().apply { models.connected(null); text() })
        denied(AgentThread(program).apply {
            this.channel = channel
            activeModel = channel.model
            models.connected(null)
            update(mapOf("type" to "ready"))
        })
        assertNull(CliHistoryAccess.read(channel, JSONObject(row.toString()).put("noAuth", true)))
        assertNull(CliHistoryAccess.read(channel, JSONObject(row.toString()).also { it.remove("apiKey") }))
        assertNull(CliHistoryAccess.read(channel.copy(agent = AgentProgram.CUSTOM), row))
        assertNull(CliHistoryAccess.read(channel.copy(direct = true), row))
        val remote = AgentArchive({ prefix -> entries.keys.filter { it.startsWith(prefix) } }, vault, "ssh:test")
        remote.snapshot(thread)()
        assertFalse(JSONObject(entries.getValue(file)).has("plainHistory"))
        assertTrue(archive.load().isEmpty())
        denied(remote.load().single().apply { attach() })
    }
}
