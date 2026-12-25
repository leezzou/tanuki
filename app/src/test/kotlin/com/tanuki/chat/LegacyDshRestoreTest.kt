package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import com.tanuki.storage.SnapshotFormat
import java.io.File
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 用真实的恢复日志格式、账号存储和归档逻辑复现同名模型换账号的场景，不读设备数据。 */
class LegacyDshRestoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val state by lazy { folder.newFolder("state") }
    private val values = mutableMapOf<String, String>()
    private val vault = object : SecretVault {
        override fun get(name: String) = values[name]
        override fun put(name: String, value: String) { values[name] = value }
        override fun remove(name: String) { values.remove(name) }
    }
    private val codex = AgentProgram.CODEX
    private val claude = AgentProgram.CLAUDE
    private fun profiles() = AccountProfiles(vault) { SnapshotFormat.login(state, "") }
    private fun legacy(store: AccountProfiles) =
        store.account(ChannelAccess.DEEPSEEK, "旧本机登录", listOf("flash", "pro"))
    private fun restore(token: String, phase: String = "verified") {
        File(state, SnapshotFormat.JOURNAL).writeText(JSONObject().put("phase", phase)
            .put("snapshot", "snapshot-1").put("token", token).toString())
    }

    @Test fun restoredLoginDoesNotReuseArchivedAuthorizationOrOtherAgentsDefault() {
        val before = profiles()
        val id = legacy(before)
        before.assign(codex, id, "pro")
        before.assign(claude, id, "flash")
        val old = before.freshSelection(codex)
        val binding = checkNotNull(before.binding(codex, old))
        val agent = AgentThread(codex).also {
            it.models.pinned = old
            it.route = "managed|${binding.revision}|pro"
            it.continuation = "saved-cli-session"
            it.draft = "未发送"
            it.restoreMessage(JSONObject().put("text", "已归档"))
        }
        fun archives() = AgentArchive({ prefix -> values.keys.filter { it.startsWith(prefix) } }, vault, "phone")
        archives().snapshot(agent).invoke()
        assertEquals(binding, profiles().binding(codex, old))

        // 即使 DSH 已启动并同步了完全相同的目录，也不能用 A 账号接力 B 的对话。
        restore("restore-of-A")
        assertTrue(binding.issue(before).isNotEmpty())
        val now = profiles()
        assertEquals(id, legacy(now))
        val restored = archives().load().single()
        assertEquals("未发送", restored.draft)
        assertEquals("saved-cli-session", restored.continuation)
        val pinned = checkNotNull(restored.models.pinned)
        val pick = checkNotNull(old.pick)
        val updated = pick.copy(revision = now.get(id).getString("revision"))
        assertNotEquals(pick.revision, updated.revision)
        assertFalse(now.list().toString().contains("restore-of-A"))
        assertEquals(listOf("CODEX", "CLAUDE"), now.list().single()["reviewDsh"])
        now.changeAccess(id, mapOf("enabled" to false))
        now.changeAccess(id, mapOf("enabled" to true))
        assertTrue(runCatching { now.assign(codex, id, "pro") }.isFailure)
        repeat(2) {
            val reopened = profiles()
            assertThrows(LegacyDshChanged::class.java) { reopened.conversationRoute(codex, pinned) }
            assertTrue(runCatching { reopened.independentSelection(codex, pinned, restored.route) }.isFailure)
            assertTrue(runCatching { reopened.launchBinding(codex, pick) }.isFailure)
            assertTrue(runCatching { reopened.applySelection(codex, old) }.isFailure)
            assertTrue(runCatching { reopened.binding(codex, CliSelection.personal()) }.isFailure)
            assertTrue(runCatching { reopened.binding(codex) }.isFailure)
            assertTrue(runCatching { reopened.freshSelection(codex) }.isFailure)
            val disabled = reopened.launchOptions().single()
            assertEquals(listOf("CODEX", "CLAUDE"), disabled["agents"])
            assertEquals(false, disabled["available"])
        }
        now.applySelection(codex, CliSelection.launched(updated))
        val confirmed = profiles()
        assertEquals(updated, confirmed.freshSelection(codex).pick)
        assertEquals(listOf("CODEX"), confirmed.launchOptions().single()["visible"])
        assertEquals(listOf("CLAUDE"), confirmed.list().single()["reviewDsh"])
        assertTrue(runCatching { confirmed.freshSelection(claude) }.isFailure)
        assertThrows(LegacyDshChanged::class.java) { confirmed.conversationRoute(codex, pinned) }
        assertTrue(runCatching { confirmed.independentSelection(codex, null, restored.route) }.isFailure)
        assertTrue(binding.issue(confirmed).isNotEmpty())
        restore("another-restore-of-A")
        assertTrue(runCatching { profiles().launchBinding(codex, updated) }.isFailure)
        assertTrue(runCatching { profiles().freshSelection(codex) }.isFailure)
    }

    @Test fun onlyLocalStaleAuthorizationChangesTheReconnectAction() {
        val thread = AgentThread(codex)
        fun finish(reselect: Boolean = false, remote: Boolean = false, cancelled: Boolean = false): Boolean {
            val owner = Job()
            thread.job = owner
            if (cancelled) owner.cancel()
            assertTrue(thread.finishConnection(owner, "相同提示", remote, reselect = reselect))
            return thread.frame()["cliReselect"] == true
        }
        assertFalse(finish())
        assertTrue(finish(reselect = true))
        thread.error = ""
        assertFalse(thread.frame()["cliReselect"] == true)
        assertFalse(finish(reselect = true, remote = true))
        assertFalse(finish(reselect = true, cancelled = true))
        thread.update(mapOf("type" to "ready"))
        assertFalse(finish(reselect = true))
        assertFalse(finish())
    }

    @Test fun accountAssignedAfterRestoreStaysSelectedUntilASeparateRestore() {
        restore("already-restored")
        val store = profiles()
        val id = legacy(store)
        val selected = CliSelection.launched(AgentModelChoice(id, store.get(id).getString("revision"), "flash"))
        store.applySelection(codex, selected)
        legacy(profiles())
        assertEquals(selected.pick, profiles().freshSelection(codex).pick)
        val key = profiles().get(id).getString("revision")
        restore("new-restore")
        assertNotEquals(key, profiles().get(id).getString("revision"))
        assertTrue(runCatching { store.applySelection(codex, selected) }.isFailure)
        store.applySelection(codex, CliSelection.personal())
        assertNull(profiles().freshSelection(codex).pick)
        assertFalse(profiles().list().single().containsKey("reviewDsh"))
    }

    @Test fun unreadableOrUnverifiedRestoreBlocksOnlyLegacyDsh() {
        val store = profiles()
        val id = legacy(store)
        store.assign(codex, id, "flash")
        val original = checkNotNull(store.binding(codex))
        val independent = "deepseek-" + "d".repeat(32)
        store.deepSeek(independent, mapOf("flash" to "F"))
        store.changeAccess(independent, mapOf("visible" to listOf("CLAUDE")))
        store.assign(claude, independent, "flash")
        val phone = checkNotNull(store.binding(claude))
        val keyId = store.saveFromEditor(mapOf("name" to "测试渠道", "provider" to "openai",
            "apiKey" to "synthetic-key", "agents" to listOf("QWEN"),
            "model" to "flash", "models" to listOf("flash")), false)
        val api = checkNotNull(store.binding(AgentProgram.QWEN))
        for (phase in listOf("prepared", "switched", "broken", "verified")) {
            restore("synthetic-account", phase)
            assertTrue(original.issue(store).isNotEmpty())
            assertTrue(runCatching { store.freshSelection(codex) }.isFailure)
            assertEquals(phone, store.binding(claude))
            assertEquals(api, store.binding(AgentProgram.QWEN))
            store.changeAccess(independent, mapOf("enabled" to false))
            assertTrue(phone.issue(store).isNotEmpty())
            store.changeAccess(independent, mapOf("enabled" to true))
            store.changeAccess(keyId, mapOf("enabled" to false))
            assertTrue(api.issue(store).isNotEmpty())
            store.changeAccess(keyId, mapOf("enabled" to true))
            assertEquals("", api.issue(store))
            assertEquals("", phone.issue(store))
        }
    }
}
