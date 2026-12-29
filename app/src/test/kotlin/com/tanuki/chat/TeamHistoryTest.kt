// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.util.UUID
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class TeamHistoryTest {
    private val store = mutableMapOf<String,String>()
    private var writes = 0
    private var blocked = false
    private var failed = 0
    private val vault = object : SecretVault {
        override fun get(name: String): String? {
            check(!blocked)
            return store[name]
        }
        override fun put(name: String, value: String) {
            writes++
            check(!blocked)
            store[name] = value
        }
        override fun remove(name: String) { check(!blocked); store.remove(name) }
    }

    private fun CoroutineScope.history() = TeamHistory(this,{ vault },{ failed++ },Dispatchers.Unconfined)
    private fun uuid() = UUID.randomUUID().toString()
    private val session = "cli-" + uuid()
    private val turn = uuid()
    private val peer = TeamPeer("target","phone","opaqueLease","CODEX",session,"oldTurn",
        "privateModel","privateRoute",TeamWorkspace("phone","phone","/temporary/path"),true,
        hostName = "privateHost",title = "privateTitle")
    private val plan = TeamPlan({ listOf(peer) }, { 1000L })
    private fun start() {
        val preview = plan.preview(TeamRequest("privateGoal",listOf(TeamPick(peer.id,"planner","privateAssignment"))))
        assertNull(plan.checkpoint())
        val member = plan.confirm(preview.token).single()
        assertEquals(peer,plan.take(member)?.peer)
        assertTrue(plan.accepted(member,turn))
    }
    private val row get() = checkNotNull(plan.checkpoint())
    private val entry get() = row.phases.single().entries.single()
    private fun project(history: TeamHistory) = history.frame { it.resolve("completed","这台手机") }
    private fun args(history: TeamHistory) = mapOf(
        "id" to "different-session", "op" to "locateHistory", "roomId" to row.id, "runId" to entry.runId,
        "historyRevision" to project(history).getValue("historyRevision"))

    @Test fun reloadDoesNotWriteOrRevealTheOriginalInstructions() = runBlocking {
        val monitor = history()
        monitor.open()
        start()
        monitor.observe(plan.revision,plan::checkpoint)
        plan.finish(entry.runId,"completed","privateResult")
        monitor.observe(plan.revision,plan::checkpoint)
        monitor.open()
        val raw = String(Base64.getDecoder().decode(store.values.single()))
        assertTrue("private" !in raw && "opaqueLease" !in raw)
        val rendered = project(monitor).toString()
        assertTrue("private" !in rendered && session !in rendered && turn !in rendered)
        assertTrue("done" in rendered && "planner" in rendered)
        assertEquals(1,writes)
        val old = args(monitor)
        val restored = history()
        restored.open()
        assertEquals(project(monitor)["history"],project(restored)["history"])
        assertTrue(runCatching { restored.destination(old) { it.resolve("completed","phone") } }.isFailure)
        val path = args(restored)
        assertEquals(entry,restored.destination(path) { it.resolve("completed","phone") })
        for (reason in listOf("revoked","offline","unavailable","unconfirmed")) {
            assertTrue(runCatching { restored.destination(path) { TeamDestination(reason) } }.isFailure)
        }
        assertTrue(runCatching { restored.destination(path + ("host" to "phone")) {
            it.resolve("completed","phone")
        } }.isFailure)
        assertEquals(1,writes)
        assertEquals(0,failed)
    }

    @Test fun forgettingDuringTheRunCannotResurrectIt() = runBlocking {
        val monitor = history()
        monitor.open()
        start()
        monitor.observe(plan.revision,plan::checkpoint)
        val target = args(monitor) - "runId" + ("op" to "forgetHistory")
        monitor.forget(target)
        assertTrue(plan.active)
        plan.finish(entry.runId,"completed","privateReply")
        monitor.observe(plan.revision,plan::checkpoint)
        monitor.open()
        assertTrue(store.isEmpty())
        assertEquals(emptyList<Frame>(),project(monitor)["history"])
        assertTrue(runCatching { monitor.forget(target) }.isFailure)
    }

    @Test fun corruptReadAndOfflineWriteDoNotOverwriteOrExposeHistory() = runBlocking {
        store["team_history_v1"] = "broken"
        val monitor = history()
        monitor.open()
        assertEquals(mapOf("historyUnavailable" to true),project(monitor))
        start()
        monitor.observe(plan.revision,plan::checkpoint)
        assertEquals("broken",store.values.single())
        store.clear()
        monitor.open()
        blocked = true
        monitor.observe(plan.revision,plan::checkpoint)
        monitor.open()
        assertEquals(mapOf("historyUnavailable" to true),project(monitor))
        blocked = false
        monitor.open()
        yield()
        assertEquals(listOf(row),TeamIndex.decode(store.values.single()))
        assertNotNull(project(monitor)["history"])
    }

    @Test fun agentArchiveGuardsTheSameTurnAcrossProcessRecreation() {
        val thread = AgentThread(AgentProgram.CODEX,session)
        val first = uuid()
        thread.teamReceipts.record(first,"completed")
        thread.teamReceipts.record(turn,"running")
        val names = { prefix: String -> store.keys.filter { it.startsWith(prefix) } }
        val archive = AgentArchive(names,vault,"phone")
        archive.snapshot(thread).invoke()
        assertTrue(AgentArchive(names,vault,"other-host").load().isEmpty())
        val restored = AgentArchive(names,vault,"phone").load().single()
        assertEquals(first,restored.teamReceipts.snapshot().keys.first())
        assertEquals("completed",restored.teamReceipts[first])
        assertEquals("unconfirmed",restored.teamReceipts[turn])
        assertNull(restored.teamReceipts[uuid()])
        assertNull(restored.pulse)
        assertFalse(restored.running)
        start()
        assertEquals("interrupted",entry.resolve(restored.teamReceipts[turn],"phone").state)
        assertFalse(entry.resolve(null,"phone").canOpen)
        val remote = entry.copy(host = "a".repeat(64))
        assertEquals("unconfirmed",remote.resolve("unconfirmed","ssh").state)
    }

    @Test fun corruptReceiptListHasNoPartialAuthorizationAndIsBounded() {
        val log = TeamReceipts()
        log.restore(JSONArray().put(TeamReceipts.encode(mapOf(turn to "completed")).get(0)).put("unknown"))
        assertNull(log[turn])
        log.record(turn,"failed")
        repeat(33) { log.record(uuid(),"completed") }
        assertEquals(32,log.snapshot().size)
        assertNull(log[turn])
    }
}
