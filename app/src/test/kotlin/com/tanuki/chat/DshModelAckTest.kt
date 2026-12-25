package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshModelSelection
import com.tanuki.web.DshTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 合成官方账号、API 渠道和会话。旧模型同样可用，避免测试只因旧渠道无效而通过。 */
class DshModelAckTest {
    private var reading: (String) -> Unit = {}
    private var removing: (String) -> Unit = {}
    private val memory = InMemoryPlanVault()
    private val vault = object : SecretVault by memory {
        override fun get(name: String) = memory.get(name).also { reading(name) }
        override fun remove(name: String) { memory.remove(name); removing(name) }
    }
    private val profiles = AccountProfiles(vault)
    private val official = profiles.account(ChannelAccess.DEEPSEEK, "本地模拟", listOf("a", "b")).also {
        profiles.changeAccess(it, mapOf("visible" to listOf("DSH")))
    }
    private val key = profiles.save(mapOf(
        "provider" to "openai", "name" to "模拟", "baseUrl" to "https://unit.invalid/v1",
        "model" to "a", "models" to listOf("a", "b"), "apiKey" to "synthetic",
        "agents" to emptyList<String>(), "visible" to listOf("DSH")
    )).also { profiles.linked(it, true) }
    private val plan = ("plan-" + "1".repeat(32)).also {
        profiles.plan(it, mapOf("a" to "甲", "b" to "乙"))
        profiles.changeAccess(it, mapOf("visible" to listOf("DSH")))
    }
    private var owner = "s1"
    private var seq = 8L
    private var actual = DshModelSelection(ChannelAccess.DEEPSEEK, "a")
    private var reported: DshModelSelection? = actual
    private var after: (String) -> Unit = {}
    private var selects = 0
    private var reads = 0
    private fun DshModelSelection.wire() = JSONObject().put("provider", provider).put("model", model)
        .put("reasoningEffort", reasoningEffort)
    private val host = object : DshTransport {
        override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
        override fun live(sessionId: String) = emptyFlow<DshLiveEvent>()
        override fun reset() = Unit
        override suspend fun call(method: String, args: JSONObject): Any? {
            val request = args.getJSONObject("request")
            assertEquals(owner, request.getString("sessionId"))
            val response = when (method) {
                "session/selectModel" -> {
                    selects++
                    JSONObject().put("selected", reported?.wire())
                }
                "session/projections" -> {
                    reads++
                    JSONObject().put("kind", "sequenced").put("asOfSeq", seq)
                        .put("values", JSONObject().put("modelSelection", JSONObject()
                            .put("next", actual.wire()).put("lastUsed", reported?.wire())))
                }
                else -> error("禁止回退或发消息")
            }
            after(method)
            return response
        }
    }
    private fun gate() = DshModelVerifier(AccountProfiles(vault), host) { it == owner }
    private fun choice(id: String = official, model: String = "a", effort: String? = null): DshModelAck {
        val row = profiles.get(id)
        return DshModelAck(owner, DshModelSelection(row.dshRoute(), model, effort), id, row.getString("revision"))
    }
    private suspend fun choose(pick: DshModelAck) = gate().select(pick) { verify ->
        host.selectAndConfirm(pick.session, pick.selection, verify)
    }
    private fun pending() = requireNotNull(AccountProfiles(vault).waiting.receipt(owner))
    private suspend fun changed(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue("预期阻止旧模型，实际为 $failure", failure is DshSelectionChanged)
    }

