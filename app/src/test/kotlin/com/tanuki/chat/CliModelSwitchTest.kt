package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import org.json.JSONArray
import org.json.JSONObject
import com.tanuki.runtime.AgentProgram
import org.junit.Assert.*
import org.junit.Test

class CliModelSwitchTest {
    private val vault = object : SecretVault {
        var writes = 0
        private val entries = mutableMapOf<String, String>()
        fun names(prefix: String) = entries.keys.filter { it.startsWith(prefix) }
        override fun get(name: String) = entries[name]
        override fun put(name: String, value: String) { writes++; entries[name] = value }
        override fun remove(name: String) { entries.remove(name) }
    }
    private val profiles = AccountProfiles(vault)
    private val program = AgentProgram.CODEX
    private val account = "deepseek-" + "d".repeat(32)
    private val other = "deepseek-" + "e".repeat(32)
    private val catalog = mapOf("flash" to "F", "pro" to "P")

    private fun allow(id: String) {
        profiles.deepSeek(id, catalog)
        profiles.changeAccess(id, mapOf("visible" to listOf("CODEX", "CLAUDE")))
    }

    private fun pick(id: String = account, model: String = "pro") =
        CliSelection.launched(AgentModelChoice(id, profiles.get(id).getString("revision"), model))

    private fun ready() = AgentThread(program).apply {
        allow(account)
        profiles.assign(program, account, "flash")
        val binding = checkNotNull(profiles.binding(program))
        channel = binding
        activeModel = binding.model
        models.pinned = pick(model = "flash")
        route = "managed|${binding.revision}|flash"
        connection = "first"
        continuation = "previous"
        update(mapOf("type" to "ready"))
    }

    private fun AgentThread.reply(text: String = "合成回答") {
        update(mapOf("type" to "chunk", "text" to text))
        update(mapOf("type" to "done"))
    }

    @Test fun selectionBoundToSessionWithTurnAndScope() {
        val thread = AgentThread(AgentProgram.CODEX)
        thread.connection = "test"
        thread.update(mapOf("type" to "ready"))
        val before = thread.frame()["modelTicket"] as? String
        assertFalse("会话选模须有防止旧点击的票据",before.isNullOrBlank())
        thread.begin("合成提问")
        val running = thread.frame()["modelTicket"]
        assertNotEquals(before,running)
        thread.update(mapOf("type" to "done"))
        assertNotEquals(running,thread.frame()["modelTicket"])
    }

    @Test fun confirmationMayStraddleACompleteReplyOnTheSameConnection() {
        val thread = ready()
        thread.begin("提问")
        val turn = thread.models.ticket
        thread.reply()
        assertEquals(turn, thread.frame()["completedModelTicket"])
        assertNotEquals(turn, thread.models.ticket)
        assertThrows(IllegalStateException::class.java) { thread.models.checkSend(turn) }
        val next = thread.models.begin(turn, pick(), true)
        assertEquals("", thread.frame()["completedModelTicket"])
        assertTrue(thread.models.consume(next))
        assertThrows(IllegalStateException::class.java) { thread.models.begin(turn, pick(), true) }
    }

    @Test fun finishedTurnDoesNotPermitOpeningAnotherAccountOrReplayingAConfirmation() {
        val thread = ready()
        allow(other)
        thread.begin("提问")
        val turn = thread.models.ticket
        thread.reply()
        assertThrows(IllegalStateException::class.java) { thread.models.begin(turn, pick(other), false) }
        assertThrows(IllegalStateException::class.java) { thread.models.begin(turn, pick(other), true) }
        thread.models.leave()
        assertEquals("", thread.frame()["completedModelTicket"])
        assertThrows(IllegalStateException::class.java) { thread.models.begin(turn, pick(), true) }
    }

