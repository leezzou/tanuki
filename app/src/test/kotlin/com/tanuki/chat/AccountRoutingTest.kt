package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import io.flutter.plugin.common.MethodCall
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountRoutingTest {
    private val vault = object : SecretVault {
        val entries = mutableMapOf<String, String>()
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val store = AccountProfiles(vault)
    private val codex = AgentProgram.CODEX
    private val id = "deepseek-" + "d".repeat(32)
    private val second = "deepseek-" + "e".repeat(32)
    private val models = mapOf("flash" to "F", "pro" to "P")

    private fun allowCodex(key: String) {
        store.deepSeek(key, models)
        store.changeAccess(key, mapOf("visible" to listOf("CODEX")))
    }

    @Test fun duplicateAssignmentsNeverFallBackToVendorLogin() {
        allowCodex(id)
        allowCodex(second)
        val rows = JSONArray(vault.get("profiles"))
        rows.objects().forEach { it.put("agents", JSONArray(listOf("CODEX"))) }
        vault.put("profiles", rows.toString())
        assertThrows(IllegalStateException::class.java) { store.binding(codex) }
        assertThrows(IllegalStateException::class.java) { store.connection(codex) }
    }

    @Test fun staleAvailabilityCannotReenableSignedOutAccountOrAnotherIdentity() {
        allowCodex(id)
        store.assign(codex, id, "flash")
        val bound = requireNotNull(store.binding(codex))
        val row = store.get(id).put("signedIn", false)
        assertFalse(ChannelAccess.allowed(row, "CODEX", "flash"))
        assertTrue(bound.issue(row).isNotEmpty())
        row.put("signedIn", true).put("id", second)
        assertTrue(bound.issue(row).isNotEmpty())
    }

    @Test fun aBadCatalogEntryCannotHideOtherGrantedDeepSeekModels() {
        val response = JSONObject("""{"data":[{"id":"flash"},{"id":"bad","input_modalities":[8]},
            {"id":"pro","output_modalities":["text"]},{"id":12345},{"id":null},{"id":"pic","output_modalities":["image"]}]}""")
        assertEquals(listOf("flash","pro"), deepSeekModels(response).keys.toList())
    }

    private fun select(view: String = id, model: String = "flash") =
        CliSelection.checked("phone", "phone", view, store.get(view).getString("revision"), model, false)

    private fun official() = CliSelection.checked("phone", "phone", "", null, null, true)

    @Test fun zeroOrPartialPayloadCannotResetTheSelectedChannel() {
        allowCodex(id)
        val selected = select()
        store.applySelection(codex, selected)
        fun attempt(scope: String? = "phone", profile: String = id, version: String? = "v", model: String? = "flash", reset: Boolean = false) {
            assertThrows(IllegalArgumentException::class.java) {
                CliSelection.checked(scope, "phone", profile, version, model, reset)
            }
        }
        attempt(scope = "previous")
        attempt(scope = null)
        attempt(version = "")
        attempt(model = null)
        attempt(profile = "", version = null, model = null)
        attempt(reset = true)
        attempt(profile = "", reset = true)
        assertEquals(id, store.binding(codex, selected)?.id)
    }

    @Test fun delayedConnectCannotChargeAnotherKeyOrUseVendorLogin() {
        allowCodex(id)
        allowCodex(second)
        val chosen = select()
        store.applySelection(codex, chosen)
        val first = requireNotNull(store.binding(codex, chosen))
        assertTrue(first.hosted)
        assertEquals("flash", first.model)
        store.applySelection(codex, select(second))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertEquals(second, store.binding(codex)?.id)
        store.applySelection(codex, official())
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertNull(store.binding(codex, official()))
        store.applySelection(codex, chosen)
        assertThrows(IllegalStateException::class.java) { store.binding(codex, official()) }
    }

    @Test fun failedFirstConnectRetainsSelectionUntilSuccessfulRetry() {
        allowCodex(id)
        allowCodex(second)
        val chosen = select()
        store.applySelection(codex, chosen)
        val thread = AgentThread(codex).apply { pinSelection(chosen) }
        assertEquals("pending", thread.route)
        store.applySelection(codex, select(second))
        repeat(2) {
            assertThrows(IllegalStateException::class.java) { store.binding(codex, thread.pendingSelection) }
        }
        store.applySelection(codex, chosen)
        val first = requireNotNull(store.binding(codex, thread.pendingSelection))
        thread.route = "managed|${first.revision}|${first.model}"
        assertNull(thread.pendingSelection)
        assertThrows(IllegalStateException::class.java) { thread.pinSelection(select(second)) }
    }

    @Test fun explicitVendorSettingsNeverChargeNewOrLegacyAssignments() {
        for (action in listOf("agent", "parallelAdd")) {
            val args = mapOf("program" to "CODEX", "useDefault" to true, "scope" to "phone")
            val call = MethodCall(action, args)
            val pinned = requireNotNull(requestedCliDefault(call, false, "phone"))
            store.applySelection(codex, official())
            assertNull(store.binding(codex, pinned))
            allowCodex(id)
            store.assign(codex, id, "pro")
            assertThrows(IllegalStateException::class.java) { store.binding(codex, pinned) }
            assertEquals(id, store.binding(codex)?.id)
            val legacy = store.account("deepseek-account", "旧登录", listOf("flash"))
            store.assign(codex, legacy, "flash")
            assertThrows(IllegalStateException::class.java) { store.binding(codex, pinned) }
            assertEquals(legacy, store.binding(codex)?.id)
            assertThrows(IllegalArgumentException::class.java) { requestedCliDefault(call, true, "phone") }
            assertThrows(IllegalArgumentException::class.java) { requestedCliDefault(call, false, "other") }
            for (key in listOf("profileId", "revision", "model")) {
                assertThrows(IllegalArgumentException::class.java) {
                    requestedCliDefault(MethodCall(action, args + (key to "unexpected")), false, "phone")
                }
            }
            assertNull(requestedCliDefault(MethodCall(action, mapOf("program" to "CODEX")), false, "phone"))
        }
    }

    @Test fun switchingModelsOrNarrowingAccessDuringLaunchIsNotImplicitConsent() {
        allowCodex(id)
        val chosen = select(model = "pro")
        store.applySelection(codex, chosen)
        store.applySelection(codex, select())
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        store.applySelection(codex, chosen)
        store.changeAccess(id, mapOf("modelAccess" to mapOf("CODEX" to listOf("flash"))))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, chosen) }
        assertThrows(IllegalArgumentException::class.java) { store.applySelection(codex, chosen) }
    }

    @Test fun stalePickerCannotSelectAReplacedApiKey() {
        val seed = mapOf("provider" to "openai", "name" to "测试", "agents" to emptyList<String>(),
            "model" to "flash", "models" to listOf("flash","pro"), "apiKey" to "fixture-original")
        val channel = store.save(seed)
        val chosen = select(channel)
        allowCodex(id)
        store.applySelection(codex, select())
        store.save(seed + mapOf("id" to channel, "apiKey" to "fixture-rotated"))
        assertThrows(IllegalStateException::class.java) { store.applySelection(codex, chosen) }
        assertEquals(id, store.binding(codex)?.id)
        val current = select(channel)
        store.applySelection(codex, current)
        assertEquals(channel, store.binding(codex, current)?.id)
        store.save(seed + mapOf("id" to channel, "agents" to listOf("CODEX"), "apiKey" to "fixture-third"))
        assertThrows(IllegalStateException::class.java) { store.binding(codex, current) }
    }

    @Test fun explicitLegacyDshAccountsRemainSelectableOutsideSetup() {
        val legacy = store.account("deepseek-account","本机旧登录", listOf("flash","pro"))
        assertTrue(store.launchOptions().isEmpty())
        val chosen = select(legacy)
        store.applySelection(codex, chosen)
        val binding = requireNotNull(store.binding(codex, chosen))
        assertTrue(binding.account)
        assertFalse(binding.hosted)
        assertThrows(IllegalStateException::class.java) { store.bindChoice(codex, chosen.pick!!) }
    }
}
