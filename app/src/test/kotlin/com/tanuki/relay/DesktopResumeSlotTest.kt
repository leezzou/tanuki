package com.tanuki.relay

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopResumeSlotTest {
    private val device = "desktop:" + "a".repeat(64)
    private val revision = UUID.randomUUID().toString()
    private val identity = DesktopAgentIdentity(DesktopAgent.CLAUDE,
        "claude/" + UUID.randomUUID(),UUID.randomUUID().toString(),"/project")

    private fun bookmark(rev: String = revision, who: DesktopAgentIdentity = identity, model: String? = null) =
        DesktopAgentBookmark.created(device,rev,who,"default",model)

    private inner class Disk {
        var stored: JSONObject? = null
        var available = true
        fun open() = DesktopResumeSlot(device,revision,stored) { expected, next ->
            pairRequire(available && stored?.text("serial")==expected,"无法写入旧记录")
            stored = next?.let { PairJson.parse(it.toString()) }
        }
    }

    private suspend fun denied(action: suspend () -> Unit) {
        assertTrue(runCatching { action() }.exceptionOrNull() is PairProblem)
    }

    @Test fun retryDraftRequiresVerifiedOwnershipAndNeverCrossesInstancesOrTurns() {
        val record = bookmark()
        val copy = DesktopAgentBookmark.fromJson(record.toJson())
        val retry = DesktopRetry()
        assertFalse(retry.consumeRequest(copy))
        retry.request(record,"  草稿  ")
        assertNull(retry.restored(record))
        assertTrue(retry.consumeRequest(copy))
        assertFalse(retry.consumeRequest(copy))
        assertEquals("  草稿  ",retry.restored(copy))
        assertNull(retry.restored(copy))
        val different = DesktopAgentIdentity(identity.agent, identity.key, UUID.randomUUID().toString(), identity.cwd)
        for (changed in listOf(null,bookmark(who=different),bookmark(rev=UUID.randomUUID().toString()),
            bookmark(model="other"),record.next(UUID.randomUUID().toString()))) {
            retry.request(record,"草稿")
            assertFalse(retry.consumeRequest(changed))
            assertFalse(retry.consumeRequest(copy))
            assertNull(retry.restored(copy))
            retry.request(record,"草稿")
            assertTrue(retry.consumeRequest(copy))
            assertNull(retry.restored(changed))
            assertNull(retry.restored(copy))
        }
        retry.request(record,null)
        assertTrue(retry.consumeRequest(copy))
        assertNull(retry.restored(copy))
    }

    @Test fun retainsOnlyOwnedIdentifiersAndForgetsAfterConfirmedClose() = runBlocking {
        val disk = Disk()
        val first = disk.open()
        assertNull(first.previous())
        val value = bookmark()
        first.save(value)
        val pending = value.next(UUID.randomUUID().toString())
        first.save(pending)
        val saved = checkNotNull(disk.stored)
        assertEquals(setOf("serial","value"),saved.keys().asSequence().toSet())
        assertEquals(setOf("v","pairingId","pairingRevision","agent","key","instance","cwd","mode","model","submissions"),
            saved.objectAt("value").keys().asSequence().toSet())
        val restored = disk.open()
        assertEquals(pending.key,restored.previous()?.key)
        assertEquals(pending.submissions,restored.previous()?.submissions)
        restored.clear()
        assertNull(disk.open().previous())
    }

    @Test fun otherClientsAndDelayedCloseCannotReplaceOrDeleteNewOwnership() = runBlocking {
        val disk = Disk()
        val first = disk.open()
        val value = bookmark()
        first.save(value)
        val second = disk.open()
        val next = value.next(UUID.randomUUID().toString())
        second.save(next)
        denied { first.clear() }
        denied { first.save(value.next(UUID.randomUUID().toString())) }
        denied { second.save(value) }
        assertEquals(next.submissions,disk.open().previous()?.submissions)
    }

    @Test fun identityChangesOrFullStorageNeverEraseExistingRecords() = runBlocking {
        val disk = Disk()
        val active = disk.open()
        val old = bookmark()
        active.save(old)
        denied { active.save(bookmark(UUID.randomUUID().toString())) }
        denied { active.save(bookmark(model="other")) }
        denied { active.save(bookmark(who=DesktopAgentIdentity(identity.agent,identity.key,
            identity.instance,"/other"))) }
        denied { active.save(bookmark(who=DesktopAgentIdentity(identity.agent,identity.key,
            UUID.randomUUID().toString(),identity.cwd))) }
        disk.available = false
        denied { active.save(old.next(UUID.randomUUID().toString())) }
        denied { active.clear() }
        assertTrue(checkNotNull(active.previous()).submissions.isEmpty())
        assertEquals(old.instance,disk.open().previous()?.instance)
        val stored = checkNotNull(disk.stored)
        stored.objectAt("value").put("pairingRevision",UUID.randomUUID().toString())
        denied { disk.open() }
    }
}
