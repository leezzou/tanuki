// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import org.junit.Assert.*
import org.junit.Test

class TaskBookTest {
    private val first = AlertScope("device-one", "CODEX", "session-one")
    private val second = first.copy(host = "device-two")
    private fun lane(id: AlertScope = first, key: String = "lease", task: String = "job-one",
        state: String = "running", tick: Long = 1L, mark: String = "", online: Boolean = true) =
        TaskLane(id, key, "卧室的电脑", "Codex", "内部项目", online, online, false,
            TaskPulse(task, state, tick, mark))

    @Test fun aDuplicateNameCannotChangeTheDestination() {
        val book = TaskBook()
        val one = lane()
        val two = lane(second)
        val view = book.refresh(listOf(one, two))
        assertEquals(2, view.rows.size)
        val key = view.rows.single { it.lane.scope == first }.key
        val next = book.refresh(listOf(two,one))
        assertSame(one,next.pick(key)?.lane)
        assertNull(book.refresh(listOf(two,one.copy(lease = "reconnected"))).pick(key))
        val away = book.refresh(listOf(one.copy(online = false, canOpen = false),two))
        assertNull(away.pick(key))
        assertTrue(away.rows.any { it.lane.scope == second && it.lane.canOpen })
        assertNull(book.refresh(listOf(two)).pick(key))
    }

    @Test fun taskAndApprovalTransitionsAreEmittedOnlyOnce() {
        val book = TaskBook()
        val start = lane()
        val wait = lane(state = "waiting", mark = "request-A")
        val final = lane(state = "completed", tick = 15)
        val old = book.refresh(listOf(start)).rows.single()
        val open = book.refresh(listOf(wait))
        assertEquals("waiting",open.changes.single().now.state)
        assertNull(open.pick(old.key))
        assertTrue(book.refresh(listOf(wait)).changes.isEmpty())
        val newer = book.refresh(listOf(lane(state="waiting", mark="request-B")))
        assertEquals(1,newer.changes.size)
        assertNull(newer.pick(open.rows.single().key))
        val finished = book.refresh(listOf(final))
        assertEquals(1,finished.changes.size)
        assertEquals("completed",finished.rows.single().state)
        assertTrue(book.refresh(listOf(final)).changes.isEmpty())
    }

    @Test fun aLostConnectionDoesNotFailOrFinishARemoteTask() {
        val book = TaskBook()
        val running = lane()
        book.refresh(listOf(running))
        val off = book.refresh(listOf(running.copy(online = false,canOpen = false)))
        assertEquals("running",off.rows.single().state)
        assertFalse(off.rows.single().lane.canOpen)
        assertTrue(off.changes.isEmpty())
        val restored = TaskBook.restore(book.bytes())
        val result = restored.refresh(listOf(lane(state="completed",tick=100)))
        assertEquals("completed",result.changes.single().now.state)
        assertFalse(result.changes.single().initial)
        assertFalse(result.rows.single().historical)
    }

    @Test fun receiptIndexContainsNoNamesMessagesOrRawHandles() {
        val book = TaskBook()
        book.refresh(listOf(lane()))
        book.refresh(listOf(lane(state="completed",tick=5)))
        book.refresh(listOf(lane(task="job-two",tick=6)))
        val stored = book.bytes()
        val plain = String(stored,Charsets.UTF_8)
        for (value in listOf("CODEX","session-one","job-one","job-two","内部项目","lease","卧室的电脑","device-one")) {
            assertFalse(plain.contains(value))
        }
        val copy = TaskBook.restore(stored)
        val after = copy.refresh(listOf(lane(task="job-two",tick=6),lane(second)))
        assertEquals(3,after.rows.size)
        assertEquals("completed",after.rows.single { it.historical }.state)
        assertTrue(after.rows.single { it.historical }.lane.scope == first)
        assertEquals(1,after.changes.size)
        assertTrue(after.changes.single().initial)
        assertTrue(copy.refresh(listOf(lane(second))).rows.all { it.lane.scope == second })
        assertTrue(runCatching { TaskBook.restore(stored.copyOf(stored.size-1)) }.isFailure)
        assertTrue(runCatching { TaskBook.restore(stored+byteArrayOf(1)) }.isFailure)
    }

    @Test fun pendingTasksAreNotEvictedByQuickResults() {
        val book = TaskBook()
        val wait = lane(second,state="waiting",mark="wait")
        repeat(440) {
            val done = lane(task="finished-$it",state="completed",tick=it+2L)
            book.refresh(listOf(wait,done))
        }
        val current = book.refresh(listOf(wait,lane(task="next",tick=900L)))
        assertEquals("waiting",current.rows.first().state)
        assertEquals("running",current.rows[1].state)
        assertTrue(current.rows.size <= 402)
        assertTrue(book.bytes().size < 128*1024)
    }

    @Test fun sameHostWithoutAuthorizationAndDeletedSessionsDoNotRetainDisplayRows() {
        val book = TaskBook()
        val lane = lane(state="failed", tick=7)
        book.refresh(listOf(lane))
        assertTrue(book.refresh(emptyList()).rows.isEmpty())
        val view = book.refresh(listOf(lane.copy(scope=lane.scope.copy(host="new-device"),pulse=null)))
        assertTrue(view.rows.isEmpty())
        assertTrue(book.refresh(listOf(lane.copy(pulse=null))).rows.single().historical)
        book.forget(first.host)
        assertTrue(book.refresh(listOf(lane.copy(pulse=null))).rows.isEmpty())
    }
}
