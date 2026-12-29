// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class TeamIndexTest {
    private fun id() = UUID.randomUUID().toString()
    private val turn = TeamEntry(id(),"phone","", "CODEX","cli-" + id(),id(),"planner","waiting")
    private fun room(member: TeamEntry = turn, time: Long = 1) =
        TeamRoom(id(), listOf(TeamPhase("work",time,listOf(member))))
    private fun checkRejected(action: () -> Unit) = assertTrue(runCatching(action).isFailure)

    @Test fun roundTripsOnlyIdentitiesWithLimitsAndDetectsTruncation() {
        val r = room()
        val value = TeamIndex.encode(listOf(r))
        assertEquals(listOf(r), TeamIndex.decode(value))
        assertFalse(r.toString().contains(turn.session))
        assertFalse(turn.toString().contains(turn.turn))
        checkRejected { TeamIndex.decode(value.dropLast(8)) }
        checkRejected { TeamIndex.decode(value + value) }
        checkRejected { TeamIndex.decode("e30=") }
        checkRejected { TeamIndex.encode(listOf(r, r)) }
        checkRejected { TeamIndex.encode(List(TeamIndex.LIMIT + 1) { room(time = it.toLong()) }) }
        checkRejected { TeamIndex.encode(listOf(r.copy(phases = r.phases + r.phases))) }
        checkRejected { TeamIndex.encode(listOf(room(turn.copy(role = "root")))) }
        checkRejected { TeamIndex.encode(listOf(room(turn.copy(state = "pretend")))) }
        checkRejected { TeamIndex.encode(listOf(room(turn.copy(session = "bad\n")))) }
    }

    @Test fun latestSnapshotsReplaceOnlyTheirRoomAndForgottenRoomCannotReappear() {
        val book = TeamIndex(emptyList())
        val start = room()
        assertTrue(book.update(start))
        val first = book.revision
        assertFalse(book.update(start))
        assertEquals(first,book.revision)
        val next = start.copy(phases = start.phases + TeamPhase("summary",2,listOf(turn.copy(runId = id()))))
        assertTrue(book.update(next))
        assertEquals(listOf(next),book.rooms)
        checkRejected { book.find(first,start.id,turn.runId) }
        assertEquals(turn,book.find(book.revision,start.id,turn.runId))
        checkRejected { book.find(book.revision,id(),turn.runId) }
        checkRejected { book.find(book.revision,start.id,id()) }
        val fresh = room()
        book.update(fresh)
        assertEquals(listOf(fresh,next),book.rooms)
        val old = book.revision
        book.forget(old,next.id)
        assertEquals(listOf(fresh),book.rooms)
        assertFalse(book.update(next))
        checkRejected { book.forget(old,fresh.id) }
        checkRejected { book.find(book.revision,next.id,turn.runId) }
    }

    @Test fun trimsOldestWithoutDependingOnClockOrder() {
        val book = TeamIndex(emptyList())
        val rows = List(TeamIndex.LIMIT + 5) { room(time = (100 - it).toLong()) }
        rows.forEach { book.update(it) }
        assertEquals(rows.takeLast(TeamIndex.LIMIT).reversed(),book.rooms)
        val reload = TeamIndex(TeamIndex.decode(TeamIndex.encode(book.rooms)))
        assertEquals(book.rooms,reload.rooms)
        assertNotEquals(book.revision,reload.revision)
    }
}
