package com.tanuki.chat

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.ServiceState
import org.junit.Assert.*
import org.junit.Test

class CliStartReviewTest {
    private val program = AgentProgram.CODEX
    private val old = ChannelBinding("account-deepseek-account", "v2", "pro", program, account = true)
    private val choice = AgentModelChoice(old.id, old.revision, old.model)
    private val permit = DshStartPermission(program, choice, 7)
    private val offline = BoundDshState(ServiceState.STOPPED, RecoveryMode.NORMAL, true, 7)
    private val proposal = NewCliRoute("cli-1", "session-1", "model-turn", program, null, choice, "本机账号", 7L)

    @Test fun cannotStartLegacyServiceWithoutThisProgramModelAndGeneration() {
        assertFalse(offline.permits(old, null))
        assertTrue(offline.permits(old, permit))
        for (change in listOf(old.copy(id = "else"), old.copy(agent = AgentProgram.CLAUDE),
            old.copy(model = "other"), old.copy(revision = "v3"), old.copy(account = false)))
            assertFalse(offline.permits(change, permit))
        for (state in listOf(offline.copy(generation = 9), offline.copy(installed = false),
            offline.copy(mode = RecoveryMode.SAFE), offline.copy(mode = RecoveryMode.PROBATION),
            offline.copy(service = ServiceState.STOPPING)))
            assertFalse(state.permits(old, permit))
    }

    @Test fun hostedAndPersonalChannelsNeverAskForLocalDsh() {
        assertTrue(old.needsLocalDsh)
        assertFalse(old.copy(id = "deepseek-" + "a".repeat(32)).needsLocalDsh)
        assertFalse(old.copy(plan = true).needsLocalDsh)
        assertFalse(old.copy(account = false).needsLocalDsh)
        assertFalse(offline.usable)
        assertTrue(offline.copy(service = ServiceState.RUNNING).usable)
        assertFalse(offline.copy(service = ServiceState.RUNNING, mode = RecoveryMode.SAFE).usable)
    }

    private fun challenge(review: CliStartReview, route: NewCliRoute = proposal): String {
        val request = assertThrows(CliStartRequired::class.java) { review.authorize(route, null) }
        val fields = request.prompt
        assertEquals(setOf("label","model","startDsh","review"), fields.keys)
        assertEquals(route.label, fields["label"])
        assertEquals(route.target?.model, fields["model"])
        assertEquals(route.startGeneration != null, fields["startDsh"])
        return fields["review"] as String
    }

    @Test fun offlineDefaultCanOnlyBeStartedOnceEvenWhenAlreadyAssigned() {
        val review = CliStartReview()
        val same = proposal.copy(previous = choice)
        val id = challenge(review, same)
        assertEquals(permit, review.authorize(same, id))
        assertThrows(CliSelectionChanged::class.java) { review.authorize(same, id) }
        assertNotEquals(id, challenge(review, same))
    }

    @Test fun changingChannelNeverChargesImplicitlyOrStartsAnotherService() {
        val review = CliStartReview()
        val personal = proposal.copy(target = null, startGeneration = null)
        assertNull(review.authorize(personal, null))
        val independent = proposal.copy(target = choice.copy(id = "profile"), startGeneration = null)
        val id = challenge(review, independent)
        assertNull(review.authorize(independent, id))
        assertNull(review.authorize(independent.copy(previous = independent.target), null))
        assertThrows(CliSelectionChanged::class.java) { review.authorize(independent, "forged") }
        assertThrows(CliSelectionChanged::class.java) { review.authorize(personal, id) }
    }

    @Test fun reviewCannotMoveToAnotherSessionTurnChannelOrStartup() {
        val review = CliStartReview()
        for (changed in listOf(proposal.copy(session = "other"), proposal.copy(scope = "other"),
            proposal.copy(turn = "next"), proposal.copy(program = AgentProgram.CLAUDE),
            proposal.copy(previous = choice), proposal.copy(target = choice.copy(model = "flash")),
            proposal.copy(target = choice.copy(revision = "v3")), proposal.copy(label = "已改名"),
            proposal.copy(startGeneration = 8), proposal.copy(startGeneration = null))) {
            val id = challenge(review)
            assertThrows(CliSelectionChanged::class.java) { review.authorize(changed, id) }
            assertThrows(CliSelectionChanged::class.java) { review.authorize(proposal, id) }
        }
    }

    @Test fun staleReviewIsNeverReplacedByLaterApproval() {
        val review = CliStartReview()
        val id = challenge(review)
        val next = challenge(review)
        assertNotEquals(id, next)
        assertThrows(CliSelectionChanged::class.java) { review.authorize(proposal, id) }
        val latest = challenge(review)
        review.invalidate()
        assertThrows(CliSelectionChanged::class.java) { review.authorize(proposal, latest) }
    }
}
