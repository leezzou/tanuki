package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import org.json.JSONArray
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

    @Test fun pauseBeforeSetupAndResumePreservesExactModelAfterRestart() {
        profiles.waiting.remember(id, "demo/second")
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
        profiles.waiting.remember(id, "demo/first")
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
        profiles.waiting.remember(id, "demo/second")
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
        profiles.waiting.remember("other", "demo/second")
        profiles.waiting.remember(id, "demo/first")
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
                DshModelStatus.UNSELECTED, DshModelStatus.PAUSED, DshModelStatus.HIDDEN, DshModelStatus.UNAVAILABLE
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
        profiles.waiting.importIfEmpty(id, "demo/second")
        profiles.waiting.importIfEmpty("other", "demo/first")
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
