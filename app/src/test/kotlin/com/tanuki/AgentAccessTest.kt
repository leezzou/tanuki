package com.tanuki

import com.tanuki.runtime.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AgentAccessTest {
    private open class Pipe : AgentPipe {
        override val input = ByteArrayInputStream(byteArrayOf())
        override val output = ByteArrayOutputStream()
        override fun close() = Unit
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
}
