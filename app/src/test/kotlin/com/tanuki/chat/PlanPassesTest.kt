package com.tanuki.chat

import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Test

class PlanPassesTest {
    private var now = 100L
    private val passes = PlanPasses { now }
    private val selection = PlanSelection("plan-" + "a".repeat(32), "rev1", "gpt-test", "CODEX")

    @Test
    fun onlyPreviouslyGrantedLocalWorkCanOutliveForegroundSelection() {
        var active = true
        val ordinary = checkNotNull(passes.redeem(passes.issue(selection)))
        assertFalse(ordinary.valid(phoneSelected = false))
        assertTrue(ordinary.valid(phoneSelected = true))
        val id = passes.issue(selection) { active }
        val grant = checkNotNull(passes.redeem(id))
        assertEquals(selection, grant.choice)
        assertTrue(grant.valid(phoneSelected = false))
        assertNull(passes.redeem(id))
        active = false
        assertFalse(grant.valid(phoneSelected = false))
        assertFalse(grant.valid(phoneSelected = true))
        val stopped = passes.issue(selection) { false }
        assertNull(passes.redeem(stopped))
    }

    @Test
    fun boundGrantExpiresWhileReadingPayloadAndCannotFollowAnotherAttempt() {
        var attempt = 7
        val grant = checkNotNull(passes.redeem(passes.issue(selection) { attempt == 7 }))
        attempt++
        assertFalse(grant.valid(true))
        val another = checkNotNull(passes.redeem(passes.issue(selection) { attempt == 8 }))
        now += 15_000L
        assertFalse(another.valid(false))
    }

    @Test
    fun onePassDeliversExactlyTheSelectedAccountAndModelOnce() {
        val id = passes.issue(selection)
        assertNull(passes.consume("other"))
        val executor = Executors.newFixedThreadPool(4)
        try {
            val results = List(10) { executor.submit<PlanSelection?> { passes.consume(id) } }
            assertEquals(listOf(selection), results.mapNotNull { it.get() })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun expiryAndInvalidSelectionsNeverDeliverAnAccount() {
        val id = passes.issue(selection)
        now += 15_000L
        assertNull(passes.consume(id))
        for (invalid in
            listOf(
                selection.copy(id = "not-a-plan"),
                selection.copy(revision = ""),
                selection.copy(model = "bad\nmodel"),
                selection.copy(agent = "OTHER"),
            )) {
            assertTrue(runCatching { passes.issue(invalid) }.isFailure)
        }
        repeat(128) { passes.issue(selection) }
        assertTrue(runCatching { passes.issue(selection) }.isFailure)
        now += 15_000L
        assertEquals(selection, passes.consume(passes.issue(selection)))
    }
}
