package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal class InMemoryPlanVault : SecretVault {
    private val rows = mutableMapOf<String, String>()

    override fun get(name: String) = rows[name]

    override fun put(name: String, value: String) {
        rows[name] = value
    }

    override fun remove(name: String) {
        rows.remove(name)
    }
}

internal fun syntheticGrant(number: Int = 1) =
    JSONObject()
        .put("access_token", "access-fixture-$number")
        .put("refresh_token", "rotate-fixture-$number")
        .put("expires_in", 3600)
        .put("scope", "resource.invoke $PLAN_USE")
        .put("token_type", "Bearer")

class PlanCredentialsTest {
    private val vault = InMemoryPlanVault()
    private val id = "plan-" + "a".repeat(32)
    private val baseline = PlanRegistration("oaiapp_test", "synthetic-account")
    private val initial = baseline.withTokens(syntheticGrant(), 1000, false)

    @Test
    fun registrationSurvivesSignOutButCredentialsAreRemoved() {
        val host = PlanRegistration.hostId(vault)
        assertTrue(host.startsWith("urn:uuid:"))
        assertNotEquals(host, PlanRegistration.hostId(InMemoryPlanVault()))
        initial.write(vault, id)
        val read = PlanRegistration.read(vault, id)
        assertTrue(read.renewable)
        assertFalse(read.toString().contains("fixture"))
        assertTrue(read.nearExpiry(4510))
        assertFalse(read.nearExpiry(4509))
        assertEquals("https://api.openai.com/v1", read.renewalForm()["resource"])
        assertFalse(read.renewalForm().containsKey("scope"))
        assertEquals("refresh_token", read.revokeForm()["token_type_hint"])
        read.signedOut().write(vault, id)
        assertFalse(vault.get("auth_$id")!!.contains("fixture"))
        val cleared = PlanRegistration.read(vault, id)
        assertFalse(cleared.renewable)
        assertEquals(initial.subject, cleared.subject)
        assertEquals(initial.client, cleared.client)
        assertEquals(host, PlanRegistration.hostId(vault))
    }

    @Test
    fun rotationDoesNotReuseOldAccessOrSilentlyRegainScope() {
        val rotated = initial.withTokens(syntheticGrant(2), 4100, true)
        assertEquals("rotate-fixture-2", rotated.refresh)
        val another =
            rotated.withTokens(
                syntheticGrant(3).apply {
                    remove("scope")
                    remove("refresh_token")
                },
                7500,
                true,
            )
        assertEquals("access-fixture-3", another.access)
        assertEquals("rotate-fixture-2", another.refresh)
        assertThrows(PlanPermissionMissing::class.java) {
            another.withTokens(syntheticGrant(4).put("scope", "openid"), 9000, true)
        }
        for (name in listOf("access_token", "refresh_token", "scope", "expires_in")) {
            assertTrue(
                runCatching {
                        another.withTokens(syntheticGrant(4).apply { remove(name) }, 9000, false)
                    }
                    .isFailure
            )
        }
        assertTrue(
            runCatching {
                    initial.withTokens(
                        syntheticGrant(5).apply { remove("access_token") },
                        7500,
                        true,
                    )
                }
                .isFailure
        )
        assertTrue(runCatching { initial.write(vault, "profiles") }.isFailure)
    }

    @Test
    fun onlySelectableModelsRetainTheirLabelsInServerOrder() {
        fun row(slug: String, label: String, visibility: String = "list") =
            JSONObject().put("visibility", visibility).put("slug", slug).put("display_name", label)
        val response =
            JSONObject()
                .put(
                    "models",
                    JSONArray()
                        .put(row("z-2", "First"))
                        .put(row("invisible", "No", "hide"))
                        .put(row("z-2", "Second"))
                        .put(row("../bad", "No"))
                        .put(row("m-1", ""))
                        .put(row("f", "Invalid\nText")),
                )
        val catalog = planModels(response)
        assertEquals(listOf("z-2", "m-1", "f"), catalog.keys.toList())
        assertEquals(listOf("First", "m-1", "f"), catalog.values.toList())
    }
}
