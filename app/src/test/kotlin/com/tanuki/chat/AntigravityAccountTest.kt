package com.tanuki.chat

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AntigravityAccountTest {
    private val vault = object : SecretVault {
        val data = mutableMapOf<String, String>()
        override fun get(name: String) = data[name]
        override fun put(name: String, value: String) { data[name] = value }
        override fun remove(name: String) { data.remove(name) }
    }
    private val profiles = AccountProfiles(vault)
    private val agy = AgentProgram.ANTIGRAVITY
    private val id = "deepseek-" + "a".repeat(32)
    private val models = mapOf("ds-a" to "A", "vendor/pro" to "B")
    private fun select(key: String = id, model: String = "vendor/pro") =
        AgentModelChoice(key, profiles.get(key).getString("revision"), model)
    private fun allow(key: String = id) = profiles.changeAccess(key, mapOf(
        "visible" to listOf("CODEX", "ANTIGRAVITY"),
        "antigravity" to true,
        "modelAccess" to mapOf("ANTIGRAVITY" to listOf("vendor/pro"))
    ))

    @Test fun oldDefaultAndBulkVisibilityDoNotGrantANewAgent() {
        profiles.deepSeek(id, models)
        assertFalse(ChannelAccess.allowed(profiles.get(id), agy.name))
        val row = profiles.get(id)
        row.remove("visible")
        assertFalse(ChannelAccess.allowed(row, agy.name))
        row.put("visible", JSONArray(ChannelAccess.all))
        assertFalse(ChannelAccess.allowed(row, agy.name))
        profiles.changeAccess(id, mapOf("visible" to ChannelAccess.all))
        assertFalse(ChannelAccess.allowed(profiles.get(id), agy.name))
        assertTrue(ChannelAccess.allowed(profiles.get(id), "CODEX"))
        assertTrue(runCatching { profiles.bindChoice(agy, select()) }.isFailure)
    }

    @Test fun compatibilityRequiresVerifiedLocalVersionAndKeepsLegacyDshSeparate() {
        val row = mapOf("program" to agy.name,"state" to "INSTALLED","source" to "LOCAL","version" to "1.6.4")
        assertTrue(managedAntigravity(row, true))
        assertFalse(managedAntigravity(row, false))
        assertFalse(managedAntigravity(row - "source", true))
        assertFalse(managedAntigravity(row + ("program" to "CODEX"), true))
        assertFalse(managedAntigravity(row + ("state" to "AVAILABLE"), true))
        for (version in listOf("", "1.5.99", "1.6.3", "1.6.4-alpha", "1.6.4.1", "1.06.04")) {
            assertFalse(managedAntigravity(row + ("version" to version), true))
        }
        for (version in listOf("1.6.10", "1.7.0", "2.0.0")) {
            assertTrue(managedAntigravity(row + ("version" to version), true))
        }
        assertTrue(AccountProfiles.forHost(false).values.none { agy.name in it })
        assertTrue(agy.name in AccountProfiles.forHost(true).getValue(DEEPSEEK_PROVIDER))
        assertTrue(agy.name in AccountProfiles.forHost(true).getValue(PLAN_PROVIDER))
        assertFalse(agy.name in AccountProfiles.forHost(true).getValue(ChannelAccess.DEEPSEEK))
        val legacy = profiles.account(ChannelAccess.DEEPSEEK, "旧登录", listOf("vendor/pro"))
        allow(legacy)
        assertFalse(ChannelAccess.allowed(profiles.get(legacy), agy.name))
        assertTrue(runCatching { profiles.assign(agy, legacy) }.isFailure)
    }

    @Test fun localInventoryCanRecoverAfterDowngradeOrFailedProbe() = runBlocking {
        val setup = AgentSetup(this, {}) { _, _ -> error("只允许清单检测") }
        suspend fun read(state: String) {
            val rows = AgentProgram.entries.joinToString("\n") {
                it.name + " " + if (it == agy) state else "MISSING"
            }
            setup.refresh {
                object : AgentPipe {
                    override val input = "START\n$rows\nDONE\n".byteInputStream()
                    override val output = ByteArrayOutputStream()
                    override fun close() = input.close()
                }
            }
        }
        read("INSTALLED 1.6.4 1.6.4 LOCAL")
        assertTrue(setup.verifiedAgy(true))
        assertFalse(setup.verifiedAgy(false))
        setup.invalidateAntigravity()
        assertFalse(setup.verifiedAgy(true))
        read("AVAILABLE")
        assertFalse(setup.verifiedAgy(true))
        read("INSTALLED 1.6.2 1.6.4 LOCAL")
        assertFalse(setup.verifiedAgy(true))
        read("INSTALLED 1.7.1 1.7.1 OFFLINE")
        assertTrue(setup.verifiedAgy(true))
    }

    @Test fun newChatUsesCurrentDefaultWithoutRebindingOldChatOrFallingBackOnRevocation() {
        val second = "deepseek-" + "b".repeat(32)
        assertNull(profiles.freshSelection(agy).pick)
        for (key in listOf(id, second)) {
            profiles.deepSeek(key, models)
            allow(key)
        }
        val first = profiles.bindChoice(agy, select())
        val previous = profiles.freshSelection(agy)
        assertEquals(select(), previous.pick)
        profiles.assign(agy, second, "vendor/pro")
        val next = profiles.freshSelection(agy)
        assertEquals(select(second), next.pick)
        assertEquals(id, first.requireAvailable(profiles).getString("id"))
        assertTrue(runCatching { profiles.binding(agy, previous) }.isFailure)
        profiles.changeAccess(second, mapOf("visible" to listOf(agy.name), "antigravity" to true,
            "modelAccess" to mapOf(agy.name to models.keys.toList())))
        profiles.assign(agy, second, "ds-a")
        val switched = profiles.freshSelection(agy)
        assertEquals(select(second, "ds-a"), switched.pick)
        assertTrue(runCatching { profiles.binding(agy, next) }.isFailure)
        profiles.changeAccess(second, mapOf("enabled" to false))
        assertTrue(runCatching { profiles.freshSelection(agy) }.isFailure)
        assertTrue(runCatching { profiles.binding(agy, switched)!!.requireAvailable(profiles) }.isFailure)
        profiles.applySelection(agy, CliSelection.personal())
        assertNull(profiles.freshSelection(agy).pick)
        assertTrue(runCatching { profiles.binding(agy, switched) }.isFailure)
    }

    @Test fun managedKeysOnlyAndSelectionNeverRevealsCredentialToCli() {
        val draft = mapOf("provider" to "openai", "name" to "本机测试", "apiKey" to "synthetic-only",
            "model" to "ds-a", "models" to models.keys.toList(), "agents" to listOf("CODEX"))
        assertTrue(runCatching { profiles.save(draft + ("agents" to listOf(agy.name))) }.isFailure)
        assertTrue(runCatching { profiles.save(draft + ("antigravity" to true)) }.isFailure)
        val key = profiles.save(draft)
        assertFalse(ChannelAccess.allowed(profiles.get(key), agy.name))
        allow(key)
        val bound = profiles.bindChoice(agy, select(key))
        assertTrue(bound.config().getBoolean("managed"))
        assertFalse(bound.config().toString().contains("synthetic-only"))
        assertFalse(profiles.launchOptions().toString().contains("synthetic-only"))
        assertTrue(runCatching { profiles.connection(agy) }.isFailure)
        assertTrue(runCatching { profiles.binding(agy, CliSelection.personal()) }.isFailure)
        profiles.applySelection(agy, CliSelection.personal())
        assertNull(profiles.binding(agy, CliSelection.personal()))
        assertEquals(0, profiles.connection(agy).second.length())
        assertEquals(key, profiles.binding(AgentProgram.CODEX)?.id)
        val unmanaged = profiles.save((draft - "models") + ("name" to "旧配置"))
        profiles.changeAccess(unmanaged, mapOf("visible" to listOf(agy.name), "antigravity" to true))
        assertFalse(ChannelAccess.allowed(profiles.get(unmanaged), agy.name))
    }

    @Test fun explicitHostedGrantRechecksScopeAndSupportsRevocation() {
        profiles.deepSeek(id, models)
        allow()
        assertTrue(runCatching { profiles.bindChoice(agy, select(model = "ds-a")) }.isFailure)
        assertTrue(runCatching { profiles.bindChoice(agy, select().copy(revision = "stale")) }.isFailure)
        val bound = profiles.bindChoice(agy, select())
        assertTrue(bound.hosted)
        assertEquals("vendor/pro", bound.config().getString("model"))
        assertFalse(bound.config().has("baseUrl"))
        profiles.deepSeek(id, models)
        assertEquals("", bound.issue(profiles))
        profiles.changeAccess(id, mapOf("enabled" to false))
        assertEquals("渠道已暂停", bound.issue(profiles))
        profiles.changeAccess(id, mapOf("enabled" to true))
        assertEquals("", bound.issue(profiles))
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        assertTrue(bound.issue(profiles).isNotEmpty())
        assertTrue(runCatching { bound.requireAvailable(profiles) }.isFailure)
        assertTrue(runCatching { profiles.binding(agy) }.isFailure)
        profiles.changeAccess(id, mapOf("visible" to ChannelAccess.all))
        assertFalse(ChannelAccess.allowed(profiles.get(id), agy.name))
    }
}