    @Test fun confirmationCannotCrossANewPromptDisconnectInterruptionOrToolTrace() {
        val changes = listOf<(AgentThread) -> Unit>(
            { it.reply(); it.begin("下一条") },
            { it.reply(); it.connection = "second" },
            { it.reply(); it.endConnection(keepText = true) },
            { it.reply(); it.channelIssue = "已撤权" },
            { it.update(mapOf("type" to "chunk", "text" to "未完成"))
              it.update(mapOf("type" to "done", "reason" to "cancelled")) },
            { it.update(mapOf("type" to "error", "message" to "拒绝")) },
            { it.update(mapOf("type" to "done")) },
            { it.update(mapOf("type" to "tool", "callId" to "tool")); it.reply() }
        )
        changes.forEach { change ->
            val thread = ready()
            thread.begin("提问")
            val ticket = thread.models.ticket
            change(thread)
            assertEquals("", thread.frame()["completedModelTicket"])
            assertThrows(IllegalStateException::class.java) { thread.models.begin(ticket, pick(), true) }
        }
    }

    @Test fun queuedChangeKeepsVisibleTextAndDraftWithoutSendingOrChangingDefaults() {
        val thread = ready()
        val models = thread.models
        thread.begin("原问题")
        thread.draft = "尚未发送"
        val old = models.ticket
        val choice = pick()
        val writes = vault.writes
        val request = models.begin(old, choice, true)
        assertTrue(thread.running)
        assertEquals("flash", thread.activeModel)
        assertEquals("pro", models.frame()?.get("model"))
        assertThrows(IllegalStateException::class.java) { models.begin(old, choice, true) }
        assertThrows(IllegalStateException::class.java) { models.consume(request) }
        thread.reply()
        assertThrows(IllegalStateException::class.java) { models.checkSend(models.ticket) }
        val target = checkNotNull(profiles.conversationRoute(program, choice).binding)
        assertEquals("pro", target.model)
        assertTrue(models.consume(request))
        thread.endConnection(keepText = true)
        models.pin(choice)
        assertEquals("", thread.continuation)
        assertEquals("pro", thread.activeModel)
        assertEquals("尚未发送", thread.draft)
        assertEquals(listOf("原问题", "合成回答"), thread.history.map { it["text"] })
        assertEquals(1, thread.attempt)
        assertFalse(models.blocked)
        assertEquals("flash", profiles.binding(program)?.model)
        assertEquals(writes, vault.writes)
        assertThrows(IllegalStateException::class.java) { models.checkSend(old) }
        assertThrows(IllegalStateException::class.java) { models.consume(request) }
    }

    @Test fun cancellationAndLeavingPreventLateActivationAndOldTickets() {
        val thread = ready()
        val models = thread.models
        val before = models.ticket
        val first = models.begin(before, pick(), true)
        val cancel = models.frame()!!["ticket"] as String
        models.cancel(cancel)
        assertFalse(models.blocked)
        assertThrows(IllegalStateException::class.java) { models.begin(before, pick(), true) }
        val next = models.begin(models.ticket, pick(), true)
        assertThrows(IllegalStateException::class.java) { models.cancel(cancel) }
        assertThrows(IllegalStateException::class.java) { models.consume(first) }
        models.leave()
        assertThrows(IllegalStateException::class.java) { models.consume(next) }
        assertThrows(IllegalStateException::class.java) { models.checkSend(models.ticket) }
        assertTrue((models.frame()!!["issue"] as String).isNotBlank())
        models.cancel(models.frame()!!["ticket"] as String)
        models.checkSend(models.ticket)
        assertEquals("flash", thread.activeModel)
    }

    @Test fun discontinuityOrIncompleteReplyNeverSwitchesSilently() {
        val failures = listOf<(AgentThread) -> Unit>(
            { it.update(mapOf("type" to "error")) },
            { it.update(mapOf("type" to "done", "reason" to "cancelled")) },
            { it.failSend("") },
            { it.endConnection() },
            { it.job = kotlinx.coroutines.Job(); it.finishConnection(it.job!!, null) }
        )
        for (failure in failures) {
            val thread = ready()
            thread.begin("问题")
            val models = thread.models
            val request = models.begin(models.ticket, pick(), true)
            failure(thread)
            assertTrue(models.blocked)
            assertNull(models.pending)
            assertThrows(IllegalStateException::class.java) { models.consume(request) }
            assertEquals("flash", thread.activeModel)
        }
    }

