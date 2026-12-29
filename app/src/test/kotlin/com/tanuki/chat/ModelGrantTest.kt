package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ModelGrantTest {
    private val vault = object : SecretVault {
        var data: String? = null
        var writes = 0
        var fail = false
        override fun get(name: String) = if (name == "profiles") data else null
        override fun put(name: String, value: String) {
            check(name == "profiles")
            writes++
            check(!fail)
            data = value
        }
        override fun remove(name: String) = error("不应删除账号")
    }
    private val store = AccountProfiles(vault)
    private val deep = "deepseek-" + "a".repeat(32)
    private val scope = "phone-scope"
    private val models = listOf("first", "second", "third")
    private val codex = AgentProgram.CODEX
    private val claude = AgentProgram.CLAUDE
    private fun key(name: String = "密钥", agents: List<String> = emptyList()): String =
        store.saveFromEditor(mapOf("name" to name, "provider" to "openai", "apiKey" to "fixture-key",
            "model" to "first", "models" to models, "agents" to agents), false)

    private fun request(id: String, agent: String = "CODEX", model: String = "second"): Frame {
        val row = store.get(id)
        val previous = store.list().singleOrNull { agent in (it["agents"] as List<*>) }
        return mapOf("id" to "", "scope" to scope, "program" to agent, "profileId" to id,
            "revision" to row.getString("revision"), "editRevision" to ChannelAccess.editRevision(row),
            "model" to model, "confirmed" to true, "previousId" to (previous?.get("id") ?: ""),
            "previousEditRevision" to (previous?.get("editRevision") ?: ""))
    }

    private fun grant(fields: Frame, current: () -> String? = { scope }) =
        store.grantModel(CliModelGrant.read(fields), current)

    private fun rejected(fields: Frame, current: () -> String? = { scope }) {
        val before = vault.data
        val writes = vault.writes
        assertTrue(runCatching { grant(fields, current) }.isFailure)
        assertEquals(writes, vault.writes)
        assertEquals(before, vault.data)
    }

    @Test fun 登录后无需安装即可逐个授权七款助手且每款仅获得已选模型() {
        store.deepSeek(deep, models.associateWith { it })
        val agents = listOf("CODEX", "CLAUDE", "GEMINI", "QWEN", "PI", "GOOSE", "OPENCODE")
        val revision = store.get(deep).getString("revision")
        assertTrue(ChannelAccess.visible(store.get(deep)).isEmpty())
        for ((i, agent) in agents.withIndex()) {
            val program = AgentProgram.valueOf(agent)
            val model = models[i % models.size]
            val before = vault.writes
            assertFalse(ChannelAccess.allowed(store.get(deep), agent))
            assertThrows(IllegalArgumentException::class.java) {
                store.launchBinding(program, AgentModelChoice(deep, revision, model))
            }
            grant(request(deep, agent, model))
            assertEquals(before + 1, vault.writes)
            val binding = checkNotNull(store.binding(program))
            assertTrue(binding.hosted && !binding.needsLocalDsh)
            assertEquals(model, binding.model)
            assertEquals(revision, binding.revision)
            assertEquals(binding, store.launchBinding(program, checkNotNull(store.freshSelection(program).pick)))
        }
        val row = store.get(deep)
        assertEquals(agents, ChannelAccess.visible(row))
        agents.forEachIndexed { i, agent ->
            assertEquals(listOf(models[i % models.size]), ChannelAccess.filter(row, agent))
        }
        assertEquals("first", row.getString("model"))
        assertFalse(ChannelAccess.allowed(row, "DSH"))
        assertFalse(ChannelAccess.allowed(row, "ANTIGRAVITY"))
    }

    @Test fun 改绑密钥只修改对应默认且旧会话和在途请求仍按原渠道运行(): Unit = runBlocking {
        val old = key("原渠道", listOf("CODEX", "CLAUDE"))
        store.assign(claude, old, "third")
        val target = key("新渠道", listOf("PI"))
        store.changeAccess(target, mapOf("visible" to listOf("PI", "DSH"),
            "modelAccess" to mapOf("CODEX" to listOf("third"), "PI" to listOf("first", "second"),
                "DSH" to listOf("third"))))
        store.linked(target, true)
        val oldBinding = checkNotNull(store.binding(codex))
        val other = store.binding(claude)
        val pi = store.binding(AgentProgram.PI)
        val captured = store.freshSelection(codex)
        val prior = request(target)
        val started = CompletableDeferred<Unit>()
        val task = launch {
            ActiveModelRequests.run(PlanSelection(old, oldBinding.revision, oldBinding.model, "CODEX")) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            withTimeout(5000) { started.await() }
            val before = vault.writes
            grant(prior)
            assertEquals(before + 1, vault.writes)
            assertTrue(task.isActive)
            assertEquals(oldBinding, store.conversationRoute(codex, captured).binding)
            assertEquals("", oldBinding.issue(store))
            assertEquals(other, store.binding(claude))
            assertEquals(pi, store.binding(AgentProgram.PI))
            assertEquals(target, store.binding(codex)?.id)
            assertEquals("second", store.binding(codex)?.model)
            assertEquals(listOf("CLAUDE"), store.get(old).getJSONArray("agents").strings())
            assertNotEquals(prior["previousEditRevision"], ChannelAccess.editRevision(store.get(old)))
            val row = store.get(target)
            assertEquals(listOf("second"), ChannelAccess.filter(row, "CODEX"))
            assertEquals(listOf("first", "second"), ChannelAccess.filter(row, "PI"))
            assertEquals(listOf("third"), ChannelAccess.filter(row, "DSH"))
            assertFalse(row.has("scopeRevision"))
            assertTrue(row.getBoolean("linked"))
            assertEquals(prior["revision"], row.getString("revision"))
            assertNotEquals(prior["editRevision"], ChannelAccess.editRevision(row))
            assertFalse(store.list().toString().contains("fixture-key"))
            rejected(prior)
        } finally { task.cancelAndJoin() }
    }

    @Test fun 原本可见只能在原有范围换模且不缩小或放宽范围() {
        val id = key(agents = listOf("CODEX", "PI"))
        val allowed = listOf("first", "second")
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to allowed)))
        rejected(request(id, model = "third"))
        rejected(request(id) + mapOf("previousId" to "", "previousEditRevision" to ""))
        rejected(request(id) + ("previousEditRevision" to "expired"))
        grant(request(id))
        assertEquals(allowed, ChannelAccess.filter(store.get(id), "CODEX"))
        assertEquals("second", store.binding(codex)?.model)
        grant(request(id, model = "first"))
        assertEquals("first", store.binding(codex)?.model)
        assertEquals(models, ChannelAccess.filter(store.get(id), "PI"))
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to emptyList<String>())))
        rejected(request(id))
    }

    @Test fun 重新开放隐藏的原默认只给选中模型且保留其他助手暂时下架的授权() {
        store.deepSeek(deep, models.associateWith { it })
        store.changeAccess(deep, mapOf("visible" to listOf("CODEX", "CLAUDE"),
            "modelAccess" to mapOf("CODEX" to listOf("first", "second"), "CLAUDE" to listOf("third"))))
        store.assign(codex, deep, "first")
        store.assign(claude, deep, "third")
        store.changeAccess(deep, mapOf("visible" to listOf("CLAUDE")))
        store.deepSeek(deep, mapOf("first" to "模型一", "second" to "模型二"))
        val fields = request(deep)
        rejected(fields + ("previousEditRevision" to "no-longer-current"))
        grant(fields)
        assertEquals("second", store.binding(codex)?.model)
        assertEquals(listOf("second"), ChannelAccess.filter(store.get(deep), "CODEX"))
        assertTrue(ChannelAccess.filter(store.get(deep), "CLAUDE").isEmpty())
        store.deepSeek(deep, models.associateWith { it })
        assertEquals(listOf("third"), ChannelAccess.filter(store.get(deep), "CLAUDE"))
        assertEquals("third", store.binding(claude)?.model)
        assertEquals(listOf("second"), ChannelAccess.filter(store.get(deep), "CODEX"))
    }

    @Test fun 非本人确认或附带额外参数和越界助手均不会写入() {
        assertFalse(relayChatAction("hubGrantModel"))
        val fields = request(key())
        fields.keys.forEach { rejected(fields - it) }
        for (field in fields.keys - "confirmed") rejected(fields + (field to 1))
        for (value in listOf(false, 1, "true", null)) rejected(fields + ("confirmed" to value))
        for (agent in listOf("DSH", "CUSTOM", "ANTIGRAVITY", "codex", "UNKNOWN"))
            rejected(fields + ("program" to agent))
        for (field in listOf("apiKey", "baseUrl", "visible", "modelAccess", "agents"))
            rejected(fields + (field to "extra"))
        for (field in listOf("scope", "profileId", "model", "revision", "editRevision"))
            rejected(fields + (field to ""))
        rejected(fields + ("model" to "unknown"))
        rejected(fields + ("model" to "../second"))
        rejected(fields + ("previousId" to "other"))
        rejected(fields + ("previousEditRevision" to "other"))
        rejected(fields) { null }
        rejected(fields) { "other-phone" }
        var checks = 0
        rejected(fields) { if (++checks == 1) scope else null }
    }

    @Test fun 确认等待时退到后台又恢复或切回原会话都不能继续写入() {
        var foreground = true
        var selection = 1
        val view = ModelGrantWindow({ foreground }, { selection })
        val fields = request(key())
        val previous = view.capture { true }
        foreground = false
        view.invalidate()
        val background = view.capture { true }
        foreground = true
        rejected(fields) { scope.takeIf { previous() } }
        rejected(fields) { scope.takeIf { background() } }
        val different = view.capture { true }
        selection += 2
        rejected(fields) { scope.takeIf { different() } }
        val next = view.capture { true }
        grant(fields) { scope.takeIf { next() } }
        assertEquals("second", store.binding(codex)?.model)
    }

    @Test fun 排队时窗口销毁或保存前切换助手必须重新确认() {
        val view = ModelGrantWindow({ true }, { 0 })
        val fields = request(key())
        val closed = view.capture { true }
        view.invalidate()
        rejected(fields) { scope.takeIf { closed() } }
        var allowed = true
        val changed = view.capture { allowed }
        var reads = 0
        rejected(fields) {
            if (++reads == 2) allowed = false
            scope.takeIf { changed() }
        }
        assertEquals(2, reads)
    }

    @Test fun 旧页面不能覆盖期间新增或改动的默认值也不能使用失效凭据() {
        val target = key()
        val stale = request(target)
        val original = key("原默认", listOf("CODEX"))
        rejected(stale)
        val editing = request(target)
        store.assign(codex, original, "third")
        rejected(editing)
        val changing = request(target)
        val alternative = key("其他渠道", listOf("CODEX"))
        rejected(changing)
        assertEquals(alternative, store.binding(codex)?.id)
        val fresh = request(target)
        store.changeAccess(target, mapOf("visible" to listOf("PI")))
        rejected(fresh)
        rejected(request(target) + ("revision" to "old-key"))
        val duplicate = request(target)
        val rows = JSONArray(vault.data)
        rows.objects().single { it.getString("id") == original }.getJSONArray("agents").put("CODEX")
        vault.data = rows.toString()
        rejected(duplicate)
    }

    @Test fun 其他账号匿名地址旧渠道暂停或下架模型不能从快捷入口授权() {
        val plan = "plan-" + "b".repeat(32)
        store.plan(plan, models.associateWith { it })
        rejected(request(plan))
        val legacy = store.account(ChannelAccess.DEEPSEEK, "旧账号", models)
        rejected(request(legacy))
        val manual = mapOf("name" to "网关", "provider" to "openai", "agents" to emptyList<String>(), "model" to "first")
        val noKey = store.save(manual + mapOf("models" to models, "noAuth" to true, "baseUrl" to "http://127.0.0.1"))
        rejected(request(noKey))
        rejected(request(store.save(manual + ("apiKey" to "fixture-key")), model = "first"))
        val paused = key()
        store.changeAccess(paused, mapOf("enabled" to false))
        rejected(request(paused))
        store.deepSeek(deep, models.associateWith { it }, signedIn = false)
        rejected(request(deep))
        store.deepSeek(deep, models.associateWith { it }, issue = "不可用")
        rejected(request(deep))
        store.deepSeek(deep, models.associateWith { it })
        val prior = request(deep)
        store.deepSeek(deep, mapOf("first" to "模型一"))
        rejected(prior)
        rejected(request(deep))
    }

    @Test fun 写入失败时不留下部分可见权限或错误默认值() {
        val old = key("旧渠道", listOf("CODEX"))
        val target = key("新渠道")
        val before = vault.data
        val count = vault.writes
        vault.fail = true
        assertThrows(IllegalStateException::class.java) { grant(request(target)) }
        assertEquals(count + 1, vault.writes)
        assertEquals(before, vault.data)
        assertEquals(old, store.binding(codex)?.id)
        assertFalse(ChannelAccess.allowed(store.get(target), "CODEX"))
    }

    @Test fun 快捷授权和账号页一样在操作结束后更新已连接渠道() = runBlocking {
        val seen = mutableListOf<String>()
        val result = withChannelRefresh("hubGrantModel", { seen += "refresh" }) {
            seen += "grant"
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("grant", "refresh"), seen)
    }
}
