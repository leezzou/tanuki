// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import com.tanuki.chat.AgentThread
import com.tanuki.chat.task
import com.tanuki.notify.ChatEvent
import com.tanuki.notify.ChatEventType
import com.tanuki.notify.ChatNotificationPolicy
import com.tanuki.notify.ChatNotificationRouting
import com.tanuki.notify.ChatPermissionState
import com.tanuki.notify.ChatSuppression
import com.tanuki.notify.ChatTurnState
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TaskNotificationBindingTest {
    private val permissions = ChatPermissionState(33, true, true, true, true)
    private val scope = dshAlertScope("phone", "fixture")
    private val rules = TaskAlertPolicy()
    private val dsh = ChatNotificationPolicy()

    private fun signal(
        event: String, kind: ChatEventType, owner: AlertScope = scope,
        permission: ChatPermissionState = permissions, reading: Boolean = false,
    ) = dsh.decide(ChatEvent(kind, owner.session, event, "1", ChatNotificationRouting.hostId(owner.host)),
        reading, owner.session, permission, rules.effective(owner))

    @Test fun dshUsesTheSameDeviceAgentAndSessionOverridesWithoutASecondCopy() {
        val ask = ChatEventType.PERMISSION_REQUEST
        val question = ChatEventType.WAITING_CONFIRMATION
        val done = ChatEventType.TURN_COMPLETED
        val error = ChatEventType.ERROR
        assertFalse(signal("baseline", done).notify)
        rules.setMode(AlertScope(scope.host), "quiet")
        assertFalse(signal("one", ask).notify)
        assertTrue(signal("one", ask, scope.copy(host = "another")).notify)
        rules.setMode(scope.copy(session = ""), "results")
        assertTrue(signal("two", done).notify)
        assertTrue(signal("three", error).notify)
        rules.setMode(scope, "attention")
        assertFalse(signal("four", done).notify)
        assertFalse(signal("five", error).notify)
        assertTrue(signal("six", question).notify)
        assertTrue(signal("seven", ask).notify)
        assertFalse(signal("seven", ask).notify)
        assertFalse(signal("one", ask).notify)
        assertTrue(signal("four", done, scope.copy(session = "another")).notify)
        // 来自同一事件的列表刷新仅用于状态同步。
        rules.alert(scope, "message:1", "waiting", "seven", false, true) { true }
        assertTrue(rules.notices().isEmpty())
    }

    @Test fun scopeDoesNotOverrideAndroidPermissionsOrVisibleConversation() {
        rules.setMode(scope, "results")
        for (permission in listOf(permissions.copy(runtimeGranted = false), permissions.copy(userEnabled = false),
            permissions.copy(channelEnabled = false), permissions.copy(appNotificationsEnabled = false))) {
            assertEquals(permission.blockedReason(),
                signal("one", ChatEventType.PERMISSION_REQUEST, permission = permission).suppression)
        }
        assertEquals(ChatSuppression.FOREGROUND_SESSION_VISIBLE,
            signal("two", ChatEventType.WAITING_CONFIRMATION, reading = true).suppression)
        val turns = ChatTurnState()
        assertFalse(turns.observeScopedStatus("s", true, "quiet"))
        assertFalse(turns.observeScopedStatus("s", false, "results"))
        assertFalse(turns.observeScopedStatus("s", true, "results"))
        assertFalse(turns.observeScopedStatus("s", false, "attention"))
        assertFalse(turns.observeScopedStatus("s", false, "results"))
        assertFalse(turns.observeScopedStatus("s", true, "results"))
        assertTrue(turns.observeScopedStatus("s", false, "results"))
        assertFalse(turns.observeScopedStatus("s", false, "results"))
    }

    @Test fun onlyObservedSilentEndsWithdrawALegacyWaitingCardOnce() {
        val turns = ChatTurnState()
        val retired = mutableListOf<String>()
        fun status(session: String, active: Boolean, mode: String) =
            turns.observeScopedStatus(session, active, mode) { retired.add(session) }
        assertFalse(status("unknown", false, "attention"))
        assertFalse(status("other", true, "results"))
        assertFalse(status("local", true, "quiet"))
        assertFalse(status("local", true, "results"))
        assertFalse(status("local", false, "results"))
        assertFalse(status("local", false, "results"))
        assertTrue(status("other", false, "results"))
        assertEquals(listOf("local"), retired)
    }

    private fun gemini() = AgentThread(AgentProgram.GEMINI).apply {
        connection = "fixture"
        update(mapOf("type" to "ready"))
        begin("仅本地夹具")
        update(mapOf("type" to "error", "reason" to "workspaceTrust", "message" to "确认"))
    }

    private fun AgentThread.lane() = task("phone", "lease", "手机", true, null)

    @Test fun retryChangesTaskAndWithdrawsOnlyTheWaitingCardFromThatSession() {
        val thread = gemini()
        val initial = thread.lane()
        val first = checkNotNull(initial.pulse)
        val target = initial.scope
        rules.setMode(target, "results")
        rules.alert(target, "prior", "completed", "earlier", false, false) { true }
        rules.alert(target, first.id, first.state, first.mark, false, false) { true }
        val old = rules.notices().last()
        for (other in listOf(target.copy(agent = "CODEX"), target.copy(host = "other"), target.copy(session = "new")))
            rules.alert(other, first.id, "waiting", first.mark, false, false) { true }
        val restored = TaskAlertPolicy.restore(rules.snapshot().encode())
        assertFalse(restored.reconcileWaiting(listOf(initial)))
        thread.trustRetry(thread.trustMarker)
        val now = thread.lane()
        assertNotEquals(first.id, now.pulse?.id)
        assertTrue(restored.reconcileWaiting(listOf(now)))
        assertNull(restored.consume(old.ticket))
        assertEquals(3, restored.notices().count { it.state == "waiting" })
        assertEquals(1, restored.notices().count { it.state == "completed" })
        assertFalse(restored.reconcileWaiting(listOf(now)))
        assertFalse(restored.alert(target, first.id, first.state, first.mark, false, false) { true })
    }

    @Test fun onlyAnUnambiguousOnlineUpdateCanReplaceAWaitingTask() {
        val first = gemini().lane()
        val pulse = checkNotNull(first.pulse)
        rules.alert(first.scope, pulse.id, pulse.state, pulse.mark, false, false) { true }
        val second = first.copy(pulse = TaskPulse("later", "completed", 9L))
        for (rows in listOf(emptyList(), listOf(second.copy(online = false)), listOf(first, second),
            listOf(second.copy(canOpen = false)), listOf(second.copy(silent = true)))) {
            assertFalse(rules.reconcileWaiting(rows))
            assertEquals(1, rules.notices().size)
        }
        assertTrue(rules.reconcileWaiting(listOf(second)))
        assertTrue(rules.notices().isEmpty())
        rules.alert(first.scope, "pending:2", "waiting", "model", false, false) { true }
        assertTrue(rules.reconcileWaiting(listOf(second.copy(pulse = null))))
    }

    @Test fun physicalAlertSlotIsCancelledOnGeminiRetryEvenAfterProcessRestore() = runBlocking {
        val thread = gemini()
        val row = thread.lane()
        val first = checkNotNull(row.pulse)
        rules.alert(row.scope, first.id, first.state, first.mark, false, false) { true }
        val card = rules.notices().single()
        var saved = rules.snapshot().encode()
        val cancelled = mutableListOf<Int>()
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val watcher = TaskAlerts(object : TaskAlertDevice {
                override fun load() = saved
                override fun save(bytes: ByteArray) { saved = bytes }
                override fun enabled() = true
                override fun post(notice: TaskAlertNotice) = error("不能重发")
                override fun cancel(slot: Int) { cancelled.add(slot) }
            }, lifetime)
            watcher.prepare()
            thread.trustRetry(thread.trustMarker)
            watcher.reconcileWaiting(listOf(thread.lane()))
            lifetime.coroutineContext.job.children.toList().joinAll()
            assertEquals(listOf(card.slot), cancelled)
            assertTrue(TaskAlertPolicy.restore(saved).notices().isEmpty())
        } finally {
            lifetime.cancel()
        }
    }
}
