package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanBrokerTest {
    private val vault = InMemoryPlanVault()
    private val profiles = AccountProfiles(vault)
    private val id = "plan-" + "a".repeat(32)
    private val other = "plan-" + "b".repeat(32)
    private val renewals = AtomicInteger()
    private val streams = AtomicInteger()
    private val listings = AtomicInteger()
    private val revokes = AtomicInteger()
    private var now = 1001L
    private var failRefresh = false
    private var failRevoke = false
    private var limited = false
    private var duringRenewal: (() -> Unit)? = null
    private val api =
        object : PlanApi {
            override fun exchange(form: Map<String, String>): JSONObject {
                if (failRefresh) throw PlanApiFailure(400)
                assertEquals("refresh_token", form["grant_type"])
                assertEquals("rotate-fixture-1", form["refresh_token"])
                assertEquals("oaiapp_test", form["client_id"])
                assertEquals(PLAN_API, form["resource"])
                assertEquals(1, renewals.incrementAndGet())
                duringRenewal?.invoke()
                Thread.sleep(10)
                return syntheticGrant(2)
            }

            override fun keys(): JSONObject = error("测试不请求签名服务")

            override fun list(token: String) =
                JSONObject()
                    .also { listings.incrementAndGet() }
                    .put(
                        "models",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("visibility", "list")
                                    .put("slug", "m1")
                                    .put("display_name", "One")
                            )
                            .put(
                                JSONObject()
                                    .put("visibility", "list")
                                    .put("slug", "m2")
                                    .put("display_name", "Two")
                            ),
                    )

            override fun revoke(form: Map<String, String>) {
                revokes.incrementAndGet()
                val expected =
                    if (form["token"] == "rotate-fixture-other") "oaiapp_other" else "oaiapp_test"
                assertEquals(expected, form["client_id"])
                if (failRevoke) throw PlanApiFailure(503)
            }

            override fun stream(
                token: String,
                payload: ByteArray,
                started: () -> Unit,
                output: OutputStream,
            ) {
                val data = JSONObject(payload.toString(Charsets.UTF_8))
                assertEquals(
                    when {
                        data.getString("input") == "other" -> "access-fixture-other"
                        renewals.get() == 0 -> "access-fixture-1"
                        else -> "access-fixture-2"
                    },
                    token,
                )
                assertTrue(data.getBoolean("stream"))
                assertFalse(data.getBoolean("store"))
                if (limited) throw PlanApiFailure(429)
                streams.incrementAndGet()
                started()
                output.write("data: {\"type\":\"response.completed\"}\n\n".toByteArray())
            }
        }
    private val broker = PlanBroker(vault, api, { now }, {})

    private fun create(id: String = this.id): PlanSelection {
        val record =
            PlanRegistration(if (id == this.id) "oaiapp_test" else "oaiapp_other", "synthetic")
        val grant = syntheticGrant()
        if (id == other) {
            grant.put("access_token", "access-fixture-other")
            grant.put("refresh_token", "rotate-fixture-other")
        }
        record.withTokens(grant, 1000, false).write(vault, id)
        profiles.plan(id, linkedMapOf("m1" to "One", "m2" to "Two"), renewed = true)
        return PlanSelection(id, profiles.get(id).getString("revision"), "m1", "CODEX")
    }

    private suspend fun ask(selection: PlanSelection) {
        val bytes = ByteArrayOutputStream()
        var opened = false
        val sample = if (selection.id == other) "other" else "prompt"
        broker.stream(
            selection,
            """{"input":"$sample","model":"m1"}""".toByteArray(),
            { opened = true },
            bytes,
        )
        assertTrue(opened)
        assertTrue(bytes.toString().contains("response.completed"))
    }

    @Test
    fun twoAccountsUseDifferentGrantsAndOnlyExposePublicLabels() = runBlocking {
        val selection = create()
        create(other)
        profiles.renamePlan(id, "笔记")
        val shown = profiles.list()
        assertEquals(2, shown.size)
        assertTrue(shown.any { it["name"] == "笔记" })
        val labels = shown.single { it["id"] == id }["modelNames"] as Map<*, *>
        assertEquals("One", labels["m1"])
        assertFalse(shown.toString().contains("fixture"))
        assertFalse(shown.toString().contains("oaiapp"))
        assertFalse(shown.toString().contains("synthetic"))
        assertEquals(2, broker.catalog().size)
        profiles.changeAccess(id, mapOf("visible" to listOf("DSH", "QWEN")))
        assertTrue(runCatching { ask(selection) }.isFailure)
        ask(selection.copy(agent = "QWEN"))
        profiles.changeAccess(id, mapOf("enabled" to false))
        assertTrue(runCatching { ask(selection.copy(agent = "QWEN")) }.isFailure)
        assertEquals(listOf(other), broker.catalog().map { it.getString("id") })
        assertEquals(1, streams.get())
    }

    @Test
    fun usageWarningsBelongToOneAccountAndClearOnSuccessOrLogout() = runBlocking {
        val first = create()
        val second = create(other)
        limited = true
        assertTrue(runCatching { ask(first) }.isFailure)
        assertEquals(setOf(id), broker.limits.value)
        limited = false
        ask(second)
        assertEquals(setOf(id), broker.limits.value)
        ask(first)
        assertTrue(broker.limits.value.isEmpty())
        limited = true
        assertTrue(runCatching { ask(second) }.isFailure)
        assertEquals(setOf(other), broker.limits.value)
        assertTrue(broker.logout(other))
        assertTrue(PlanRegistration.read(vault, id).renewable)
        assertFalse(PlanRegistration.read(vault, other).renewable)
        limited = false
        ask(first)
        assertTrue(broker.limits.value.isEmpty())
    }

    @Test
    fun pickerOnlyRefreshesAuthorizedAccountsForTheActiveAgent() = runBlocking {
        create()
        create(other)
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        assertEquals(other, broker.picker("DSH", null) { true }.single()["id"])
        assertEquals(1, listings.get())
        assertTrue(broker.picker("DSH", id) { true }.isEmpty())
        assertEquals(id, broker.picker("CODEX", id) { true }.single()["id"])
        assertEquals(2, listings.get())
        profiles.changeAccess(other, mapOf("enabled" to false))
        assertTrue(broker.picker("DSH", null) { true }.isEmpty())
        assertTrue(broker.picker("CODEX", id) { false }.isEmpty())
        assertTrue(broker.logout(id))
        assertTrue(broker.picker("CODEX", null) { true }.isEmpty())
        assertEquals(2, listings.get())
    }

    @Test
    fun refreshIsSerializedAndKeepsPolicyAcrossListChanges() = runBlocking {
        val selection = create()
        now = 4580L
        profiles.changeAccess(id, mapOf("modelAccess" to mapOf("DSH" to listOf("m2"))))
        (1..16).map { async(Dispatchers.Default) { ask(selection) } }.awaitAll()
        assertEquals(1, renewals.get())
        assertEquals(16, streams.get())
        assertEquals("", broker.refresh(id))
        val published = broker.catalog().single().getJSONObject("models")
        assertEquals(1, published.length())
        assertEquals("Two", published.getString("m2"))
        assertFalse(broker.catalog().toString().contains("fixture"))
        assertEquals("rotate-fixture-2", PlanRegistration.read(vault, id).refresh)
    }

    @Test
    fun revocationWhileRefreshingPreventsTheRequest() = runBlocking {
        val selection = create()
        now = 4580L
        duringRenewal = {
            runBlocking {
                withContext(agentStorageIo) { profiles.changeAccess(id, mapOf("enabled" to false)) }
            }
        }
        assertTrue(runCatching { ask(selection) }.isFailure)
        assertEquals(0, streams.get())
    }

    @Test
    fun failedRevocationClearsLocalTokensAndKeepsTheRegistration() = runBlocking {
        val selection = create()
        create(other)
        failRevoke = true
        assertFalse(broker.logout(id))
        assertEquals(3, revokes.get())
        assertFalse(PlanRegistration.read(vault, id).renewable)
        assertTrue(PlanRegistration.read(vault, other).renewable)
        assertEquals("oaiapp_test", PlanRegistration.read(vault, id).client)
        assertFalse(profiles.get(id).getBoolean("available"))
        assertTrue(runCatching { ask(selection) }.isFailure)
        assertEquals(0, streams.get())
    }

    @Test
    fun expiredGrantNeverFallsBackToAnotherAccount() = runBlocking {
        val selection = create()
        create(other)
        failRefresh = true
        now = 5000L
        assertTrue(runCatching { ask(selection) }.isFailure)
        assertFalse(PlanRegistration.read(vault, id).renewable)
        assertTrue(PlanRegistration.read(vault, other).renewable)
        assertEquals(listOf(other), broker.catalog().map { it.getString("id") })
        assertEquals(0, streams.get())
    }
}
