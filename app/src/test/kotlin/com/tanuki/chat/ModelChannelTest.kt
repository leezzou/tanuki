package com.tanuki.chat

import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ModelChannelTest {
    private fun profile(provider: String, base: String?) = JSONObject()
        .put("provider", provider).put("baseUrl", base)
        .put("name", "测试渠道").put("id", "demo").put("model", "model-a")
        .put("apiKey", "fixture-key")

    @Test fun catalogRequestsUseExactlyOneVersionAndOnlyTheProviderHeader() = runBlocking {
        for ((provider, path, expected) in listOf(
            Triple("openai", "/prefix/v1/", "/prefix/v1/models"),
            Triple("magpie", "/prefix/v1", "/prefix/v1/models"),
            Triple("openai", "/custom", "/custom/models"),
            Triple("anthropic", "/prefix/v1", "/prefix/v1/models"),
            Triple("anthropic", "/prefix/", "/prefix/v1/models"),
            Triple("google", "/prefix/v1beta/", "/prefix/v1beta/models"),
            Triple("google", "/prefix", "/prefix/v1beta/models")
        )) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val request = FutureTask {
                    server.accept().use { socket ->
                        socket.soTimeout = 4000
                        val lines = socket.getInputStream().bufferedReader().lineSequence()
                            .takeWhile { it.isNotEmpty() }.toList()
                        val body = if (provider == "google") """{"models":[{"name":"models/vendor/model-a"}]}"""
                            else """{"data":[{"id":"vendor/model-a"},{"id":"fixture-key"}]}"""
                        val reply = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " +
                            body.toByteArray().size + "\r\n\r\n" + body
                        socket.getOutputStream().write(reply.toByteArray())
                        lines
                    }
                }
                thread(isDaemon = true) { request.run() }
                val base = "http://127.0.0.1:" + server.localPort + path
                assertEquals(listOf("vendor/model-a"), ModelChannel.models(profile(provider, base)))
                val lines = request.get(5, TimeUnit.SECONDS)
                assertEquals("GET $expected HTTP/1.1", lines.first())
                val header = when (provider) {
                    "anthropic" -> "x-api-key: fixture-key"
                    "google" -> "x-goog-api-key: fixture-key"
                    else -> "authorization: bearer fixture-key"
                }
                assertEquals(listOf(header), lines.filter { it.contains("fixture-key") }.map { it.lowercase() })
            }
        }
    }

    private fun describe(setting: JSONObject? = null): JSONObject {
        val values = JSONObject().put("providers", JSONObject().put("douya-demo", setting))
        return JSONObject().put("writable", true).put("namespaces", JSONArray().put(JSONObject()
            .put("ns", "llm-pi-ai").put("revision", 7).put("user", values).put("value", values)))
    }

    @Test fun offlineChangesRetryAcrossDisconnectWithoutSelectingAnotherSession() = runBlocking {
        val values = mutableMapOf<String, String>()
        val profiles = AccountProfiles(object : com.tanuki.runtime.SecretVault {
            override fun get(name: String) = values[name]
            override fun put(name: String, value: String) { values[name] = value }
            override fun remove(name: String) { values.remove(name) }
        })
        val id = profiles.save(mapOf(
            "name" to "测试", "provider" to "openai", "apiKey" to "synthetic-only",
            "baseUrl" to "https://unit.invalid/v1", "model" to "demo-a",
            "models" to listOf("demo-a", "demo-b"), "agents" to emptyList<String>()
        ))
        profiles.linked(id, true)
        profiles.changeAccess(id, mapOf("enabled" to false))
        val ref = "DOUYA_${id.uppercase()}_API_KEY"
        var connected = false
        val calls = mutableListOf<String>()
        val transport = object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method: String, args: JSONObject): Any? {
                check(connected)
                calls.add(method)
                return when (method) {
                    "settings/describe" -> describe()
                    "credentials/describe" -> JSONObject().put(ref, JSONObject().put("configured", true))
                    "credentials/unset", "credentials/set" -> assertEquals(ref, args.getString("ref"))
                    "settings/mutate" -> {
                        val route = args.getJSONArray("ops").getJSONObject(0).getJSONObject("value")
                        assertEquals(listOf("demo-b"), route.getJSONArray("models").objects().map { it.getString("id") })
                    }
                    else -> fail("同步范围不应重选会话")
                }
            }
            override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        var receipts = 0
        ModelChannel.syncPending(transport, profiles) { receipts++ }
        assertEquals(0, receipts)
        assertTrue(profiles.pendingScopes().isNotEmpty())
        connected = true
        ModelChannel.syncPending(transport, profiles) { receipts++ }
        assertEquals(1, receipts)
        assertEquals(listOf("settings/describe", "credentials/describe", "credentials/unset"), calls)
        assertTrue(profiles.pendingScopes().isEmpty())
        calls.clear()
        profiles.changeAccess(id, mapOf("enabled" to true))
        profiles.changeAccess(id, mapOf("modelAccess" to mapOf("DSH" to listOf("demo-b"))))
        ModelChannel.syncPending(transport, profiles) { receipts++ }
        ModelChannel.syncPending(transport, profiles) { receipts++ }
        assertEquals(2, receipts)
        assertEquals(listOf("settings/describe", "settings/mutate", "credentials/set"), calls)
        assertTrue(profiles.pendingScopes().isEmpty())
    }

    @Test fun billingCredentialChangeBlocksUntilBothSettingsAndKeyAreUpdated() = runBlocking {
        val profiles = AccountProfiles(InMemoryPlanVault())
        val input = mapOf("name" to "测试", "provider" to "openai", "apiKey" to "old-fixture",
            "baseUrl" to "https://unit.invalid/v1", "model" to "demo-a",
            "models" to listOf("demo-a", "demo-b"), "agents" to listOf("CODEX"))
        val id = profiles.save(input)
        profiles.linked(id, true)
        profiles.saveFromEditor(input + mapOf("id" to id, "revision" to ChannelAccess.editRevision(profiles.get(id)),
            "apiKey" to "new-fixture"), true)
        var reject = "settings/mutate"
        var writes = 0
        val transport = object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method: String, args: JSONObject): Any? {
                check(method != reject)
                return when (method) {
                    "settings/describe" -> describe()
                    "settings/mutate" -> Unit
                    "credentials/set" -> {
                        assertEquals("new-fixture", args.getString("value"))
                        writes++
                    }
                    else -> fail("更换密钥不能自动改投其他模型或重发旧消息")
                }
            }
            override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        for (failure in listOf("settings/mutate", "credentials/set")) {
            reject = failure
            ModelChannel.syncPending(transport, profiles, id)
            assertEquals(0, writes)
            assertEquals(DshModelStatus.SYNCING, DshModelStatus.of(profiles.get(id), "demo-b"))
        }
        reject = ""
        ModelChannel.syncPending(transport, profiles, id)
        ModelChannel.syncPending(transport, profiles, id)
        assertEquals(1, writes)
        assertEquals(DshModelStatus.READY, DshModelStatus.of(profiles.get(id), "demo-b"))
    }

    private fun actual(model: String = "model-a", provider: String = "douya-demo") =
        JSONObject().put("provider", provider).put("model", model)

    private fun confirmed() = JSONObject().put("selected", actual())

    private fun projection(next: JSONObject?) = JSONObject().put("kind", "sequenced").put("asOfSeq", 1)
        .put("values", JSONObject().put("modelSelection", JSONObject().put("next", next).put("lastUsed", actual())))

    private suspend fun tryApplying(ack: Any?, snapshot: Any?): Throwable? {
        val transport = object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method: String, args: JSONObject): Any? = when (method) {
                "settings/describe" -> describe()
                "settings/mutate", "credentials/set" -> null
                "session/selectModel", "session/projections" -> {
                    val request = args.getJSONObject("request")
                    assertEquals("one", request.getString("sessionId"))
                    if (method == "session/selectModel") {
                        assertEquals("model-a", request.getString("model"))
                        assertEquals("douya-demo", request.getString("provider"))
                        ack
                    } else snapshot
                }
                else -> error("选模不得回退到默认目录或提交消息")
            }
            override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        return runCatching { ModelChannel.applyDsh(transport, profile("openai", null), "one", false) }.exceptionOrNull()
    }

    @Test fun dshKeyCannotAcceptMissingOrDifferentAcknowledgement() = runBlocking {
        for (ack in listOf(null, actual(), JSONObject().put("selected", actual("model-b")),
                JSONObject().put("selected", actual(provider = "douya-other")),
                confirmed().put("sessionId", "two"))) {
            assertTrue(tryApplying(ack, projection(actual())) is DshSelectionChanged)
        }
    }

    @Test fun dshKeyCannotSendOnOldProjectionDespiteValidReceipt() = runBlocking {
        for (view in listOf(projection(actual("model-b")), projection(actual(provider = "other")),
                projection(null), null, projection(actual()).put("sessionId", "two"),
                projection(actual()).put("kind", "migration-required"), projection(actual()).put("asOfSeq", -1))) {
            assertTrue(tryApplying(confirmed(), view) is DshSelectionChanged)
        }
        assertNull(tryApplying(confirmed(), projection(actual())))
    }

    @Test fun existingModelsAreMergedWithoutRedirectingEarlierConversations() = runBlocking {
        val base = "https://example.org/v1"
        val profile = profile("openai", base)
        val entry = JSONObject().put("baseURL", base).put("api", "openai-completions")
            .put("apiKeyEnv", "DOUYA_DEMO_API_KEY").put("models", JSONArray().put(
                JSONObject().put("id", "model-b").put("name", "已有模型")))
        val calls = mutableListOf<String>()
        val transport = object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method: String, args: JSONObject): Any? {
                calls += method
                when (method) {
                    "settings/describe" -> return describe(entry)
                    "settings/mutate" -> {
                        assertEquals(7, args.getInt("expectedRevision"))
                        val change = args.getJSONArray("ops").getJSONObject(0)
                        assertEquals("models", change.getJSONArray("path").getString(2))
                        val models = change.getJSONArray("value")
                        assertEquals(2, models.length())
                        assertEquals("已有模型", models.getJSONObject(0).getString("name"))
                        assertEquals("model-a", models.getJSONObject(1).getString("id"))
                        assertFalse(args.toString().contains("fixture-key"))
                        entry.put("models", models)
                    }
                    "credentials/set" -> Unit
                    "session/selectModel" -> return confirmed()
                    "session/projections" -> return projection(actual())
                    else -> fail("不应先删除在用凭据")
                }
                return null
            }
            override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        repeat(2) { ModelChannel.applyDsh(transport, profile, "session", false) }
        for ((field, different) in listOf("baseURL" to "https://new.example/v1", "api" to "anthropic-messages",
            "apiKeyEnv" to "UNRELATED_KEY")) {
            calls.clear()
            val original = entry.getString(field)
            entry.put(field, different)
            assertTrue(runCatching { ModelChannel.applyDsh(transport, profile, "session", false) }.isFailure)
            assertEquals(listOf("settings/describe"), calls)
            entry.put(field, original)
        }
    }

    @Test fun unrelatedAgentSelectionNeverDetachesTheActiveDshRoute() {
        val before=profile("openai","https://demo.invalid/v1").put("linked",true)
            .put("models",JSONArray(listOf("model-a","model-b")))
        val other=JSONObject(before.toString())
        ChannelAccess.apply(other,mapOf("modelAccess" to mapOf("CODEX" to listOf("model-b"))))
        assertFalse(ChannelAccess.dshScopeChanged(before,other))
        ChannelAccess.apply(other,mapOf("modelAccess" to mapOf("DSH" to listOf("model-b"))))
        assertTrue(ChannelAccess.dshScopeChanged(before,other))
        assertEquals("model-b",ChannelAccess.selected(other,"DSH"))
        val paused=JSONObject(other.toString()).put("enabled",false)
        assertTrue(ChannelAccess.dshScopeChanged(other,paused))
        assertFalse(ChannelAccess.dshScopeChanged(paused,JSONObject(paused.toString()).put("model","model-b")))
        assertTrue(ChannelAccess.dshScopeChanged(paused,other))
    }

    @Test fun scopeChangeOnlySyncsTheRouteWithoutSelectingInOtherSessions() = runBlocking {
        val base="https://example.org/v1"
        val profile=profile("openai",base).put("models",JSONArray(listOf("model-a","model-b")))
            .put("modelAccess",JSONObject().put("DSH",JSONArray(listOf("model-b"))))
        val entry = JSONObject().put("baseURL", base).put("api", "openai-completions")
            .put("apiKeyEnv", "DOUYA_DEMO_API_KEY").put("models", JSONArray().put(
                JSONObject().put("id", "model-a")))
        val calls=mutableListOf<String>()
        val transport=object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method:String,args:JSONObject):Any? {
                calls+=method
                when(method) {
                    "settings/describe" -> return describe(entry)
                    "settings/mutate" -> {
                        val models=args.getJSONArray("ops").getJSONObject(0).getJSONArray("value")
                        assertEquals(listOf("model-b"),models.objects().map { it.getString("id") })
                    }
                    "credentials/set" -> Unit
                    else -> fail("更新渠道权限不能重定向对话")
                }
                return null
            }
            override fun live(sessionId:String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        ModelChannel.syncScope(transport, profile)
        assertEquals(listOf("settings/describe","settings/mutate","credentials/set"), calls)
    }

    @Test fun staleRevisionDoesNotOverwriteOrClearCredentials() = runBlocking {
        val calls = mutableListOf<String>()
        val transport = object : DshTransport {
            override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
            override suspend fun call(method: String, args: JSONObject): Any? {
                calls += method
                when (method) {
                    "settings/describe" -> return describe()
                    "settings/mutate" -> {
                        assertEquals(7, args.getInt("expectedRevision"))
                        error("设置版本已变化")
                    }
                    else -> error("冲突期间不得写凭据")
                }
            }
            override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
            override fun reset() = Unit
        }
        assertTrue(runCatching {
            ModelChannel.applyDsh(transport, profile("openai", null), "session", false)
        }.isFailure)
        assertEquals(listOf("settings/describe", "settings/mutate"), calls)
    }

    @Test fun dshAnthropicAddsVersionInSdkAndOpenAiKeepsTheConfiguredPrefix() = runBlocking {
        for ((provider, base, expected) in listOf(
            Triple("anthropic", null, "https://api.anthropic.com"),
            Triple("anthropic", "https://example.org/proxy/v1/", "https://example.org/proxy"),
            Triple("anthropic", "https://example.org/proxy", "https://example.org/proxy"),
            Triple("anthropic", "https://v1", "https://v1"),
            Triple("openai", null, "https://api.openai.com/v1"),
            Triple("openai", "https://example.org/proxy/v1", "https://example.org/proxy/v1")
        )) {
            val calls = mutableListOf<String>()
            val transport = object : DshTransport {
                override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
                override suspend fun call(method: String, args: JSONObject): Any? {
                    calls += method
                    when (method) {
                        "settings/describe" -> return describe()
                        "settings/mutate" -> {
                            val value = args.getJSONArray("ops").getJSONObject(0).getJSONObject("value")
                            assertEquals(expected, value.getString("baseURL"))
                            assertEquals(if (provider == "anthropic") "anthropic-messages" else "openai-completions",
                                value.getString("api"))
                            assertFalse(args.toString().contains("fixture-key"))
                        }
                        "credentials/set" -> assertEquals("fixture-key", args.getString("value"))
                        "session/selectModel" -> return confirmed()
                        "session/projections" -> return projection(actual())
                    }
                    return null
                }
                override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
                override fun reset() = Unit
            }
            ModelChannel.applyDsh(transport, profile(provider, base), "local-session", false)
            assertEquals(listOf("settings/describe", "settings/mutate",
                "credentials/set", "session/selectModel", "session/projections"), calls)
        }
    }
}