    @Test fun refreshCanNeverConsumeOrReapplyBeforeFirstSend() = runBlocking {
        val pick = choice()
        profiles.waiting.remember(official, "a", requireNotNull(pick.revision))
        choose(pick)
        val confirmed = pending()
        repeat(2) { gate().verify(pending(), sending = false) }
        assertEquals("a", profiles.waiting.forSession(owner)?.model)
        actual = choice(model = "b").selection
        assertEquals(DshModelStatus.READY, DshModelStatus.of(profiles.get(official), "b"))
        changed { gate().verify(pending(), sending = true) }
        assertEquals(confirmed, pending())
        // 首发前主动另选 B，旧 A 的回执失效，新选择可发送。
        reported = actual
        choose(choice(model = "b"))
        changed { gate().verify(confirmed, sending = true) }
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.forSession(owner))
        assertNull(profiles.waiting.receipt(owner))
        assertEquals(2, selects)
    }

    @Test fun missingWrongOrUnconfirmedAckStaysBlockedAcrossReconnect() = runBlocking {
        val pick = choice()
        profiles.waiting.remember(official, "a", requireNotNull(pick.revision))
        for (ack in listOf(null, choice(model = "b").selection, choice(key).selection)) {
            reported = ack
            changed { choose(pick) }
            changed { gate().verify(pending(), sending = true) }
            assertNull(pending().sequence)
            assertEquals("a", profiles.waiting.forSession(owner)?.model)
        }
        assertEquals(0, reads)
        reported = pick.selection
        actual = choice(model = "b").selection
        changed { choose(pick) }
        actual = pick.selection
        changed { gate().verify(pending(), sending = false) }
        assertEquals(1, reads)
        choose(pick)
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
    }

    @Test fun scopedGrantsAndRevisionsAreRecheckedAfterProjection() = runBlocking {
        for (id in listOf(official, key, plan)) {
            val pick = choice(id)
            actual = pick.selection
            reported = actual
            choose(pick)
            after = { method ->
                if (method == "session/projections") profiles.changeAccess(id, mapOf("enabled" to false))
            }
            changed { gate().verify(pending(), sending = true) }
            assertEquals(pick.attempt, pending().attempt)
            after = {}
        }
    }

    @Test fun renewedAccountWithSameNamesCannotCompleteOldSelection() = runBlocking {
        val pick = choice(plan)
        actual = pick.selection
        reported = actual
        after = { method ->
            if (method == "session/projections") profiles.plan(plan, mapOf("a" to "甲", "b" to "乙"), renewed = true)
        }
        changed { choose(pick) }
        assertNull(pending().sequence)
        after = {}
        choose(choice(plan))
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
    }

    @Test fun routePinsRemainIndependentAndUnrelatedDefaultsDoNotInvalidateThem() = runBlocking {
        val first = choice(key)
        actual = first.selection
        reported = actual
        choose(first)
        val confirmed = pending()
        profiles.chooseDsh(AgentModelChoice(key, requireNotNull(first.revision), "b"))
        owner = "s2"
        changed { gate().verify(confirmed, sending = true) }
        val other = choice()
        actual = other.selection
        reported = actual
        choose(other)
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
        owner = "s1"
        assertEquals(confirmed, pending())
        actual = first.selection
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
    }

    @Test fun olderSequenceOrWrongEffortRequiresAnotherPositiveChoice() = runBlocking {
        val pick = choice(effort = "high")
        actual = pick.selection
        reported = actual
        choose(pick)
        seq--
        changed { gate().verify(pending(), sending = true) }
        seq += 2
        actual = actual.copy(reasoningEffort = "low")
        changed { gate().verify(pending(), sending = true) }
        reported = actual
        changed { choose(pick) }
        assertNull(pending().sequence)
    }

    @Test fun switchingAwayDuringAckOrReviewNeverConfirmsAnotherSession() = runBlocking {
        val first = choice()
        after = { if (it == "session/selectModel") owner = "s2" }
        changed { choose(first) }
        assertNull(profiles.waiting.receipt(owner))
        assertEquals(0, reads)
        owner = "s1"
        assertNull(pending().sequence)
        after = {}
        choose(first)
        after = { if (it == "session/projections") owner = "s2" }
        changed { gate().verify(pending(), sending = true) }
        assertEquals(seq, profiles.waiting.receipt("s1")?.sequence)
    }

    @Test fun offlineReselectionCanReplaceAPreviouslyFailedAttempt() = runBlocking {
        val pick = choice()
        reported = null
        changed { choose(pick) }
        assertNull(pending().sequence)
        profiles.waiting.remember(official, "b", requireNotNull(pick.revision))
        assertEquals("b", profiles.waiting.forSession(owner)?.model)
        assertNull(profiles.waiting.receipt(owner))
        actual = choice(model = "b").selection
        reported = actual
        choose(choice(model = "b"))
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.forSession(owner))
    }

    @Test fun switchingWhileReadingTheFinalAccountDoesNotConsumeASelection() = runBlocking {
        choose(choice())
        val pick = pending()
        reading = { if (it == "profiles") owner = "s2" }
        changed { gate().verify(pick, sending = true) }
        assertEquals(pick, profiles.waiting.receipt("s1"))
    }

    @Test fun aValidReplyForAnotherModelCannotConfirmAnEarlierAttempt() = runBlocking {
        val first = choice()
        val other = choice(model = "b")
        actual = other.selection
        reported = actual
        changed {
            gate().select(first) { verify -> host.selectAndConfirm(owner, other.selection, verify) }
        }
        assertNull(pending().sequence)
    }

    @Test fun unlinkedDeletedAndUnpinnedManagedChannelsAreNeverFallbacks() = runBlocking {
        val pick = choice(key)
        actual = pick.selection
        reported = actual
        choose(pick)
        profiles.linked(key, false)
        changed { gate().verify(pending(), sending = true) }
        profiles.remove(key)
        changed { gate().verify(pending(), sending = true) }
        changed { choose(pick.copy(id = null, revision = null)) }
        changed { choose(choice().copy(id = null, revision = null)) }
        assertEquals(1, selects)
    }

    @Test fun oldAttemptCannotConsumeAnExplicitReselectionOfTheSameModel() = runBlocking {
        choose(choice())
        val first = pending()
        choose(choice())
        changed { gate().verify(first, sending = true) }
        assertNotEquals(first.attempt, pending().attempt)
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
    }

    @Test fun cancellationDuringStorageReleaseRetainsTheExactSelection() = runBlocking {
        val choice = choice()
        profiles.waiting.remember(official, "a", requireNotNull(choice.revision))
        choose(choice)
        val first = pending()
        val attempt = launch(start = CoroutineStart.LAZY) { gate().verify(first, sending = true) }
        removing = { if (it.startsWith("dsh_selection_")) attempt.cancel() }
        attempt.start()
        attempt.join()
        assertTrue(attempt.isCancelled)
        assertEquals(first, pending())
        removing = {}
        actual = actual.copy(model = "b")
        changed { gate().verify(pending(), sending = true) }
        assertEquals(1, selects)
    }

    @Test fun explicitUnmanagedHostChoiceCanReplaceAStoredManagedSelection() = runBlocking {
        val original = choice()
        profiles.waiting.remember(official, "a", requireNotNull(original.revision))
        choose(original)
        actual = DshModelSelection("hosted-on-computer", "b")
        reported = actual
        choose(DshModelAck(owner, actual, null, null))
        assertNull(profiles.waiting.forSession(owner))
        gate().verify(pending(), sending = true)
        assertNull(profiles.waiting.receipt(owner))
    }

    @Test fun switchingOffDshAfterAValidResponseCannotConfirmIt() = runBlocking {
        val first = choice()
        after = { if (it == "session/selectModel") profiles.changeAccess(official, mapOf("visible" to emptyList<String>())) }
        changed { choose(first) }
        assertNull(pending().sequence)
        assertEquals(0, reads)
    }
}
