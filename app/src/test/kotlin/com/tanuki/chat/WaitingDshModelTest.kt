package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WaitingDshModelTest {
    private val entries = mutableMapOf<String, String>()
    private val vault = object : SecretVault {
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val profiles = AccountProfiles(vault)
    private val id = profiles.save(mapOf(
        "provider" to "openai", "name" to "测试一", "baseUrl" to "https://unit.invalid/v1",
        "model" to "demo/first", "models" to listOf("demo/first", "demo/second"), "apiKey" to "sample-only",
        "agents" to listOf("CODEX"), "visible" to listOf("DSH","CODEX")
    ))

    private fun editKey(secret: String, model: String = "demo/first") = profiles.save(mapOf(
        "id" to id, "name" to "测试一", "provider" to "openai", "baseUrl" to "https://unit.invalid/v1",
        "model" to model, "models" to listOf("demo/first","demo/second"), "agents" to listOf("CODEX"),
        "apiKey" to secret
    ))

    @Test fun rotatedKeyCannotReuseTheSameIdAndModelAfterRestart() {
        val before = profiles.get(id).getString("revision")
        profiles.waiting.remember(id, "demo/second", profiles.get(id).getString("revision"))
        assertEquals(id, editKey("replacement-only"))
        val reopened = AccountProfiles(vault)
        assertNotEquals(before, reopened.get(id).getString("revision"))
        val stale = reopened.waiting.forSession("first")!!
        assertEquals(DshModelStatus.CHANGED, stale.status(reopened.get(id)))
        assertNull(reopened.waiting.forSession("second"))
        assertFalse(entries.getValue("waiting_dsh_model").contains("replacement-only"))
    }

    @Test fun changingOnlyTheDefaultModelKeepsTheReviewedModelAndCredential() {
        val before = profiles.get(id).getString("revision")
        profiles.waiting.remember(id, "demo/first", profiles.get(id).getString("revision"))
        assertEquals(id, editKey("sample-only", "demo/second"))
        val profile = profiles.get(id)
        assertEquals(before, profile.getString("revision"))
        assertNotEquals(before, ChannelAccess.editRevision(profile))
        val waiting = AccountProfiles(vault).waiting.forSession("first")!!
        assertEquals("demo/first",waiting.model)
        assertEquals(DshModelStatus.READY, waiting.status(profile))
    }

    @Test fun unsignedOldReservationMustNotAdoptCurrentKeyOrChangeOwner() {
        entries["waiting_dsh_model"] = JSONObject().put("id",id).put("model","demo/first")
            .put("owner","first").toString()
        val reopened = AccountProfiles(vault)
        assertNull(reopened.waiting.forSession("second"))
        val old = reopened.waiting.forSession("first")!!
        assertEquals(DshModelStatus.CHANGED, old.status(reopened.get(id)))
        assertEquals("sample-only",reopened.get(id).getString("apiKey"))
    }

    @Test fun inspectingAnEditedRouteCannotClaimOrMoveTheNextSession() {
        val version = profiles.get(id).getString("revision")
        profiles.waiting.remember(id, "demo/first", version)
        val before = entries.getValue("waiting_dsh_model")
        assertNull(profiles.waiting.peek("other","one"))
        assertEquals("demo/first", profiles.waiting.peek(id,"one")!!.model)
        assertEquals(before,entries.getValue("waiting_dsh_model"))
        val claimed = profiles.waiting.forSession("two")!!
        assertEquals("two",claimed.owner)
        assertEquals(version,claimed.revision)
        assertNull(profiles.waiting.peek(id,"one"))
        assertEquals(claimed,profiles.waiting.peek(id,"two"))
    }

    @Test fun unconfirmedRecordsCannotBePromotedByAnEmptyOrMalformedVersion() {
        for (untrusted in listOf(null, "", 42, JSONObject.NULL)) {
            entries["waiting_dsh_model"] = JSONObject().put("id",id).put("model","demo/first")
                .put("revision",untrusted).toString()
            val pending = AccountProfiles(vault).waiting.forSession(null)!!
            assertEquals(DshModelStatus.CHANGED, pending.status(profiles.get(id)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            profiles.waiting.remember(id,"demo/first","")
        }
    }

    @Test fun oldPreferencesDoNotBorrowTheLatestDefaultOrCredential() {
        profiles.waiting.importUnverified(id)
        val reopened = AccountProfiles(vault)
        val old = reopened.waiting.forSession("first")!!
        assertEquals("", old.model)
        assertEquals("", old.revision)
        assertEquals(DshModelStatus.CHANGED, old.status(reopened.get(id)))
        assertNull(reopened.waiting.forSession("other"))
        val version = reopened.get(id).getString("revision")
        reopened.waiting.remember(id,"demo/second",version)
        assertEquals(DshModelStatus.READY, reopened.waiting.forSession("first")!!.status(reopened.get(id)))
    }

    @Test fun staleFormCannotChangeChoiceOrCaptureTheReplacedKey() {
        val version = profiles.get(id).getString("revision")
        val approved = AgentModelChoice(id, version, "demo/second")
        assertEquals(id, editKey("replacement-only"))
        val snapshot = entries.toMap()
        for (stale in listOf(approved, approved.copy(revision=""), approved.copy(id="other"))) {
            assertThrows(DshSelectionChanged::class.java) { profiles.chooseDsh(stale) }
        }
        assertEquals(snapshot,entries)
        val current = profiles.get(id).getString("revision")
        val config = profiles.chooseDsh(approved.copy(revision = current))
        assertEquals("demo/second",config.getString("model"))
        assertEquals("demo/first",profiles.get(id).getString("model"))
        assertEquals("demo/second",profiles.selected(id,"DSH").getString("model"))
    }

    @Test fun defaultChangeAloneCannotInvalidateOrRetargetAnOutstandingConfirmation() {
        val version = profiles.get(id).getString("revision")
        val pick = AgentModelChoice(id,version,"demo/first")
        assertEquals(id, editKey("sample-only","demo/second"))
        val edited = ChannelAccess.editRevision(profiles.get(id))
        assertNotEquals(version,edited)
        assertThrows(DshSelectionChanged::class.java) { profiles.chooseDsh(pick.copy(revision = edited)) }
        assertEquals("demo/first",profiles.chooseDsh(pick).getString("model"))
        assertEquals("demo/second",profiles.get(id).getString("model"))
    }

    @Test fun sameIdReloginNeverReusesAStoredSelection() {
        val plan = "plan-" + "a".repeat(32)
        val catalog = mapOf("sample" to "示例")
        profiles.plan(plan,catalog)
        profiles.changeAccess(plan,mapOf("visible" to listOf("DSH")))
        val version = profiles.get(plan).getString("revision")
        profiles.waiting.remember(plan,"sample",version)
        profiles.plan(plan,catalog,renewed = true)
        val restarted = AccountProfiles(vault)
        assertEquals(DshModelStatus.CHANGED, restarted.waiting.forSession("new")!!.status(restarted.get(plan)))
        assertThrows(DshSelectionChanged::class.java) {
            restarted.chooseDsh(AgentModelChoice(plan,version,"sample"))
        }
    }

    @Test fun pauseBeforeSetupAndResumePreservesExactModelAfterRestart() {
        profiles.waiting.remember(id, "demo/second", profiles.get(id).getString("revision"))
        profiles.changeAccess(id, mapOf("enabled" to false))
        val pending = AccountProfiles(vault).waiting.forSession(null)!!
        assertEquals(DshModelStatus.PAUSED, pending.status(profiles.get(id)))
        assertFalse(entries.filterKeys { it != "profiles" }.values.any { "sample-only" in it })
        profiles.changeAccess(id, mapOf("enabled" to true))
        val restored = AccountProfiles(vault).waiting.forSession("first")!!
        assertEquals("demo/second", restored.model)
        assertEquals(DshModelStatus.READY, restored.status(profiles.get(id)))
    }

    @Test fun disabledSelectionDoesNotTransferToAnotherConversation() {
        profiles.waiting.remember(id, "demo/first", profiles.get(id).getString("revision"))
        profiles.changeAccess(id, mapOf("enabled" to false))
        val first = profiles.waiting.forSession("one")!!
        val restarted = AccountProfiles(vault).waiting
        assertNull(restarted.forSession("two"))
        assertNull(restarted.forSession(null))
        assertEquals(first, restarted.forSession("one"))
        assertFalse(restarted.drop(id, "two"))
        assertTrue(restarted.drop(id, "one"))
        assertNull(restarted.forSession("one"))
    }

    @Test fun scopeChangesNeverFallThroughToAnotherModelOrProvider() {
        profiles.waiting.remember(id, "demo/second", profiles.get(id).getString("revision"))
        val pending = profiles.waiting.forSession(null)!!
        profiles.changeAccess(id, mapOf("modelAccess" to mapOf("DSH" to listOf("demo/first"))))
        assertEquals(DshModelStatus.HIDDEN, pending.status(profiles.get(id)))
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        assertEquals(DshModelStatus.HIDDEN, pending.status(profiles.get(id)))
        assertEquals(DshModelStatus.UNAVAILABLE, pending.status(profiles.get(id).put("id", "other")))
        assertEquals(DshModelStatus.UNAVAILABLE, pending.status(profiles.get(id).put("models", JSONArray().put("demo/first"))))
        assertEquals(DshModelStatus.UNAVAILABLE, pending.status(null))
        assertEquals(DshModelStatus.UNAVAILABLE, pending.status(profiles.get(id).put("available", false)))
    }

    @Test fun changingOrRemovingChannelsDoesNotLeaveAStaleReservation() {
        profiles.waiting.remember("other", "demo/second", "other-revision")
        profiles.waiting.remember(id, "demo/first", profiles.get(id).getString("revision"))
        assertFalse(profiles.waiting.drop("other"))
        assertEquals(id, profiles.waiting.forSession("one")!!.id)
        profiles.remove(id)
        assertNull(profiles.waiting.forSession("one"))
    }

    @Test fun inactiveSelectionDoesNotPublishAUsableModelName() {
        for (status in DshModelStatus.entries) {
            val frame = status.frame("demo/first", "douya-$id")
            assertEquals(if (status == DshModelStatus.READY) "demo/first" else "", frame["currentModel"])
            assertEquals(if (status == DshModelStatus.READY) "douya-$id" else "", frame["currentProvider"])
            assertEquals(status.label, frame["modelStatus"])
            val blocked = status in setOf(
                DshModelStatus.UNSELECTED, DshModelStatus.PAUSED, DshModelStatus.HIDDEN, DshModelStatus.UNAVAILABLE,
                DshModelStatus.CHANGED
            )
            assertEquals(blocked, frame["modelBlocked"])
        }
    }

    @Test fun checkingNewSessionDoesNotExposeOrApplyThePreviousSelection() {
        for (old in DshModelStatus.entries) {
            val frame = old.frame("old/model", "douya-old", checking = true)
            assertEquals(true, frame["checkingModel"])
            assertEquals("", frame["currentProvider"])
            assertEquals("", frame["currentModel"])
            assertEquals("", frame["modelStatus"])
            assertEquals(false, frame["modelBlocked"])
            assertEquals(false, old.frame("now/model", "douya-now")["checkingModel"])
        }
    }

    @Test fun earlierInstallNeverReplacesAMoreRecentSelection() {
        profiles.waiting.remember(id, "demo/second", profiles.get(id).getString("revision"))
        profiles.waiting.importUnverified("other")
        val selected = profiles.waiting.forSession(null)!!
        assertEquals(id, selected.id)
        assertEquals("demo/second", selected.model)
    }

    @Test fun offlinePauseIsDurableAndLastChangeWins() {
        profiles.linked(id, true)
        profiles.changeAccess(id, mapOf("enabled" to false))
        val reopened = AccountProfiles(vault)
        assertEquals(true, reopened.list().single()["awaitingDsh"])
        val paused = reopened.pendingScopes().single()
        assertEquals(DshModelStatus.PAUSED, DshModelStatus.of(paused, "demo/first"))
        assertFalse(ChannelAccess.allowed(paused, "CODEX"))
        reopened.changeAccess(id, mapOf("enabled" to true))
        assertFalse(reopened.scopeApplied(paused))
        val enabled = reopened.pendingScopes().single()
        assertEquals(DshModelStatus.SYNCING, DshModelStatus.of(enabled, "demo/first"))
        assertTrue(reopened.scopeApplied(enabled))
        assertEquals(DshModelStatus.READY, DshModelStatus.of(reopened.get(id), "demo/first"))
        assertTrue(reopened.pendingScopes().isEmpty())
        assertFalse(reopened.list().single().containsKey("scopeRevision"))
    }

    @Test fun offlineVisibilityChangesDoNotRewriteUnrelatedRoutes() {
        profiles.changeAccess(id, mapOf("enabled" to false))
        assertTrue(profiles.pendingScopes().isEmpty())
        profiles.changeAccess(id, mapOf("enabled" to true))
        profiles.linked(id, true)
        profiles.changeAccess(id, mapOf("visible" to listOf("DSH")))
        assertTrue(profiles.pendingScopes().isEmpty())
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX")))
        val row = profiles.pendingScopes().single()
        assertEquals(DshModelStatus.HIDDEN, DshModelStatus.of(row, "demo/first"))
        profiles.linked(id, false)
        assertTrue(profiles.pendingScopes().isEmpty())
        assertFalse(profiles.scopeApplied(row))
    }
}
