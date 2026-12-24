package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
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
        store.chooseDsh(id, "test/deep")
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
}
