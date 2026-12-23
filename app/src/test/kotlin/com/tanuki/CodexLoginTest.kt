package com.tanuki

import com.tanuki.chat.readCodexLogin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CodexLoginTest {
    @Test fun onlyAcceptsOfficialDeviceFlowOnce() = runBlocking {
        val header = "START\nINSTALLED\n"
        val challenge = "DEVICE https://auth.openai.com/codex/device TEST-AB123"
        var received = ""
        readCodexLogin((header + challenge + "\nSUCCESS\n").byteInputStream()) { received = it }
        assertEquals("TEST-AB123", received)
        for (bad in listOf(challenge.replace(".com", ".com.example.org"), challenge + " ", challenge.replace("TEST-", ""),
            "OPEN https://auth.openai.com/oauth/authorize", challenge.replace("device", "device?auth=test"),
            challenge.replace("TEST-", "test-"), "X".repeat(300))) {
            var opened = false
            assertTrue(runCatching { readCodexLogin((header + bad + "\nSUCCESS\n").byteInputStream()) { opened = true } }.isFailure)
            assertFalse(opened)
        }
        assertTrue(runCatching { readCodexLogin((header + challenge + "\nFAILED\n").byteInputStream()) {} }.isFailure)
    }
}
