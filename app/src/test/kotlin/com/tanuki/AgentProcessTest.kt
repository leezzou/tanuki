package com.tanuki

import com.tanuki.runtime.AgentProcess
import com.tanuki.runtime.AgentProgram
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class AgentProcessTest {
    @Test fun acceptsOnlyAnExactPresetAndSnapshotsArguments() {
        for (entry in AgentProgram.entries) assertEquals(entry.argv, AgentProcess.checked(entry.argv))
        val mutable = mutableListOf("gemini", "--acp")
        val safe = AgentProcess.checked(mutable)
        mutable[0] = "sh"
        assertEquals(listOf("gemini", "--acp"), safe)
        for (input in listOf(emptyList(), listOf("gemini"), listOf("sh", "-c", "echo x"),
            listOf("opencode", "acp", "--extra"), listOf("/tmp/claude-agent-acp"), listOf("codex-acp\n"))) {
            assertThrows(IllegalArgumentException::class.java) { AgentProcess.checked(input) }
        }
    }

    @Test fun onlyFirstSupervisorLineCanRegisterAndRemainingStderrIsDrained() {
        val first = "TANUKI_IDENTITY pid=20 ppid=10 uid=10000 euid=10000 gid=10000 pgid=20"
        val lines = mutableListOf<String>()
        val stream = ByteArrayInputStream((first + "\n" + "x".repeat(256000) + "\n" + first + "\n").toByteArray())
        AgentProcess.drain(stream, lines::add)
        assertEquals(listOf(first), lines)
        assertEquals(0, stream.available())
    }

    @Test fun invalidFirstLineCannotBeReplacedByChild() {
        for (text in listOf("first\nTANUKI_IDENTITY pid=99\n", "", "x".repeat(50000), "TANUKI_IDENTITY " + "9".repeat(5000) + "\n", "TANUKI_IDENTITY pid=99")) {
            val stream = ByteArrayInputStream(text.toByteArray())
            AgentProcess.drain(stream) { fail("拒绝不完整或超长的身份行") }
            assertEquals(0, stream.available())
        }
    }
}
