// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TaskAlertsTest {
    private val host = AlertScope("fixture-host-a")
    private val agent = host.copy(agent = "CODEX")
    private val session = agent.copy(session = "fixture-session")
    private val other = session.copy(host = "fixture-host-b")
    private val task = "fixture-task"

    private fun TaskAlertPolicy.report(
        state: String = "waiting", mark: String = "receipt-1", target: AlertScope = session,
        id: String = task, foreground: Boolean = false, silent: Boolean = false, enabled: Boolean = true,
    ) = alert(target, id, state, mark, foreground, silent) { enabled }

    @Test fun closestExplicitModeWinsAndChangingTheParentPreservesChildren() {
        val policy = TaskAlertPolicy()
        for (level in listOf(host, agent, session)) {
            assertEquals("inherit", policy.mode(level))
            assertEquals("attention", policy.effective(level))
        }
        policy.setMode(host, "results")
        assertEquals("results", policy.effective(session))
        policy.setMode(agent, "quiet")
        assertEquals("quiet", policy.effective(session))
        policy.setMode(session, "attention")
        policy.setMode(host, "quiet")
        assertEquals("attention", policy.effective(session))
        policy.setMode(session, "inherit")
        assertEquals("quiet", policy.effective(session))
        policy.setMode(agent, "inherit")
        policy.setMode(host, "inherit")
        assertEquals("attention", policy.effective(session))
        assertThrows(IllegalArgumentException::class.java) { policy.setMode(host, "allow") }
    }

    @Test fun onlyUsefulBackgroundEventsReachTheSystem() {
        val states = listOf("running", "waiting", "completed", "failed", "cancelled", "interrupted", "unknown")
        for (mode in listOf("quiet", "attention", "results")) {
            val policy = TaskAlertPolicy()
            policy.setMode(host, mode)
            for (state in states) policy.report(state, id = "task-$state")
            val expected = when (mode) {
                "quiet" -> emptyList()
                "attention" -> listOf("waiting")
                else -> listOf("waiting", "completed", "failed", "interrupted")
            }
            assertEquals(expected, policy.notices().map { it.state })
        }
    }

    @Test fun foregroundSilentDisabledAndQuietEventsDoNotReplayWhenAllowed() {
        val policy = TaskAlertPolicy()
        policy.report(mark = "in-app", foreground = true)
        policy.report(mark = "startup", silent = true)
        policy.report(mark = "denied", enabled = false)
        policy.setMode(agent, "quiet")
        policy.report(mark = "muted")
        policy.setMode(agent, "results")
        val next = TaskAlertPolicy.restore(policy.snapshot().encode())
        for (seen in listOf("in-app", "startup", "denied", "muted")) next.report(mark = seen)
        assertTrue(next.notices().isEmpty())
        next.report(mark = "new")
        assertEquals(1, next.notices().size)
    }

    @Test fun newApprovalSupersedesTheOldOneAndLateReceiptsDoNotReplaceIt() {
        val policy = TaskAlertPolicy()
        policy.report()
        val first = policy.notices().single()
        assertFalse(policy.report())
        policy.report(mark = "second")
        val second = policy.notices().single()
        assertNotEquals(first.ticket, second.ticket)
        assertFalse(policy.report())
        assertNull(policy.consume(first.ticket))
        assertSame(second, policy.notices().single())
        policy.report("running", mark = "")
        assertNull(policy.consume(second.ticket))
        policy.report(mark = "third")
        policy.report("cancelled")
        assertTrue(policy.notices().isEmpty())
    }

    @Test fun resultResolvesWaitingEvenWhenResultNotificationsAreOff() {
        val policy = TaskAlertPolicy()
        policy.report()
        val ticket = policy.notices().single().ticket
        policy.report("completed")
        assertTrue(policy.notices().isEmpty())
        assertNull(policy.consume(ticket))
        policy.setMode(agent, "results")
        policy.report("completed")
        assertTrue(policy.notices().isEmpty())
    }

    @Test fun ticketsAreOpaqueSingleUseAndBoundToAllFourIdentifiersAfterReload() {
        val policy = TaskAlertPolicy()
        policy.report()
        val ticket = policy.notices().single().ticket
        val restored = TaskAlertPolicy.restore(policy.snapshot().encode())
        assertNull(restored.consume("not-a-ticket"))
        assertNull(restored.consume(java.util.UUID.randomUUID().toString()))
        val target = checkNotNull(restored.consume(ticket))
        assertTrue(target.matches(session, task))
        assertFalse(target.matches(other, task))
        assertFalse(target.matches(session.copy(agent = "PI"), task))
        assertFalse(target.matches(session.copy(session = "other"), task))
        assertFalse(target.matches(session, "other-task"))
        assertNull(restored.consume(ticket))
        assertNull(TaskAlertPolicy.restore(restored.snapshot().encode()).consume(ticket))
        assertFalse(restored.report())
    }

    @Test fun policyQuietingAndForgettingAreScopedToOneDevice() {
        val policy = TaskAlertPolicy()
        policy.setMode(host, "results")
        policy.setMode(session, "attention")
        policy.report()
        policy.report(target = other)
        policy.report(state = "completed", target = agent, id = "agent-maintenance")
        val original = policy.notices()
        assertEquals(3, original.size)
        policy.setMode(host, "quiet")
        assertEquals(2, policy.notices().size)
        assertNull(policy.consume(original[2].ticket))
        policy.forget(host.host)
        assertEquals("inherit", policy.mode(session))
        assertEquals("inherit", policy.mode(host))
        assertNull(policy.consume(original[0].ticket))
        assertEquals(original[1].ticket, policy.notices().single().ticket)
        val restored = TaskAlertPolicy.restore(policy.snapshot().encode())
        assertFalse(restored.report())
        restored.clear(other, task)
        assertTrue(restored.notices().isEmpty())
        assertNull(restored.consume(original[1].ticket))
        assertFalse(restored.report(target = other))
    }

    @Test fun noRawIdentifiersOrReceiptContentInArchiveOrDiagnosticStrings() {
        val policy = TaskAlertPolicy()
        val mark = "fixture-receipt-from-a-private-location"
        policy.setMode(session, "results")
        policy.report(mark = mark)
        val notice = policy.notices().single()
        val bytes = policy.snapshot().encode()
        val joined = String(bytes, Charsets.ISO_8859_1) + session + notice + policy.consume(notice.ticket)
        for (text in listOf(host.host, agent.agent, session.session, task, mark, "fixture-")) {
            assertFalse(joined.contains(text))
        }
        assertFalse(notice.toString().contains(notice.ticket))
        assertThrows(Exception::class.java) { TaskAlertPolicy.restore(bytes.copyOf(bytes.size - 1)) }
        assertThrows(Exception::class.java) { TaskAlertPolicy.restore(bytes + 0.toByte()) }
    }

    @Test fun invalidContextsAndUnstableReceiptsAreNotDelivered() {
        val policy = TaskAlertPolicy()
        for (scope in listOf(AlertScope(""), AlertScope("other", "", "orphan"), AlertScope("bad\nhost"))) {
            assertFalse(policy.report(target = scope))
        }
        assertFalse(policy.report(id = ""))
        assertFalse(policy.report(mark = ""))
        assertFalse(policy.report(mark = "x".repeat(8192)))
        assertTrue(policy.notices().isEmpty())
    }

    @Test fun boundResultsWithoutEvictingAnOutstandingQuestion() {
        val policy = TaskAlertPolicy()
        policy.setMode(host, "results")
        policy.report()
        val waiting = policy.notices().single().ticket
        repeat(80) { policy.report("completed", id = "result-$it") }
        val active = policy.notices()
        assertTrue(active.size <= 24)
        assertEquals(active.size, active.map { it.slot }.toSet().size)
        assertEquals(active.size, active.map { it.ticket }.toSet().size)
        assertTrue(checkNotNull(policy.consume(waiting)).matches(session, task))
    }

    private class Sink : TaskAlertDevice {
        var stored: ByteArray? = null
        var allowed = true
        var onSave: () -> Unit = {}
        var throwOnPost = false
        val posted = mutableListOf<TaskAlertNotice>()
        val cancelled = mutableListOf<Int>()
        override fun load() = stored
        override fun save(bytes: ByteArray) {
            onSave()
            stored = bytes
        }
        override fun enabled() = allowed
        override fun post(notice: TaskAlertNotice) {
            if (throwOnPost) throw SecurityException("denied")
            posted.add(notice)
        }
        override fun cancel(slot: Int) { cancelled.add(slot) }
    }

    private fun checkRuntime(block: suspend (TaskAlerts, Sink, CoroutineScope) -> Unit) = runBlocking {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sink = Sink()
        val alerts = TaskAlerts(sink, parent)
        try {
            alerts.prepare()
            block(alerts, sink, parent)
        } finally { parent.cancel() }
    }

    private suspend fun CoroutineScope.settle() {
        while (true) {
            val jobs = coroutineContext.job.children.toList()
            if (jobs.isEmpty()) return
            jobs.joinAll()
        }
    }

    @Test fun permissionRevokedDuringDeliveryIsSilentAndNotRetried() = checkRuntime { alerts, sink, parent ->
        sink.throwOnPost = true
        alerts.alert(session, task, "waiting", "a", foreground = false)
        parent.settle()
        sink.throwOnPost = false
        alerts.alert(session, task, "waiting", "a", foreground = false)
        sink.allowed = false
        assertFalse(alerts.enabled())
        alerts.alert(session, task, "waiting", "b", foreground = false)
        parent.settle()
        sink.allowed = true
        alerts.alert(session, task, "waiting", "b", foreground = false)
        parent.settle()
        assertTrue(sink.posted.isEmpty())
        alerts.alert(session, task, "waiting", "c", foreground = false)
        parent.settle()
        assertEquals(1, sink.posted.size)
    }

    @Test fun coldStartRecoversAVisibleCardWithoutRepostingAndClearCancelsItsOriginalSlot() =
        checkRuntime { alerts, sink, parent ->
            alerts.setMode(agent, "results")
            alerts.alert(session, task, "failed", "a", foreground = false)
            parent.settle()
            val card = sink.posted.single()
            val restarted = TaskAlerts(sink, parent)
            restarted.prepare()
            restarted.prepare()
            assertEquals("results", restarted.mode(agent))
            assertEquals("results", restarted.effective(session))
            restarted.alert(session, task, "failed", "a", foreground = false, silent = true)
            restarted.alert(session, task, "failed", "a", foreground = false)
            parent.settle()
            assertEquals(1, sink.posted.size)
            restarted.clear(session, task)
            parent.settle()
            assertEquals(listOf(card.slot), sink.cancelled)
        }

    @Test fun forgettingDuringAnOutstandingWritePreventsLatePosting() = checkRuntime { alerts, sink, parent ->
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        sink.onSave = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        alerts.alert(session, task, "waiting", "a", foreground = false)
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            alerts.forget(session.host)
        } finally { release.countDown() }
        parent.settle()
        assertTrue(sink.posted.isEmpty())
        val restored = TaskAlertPolicy.restore(sink.stored)
        assertTrue(restored.notices().isEmpty())
        assertFalse(restored.report(mark = "a"))
    }

    @Test fun storageErrorsDoNotTurnSilentTasksIntoDelayedNotifications() = checkRuntime { alerts, sink, parent ->
        sink.onSave = { throw java.io.IOException("storage") }
        alerts.alert(session, task, "waiting", "a", foreground = false)
        parent.settle()
        sink.onSave = {}
        alerts.setMode(host, "results")
        parent.settle()
        assertTrue(sink.posted.isEmpty())
        alerts.alert(session, task, "waiting", "b", foreground = false)
        parent.settle()
        assertEquals(1, sink.posted.size)
    }

    @Test fun returningToTheAppDuringPersistenceSuppressesTheOutstandingDelivery() =
        checkRuntime { alerts, sink, parent ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            sink.onSave = {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            alerts.alert(session, task, "waiting", "a", foreground = false)
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                alerts.alert(session, task, "waiting", "a", foreground = true)
                alerts.alert(session, task, "waiting", "a", foreground = false)
            } finally { release.countDown() }
            parent.settle()
            alerts.alert(session, task, "waiting", "a", foreground = false)
            parent.settle()
            assertTrue(sink.posted.isEmpty())
        }

    @Test fun aPendingApprovalStillDeduplicatesAfterMoreThanTheHistoryLimit() {
        val policy = TaskAlertPolicy()
        policy.report()
        val card = policy.notices().single()
        repeat(4200) { policy.report("completed", id = "closed-$it", silent = true) }
        val encoded = policy.snapshot().encode()
        assertTrue(encoded.size <= ALERT_BYTES_LIMIT)
        val restored = TaskAlertPolicy.restore(encoded)
        assertFalse(restored.report())
        assertEquals(card.ticket, restored.notices().single().ticket)
    }

    @Test fun invalidStoredPreferencesNeverReenableMutedAlertsOrOverwriteTheOriginal() = runBlocking {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sink = Sink()
        val invalid = byteArrayOf(1, 0, 0)
        sink.stored = invalid
        try {
            val alerts = TaskAlerts(sink, parent)
            alerts.prepare()
            assertFalse(alerts.enabled())
            assertEquals("quiet", alerts.effective(session))
            alerts.alert(session, task, "waiting", "a", foreground = false)
            parent.settle()
            assertTrue(sink.posted.isEmpty())
            assertArrayEquals(invalid, sink.stored)
            sink.stored = null
            alerts.prepare()
            assertTrue(alerts.enabled())
        } finally { parent.cancel() }
    }

    @Test fun permissionLossBetweenReceiptAndSaveDoesNotReplay() = checkRuntime { alerts, sink, parent ->
        sink.onSave = { sink.allowed = false }
        alerts.alert(session, task, "waiting", "a", foreground = false)
        parent.settle()
        sink.onSave = {}
        sink.allowed = true
        alerts.alert(session, task, "waiting", "a", foreground = false)
        parent.settle()
        assertTrue(sink.posted.isEmpty())
        val data = TaskAlertPolicy.restore(sink.stored)
        assertTrue(data.notices().isEmpty())
        assertFalse(data.report(mark = "a"))
    }

    @Test fun opaqueMarksCanContainFieldSeparatorsWithoutStoringTheRawText() {
        val policy = TaskAlertPolicy()
        val composite = "approval\u0000fixture-protocol-value"
        assertTrue(policy.report(mark = composite))
        val bytes = policy.snapshot().encode()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("fixture-protocol-value"))
        assertFalse(TaskAlertPolicy.restore(bytes).report(mark = composite))
    }

    @Test fun revocationBeforeStartupLoadCancelsStoredNotificationsAndDoesNotReopenOldReceipts() =
        checkRuntime { alerts, sink, parent ->
            alerts.setMode(host, "results")
            alerts.alert(session, task, "waiting", "old", foreground = false)
            parent.settle()
            val original = sink.posted.single()
            val restored = TaskAlerts(sink, parent)
            restored.forget(host.host)
            parent.settle()
            assertEquals("inherit", restored.mode(host))
            assertEquals(listOf(original.slot), sink.cancelled)
            val data = TaskAlertPolicy.restore(sink.stored)
            assertTrue(data.notices().isEmpty())
            assertNull(data.consume(original.ticket))
            assertFalse(data.report(mark = "old"))
        }
}
