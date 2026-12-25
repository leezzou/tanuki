package com.tanuki.chat

import com.tanuki.runtime.AgentBusy
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 合成 SSH 只读管道，不访问用户主机、环境或账号。 */
class SshInventoryIssueTest {
    private fun CoroutineScope.setup() = AgentSetup(this, {}) { _, _ -> error("不得启动安装器") }
    private fun pipe(stream: InputStream) = object : AgentPipe {
        override val input = stream
        override val output = ByteArrayOutputStream()
        override fun close() { input.close() }
    }
    private fun pipe(text: String) = pipe(text.byteInputStream())
    private fun inventory(status: String) =
        AgentProgram.entries.joinToString("\n", "START\n", "\nDONE\n") { it.name + " " + status }

    private fun assertBatch(setup: AgentSetup, state: String, invalid: Boolean = false) {
        assertEquals(AgentProgram.entries.size, setup.frames().size)
        for (program in AgentProgram.entries) {
            val expected = mutableMapOf<String, Any>("program" to program.name, "state" to state)
            if (invalid) expected["invalidInventory"] = true
            assertEquals(expected, setup.frames().single { it["program"] == program.name })
        }
        assertFalse(setup.checking)
    }

    @Test fun invalidInventoryIsOneSanitizedBatchAndDoesNotSurviveRetry() = runBlocking {
        val setup = setup()
        for (response in listOf(
            "", "SYNTHETIC_INVALID_HEADER\n", "START\nCODEX MISSING\n", "START\nNO_NODE\nEXTRA\n",
            "START\n" + "A".repeat(80) + "\n", inventory("AVAILABLE") + "extra\n",
            inventory("AVAILABLE").replace("CLAUDE AVAILABLE", "CODEX AVAILABLE")
        )) {
            setup.refresh { pipe(response) }
            assertBatch(setup, "FAILED", invalid = true)
            setup.refresh { pipe(inventory("AVAILABLE")) }
            assertBatch(setup, "AVAILABLE")
        }
    }

    @Test fun validNodeOrIndividualFailuresNeverBecomeProtocolFailures() = runBlocking {
        val setup = setup()
        setup.refresh { pipe("START\nNO_NODE\n") }
        assertBatch(setup, "NO_NODE")
        setup.refresh { pipe(inventory("FAILED")) }
        assertBatch(setup, "FAILED")
        setup.refresh { pipe(inventory("MISSING").replace("CODEX MISSING", "CODEX NO_NODE")) }
        assertEquals(1, setup.frames().count { it["state"] == "NO_NODE" })
        assertTrue(setup.frames().none { "invalidInventory" in it })
    }

    @Test fun transportErrorBusyOrCancellationHasNoRemoteDiagnosis() = runBlocking {
        val setup = setup()
        setup.refresh { throw AgentBusy() }
        assertBatch(setup, "BUSY")
        setup.refresh { throw IllegalArgumentException("打开失败") }
        assertBatch(setup, "FAILED")
        for (error in listOf(IOException("中断"), IllegalStateException("连接关闭"))) {
            setup.refresh { pipe(object : InputStream() { override fun read(): Int = throw error }) }
            assertBatch(setup, "FAILED")
        }
        try {
            setup.refresh { pipe(object : InputStream() {
                override fun read(): Int = throw CancellationException("切换主机")
            }) }
            fail("不应截获用户取消")
        } catch (_: CancellationException) {
            assertBatch(setup, "FAILED")
        }
    }
}