    @Test fun lostContextRequiresSeparateConfirmationAndNeverCarriesToolsOrLongReplies() {
        val changes = listOf<(AgentThread) -> Unit>(
            { it.update(mapOf("type" to "tool", "callId" to "t")); it.reply() },
            { it.reply("x".repeat(CliModelSwitch.MAX_TEXT)) },
            { it.reply(); it.history[0] = it.history[0] + ("textOnly" to false) },
            { it.reply(); it.models.loseContext() },
            { it.reply(); it.channelIssue = "已暂停" }
        )
        for (change in changes) {
            val thread = ready()
            thread.begin("问题")
            val models = thread.models
            val request = models.begin(models.ticket, pick(), true)
            change(thread)
            assertFalse(models.consume(request))
            assertTrue(models.blocked)
            assertEquals("previous", thread.continuation)
            assertEquals("flash", thread.activeModel)
            val fresh = models.begin(models.ticket, pick(), false)
            assertFalse(fresh.keep)
            assertTrue(models.consume(fresh))
        }
        val trimmed = ready()
        repeat(126) { trimmed.begin("问题"); trimmed.reply() }
        assertEquals("", trimmed.models.carryRevision)
    }

    @Test fun wrongChannelCredentialOrSameModelCannotInheritText() {
        val thread = ready()
        allow(other)
        val models = thread.models
        val stale = CliSelection.launched(AgentModelChoice(account,"different","pro"))
        for (wrong in listOf(pick(other), pick(model = "flash"), stale, CliSelection.personal())) {
            assertThrows(IllegalStateException::class.java) { models.begin(models.ticket, wrong, true) }
            assertFalse(models.blocked)
        }
        val request = models.begin(models.ticket, pick(other), false)
        assertEquals(other, profiles.conversationRoute(program, request.selection).binding?.id)
        assertTrue(models.consume(request))
        assertEquals(account, profiles.binding(program)?.id)
        assertEquals("previous", thread.continuation)
    }

    @Test fun authRefreshAccountRotationAndModelRestrictionsAreRecheckedWithoutWriting() {
        ready()
        val choice = pick()
        profiles.changeAccess(account, mapOf("modelAccess" to mapOf("CODEX" to listOf("flash"))))
        val after = vault.writes
        assertTrue(runCatching { profiles.conversationRoute(program, choice).binding }.isFailure)
        assertEquals("pro", profiles.conversationRoute(AgentProgram.CLAUDE, choice).binding?.model)
        assertEquals(after, vault.writes)
        profiles.changeAccess(account, mapOf("visible" to listOf("CLAUDE")))
        assertTrue(runCatching { profiles.conversationRoute(program, choice).binding }.isFailure)
        profiles.changeAccess(account, mapOf("enabled" to false))
        assertTrue(runCatching { profiles.conversationRoute(AgentProgram.CLAUDE, choice).binding }.isFailure)
        val seed = mapOf("name" to "合成渠道", "provider" to "openai", "agents" to emptyList<String>(),
            "models" to listOf("flash","pro"), "model" to "flash", "apiKey" to "synthetic-only")
        val channel = profiles.save(seed)
        val old = pick(channel)
        assertEquals("pro", profiles.conversationRoute(program, old).binding?.model)
        profiles.save(seed + mapOf("id" to channel, "apiKey" to "synthetic-rotated"))
        assertTrue(runCatching { profiles.conversationRoute(program, old).binding }.isFailure)
    }

    @Test fun providerOnlyLoginIsNotAnIdentityForHistoryTransfer() {
        val thread = ready()
        thread.channel = checkNotNull(thread.channel).copy(id = "account-deepseek-account")
        assertEquals("", thread.models.carryRevision)
        assertEquals("DeepSeek", profiles.conversationRoute(program, pick()).label)
    }

    @Test fun pinnedPersonalLoginNeverBorrowsAnotherWindowsDefault() {
        ready()
        val personal = CliSelection.personal()
        val writes = vault.writes
        assertNull(profiles.conversationRoute(program, personal).binding)
        val (revision, fields) = profiles.conversationCli(program, personal)
        assertEquals("default", revision)
        assertEquals(0, fields.length())
        assertThrows(IllegalStateException::class.java) { profiles.conversationCli(program, pick()) }
        assertEquals(writes, vault.writes)
        assertEquals(account, profiles.binding(program)?.id)
    }

