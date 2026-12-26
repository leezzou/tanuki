package com.tanuki

import com.tanuki.runtime.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentAccessTest {
    private open class Pipe : AgentPipe {
        override val input = ByteArrayInputStream(byteArrayOf())
        override val output = ByteArrayOutputStream()
        override fun close() = Unit
    }

    @Test fun aliasesOfTheSameVerifiedSshLoginShareOnlyTheMaintenanceGate() = runBlocking {
        val access = AgentAccess { id ->
            SshMaintenanceOwner(if (id == 4) "key-b" else "key-a", if (id == 3) "other" else "fixture")
        }
        suspend fun install(id: Int) = access.open(id, AgentProgram.CODEX, true) { Pipe() }
        suspend fun start(id: Int) = access.open(id, AgentProgram.CODEX, null) { Pipe() }
        install(1).use {
            assertTrue(runCatching { install(2) }.exceptionOrNull() is AgentBusy)
            assertTrue(runCatching { start(2) }.exceptionOrNull() is AgentBusy)
            install(3).close()
            install(4).close()
        }
        start(1).use {
            start(2).use {
                access.update(1, AgentProgram.CLAUDE) { Pipe() }.use {
                    assertTrue(runCatching { access.update(2, AgentProgram.CODEX) { Pipe() } }.exceptionOrNull() is AgentBusy)
                }
            }
        }
        install(2).close()
    }

    @Test fun installationWaitsForAnAlreadyClosedInventoryPipe() = runBlocking {
        val access = AgentAccess()
        val previous = object : Pipe(), TrackedLocalPipe {
            lateinit var exited: () -> Unit
            override fun onStopped(callback: () -> Unit) { exited = callback }
        }
        val inspection = access.open(null, AgentProgram.GEMINI, false) { previous }
        suspend fun install() = access.open(null, AgentProgram.GEMINI, true) { Pipe() }
        assertTrue(runCatching { install() }.exceptionOrNull() is AgentBusy)
        inspection.close()
        val next = async(start=CoroutineStart.UNDISPATCHED) { runCatching { install() } }
        assertFalse("进程退出前不能让安装器启动或误报繁忙", next.isCompleted)
        previous.exited()
        next.await().getOrThrow().close()
    }

    @Test fun cancelledFollowupNeverStartsTheNextCommand() = runBlocking {
        val access = AgentAccess()
        val previous = object : Pipe(), TrackedLocalPipe {
            lateinit var exited: () -> Unit
            override fun onStopped(callback: () -> Unit) { exited = callback }
        }
        access.open(null, AgentProgram.GOOSE, false) { previous }.close()
        var opened = false
        val next = async(start=CoroutineStart.UNDISPATCHED) {
            runCatching { access.open(null,AgentProgram.QWEN,true) { opened=true; Pipe() } }
        }
        next.cancelAndJoin()
        previous.exited()
        assertFalse(opened)
        access.open(null,AgentProgram.QWEN,true) { Pipe() }.close()
    }

    @Test fun oneSetupPerHostAndNoInstallingIntoLiveProgram() = runBlocking {
        val access = AgentAccess()
        suspend fun start(host: Int?, install: Boolean?, program: AgentProgram = AgentProgram.CODEX) =
            access.open(host, program, install) { Pipe() }
        val first = start(1, true)
        start(2, true).close()
        start(null, true).close()
        assertTrue(runCatching { start(1, false, AgentProgram.GEMINI) }.exceptionOrNull() is AgentBusy)
        assertTrue(runCatching { start(1, null) }.exceptionOrNull() is AgentBusy)
        start(1, null, AgentProgram.GEMINI).close()
        first.close()
        first.close()
        val live = start(1, null)
        start(1, false).close()
        assertTrue(runCatching { start(1, true) }.exceptionOrNull() is AgentBusy)
        live.close()
        start(1, true).close()
    }

    @Test fun versionSwitchSharesOnlyWithChatAndStillExcludesInstallAndLogin() = runBlocking {
        val gate = AgentAccess()
        suspend fun change() = gate.update(null, AgentProgram.QWEN) { Pipe() }
        val live = gate.open(null, AgentProgram.QWEN, null) { Pipe() }
        val staged = change()
        assertTrue(runCatching { change() }.exceptionOrNull() is AgentBusy)
        assertTrue(runCatching { gate.open(null, AgentProgram.CODEX, true) { Pipe() } }.exceptionOrNull() is AgentBusy)
        gate.open(4, AgentProgram.QWEN, true) { Pipe() }.close()
        staged.close()
        live.close()
        val login = gate.open(null, AgentProgram.QWEN, true) { Pipe() }
        assertTrue(runCatching { change() }.exceptionOrNull() is AgentBusy)
        login.close()
        assertTrue(runCatching { gate.update(null, AgentProgram.CUSTOM) { Pipe() } }.isFailure)
    }

    @Test fun leaseHeldUntilExitAndRestoredAfterFailure() = runBlocking {
        val access = AgentAccess()
        val child = object : Pipe(), TrackedLocalPipe {
            lateinit var done: () -> Unit
            override fun onStopped(callback: () -> Unit) { done = callback }
        }
        suspend fun install() = access.open(null, AgentProgram.CODEX, true) { Pipe() }
        access.open(null, AgentProgram.CODEX, null) { child }.close()
        assertTrue(runCatching { install() }.exceptionOrNull() is AgentBusy)
        child.done()
        assertTrue(runCatching { access.open(null, AgentProgram.GEMINI, true) { error("模拟启动失败") } }.isFailure)
        install().close()
    }

    @Test fun scriptChangesExcludeOnlyLocalCustomSessionsAndReleaseOnFailure() = runBlocking {
        val gate = AgentAccess()
        suspend fun local() = gate.open(null, AgentProgram.CUSTOM, null) { Pipe() }
        val previous = object : Pipe(), TrackedLocalPipe {
            lateinit var stopped: () -> Unit
            override fun onStopped(callback: () -> Unit) { stopped = callback }
        }
        val session = gate.open(null, AgentProgram.CUSTOM, null) { previous }
        assertTrue(runCatching { gate.changeCustom { } }.exceptionOrNull() is AgentBusy)
        session.close()
        assertTrue(runCatching { gate.changeCustom { } }.exceptionOrNull() is AgentBusy)
        previous.stopped()
        gate.changeCustom {
            assertTrue(runCatching { local() }.exceptionOrNull() is AgentBusy)
            assertTrue(runCatching { gate.changeCustom { } }.exceptionOrNull() is AgentBusy)
            gate.open(null, AgentProgram.CODEX, null) { Pipe() }.close()
            gate.open(3, AgentProgram.CUSTOM, null) { Pipe() }.close()
        }
        assertTrue(runCatching { gate.changeCustom { error("导入失败") } }.isFailure)
        local().close()
    }
}
