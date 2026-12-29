// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelSpecStoreTest {
    private class Memory : SecretVault {
        val data = mutableMapOf<String,String>()
        var fail = false
        var unreadable = false
        override fun getStrict(name: String): String? {
            if (unreadable) error("synthetic-unreadable")
            return get(name)
        }
        @Synchronized override fun get(name: String) = data[name].also { Thread.yield() }
        @Synchronized override fun put(name: String, value: String) {
            if (fail) error("synthetic-private-path")
            check(name.matches(Regex("[a-z0-9_-]{1,160}")))
            data[name] = value
        }
        @Synchronized override fun remove(name: String) { data.remove(name) }
    }

    private val vault = Memory()
    private val store get() = ModelSpecStore(vault)
    private val first = "one/full-model"
    private val second = "two/full-model"
    private fun row(provider: String = "openai", rev: String = "r", id: String = "p") =
        JSONObject().put("id", id).put("revision", rev).put("provider", provider)
            .put("editRevision", "edit").put("models", JSONArray(listOf(first, second))).put("noAuth", true)

    private fun read(profile: JSONObject, model: String = first) = store.read(profile, model, "scope")
    private fun apply(profile: JSONObject, value: Any?, view: Frame = read(profile)): Frame =
        store.set(profile, view["modelId"] as String, "scope", view["editRevision"] as String,
            view["specRevision"] as String, mapOf("outputCap" to value))

    private fun refresh(profile: JSONObject, json: String, complete: Boolean = true, model: String = first) {
        val list = ModelSpecCatalog(profile.getString("provider"))
        list.add(model, JSONObject(json).put("id", model))
        store.refresh(profile, list, complete)
    }

    private fun section(view: Frame, field: String) = view[field] as Map<*, *>
    private fun fact(view: Frame, key: String) = (section(view, "facts")[key] as? Map<*, *>)?.get("value")

    @Test fun noClaimsUntilDeclaredAndManualLimitsAreIsolated() {
        val p = row()
        val initial = read(p)
        assertTrue(section(initial, "facts").isEmpty())
        assertTrue(section(initial, "settings").isEmpty())
        assertEquals("managedLocalCli", section(initial, "effective")["appliesTo"])
        assertNull(store.outputCap(p, first))
        val updated = apply(p, 250, initial)
        assertEquals(250, section(updated, "settings")["outputCap"])
        assertEquals(250, section(updated, "effective")["outputCap"])
        assertEquals("edit", updated["editRevision"])
        assertNotEquals(initial["specRevision"], updated["specRevision"])
        assertEquals(250, store.outputCap(p, first))
        assertNull(store.outputCap(p, second))
        assertNull(store.outputCap(row(id = "other"), first))
        assertNull(store.outputCap(row(rev = "next"), first))
        assertNull(store.outputCap(row(provider = "google"), first))
        assertThrows(Exception::class.java) { apply(p, 99, initial) }
        assertThrows(Exception::class.java) { apply(row(id = "other"), 111, initial) }
        assertThrows(Exception::class.java) { apply(row(rev = "new"), 111, initial) }
        assertThrows(Exception::class.java) { apply(p, 111, initial + ("modelId" to second)) }
        assertThrows(Exception::class.java) { apply(p.put("editRevision", "other"), 111, updated) }
        val reset = apply(p, null)
        assertNull(store.outputCap(p, first))
        assertNotEquals(initial["specRevision"], reset["specRevision"])
        assertThrows(Exception::class.java) { apply(p, 111, initial + ("editRevision" to "other")) }
    }

    @Test fun parsesGatewayDeclarationsWithoutStoringCatalogOrLosingFalse() {
        val p = row("magpie")
        refresh(p, """{"display_name":"private-marker","context_length":4096,"max_input_tokens":3600,
            "max_context_window":500000,"max_output_tokens":1024,"modalities":{"input":["text"],"output":["image"]},
            "reasoning":true,"supported_reasoning_levels":[{"effort":"low"},"high","high","private-marker"],
            "supported_parameters":["tools","tool_choice"]}""")
        val v = read(p)
        assertEquals(4096, fact(v, "context"))
        assertEquals(3600, fact(v, "inputLimit"))
        assertEquals(1024, fact(v, "outputLimit"))
        assertEquals(false, fact(v, "imageInput"))
        assertEquals(true, fact(v, "tools"))
        assertEquals(true, fact(v, "reasoning"))
        assertEquals(listOf("low", "high"), fact(v, "efforts"))
        assertTrue(section(v, "facts").values.all { (it as Map<*, *>)["source"] == "gateway" })
        assertFalse("private-marker" in v.toString())
        assertEquals(1024, section(v, "effective")["outputCapLimit"])
        assertThrows(Exception::class.java) { apply(p, 1025) }
        assertNull(store.outputCap(p, first))
    }

    @Test fun invalidFieldsAreIsolatedAndDoNotImplyOtherAbilities() {
        val p = row()
        refresh(p, """{"context_length":"999","max_input_tokens":3.1,"max_output_tokens":99999999999,
            "max_context_window":888,"supports_dynamic_tools":true,"tools":{"dynamic_load":true},
            "supported_parameters":["tool_choice"],"input_modalities":[1],"output_modalities":["image"],
            "reasoning":true,"reasoning_levels":["secret-unlisted"]}""")
        val v = read(p)
        assertEquals(setOf("reasoning"), section(v, "facts").keys)
        assertEquals(true, fact(v, "reasoning"))
        refresh(p, """{"context_window":600,"tool_call":false,"supports_images":true,"reasoning":false}""")
        assertEquals(600, fact(read(p), "context"))
        assertEquals(false, fact(read(p), "tools"))
        assertEquals(false, fact(read(p), "reasoning"))
        assertEquals(true, fact(read(p), "imageInput"))
        assertThrows(Exception::class.java) { apply(p, 601) }
    }

    @Test fun googleInputLimitDoesNotBecomeContextAndMismatchedIdsAreIgnored() {
        val p = row("google")
        val c = ModelSpecCatalog("google")
        c.add(first, JSONObject().put("name", "models/$first").put("inputTokenLimit", 100).put("outputTokenLimit", 800))
        c.add(second, JSONObject().put("id", first).put("outputTokenLimit", 800))
        store.refresh(p, c, true)
        assertNull(fact(read(p), "context"))
        assertEquals(100, fact(read(p), "inputLimit"))
        assertEquals(800, fact(read(p), "outputLimit"))
        assertTrue(section(read(p, second), "facts").isEmpty())
        apply(p, 700)
        assertEquals(700, store.outputCap(p, first))
        assertThrows(Exception::class.java) { store.refresh(p, ModelSpecCatalog("magpie"), true) }
    }

    @Test fun restrictionsSurviveIncompleteRefreshRemovalAndLoweredLimits() {
        val p = row()
        refresh(p, """{"context_window":4000,"max_output_tokens":1000,"input_modalities":["image","text"]}""")
        val firstView = apply(p, 800)
        refresh(p, """{"max_output_tokens":500}""", false)
        assertEquals(4000, fact(read(p), "context"))
        assertEquals(800, section(read(p), "settings")["outputCap"])
        assertEquals(500, store.outputCap(p, first))
        assertThrows(Exception::class.java) { apply(p, 400, firstView) }
        p.put("models", JSONArray(listOf(second)))
        refresh(p, """{"max_output_tokens":100}""", model = second)
        assertThrows(Exception::class.java) { read(p, first) }
        p.put("models", JSONArray(listOf(first, second)))
        assertEquals(800, store.outputCap(p, first))
        assertNull(store.outputCap(p, second))
        refresh(p, """{"context_length":3000}""")
        assertNull(fact(read(p), "outputLimit"))
        assertEquals(800, store.outputCap(p, first))
    }

    @Test fun onlyManagedKeysAndIndependentDeepSeekAreEligible() {
        val p = row().apply { remove("noAuth"); put("apiKey", "synthetic-only") }
        assertTrue(ModelSpecStore.supports(p))
        assertFalse("synthetic-only" in read(p).toString())
        val account = row("deepseek-login", id = "deepseek-" + "a".repeat(32)).put("account", true)
        account.remove("noAuth")
        assertEquals(131072, section(read(account), "effective")["outputCapLimit"])
        assertNull(fact(read(account), "outputLimit"))
        assertThrows(Exception::class.java) { apply(account, 131073) }
        apply(account, 131072)
        for (bad in listOf(row().apply { remove("models") }, row().apply { remove("noAuth") },
            row("plan").put("account", true), row("deepseek-account").put("account", true))) {
            assertFalse(ModelSpecStore.supports(bad))
            assertNull(store.outputCap(bad, first))
            assertThrows(Exception::class.java) { read(bad) }
        }
    }

    @Test fun patchesRequireOneExplicitKeyAndPositiveInteger() {
        val p = row()
        val v = read(p)
        for (bad in listOf(false, true, -1, 0, 1.0, "100", Long.MAX_VALUE, JSONObject.NULL)) {
            assertThrows(Exception::class.java) { apply(p, bad, v) }
        }
        for (bad in listOf(emptyMap<String,Any>(), mapOf("outputCap" to 1, "foo" to "no"))) {
            assertThrows(Exception::class.java) {
                store.set(p, first, "scope", "edit", v["specRevision"] as String, bad)
            }
        }
        assertNull(store.outputCap(p, first))
        apply(p, 1L)
        assertEquals(1, store.outputCap(p, first))
    }

    @Test fun unreadableStorageIsNeverTreatedAsNoLimitOrOverwritten() {
        val p = row()
        apply(p, 44)
        val before = vault.data.toMap()
        vault.fail = true
        val failed = assertThrows(IllegalStateException::class.java) { apply(p, 55) }
        assertFalse("synthetic" in failed.toString())
        assertEquals(before, vault.data)
        vault.fail = false
        val key = vault.data.keys.single()
        vault.data[key] = "damaged"
        assertThrows(IllegalStateException::class.java) { store.outputCap(p, first) }
        assertThrows(IllegalStateException::class.java) { refresh(p, """{"max_output_tokens":256}""") }
        assertEquals("damaged", vault.data[key])
        store.clear("p")
        assertTrue(vault.data.isEmpty())
    }

    @Test fun simultaneousEditorsCannotOverwriteOtherChanges() {
        val p = row()
        val v = read(p)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val edits = (1..10).map { n -> pool.submit<Boolean> {
                start.await()
                runCatching { apply(p, n, v) }.isSuccess
            } }
            start.countDown()
            assertEquals(1, edits.count { it.get(5, TimeUnit.SECONDS) })
        } finally { pool.shutdownNow() }
        assertTrue(store.outputCap(p, first) in 1..10)
    }

    @Test fun unreadableCiphertextAndMisplacedRecordsNeverBypassCaps() {
        val p = row()
        val other = row(id = "other")
        apply(p, 4)
        apply(other, 7)
        assertEquals(2, vault.data.size)
        vault.unreadable = true
        val failure = assertThrows(IllegalStateException::class.java) { store.outputCap(p, first) }
        assertFalse("synthetic-unreadable" in failure.toString())
        vault.unreadable = false
        val slot = specStorageKey("p")
        val data = vault.data.getValue(slot)
        val modified = Base64.getDecoder().decode(data)
        modified[modified.lastIndex] = (modified.last().toInt() xor 1).toByte()
        for (bad in listOf(data.dropLast(4), Base64.getEncoder().encodeToString(modified),
            vault.data.getValue(specStorageKey("other")))) {
            vault.data[slot] = bad
            assertThrows(IllegalStateException::class.java) { store.outputCap(p, first) }
            assertEquals(7, store.outputCap(other, first))
        }
        store.clear("p")
        assertNull(store.outputCap(p, first))
        assertEquals(7, store.outputCap(other, first))
    }

    @Test fun fullCatalogFitsOneChannelAndHasNoFreeTextOrRawIdentifiers() {
        val names = (1..1000).map { "private-model-$it" }
        val p = row(id = "private-profile-47", rev = "private-revision-79")
            .put("models", JSONArray(names))
        val list = ModelSpecCatalog("openai")
        for ((index, id) in names.withIndex()) {
            list.add(id, JSONObject().put("id", id).put("description", "private-description")
                .put("context_length", 2048).put("max_output_tokens", index + 1)
                .put("input_modalities", JSONArray(listOf("text", "image")))
                .put("reasoning_levels", JSONArray(modelSpecLevels)).put("tool_call", false))
        }
        store.refresh(p, list, true)
        assertEquals(1, vault.data.size)
        val bytes = Base64.getDecoder().decode(vault.data.values.single())
        assertTrue(bytes.size < 128 * 1024)
        assertFalse("private-" in bytes.toString(Charsets.ISO_8859_1))
        assertEquals(1, fact(read(p, names.first()), "outputLimit"))
        assertEquals(1000, fact(read(p, names.last()), "outputLimit"))
        assertEquals(modelSpecLevels, fact(read(p, names.last()), "efforts"))
        apply(p, 500, read(p, names.last()))
        assertEquals(500, store.outputCap(p, names.last()))
        assertNull(store.outputCap(p, names.first()))
    }

    @Test fun unrelatedModelsPreserveTicketsAndChangedScopesCannotCommit() {
        val p = row()
        val v = read(p)
        refresh(p, """{"max_output_tokens":256}""", model = second)
        assertEquals(v["specRevision"], read(p)["specRevision"])
        assertThrows(Exception::class.java) {
            store.set(p, first, "another", "edit", v["specRevision"] as String, mapOf("outputCap" to 128))
        }
        apply(p, 77, v)
        val previous = vault.data.toMap()
        val unchanged = read(p)
        apply(p, 77, unchanged)
        assertEquals(previous, vault.data)
        assertEquals(unchanged["specRevision"], read(p)["specRevision"])
        val next = row(rev = "rotated")
        assertNull(store.outputCap(next, first))
        assertTrue(section(read(next, second), "facts").isEmpty())
        apply(next, 33)
        assertEquals(33, store.outputCap(next, first))
        assertNull(store.outputCap(p, first))
    }

    @Test fun contradictoryOrIncompleteDeclarationsNeverInventSupport() {
        val p = row()
        refresh(p, """{"supports_images":true,"input_modalities":["text"],
            "tool_call":false,"supported_parameters":["tools"],"reasoning_levels":["low"],"reasoning":false,
            "context_window":500,"context_length":250}""")
        assertEquals(setOf("reasoning"), section(read(p), "facts").keys)
        val list = ModelSpecCatalog("openai")
        for (tokens in listOf(33, 66)) list.add(first, JSONObject().put("id", first).put("max_output_tokens", tokens))
        store.refresh(p, list, true)
        assertTrue(section(read(p), "facts").isEmpty())
        refresh(p, """{"reasoning_levels":["low","high"],"supports_tool_use":false}""")
        assertEquals(false, fact(read(p), "tools"))
        assertEquals(listOf("low", "high"), fact(read(p), "efforts"))
        assertNull(fact(read(p), "reasoning"))
        val router = row("openrouter", id = "other")
        refresh(router, """{"architecture":{"input_modalities":["text","image"]},"supported_parameters":["tools"]}""")
        assertEquals(true, fact(read(router), "imageInput"))
        assertEquals(true, fact(read(router), "tools"))
        assertNull(fact(read(router), "efforts"))
    }
    @Test fun realProfileEditorAndHostedRefreshKeepPolicyApartFromSavedCredentials() {
        val profiles = AccountProfiles(vault)
        val form = mapOf("name" to "示例", "provider" to "openai", "apiKey" to "fixture-only",
            "model" to first, "models" to listOf(first, second), "agents" to emptyList<String>())
        val id = profiles.saveFromEditor(form, false)
        val original = profiles.get(id)
        val before = vault.get("profiles")
        apply(original, 83)
        assertEquals(before, vault.get("profiles"))
        fun edit(key: String) {
            profiles.saveFromEditor(form + mapOf("id" to id, "revision" to ChannelAccess.editRevision(profiles.get(id)),
                "model" to second, "apiKey" to key), false)
        }
        edit("")
        assertEquals(83, store.outputCap(profiles.get(id), first))
        assertNull(store.outputCap(profiles.get(id), second))
        edit("fixture-rotated")
        assertNull(store.outputCap(profiles.get(id), first))

        val hosted = "deepseek-" + "d".repeat(32)
        profiles.deepSeek(hosted, mapOf(first to "A", second to "B"))
        apply(profiles.get(hosted), 71)
        profiles.deepSeek(hosted, mapOf(first to "显示名称变化"))
        assertEquals(71, store.outputCap(profiles.get(hosted), first))
        profiles.deepSeek(hosted, mapOf(first to "A"), renewed = true)
        assertNull(store.outputCap(profiles.get(hosted), first))
    }

    @Test fun whenTheDirectoryDisappearsKeepTheCapButNeverReviveAnOldGrant() {
        val profiles = AccountProfiles(vault)
        val id = "deepseek-" + "b".repeat(32)
        val catalog = mapOf(first to "A")
        fun sync(models: Map<String, String>) {
            profiles.deepSeek(id, models, if (models.isEmpty()) "暂无可用模型" else "")
            store.refresh(profiles.get(id), ModelSpecCatalog(DEEPSEEK_PROVIDER), complete = true)
        }
        sync(catalog)
        val before = profiles.get(id)
        val stale = apply(before, 37)
        repeat(2) {
            sync(emptyMap())
            val empty = profiles.get(id)
            assertFalse(ChannelAccess.available(empty))
            assertNotEquals(before.getString("revision"), empty.getString("revision"))
            sync(catalog)
            val current = profiles.get(id)
            assertNotEquals(empty.getString("revision"), current.getString("revision"))
            assertNotEquals(before.getString("revision"), current.getString("revision"))
            assertEquals(37, store.outputCap(current, first))
            assertThrows(IllegalStateException::class.java) { apply(current, 80, stale) }
        }
        sync(emptyMap())
        profiles.deepSeek(id, null, signedIn = false)
        sync(catalog)
        assertNull(store.outputCap(profiles.get(id), first))
        apply(profiles.get(id), 19)
        profiles.deepSeek(id, null, "正在刷新", renewed = true)
        sync(catalog)
        assertNull(store.outputCap(profiles.get(id), first))
    }
}