    @Test fun savedRouteAndBranchStayOnTheConfirmedModelAfterGlobalDefaultChanges() {
        val thread = ready()
        thread.begin("问题")
        thread.reply()
        val branch = thread.forkReply(2)
        val pin = CliModelSwitch.encode(checkNotNull(thread.models.pinned))
        assertEquals(setOf("id", "revision", "model"), pin.keys().asSequence().toSet())
        val value = JSONObject().put("title","已保存").put("route",thread.route)
            .put("history", AgentArchive.transcript(thread.history, 2000, archive = true))
            .put("modelPin", pin).put("modelPending", true)
        val restored = AgentThread(program)
        AgentArchive.restoreHistory(restored, value)
        allow(other)
        profiles.assign(program, other, "pro")
        assertTrue(restored.models.blocked)
        assertNull(restored.models.pending)
        assertTrue(restored.models.frame()!!["issue"].toString().isNotBlank())
        for (session in listOf(restored, branch)) {
            val pinned = checkNotNull(session.models.pinned)
            val selected = checkNotNull(profiles.conversationRoute(program, pinned).binding)
            assertEquals(account, selected.id)
            assertEquals("flash", selected.model)
            session.channel = selected
            session.activeModel = selected.model
            session.update(mapOf("type" to "ready"))
            assertEquals("", session.models.carryRevision)
        }
        assertEquals(other, profiles.binding(program)?.id)
        val broken = AgentThread(program)
        AgentArchive.restoreHistory(broken, value.put("modelPin", JSONArray()))
        assertNull(broken.models.pinned)
        assertEquals("invalid", broken.route)
    }

    @Test fun pendingIntentIsNotSerializedAndCrashRecoveryNeverReplaysIt() {
        val thread = ready()
        allow(other)
        val archive = AgentArchive(vault::names, vault, "phone")
        thread.begin("第一轮")
        thread.draft = "私有草稿"
        val request = thread.models.begin(thread.models.ticket, pick(other), false)
        val cancelId = thread.models.frame()!!["ticket"].toString()
        val write = archive.snapshot(thread)
        thread.reply()
        assertTrue(thread.models.consume(request))
        write()
        val raw = checkNotNull(vault.get(vault.names("threads_").single()))
        assertFalse(other in raw)
        assertFalse(cancelId in raw)
        assertFalse("apiKey" in raw)
        val reopened = archive.load().single()
        assertEquals(thread.id, reopened.id)
        assertEquals("私有草稿", reopened.draft)
        assertEquals("flash", reopened.activeModel)
        assertEquals(account, reopened.models.pinned?.pick?.id)
        assertTrue(reopened.models.blocked)
        assertNull(reopened.models.pending)
        assertThrows(IllegalStateException::class.java) { reopened.models.cancel(cancelId) }
        assertTrue(AgentArchive(vault::names, vault, "other").load().isEmpty())
    }

    @Test fun checkpointImmediatelyAfterSwitchCarriesOnlyTheConfirmedChannelAndVisibleText() {
        val thread = ready()
        val archive = AgentArchive(vault::names, vault, "phone")
        thread.begin("原问题")
        thread.reply()
        val change = thread.models.begin(thread.models.ticket, pick(), true)
        assertTrue(thread.models.consume(change))
        thread.endConnection(keepText = true)
        thread.models.pin(change.selection)
        archive.snapshot(thread)()
        allow(other)
        profiles.assign(program, other)
        val restored = archive.load().single()
        assertEquals("", restored.continuation)
        assertEquals("pending", restored.route)
        assertFalse(restored.models.blocked)
        val pinned = checkNotNull(restored.models.pinned)
        val selected = checkNotNull(profiles.conversationRoute(program, pinned).binding)
        assertEquals("pro", selected.model)
        assertEquals(account, selected.id)
        assertEquals(other, profiles.binding(program)?.id)
        assertEquals(listOf("原问题", "合成回答"), restored.history.map { it["text"] })
    }

    @Test fun uncredentialedLegacyProfileDoesNotElectOfficialLogin() {
        val old = profiles.save(mapOf("name" to "旧配置", "model" to "pro", "provider" to "openai",
            "agents" to emptyList<String>()))
        assertTrue(runCatching { profiles.conversationRoute(program, pick(old)) }.isFailure)
        assertTrue(runCatching { profiles.conversationCli(program, pick(old)) }.isFailure)
        assertEquals("pro", profiles.conversationCli(AgentProgram.CUSTOM, pick(old)).second.getString("model"))
    }
}
