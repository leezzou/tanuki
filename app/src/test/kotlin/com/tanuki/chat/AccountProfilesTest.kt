package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AccountProfilesTest {
    private val vault = object : SecretVault {
        val entries = mutableMapOf<String, String>()
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val store = AccountProfiles(vault)
    private val profile = mapOf("name" to "测试", "baseUrl" to "http://127.0.0.1:3425/v1", "provider" to "openai",
        "model" to "test/model", "apiKey" to "hidden-example", "agents" to listOf("CODEX", "QWEN"))

    @Test fun sharedCredentialKeepsActiveModelsButRejectsOldFormsAndRevokedAccess(): Unit = runBlocking {
        val values = profile + mapOf("agents" to listOf("CODEX","CLAUDE"),
            "models" to listOf("test/model","test/b","test/c"))
        val id = store.saveFromEditor(values,false)
        store.assign(AgentProgram.CLAUDE,id,"test/b")
        val before = store.list().single()
        fun form(row: Frame) = values + mapOf("id" to id,"apiKey" to "",
            "revision" to (row["editRevision"] ?: row["revision"]),"model" to "test/c")
        val codex = checkNotNull(store.binding(AgentProgram.CODEX))
        val claude = checkNotNull(store.binding(AgentProgram.CLAUDE))
        val scope = this
        suspend fun inFlight(channel: ChannelBinding): Job {
            val ready = CompletableDeferred<Unit>()
            val job = scope.launch {
                ActiveModelRequests.run(PlanSelection(id,channel.revision,channel.model,channel.agent.name)) {
                    ready.complete(Unit)
                    awaitCancellation()
                }
            }
            withTimeout(5_000) { ready.await() }
            return job
        }
        val first = inFlight(codex)
        val second = inFlight(claude)
        try {
            val oldForm = form(before)
            store.saveFromEditor(oldForm,false)
            val updated = store.list().single()
            assertEquals(before["revision"], updated["revision"])
            assertNotEquals(oldForm["revision"],updated["editRevision"])
            assertEquals("test/c",store.binding(AgentProgram.CODEX)?.model)
            assertEquals(claude,store.binding(AgentProgram.CLAUDE))
            assertEquals("test/model",codex.model)
            assertTrue(first.isActive && second.isActive)
            assertEquals("",codex.issue(store))
            assertEquals("",claude.issue(store))
            assertTrue(runCatching { store.saveFromEditor(oldForm + ("model" to "test/model"),false) }.isFailure)
            assertTrue(runCatching {
                store.changeAccess(id,mapOf("enabled" to false),oldForm.getValue("revision") as String)
            }.isFailure)
            val keep = listOf("test/model","test/c")
            store.saveFromEditor(form(updated) + ("models" to keep),false)
            withTimeout(5_000) { second.join() }
            assertTrue(first.isActive && second.isCancelled)
            assertEquals("模型不可用",claude.issue(store))
            val rekey = form(store.list().single()) + mapOf("models" to keep,"apiKey" to "new-fixture")
            store.saveFromEditor(rekey,false)
            withTimeout(5_000) { first.join() }
            assertTrue(first.isCancelled)
            assertEquals("渠道已变更",codex.issue(store))
            assertNotEquals(codex.revision,store.binding(AgentProgram.CODEX)?.revision)
        } finally { first.cancel(); second.cancel() }
    }

    @Test fun oldVisibilityPageCannotRestoreDeepSeekOrPlanAuthorization() {
        val catalog = mapOf("one" to "One","two" to "Two")
        for (id in listOf("deepseek-" + "a".repeat(32),"plan-" + "b".repeat(32))) {
            fun publish(values: Map<String,String> = catalog, renewed:Boolean=false) {
                if (id.startsWith("plan-")) store.plan(id,values,renewed=renewed)
                else store.deepSeek(id,values,renewed=renewed)
            }
            fun ticket() = ChannelAccess.editRevision(store.get(id))
            val both = mapOf("visible" to listOf("CODEX","CLAUDE"))
            publish()
            store.changeAccess(id,both,ticket())
            val first = AgentModelChoice(id,store.get(id).getString("revision"),"one")
            val codex = store.bindChoice(AgentProgram.CODEX,first)
            val claude = store.bindChoice(AgentProgram.CLAUDE,first.copy(model="two"))
            val pending = ticket()
            val stale = both + mapOf("modelAccess" to mapOf("CLAUDE" to listOf("two")))
            store.changeAccess(id,mapOf("visible" to listOf("CLAUDE")),pending)
            assertThrows(IllegalStateException::class.java) { store.changeAccess(id,stale,pending) }
            assertNotEquals(pending,ticket())
            assertEquals("渠道未开放",codex.issue(store))
            assertThrows(IllegalStateException::class.java) { codex.requireAvailable(store) }
            claude.requireAvailable(store)
            assertEquals(claude,store.binding(AgentProgram.CLAUDE))
            assertEquals(first.revision,store.get(id).getString("revision"))
            val beforeUpdate = ticket()
            publish()
            assertEquals(beforeUpdate,ticket())
            val reduced = mapOf("two" to "Two")
            publish(reduced)
            assertThrows(IllegalStateException::class.java) { store.changeAccess(id,both,beforeUpdate) }
            claude.requireAvailable(store)
            val beforeLogin = ticket()
            publish(reduced,renewed=true)
            assertThrows(IllegalStateException::class.java) { store.changeAccess(id,both,beforeLogin) }
            assertNotEquals(first.revision,store.get(id).getString("revision"))
            assertFalse(ChannelAccess.allowed(store.get(id),"CODEX"))
            store.changeAccess(id,both,ticket())
            assertTrue(ChannelAccess.allowed(store.get(id),"CODEX"))
        }
    }

    @Test fun staleDeepSeekCatalogPageCannotReplayGrantsAfterSignOut() {
        val id = store.account("deepseek-account","测试",listOf("one"))
        fun ticket() = ChannelAccess.editRevision(store.get(id))
        val old = ticket()
        val patch = mapOf("visible" to listOf("CODEX"))
        store.changeAccess(id,mapOf("visible" to emptyList<String>()),old)
        assertThrows(IllegalStateException::class.java) { store.changeAccess(id,patch,old) }
        val disabled = ticket()
        store.account("deepseek-account","测试",emptyList(),"需要登录")
        store.account("deepseek-account","测试",listOf("one"))
        assertThrows(IllegalStateException::class.java) { store.changeAccess(id,patch,disabled) }
        assertFalse(ChannelAccess.allowed(store.get(id),"CODEX"))
    }

    @Test fun obsoleteRemovalDialogCannotDeleteOrDetachANewerKey() {
        val input = profile + mapOf("agents" to listOf("CODEX"))
        val id = store.saveFromEditor(input, false)
        fun ticket() = ChannelAccess.editRevision(store.get(id))
        val original = ticket()
        store.saveFromEditor(input + mapOf("id" to id, "revision" to original, "apiKey" to "new-fixture-key"), false)
        val replacement = ticket()
        assertNotEquals(original, replacement)
        assertThrows(IllegalStateException::class.java) { store.remove(id, original) }
        assertEquals(replacement,ticket())
        store.linked(id,true)
        val before = ticket()
        store.changeAccess(id,mapOf("enabled" to false),before)
        assertThrows(IllegalStateException::class.java) { store.forDetach(id,before) }
        assertThrows(IllegalStateException::class.java) { store.linked(id,false,before) }
        assertThrows(IllegalArgumentException::class.java) { store.remove(id,ticket()) }
        assertTrue(store.forDetach(id,ticket()).getBoolean("linked"))
        store.linked(id,false,ticket())
        assertThrows(IllegalStateException::class.java) { store.forDetach(id,ticket()) }
        assertThrows(IllegalStateException::class.java) { store.remove(id,replacement) }
        store.remove(id,ticket())
        assertNull(store.find(id))
    }

    @Test fun staleVisibilityEditorCannotAuthorizeAReplacementCredential() {
        val id = store.saveFromEditor(profile + mapOf("agents" to emptyList<String>()), false)
        val original = store.get(id).getString("revision")
        store.saveFromEditor(profile + mapOf("id" to id, "agents" to emptyList<String>(),
            "revision" to original, "apiKey" to "fixture-replacement"), false)
        val replacement = store.get(id).getString("revision")
        assertNotEquals(original, replacement)
        val grant = mapOf("visible" to listOf("CLAUDE"))
        assertTrue(runCatching { store.changeAccess(id,grant,original) }.isFailure)
        assertFalse(ChannelAccess.allowed(store.get(id),"CLAUDE"))
        store.changeAccess(id,grant,replacement)
        assertTrue(ChannelAccess.allowed(store.get(id),"CLAUDE"))
    }

    @Test fun 修改另一个助手时不应丢掉已下架模型的授权范围() {
        val id = "deepseek-" + "e".repeat(32)
        val catalog = mapOf("one" to "A", "two" to "B", "three" to "C")
        val codex = AgentProgram.CODEX
        store.deepSeek(id, catalog)
        val first = store.changeAccess(id, mapOf("visible" to listOf("CODEX"),
            "modelAccess" to mapOf("CODEX" to listOf("one", "two"))))
        val original = AgentModelChoice(id, first.getString("revision"), "one")
        store.bindChoice(codex, original)
        store.deepSeek(id, catalog - "one")
        val projected = store.list().single()
        val scopes = projected["modelAccess"] as Map<*, *>
        assertEquals(listOf("two"), scopes["CODEX"])
        store.changeAccess(id, mapOf("visible" to listOf("CODEX", "CLAUDE"),
            "modelAccess" to mapOf("CLAUDE" to listOf("three"), "CODEX" to scopes["CODEX"])))
        store.deepSeek(id, catalog)
        assertEquals(original, store.freshSelection(codex).pick)
        assertEquals(listOf("one", "two"), ChannelAccess.filter(store.get(id), "CODEX"))
        assertEquals(listOf("three"), ChannelAccess.filter(store.get(id), "CLAUDE"))
    }

    @Test fun 用户重新编辑本助手的限制后不恢复下架期间已移除的范围() {
        val id = "deepseek-" + "f".repeat(32)
        val catalog = mapOf("one" to "A", "two" to "B", "three" to "C")
        store.deepSeek(id, catalog)
        val row = store.changeAccess(id, mapOf("visible" to listOf("CODEX"),
            "modelAccess" to mapOf("CODEX" to listOf("one", "two"))))
        store.bindChoice(AgentProgram.CODEX, AgentModelChoice(id, row.getString("revision"), "one"))
        store.deepSeek(id, catalog - "one")
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two")),
            "editedLimits" to listOf("CODEX")))
        store.deepSeek(id, catalog)
        assertEquals(listOf("two"), ChannelAccess.filter(store.get(id), "CODEX"))
        assertThrows(IllegalStateException::class.java) { store.binding(AgentProgram.CODEX) }
    }

    @Test fun 手动密钥移除另一个助手指定的模型后只能显式重选() {
        val values = profile + mapOf("models" to listOf("test/model", "custom"))
        val id = store.save(values)
        store.assign(AgentProgram.QWEN, id, "custom")
        store.save(values + mapOf("id" to id, "models" to listOf("test/model")))
        assertEquals("test/model", store.freshSelection(AgentProgram.CODEX).pick?.model)
        assertThrows(IllegalStateException::class.java) { store.freshSelection(AgentProgram.QWEN) }
        assertEquals(listOf("QWEN"), store.launchOptions().single()["needsChoice"])
        store.assign(AgentProgram.QWEN, id, "test/model")
        assertEquals("test/model", store.freshSelection(AgentProgram.QWEN).pick?.model)
    }

    @Test fun 手动密钥限制已绑定的默认模型时必须重选() {
        val id = store.save(profile + mapOf("models" to listOf("test/model", "two", "three")))
        val program = AgentProgram.CODEX
        val original = AgentModelChoice(id, store.get(id).getString("revision"), "test/model")
        store.bindChoice(program, original)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two", "three"))))
        assertEquals(listOf("CODEX"), store.list().single()["needsChoice"])
        assertThrows(IllegalStateException::class.java) { store.freshSelection(program) }
        assertEquals("test/model", store.freshSelection(AgentProgram.QWEN).pick?.model)
        store.applySelection(program, CliSelection.launched(original.copy(model = "three")))
        assertEquals("three", store.freshSelection(program).pick?.model)
    }

    @Test fun 放宽手动密钥范围不能把正在使用的模型换回渠道默认值() {
        val models = listOf("test/model", "two", "three")
        val values = profile + mapOf("models" to models, "modelAccess" to mapOf("CODEX" to listOf("three")))
        val id = store.save(values)
        assertEquals("three", store.freshSelection(AgentProgram.CODEX).pick?.model)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two", "three"))))
        assertEquals("three", store.freshSelection(AgentProgram.CODEX).pick?.model)
        store.changeAccess(id, mapOf("modelAccess" to emptyMap<String, List<String>>()))
        assertEquals("three", store.freshSelection(AgentProgram.CODEX).pick?.model)
        assertEquals("test/model", store.freshSelection(AgentProgram.QWEN).pick?.model)
        store.assign(AgentProgram.CODEX, id, "test/model")
        assertEquals("test/model", store.freshSelection(AgentProgram.CODEX).pick?.model)
    }

    @Test fun 只允许一个非默认模型后再缩小范围也不能替换() {
        val values = profile + mapOf("models" to listOf("test/model", "two", "three"),
            "modelAccess" to mapOf("CODEX" to listOf("two")))
        val id = store.save(values)
        assertEquals("two", store.freshSelection(AgentProgram.CODEX).pick?.model)
        store.save(values + mapOf("id" to id, "modelAccess" to mapOf("CODEX" to listOf("three"))))
        assertThrows(IllegalStateException::class.java) { store.freshSelection(AgentProgram.CODEX) }
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two", "three"))))
        assertEquals("two", store.freshSelection(AgentProgram.CODEX).pick?.model)
    }

    @Test fun 限制为暂时唯一的模型后再确认原范围不会开放恢复的其他模型() {
        val id = "plan-" + "1".repeat(32)
        val both = mapOf("one" to "A", "two" to "B")
        store.plan(id, both)
        store.changeAccess(id, mapOf("visible" to listOf("CODEX"), "modelAccess" to mapOf("CODEX" to listOf("two"))))
        store.plan(id, both - "one")
        store.changeAccess(id, mapOf("modelAccess" to store.list().single()["modelAccess"]))
        store.plan(id, both)
        assertEquals(listOf("two"), ChannelAccess.filter(store.get(id), "CODEX"))
    }

    @Test fun 仅限制可用模型不能自动决定替代模型() {
        val id = "plan-" + "e".repeat(32)
        val catalog = mapOf("one" to "A", "two" to "B", "three" to "C")
        val program = AgentProgram.CODEX
        store.plan(id, catalog)
        val first = store.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        val original = AgentModelChoice(id, first.getString("revision"), "one")
        store.bindChoice(program, original)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two", "three"))))
        assertThrows(IllegalStateException::class.java) { store.freshSelection(program) }
        assertEquals(listOf("CODEX"), store.list().single()["needsChoice"])
        store.applySelection(program, CliSelection.launched(original.copy(model = "three")))
        assertEquals("three", store.freshSelection(program).pick?.model)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("two"))))
        assertThrows(IllegalStateException::class.java) { store.freshSelection(program) }
    }

    @Test fun 已达到长度限制且带编号的同名渠道仍能递增() {
        val base = "x".repeat(46)
        val values = profile + mapOf("name" to "$base 2", "agents" to emptyList<String>(),
            "models" to listOf("test/model"))
        store.saveFromEditor(values, false)
        val second = store.saveFromEditor(values, false)
        assertEquals("$base 3", store.get(second).getString("name"))
    }

    @Test fun 已绑定的账号模型消失时等待重选且不影响其他助手() {
        for (id in listOf("deepseek-" + "a".repeat(32), "plan-" + "b".repeat(32))) {
            fun refresh(models: Map<String, String>) {
                if (id.startsWith("plan-")) store.plan(id, models) else store.deepSeek(id, models)
            }
            val (codex, claude) = AgentProgram.CODEX to AgentProgram.CLAUDE
            val models = mapOf("one" to "One", "two" to "Two", "three" to "Three")
            refresh(models)
            store.changeAccess(id, mapOf("visible" to listOf(codex.name, claude.name)))
            val original = AgentModelChoice(id, store.get(id).getString("revision"), "one")
            val current = store.bindChoice(codex, original)
            val other = store.bindChoice(claude, original.copy(model = "two"))
            refresh(models - "one")
            fun blocked() {
                assertThrows(IllegalStateException::class.java) { store.freshSelection(codex) }
                assertThrows(IllegalStateException::class.java) { store.binding(codex) }
                val row = store.launchOptions().single { it["id"] == id }
                assertEquals(listOf(codex.name), row["needsChoice"])
                assertFalse((row["choices"] as Map<*, *>).containsKey(codex.name))
                assertTrue((row["agents"] as List<*>).contains(codex.name))
                assertEquals(other, store.binding(claude))
                other.requireAvailable(store)
            }
            blocked()
            assertEquals("模型不可用", current.issue(store))
            val next = original.copy(model = "three")
            assertEquals("three", store.launchBinding(codex, next)?.model)
            blocked()
            refresh(models)
            assertEquals(current, store.binding(codex))
            store.bindChoice(codex, next)
            refresh(models - "three")
            blocked()
            store.bindChoice(codex, original)
            assertEquals(current, store.binding(codex))
            assertEquals(other, store.binding(claude))
        }
    }

    @Test fun 暂停中经过空目录再刷新也不能把默认模型替换为返回的第一项() {
        val id = "deepseek-" + "d".repeat(32)
        val program = AgentProgram.CODEX
        store.deepSeek(id, mapOf("first" to "A", "second" to "B"))
        val row = store.changeAccess(id, mapOf("visible" to listOf(program.name)))
        store.bindChoice(program, AgentModelChoice(id, row.getString("revision"), "first"))
        store.changeAccess(id, mapOf("enabled" to false))
        store.deepSeek(id, emptyMap(), issue = "未取得模型列表")
        store.deepSeek(id, mapOf("second" to "B"))
        store.changeAccess(id, mapOf("enabled" to true))
        assertThrows(IllegalStateException::class.java) { store.freshSelection(program) }
        store.assign(program, id, "second")
        assertEquals("second", store.freshSelection(program).pick?.model)
    }

    @Test fun 手动添加的同名渠道在保存时即可区分且编号不随删除或修改密钥变化() {
        val values = profile + mapOf("name" to "DeepSeek", "agents" to emptyList<String>(), "models" to listOf("test/model"))
        val hosted = "deepseek-" + "a".repeat(32)
        store.deepSeek(hosted, mapOf("test/model" to "Test"))
        val a = store.saveFromEditor(values, false)
        val b = store.saveFromEditor(values + ("apiKey" to "alternate-test"), false)
        fun name(id: String) = store.get(id).getString("name")
        assertEquals("DeepSeek", name(hosted))
        assertEquals("DeepSeek 2", name(a))
        assertEquals("DeepSeek 3", name(b))
        store.remove(a)
        store.saveFromEditor(values + mapOf("name" to name(b), "id" to b,
            "revision" to ChannelAccess.editRevision(store.get(b)), "apiKey" to "replacement-test"), false)
        assertEquals("DeepSeek 3", name(b))
        assertEquals("DeepSeek 2", name(store.saveFromEditor(values, false)))
        val full = "a".repeat(45) + "🌱b"
        val long = values + ("name" to full)
        val first = store.saveFromEditor(long, false)
        val second = store.saveFromEditor(long, false)
        assertEquals(full, name(first))
        assertEquals("a".repeat(45) + " 2", name(second))
        assertFalse(store.list().toString().contains("-test"))
    }

    @Test fun accountBeforeInstallingAnyAgentThenCodexAndClaudeWithoutDsh() {
        val id = "deepseek-" + "a".repeat(32)
        store.deepSeek(id, mapOf("ds-a" to "A", "ds-b" to "B"))
        val row = store.launchOptions().single()
        assertTrue((row["agents"] as List<*>).isEmpty())
        assertNull(store.binding(AgentProgram.CODEX))
        assertEquals(emptyList<String>(), row["visible"])
        val pick = AgentModelChoice(id, row["revision"] as String, "ds-b")
        assertTrue(runCatching { store.bindChoice(AgentProgram.CODEX, pick) }.isFailure)
        store.changeAccess(id, mapOf("visible" to listOf("CODEX", "CLAUDE")))
        val codex = store.bindChoice(AgentProgram.CODEX, pick)
        assertTrue(codex.hosted)
        assertFalse(codex.plan)
        assertEquals("ds-b", codex.model)
        assertEquals("ds-a", store.bindChoice(AgentProgram.CLAUDE, pick.copy(model = "ds-a")).model)
        assertEquals(codex, store.binding(AgentProgram.CODEX))
        assertFalse(store.get(id).optBoolean("linked"))
        assertFalse(codex.config().has("apiKey"))
        assertTrue(codex.config().optBoolean("managed"))
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("ds-a"))))
        assertTrue(runCatching { store.bindChoice(AgentProgram.CODEX, pick) }.isFailure)
        assertEquals("模型不可用", codex.issue(store))
        store.changeAccess(id, mapOf("visible" to listOf("CLAUDE")))
        assertTrue(runCatching { store.bindChoice(AgentProgram.CODEX, pick.copy(model = "ds-a")) }.isFailure)
        assertTrue(runCatching { store.bindChoice(AgentProgram.CLAUDE, pick.copy(revision = "stale")) }.isFailure)
        assertEquals("ds-a", store.binding(AgentProgram.CLAUDE)?.model)
        store.changeAccess(id, mapOf("enabled" to false))
        assertTrue(runCatching { store.bindChoice(AgentProgram.CLAUDE, pick) }.isFailure)
        assertTrue(runCatching { store.binding(AgentProgram.CLAUDE) }.isFailure)
    }

    @Test fun editorNeverGrantsUnselectedClientsAndCanSaveWithoutAssigning() {
        val input = profile + mapOf("models" to listOf("test/model", "test/b"), "agents" to emptyList<String>())
        val id = store.saveFromEditor(input, false)
        assertTrue(ChannelAccess.visible(store.get(id)).isEmpty())
        val other = store.saveFromEditor(input + mapOf("visible" to listOf("CODEX", "CLAUDE"),
            "modelAccess" to mapOf("CODEX" to listOf("test/b"))), false)
        val row = store.get(other)
        assertTrue(ChannelAccess.allowed(row, "CODEX", "test/b"))
        assertFalse(ChannelAccess.allowed(row, "CODEX", "test/model"))
        assertTrue(ChannelAccess.allowed(row, "CLAUDE", "test/model"))
        assertFalse(ChannelAccess.allowed(row, "QWEN"))
        assertFalse(ChannelAccess.allowed(row, "DSH"))
        assertFalse(ChannelAccess.allowed(row, "ANTIGRAVITY"))
        assertTrue(row.getJSONArray("agents").strings().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            store.saveFromEditor(input + mapOf("agents" to listOf("QWEN"),"visible" to listOf("CODEX")), false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.saveFromEditor(input + ("visible" to listOf("DSH")), false)
        }
        val dsh = store.saveFromEditor(input+("visible" to listOf("DSH")), true)
        assertEquals(listOf("DSH"), ChannelAccess.visible(store.get(dsh)))
        assertThrows(IllegalArgumentException::class.java) {
            store.saveFromEditor(input + ("visible" to listOf("ANTIGRAVITY")), false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.saveFromEditor(input + mapOf("id" to other,"visible" to listOf("GEMINI")), false)
        }
        assertEquals(listOf("CODEX", "CLAUDE"),ChannelAccess.visible(store.get(other)))
    }

    @Test fun launchDoesNotExposeOrSilentlyChangeAnApiKey() {
        val id = store.save(profile + mapOf("agents" to listOf("QWEN"), "models" to listOf("test/model", "test/b")))
        val row = store.launchOptions().single()
        val choice = AgentModelChoice(id, row["revision"] as String, "test/b")
        assertFalse(row.toString().contains("hidden-example"))
        assertFalse(row.containsKey("apiKey"))
        assertTrue(runCatching { store.bindChoice(AgentProgram.CODEX, choice.copy(model = "other")) }.isFailure)
        assertNull(store.binding(AgentProgram.CODEX))
        store.save(profile + mapOf("id" to id, "agents" to listOf("QWEN"), "apiKey" to "changed-example",
            "models" to listOf("test/model", "test/b")))
        assertTrue(runCatching { store.bindChoice(AgentProgram.CODEX, choice) }.isFailure)
        assertNull(store.binding(AgentProgram.CODEX))
    }

    @Test fun pastedEndpointsUseTheSameBaseForDiscoveryAndAuthorizedAgents(): Unit = runBlocking {
        val form = profile + mapOf(
            "baseUrl" to "https://proxy.invalid/tenant/a/v1/chat/completions/",
            "models" to listOf("test/model", "test/second"),
            "agents" to listOf("CODEX", "CLAUDE"),
            "modelAccess" to mapOf("CODEX" to listOf("test/model"), "CLAUDE" to listOf("test/second"))
        )
        val base = "https://proxy.invalid/tenant/a/v1"
        assertEquals("$base/models", ModelChannel.catalogUrl(store.preview(form - "modelAccess")))
        val id = store.saveFromEditor(form, false)
        assertEquals(base, store.get(id).getString("baseUrl"))
        for ((agent, model) in listOf(AgentProgram.CODEX to "test/model", AgentProgram.CLAUDE to "test/second")) {
            val binding = checkNotNull(store.binding(agent))
            assertEquals(model, binding.model)
            assertFalse(binding.needsLocalDsh)
            val passes = KeyPasses({ "synthetic" })
            val ticket = binding.authorize(store, null, keys = passes)
            assertFalse(ticket.has("baseUrl"))
            assertFalse(ticket.has("apiKey"))
            val grant = checkNotNull(passes.redeem(ticket.getString("ticket")))
            assertEquals(base, grant.checked().getString("baseUrl"))
            assertEquals(model, grant.choice.model)
            assertEquals(agent.name, grant.choice.agent)
            assertNull(passes.redeem(ticket.getString("ticket")))
        }
        assertNull(store.binding(AgentProgram.GEMINI))
        val edit = form - "modelAccess" + mapOf("id" to id, "apiKey" to "")
        assertTrue(runCatching { store.preview(edit) }.isFailure)
        assertTrue(runCatching { store.preview(edit + ("baseUrl" to "https://other.invalid/v1")) }.isFailure)
        assertEquals("$base/models", ModelChannel.catalogUrl(store.preview(edit + ("baseUrl" to base))))
        assertFalse(store.list().toString().contains("hidden-example"))
    }

    @Test fun endpointNormalizationPreservesProxyPathsAndRejectsInvalidAddresses() {
        for ((provider, entered, expected) in listOf(
            Triple("openai", "https://api.openai.com/", "https://api.openai.com/v1/models"),
            Triple("openai", "https://api.openai.com.invalid", "https://api.openai.com.invalid/models"),
            Triple("openai", "https://proxy.invalid/custom", "https://proxy.invalid/custom/models"),
            Triple("openai", "https://proxy.invalid/custom/v1/models", "https://proxy.invalid/custom/v1/models"),
            Triple("openai", "https://proxy.invalid/custom/v1/responses", "https://proxy.invalid/custom/v1/models"),
            Triple("deepseek", "https://proxy.invalid/custom/chat/completions", "https://proxy.invalid/custom/models"),
            Triple("deepseek", "https://api.deepseek.com/anthropic/v1/messages", "https://api.deepseek.com/v1/models"),
            Triple("deepseek", "https://api.deepseek.com/v1/responses", "https://api.deepseek.com/v1/models"),
            Triple("anthropic", "https://v1/tenant/v1/messages", "https://v1/tenant/v1/models"),
            Triple("google", "https://proxy.invalid/a/v1beta/models/", "https://proxy.invalid/a/v1beta/models"),
            Triple("magpie", "https://v1", "https://v1/v1/models"),
            Triple("magpie", "http://127.0.0.1:3425/v1/responses", "http://127.0.0.1:3425/v1/models")
        )) {
            val form = profile + mapOf("provider" to provider, "agents" to emptyList<String>(), "baseUrl" to entered)
            assertEquals(expected, ModelChannel.catalogUrl(store.preview(form)))
            if (provider == "openai" && entered.endsWith("/responses"))
                assertEquals(entered, store.preview(form).getString("baseUrl"))
        }
        for (bad in listOf("http://example.invalid/v1/chat/completions", "https://one@two.invalid/v1/models",
            "https://example.invalid/v1/models?key=example", "https://example.invalid/v1/models#token")) {
            assertTrue(runCatching { store.preview(profile + ("baseUrl" to bad)) }.isFailure)
        }
    }

    @Test fun savedAddressesChangeOnlyWhenTheUserSuppliesCredentialsAgain() {
        val id = store.save(profile)
        val old = store.get(id)
        val endpoint = "https://proxy.invalid/tenant/v1/chat/completions"
        old.put("baseUrl", endpoint)
        vault.put("profiles", org.json.JSONArray().put(old).toString())
        val form = profile + mapOf("id" to id, "baseUrl" to endpoint, "apiKey" to "")
        assertEquals(endpoint, store.preview(form).getString("baseUrl"))
        assertEquals(endpoint, store.get(store.save(form)).getString("baseUrl"))
        val updated = store.save(form + ("apiKey" to "another-fixture"))
        assertEquals("https://proxy.invalid/tenant/v1", store.get(updated).getString("baseUrl"))
    }

    @Test fun explicitGatewaySharesOneCredentialAcrossProtocols() {
        val agents = listOf("CODEX", "QWEN", "GEMINI", "CLAUDE", "GOOSE")
        val config = profile + mapOf("provider" to "magpie", "agents" to agents, "baseUrl" to "https://example.test/proxy")
        assertTrue(runCatching { store.save(config + ("baseUrl" to "")) }.isFailure)
        assertTrue(runCatching { store.save(config + ("apiKey" to "")) }.isFailure)
        val id = store.save(config)
        assertEquals("https://example.test/proxy/v1", store.get(id).getString("baseUrl"))
        for (agent in agents) {
            val request = store.connection(AgentProgram.valueOf(agent)).second
            val protocol = when (agent) { "CLAUDE" -> "anthropic"; "GEMINI" -> "google"; else -> "openai" }
            assertEquals(protocol, request.getString("provider"))
            assertEquals("https://example.test/proxy" + (if (protocol == "openai") "/v1" else ""), request.getString("baseUrl"))
            assertEquals("hidden-example", request.getString("apiKey"))
        }
        assertFalse(store.list().toString().contains("hidden-example"))
        assertTrue(store.connection(AgentProgram.PI).second.length() == 0)
    }

    @Test fun gatewayRoutesPiAndOpenCodeWithoutCrossingAccountsOrChoices() {
        val id = store.save(profile + mapOf("provider" to "magpie", "agents" to listOf("PI", "OPENCODE")))
        val pi = AgentProgram.PI
        val oc = AgentProgram.OPENCODE
        val previous = store.connection(pi).first
        val other = store.connection(oc).first
        store.assign(pi, id, "openai/vendor/pro:fast")
        val (changed, config) = store.connection(pi)
        assertNotEquals(previous, changed)
        assertEquals("openai/vendor/pro:fast", config.getString("model"))
        assertEquals("openai", config.getString("provider"))
        assertEquals("hidden-example", config.getString("apiKey"))
        assertEquals(profile["baseUrl"], config.getString("baseUrl"))
        assertEquals(other, store.connection(oc).first)
        assertEquals("test/model", store.connection(oc).second.getString("model"))
        store.assign(oc, id, "vendor/a/b")
        assertEquals("vendor/a/b", store.connection(oc).second.getString("model"))
        assertEquals(changed, store.connection(pi).first)
        val newId = store.save(profile + mapOf("provider" to "google", "baseUrl" to "https://other.example/proxy/v1beta",
            "apiKey" to "second-example", "agents" to listOf("PI")))
        assertNotEquals(id, newId)
        assertEquals("second-example", store.connection(pi).second.getString("apiKey"))
        assertEquals("hidden-example", store.connection(oc).second.getString("apiKey"))
        assertFalse(store.get(id).getJSONObject("choices").has("PI"))
        assertFalse(store.list().toString().contains("-example"))
        assertTrue(runCatching { store.assign(AgentProgram.ANTIGRAVITY, id) }.isFailure)
        assertTrue(runCatching { store.assign(AgentProgram.GOOSE, newId) }.isFailure)
        store.assign(pi, "")
        assertEquals(0, store.connection(pi).second.length())
    }

    @Test fun explicitChannelsAreBoundOnlyToTheirOwnRevisionAndProtocol() {
        for (agent in listOf(AgentProgram.OPENCODE, AgentProgram.PI)) {
            for (provider in listOf("openai", "anthropic", "google", "deepseek", "groq", "openrouter", "mistral")) {
                val record = profile + mapOf("provider" to provider, "agents" to listOf(agent.name))
                val id = store.save(record)
                val (revision, init) = store.connection(agent)
                assertEquals(provider, init.getString("provider"))
                assertEquals(revision, init.getString("profileRevision"))
                val rotate = record + mapOf("id" to id, "apiKey" to "", "noAuth" to true)
                store.save(rotate)
                val config = store.connection(agent).second
                assertNotEquals(revision, config.getString("profileRevision"))
                assertTrue(config.getBoolean("noAuth"))
                assertFalse(config.has("apiKey"))
                assertTrue(runCatching { store.assign(agent, id, "vendor/../model") }.isFailure)
                assertEquals("test/model", store.connection(agent).second.getString("model"))
            }
        }
    }

    @Test fun oneCredentialSupportsIndependentModels() {
        val id = store.save(profile)
        val original = store.connection(AgentProgram.CODEX).first
        store.assign(AgentProgram.QWEN, id, "test/fast")
        store.chooseDsh(AgentModelChoice(id, store.get(id).getString("revision"), "test/deep"))
        assertEquals("test/fast", store.connection(AgentProgram.QWEN).second.getString("model"))
        assertEquals("test/deep", store.selected(id, "DSH").getString("model"))
        assertEquals("test/model", store.connection(AgentProgram.CODEX).second.getString("model"))
        assertEquals(original, store.connection(AgentProgram.CODEX).first)
        assertEquals("hidden-example", store.connection(AgentProgram.QWEN).second.getString("apiKey"))
        assertFalse(store.list().toString().contains("hidden-example"))
        assertTrue(runCatching { store.assign(AgentProgram.QWEN, id, "--invalid") }.isFailure)
        store.assign(AgentProgram.QWEN, "")
        assertFalse(store.connection(AgentProgram.QWEN).second.has("apiKey"))
        assertEquals("test/deep", store.selected(id, "DSH").getString("model"))
    }

    @Test fun tappingTheSameRouteKeepsTheIndividualModelUntilExplicitlyReset() {
        val id = store.save(profile)
        store.chooseDsh(AgentModelChoice(id, store.get(id).getString("revision"), "test/deep"))
        store.assign(AgentProgram.QWEN, id, "test/fast")
        val before = store.connection(AgentProgram.QWEN).first
        store.assign(AgentProgram.QWEN, id)
        assertEquals(before, store.connection(AgentProgram.QWEN).first)
        assertEquals("test/fast", store.connection(AgentProgram.QWEN).second.getString("model"))
        store.assign(AgentProgram.QWEN, id, "test/model")
        assertEquals("test/model", store.connection(AgentProgram.QWEN).second.getString("model"))
        assertEquals("test/deep", store.selected(id, "DSH").getString("model"))
        store.assign(AgentProgram.QWEN, id, "test/new")
        store.assign(AgentProgram.QWEN, "")
        store.assign(AgentProgram.QWEN, id)
        assertEquals("test/model", store.connection(AgentProgram.QWEN).second.getString("model"))
    }

    @Test fun sharesAcrossAssignedClientsButDoesNotExposeKeys() {
        val id = store.save(profile)
        assertFalse(store.list().toString().contains("hidden-example"))
        assertEquals("hidden-example", store.connection(AgentProgram.QWEN).second.getString("apiKey"))
        assertEquals("test/model", store.connection(AgentProgram.CODEX).second.getString("model"))
        assertFalse(store.connection(AgentProgram.GEMINI).second.has("apiKey"))
        assertTrue(runCatching { store.save(profile + mapOf("id" to id, "baseUrl" to "https://different.example", "apiKey" to "")) }.isFailure)
        store.save(profile + mapOf("id" to id, "apiKey" to "", "name" to "重命名"))
        assertEquals("hidden-example", store.connection(AgentProgram.CODEX).second.getString("apiKey"))
        store.remove(id)
        assertTrue(store.list().isEmpty())
    }

    @Test fun credentialRotationStartsWithAnIndependentContext() {
        val id = store.save(profile)
        val old = store.connection(AgentProgram.CODEX).first
        store.save(profile + mapOf("id" to id, "apiKey" to "", "name" to "新展示名"))
        assertEquals(old, store.connection(AgentProgram.CODEX).first)
        store.save(profile + mapOf("id" to id, "apiKey" to "rotated-fixture"))
        assertNotEquals(old, store.connection(AgentProgram.CODEX).first)
    }

    @Test fun linkedCredentialRequiresConsentAndFreshReceiptEvenWithIdenticalModels() {
        val id = store.save(profile)
        store.linked(id, true)
        fun edit(key: String) = profile + mapOf("id" to id, "revision" to ChannelAccess.editRevision(store.get(id)),
            "apiKey" to key, "name" to "仅修改名称")
        fun status() = DshModelStatus.of(store.get(id), "test/model")
        store.saveFromEditor(edit(""), false)
        assertTrue(store.pendingScopes().isEmpty())
        assertTrue(runCatching { store.saveFromEditor(edit("rotated"), false) }.isFailure)
        assertTrue(runCatching { store.saveFromEditor(edit("") + ("noAuth" to true), false) }.isFailure)
        assertEquals("hidden-example", store.get(id).getString("apiKey"))
        store.saveFromEditor(edit("rotated"), true)
        val stale = store.pendingScopes().single()
        assertEquals(DshModelStatus.SYNCING, status())
        store.saveFromEditor(edit("next-rotation"), true)
        assertFalse(store.scopeApplied(stale))
        assertEquals(DshModelStatus.SYNCING, status())
        assertTrue(store.scopeApplied(store.pendingScopes().single()))
        assertEquals(DshModelStatus.READY, status())
        store.saveFromEditor(edit("") + ("noAuth" to true), true)
        assertEquals(DshModelStatus.SYNCING, status())
        assertFalse(store.pendingScopes().single().has("apiKey"))
    }

    @Test fun linkedProviderCannotBeRedirectedAndDetachedAddressGetsNewRoute() {
        val id = store.save(profile)
        store.linked(id, true)
        val moved = profile + mapOf("id" to id, "baseUrl" to "https://new.example/v1", "apiKey" to "different-key")
        assertTrue(runCatching { store.save(moved) }.isFailure)
        assertTrue(runCatching { store.save(profile + mapOf("id" to id, "provider" to "magpie")) }.isFailure)
        assertEquals(profile["baseUrl"], store.get(id).getString("baseUrl"))
        assertEquals(id, store.save(profile + mapOf("id" to id, "model" to "updated")))
        store.linked(id, false)
        val next = store.save(moved)
        assertNotEquals(id, next)
        assertTrue(runCatching { store.get(id) }.isFailure)
        assertEquals(false, store.get(next).getBoolean("linked"))
    }

    @Test fun unsyncedProfileKeepsPendingIdentityWhenEdited() {
        val id = store.save(profile)
        val changed = profile + mapOf("id" to id, "baseUrl" to "https://new.example/v1", "apiKey" to "different-key")
        assertEquals(id, store.save(changed))
    }

    @Test fun rejectsInvalidOriginsAndIncompatibleBindings() {
        for (url in listOf("http://example.org", "https://bad@host", "https://host/?key=value", "file:///secret", "http://127.0.0.1.example")) {
            assertTrue(runCatching { store.save(profile + ("baseUrl" to url)) }.isFailure)
        }
        assertTrue(runCatching { store.save(profile + ("agents" to listOf("CLAUDE"))) }.isFailure)
        assertTrue(store.list().isEmpty())
    }

    @Test fun oneKeyManyModelsAndVisibilityAreIndependentFromSelectedDefaults() {
        val id = store.save(profile + mapOf("models" to listOf("test/model","v2","v3","v3"),
            "visible" to listOf("DSH","CODEX","QWEN","GOOSE"), "modelAccess" to mapOf("CODEX" to listOf("v2"))))
        val view = store.list().single()
        assertEquals(listOf("test/model","v2","v3"), view["models"])
        assertEquals("v2", store.connection(AgentProgram.CODEX).second.getString("model"))
        assertEquals("test/model",store.connection(AgentProgram.QWEN).second.getString("model"))
        assertFalse(view.toString().contains("hidden-example"))
        assertThrows(IllegalArgumentException::class.java) { store.assign(AgentProgram.CODEX,id,"test/model") }
        assertThrows(IllegalArgumentException::class.java) { store.assign(AgentProgram.CLAUDE,id,"v2") }
        assertThrows(IllegalArgumentException::class.java) { store.chooseDsh(AgentModelChoice(id, store.get(id).getString("revision"), "zzz")) }
        store.assign(AgentProgram.GOOSE,id,"v3")
        assertEquals("v3",store.connection(AgentProgram.GOOSE).second.getString("model"))
        store.changeAccess(id,mapOf("enabled" to false))
        assertFalse(store.list().single()["enabled"] as Boolean)
        assertThrows(IllegalStateException::class.java) { store.connection(AgentProgram.GOOSE) }
        assertThrows(IllegalArgumentException::class.java) { store.chooseDsh(AgentModelChoice(id, store.get(id).getString("revision"), "v2")) }
        store.changeAccess(id,mapOf("enabled" to true,"visible" to listOf("GOOSE","QWEN")))
        assertEquals("v3",store.connection(AgentProgram.GOOSE).second.getString("model"))
        assertThrows(IllegalStateException::class.java) { store.connection(AgentProgram.CODEX) }
        assertThrows(IllegalArgumentException::class.java) { store.chooseDsh(AgentModelChoice(id, store.get(id).getString("revision"), "v2")) }
        assertFalse(store.list().toString().contains("hidden-example"))
    }

    @Test fun accountCatalogHasNoKeyAndKeepsUserControlsAcrossRefresh(){
        val id=store.account("deepseek-account","DeepSeek 账号",listOf("flash","pro"))
        val view=store.list().single()
        assertEquals(true,view["account"])
        assertEquals(false,view["hasKey"])
        assertFalse(store.get(id).has("apiKey"))
        store.assign(AgentProgram.CLAUDE,id,"pro")
        store.changeAccess(id,mapOf("visible" to listOf("DSH","CLAUDE"),"modelAccess" to mapOf("CLAUDE" to listOf("pro"))))
        assertEquals(id,store.account("deepseek-account","DeepSeek 账号",listOf("fast","flash","pro")))
        assertEquals("pro",store.connection(AgentProgram.CLAUDE).second.getString("model"))
        assertThrows(IllegalArgumentException::class.java) {store.assign(AgentProgram.PI,id,"flash")}
        assertThrows(IllegalArgumentException::class.java) {store.save(profile+("id" to id))}
        store.account("deepseek-account","DeepSeek 账号",listOf("flash"))
        assertThrows(IllegalStateException::class.java){store.connection(AgentProgram.CLAUDE)}
        store.account("deepseek-account","DeepSeek 账号", emptyList(),"未登录")
        assertFalse(store.list().single()["available"] as Boolean)
        assertThrows(IllegalArgumentException::class.java){store.assign(AgentProgram.CLAUDE,id,"flash")}
    }

    @Test fun signedLeaseHasNoSecretAndRechecksVisibilitySpecificModelAndKeyRotation() = kotlinx.coroutines.runBlocking {
        val data=profile + mapOf("models" to listOf("test/model","pro"))
        val id=store.save(data)
        store.assign(AgentProgram.CLAUDE,id,"pro")
        val binding=requireNotNull(store.binding(AgentProgram.CLAUDE))
        assertEquals("pro",binding.config().getString("model"))
        assertFalse(binding.config().has("apiKey"))
        assertFalse(binding.config().has("baseUrl"))
        val passes = KeyPasses({ "synthetic" })
        suspend fun permit() = binding.authorize(store, null, keys = passes).also {
            assertFalse(it.has("apiKey"))
            assertFalse(it.has("baseUrl"))
            assertFalse(it.toString().contains("hidden-example"))
        }
        val first = permit()
        val stale = checkNotNull(passes.redeem(first.getString("ticket")))
        assertEquals("hidden-example", stale.checked().getString("apiKey"))
        store.changeAccess(id,mapOf("enabled" to false))
        assertTrue(runCatching { stale.checked() }.isFailure)
        assertTrue(runCatching { permit() }.isFailure)
        store.changeAccess(id,mapOf("enabled" to true, "visible" to listOf("CLAUDE"), "modelAccess" to mapOf("CLAUDE" to listOf("test/model"))))
        assertTrue(runCatching { permit() }.isFailure)
        store.changeAccess(id,mapOf("modelAccess" to mapOf("CLAUDE" to listOf("pro"))))
        permit()
        store.save(data + mapOf("id" to id, "apiKey" to "key-rotated"))
        assertTrue(runCatching { permit() }.isFailure)
        store.remove(id)
        assertTrue(runCatching { permit() }.isFailure)
    }

    @Test fun channelInputsCannotAddSecretAsModelOrInventAnAgent(){
        assertThrows(IllegalArgumentException::class.java) {store.save(profile+("models" to listOf("test/model","hidden-example")))}
        assertThrows(IllegalArgumentException::class.java) {store.save(profile+("models" to listOf("test/model","x/../y")))}
        assertThrows(IllegalArgumentException::class.java) {store.save(profile+("models" to listOf("x")))}
        assertThrows(IllegalArgumentException::class.java) {store.save(profile+("visible" to listOf("NOPE")))}
    }
}
