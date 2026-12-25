package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InventoryContinuityTest {
    private val agy = AgentProgram.ANTIGRAVITY
    private val installed = "INSTALLED 1.6.4 1.6.4 LOCAL"
    private fun CoroutineScope.setup() = AgentSetup(this, {}) { _, _ -> error("不得启动安装器") }
    private fun inventory(state: String = installed) = object : AgentPipe {
        override val input = AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") {
            it.name + " " + if (it == agy) state else "MISSING"
        }.byteInputStream()
        override val output = ByteArrayOutputStream()
        override fun close() { input.close() }
    }

    @Test fun busyCannotAuthorizeOrInvalidateAnAlreadyVerifiedTurn() = runBlocking {
        val setup = setup()
        setup.refresh { throw AgentBusy() }
        assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(agy, true) { "" })
        assertFalse(setup.verifiedAgy(true))
        setup.refresh { inventory() }
        assertTrue(setup.verifiedAgy(true))
        for (failure in listOf(AgentBusy(), IllegalStateException("合成启动失败"), AgentBusy())) {
            setup.refresh { throw failure }
            assertFalse(setup.verifiedAgy(true))
            assertTrue(setup.awaitingAgyVerification)
            assertEquals("", setup.activeChannelIssue(agy, true) { "" })
            assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(agy, false) { "" })
            assertTrue(setup.frames().all { it["state"] == if (failure is AgentBusy) "BUSY" else "FAILED" })
        }
        setup.refresh { inventory() }
        assertTrue(setup.verifiedAgy(true))
        assertFalse(setup.awaitingAgyVerification)
        assertFalse(setup.verifiedAgy(false))
    }

    @Test fun uncertainInventoryNeverMasksRevokedChannelsOrModels() = runBlocking {
        val setup = setup()
        setup.refresh { inventory() }
        setup.refresh { throw AgentBusy() }
        val link = ChannelBinding("channel", "revision", "model", agy, account = false)
        fun row() = JSONObject().put("revision", link.revision).put("noAuth", true)
            .put("models", JSONArray().put(link.model)).put("visible", JSONArray().put(agy.name))
            .put("antigravity", true)
        fun issue(value: JSONObject) = setup.activeChannelIssue(agy, true) { link.issue(value) }
        assertEquals("", issue(row()))
        assertEquals("渠道已暂停", issue(row().put("enabled", false)))
        assertEquals("渠道未开放", issue(row().put("visible", JSONArray())))
        assertEquals("模型不可用", issue(row().put("models", JSONArray().put("other"))))
        assertEquals("渠道已变更", issue(row().put("revision", "changed")))
        assertEquals("渠道已暂停", setup.activeChannelIssue(AgentProgram.CODEX, true) { "渠道已暂停" })
    }

    @Test fun downgradeMissingOrMalformedResultRevokeEvenWhenFollowedByBusy() = runBlocking {
        val setup = setup()
        for (bad in listOf("INSTALLED 1.6.3 1.6.4 LOCAL", "MISSING", "FAILED", "AVAILABLE", "INSTALLED", "X")) {
            setup.refresh { inventory() }
            setup.refresh { inventory(bad) }
            setup.refresh { throw AgentBusy() }
            assertFalse(setup.verifiedAgy(true))
            assertFalse(setup.awaitingAgyVerification)
            assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(agy, true) { "" })
        }
    }

    @Test fun singleCheckMayPreserveATurnButNeedsVersionedInventoryForNewAccess() = runBlocking {
        var result = "BUSY"
        var rechecks = 0
        lateinit var setup: AgentSetup
        setup = AgentSetup(this, {}, recheckAgy = {
            assertFalse(setup.verifiedAgy(true))
            rechecks++
            setup.refresh { inventory() }
        }) { program, install ->
            check(program == agy && !install)
            if (result == "BUSY") throw AgentBusy()
            object : AgentPipe {
                override val input = "START\n$result\n".byteInputStream()
                override val output = ByteArrayOutputStream()
                override fun close() { input.close() }
            }
        }
        setup.refresh { inventory() }
        suspend fun checkOnce() {
            setup.begin(agy, install = false)
            assertFalse(setup.verifiedAgy(true))
            assertEquals("", setup.activeChannelIssue(agy, true) { "" })
            withTimeout(5_000L) { while (setup.active != null || setup.checking) delay(1) }
        }
        checkOnce()
        assertTrue(setup.awaitingAgyVerification)
        assertEquals(0, rechecks)
        result = "INSTALLED"
        checkOnce()
        assertTrue(setup.verifiedAgy(true))
        assertEquals(1, rechecks)
        result = "MISSING"
        checkOnce()
        assertFalse(setup.verifiedAgy(true))
        assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(agy, true) { "" })
    }

    @Test fun oldInventoryCannotUndoALaterBridgeRejection() = runBlocking {
        val setup = setup()
        setup.refresh { inventory() }
        val began = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val check = launch {
            setup.refresh {
                began.complete(Unit)
                finish.await()
                inventory()
            }
        }
        began.await()
        setup.invalidateAntigravity()
        finish.complete(Unit)
        check.join()
        assertEquals(CliSession.AGY_VERSION, setup.activeChannelIssue(agy, true) { "" })
        assertFalse(setup.verifiedAgy(true))
        assertEquals("FAILED", setup.frames().single { it["program"] == agy.name }["state"])
        setup.refresh { inventory() }
        assertTrue(setup.verifiedAgy(true))
    }
}
