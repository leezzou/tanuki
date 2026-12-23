package com.tanuki

import com.tanuki.chat.isCodexAuthorization
import com.tanuki.chat.readCodexLogin
import com.tanuki.chat.authenticateCodex
import com.tanuki.runtime.AgentPipe
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import org.junit.Assert.*
import org.junit.Test

class CodexLoginTest {
    private val address = "https://auth.openai.com/oauth/authorize?response_type=code&client_id=app_EMoamEEZ73f0CkXaXp7hrann" +
        "&redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback&code_challenge=example&code_challenge_method=S256&state=fixture"

    @Test fun onlyPermitsLocalCodexAuthorization() {
        assertTrue(isCodexAuthorization(address))
        assertTrue(isCodexAuthorization(address.replace("localhost", "127.0.0.1")))
        for (url in listOf(address.replace("localhost", "example.org"), address.replace("1455","8000"),
            address.replace("openai.com", "openai.com.example"), address.replace("https:", "http:"),
            address.replace("S256","plain"), address + "&state=duplicate", address + "#part", address.replace("app_EM","app_XX"))) {
            assertFalse(isCodexAuthorization(url))
        }
    }

    @Test fun waitsForSuccessAndNeverReopens() = runBlocking {
        var opens = 0
        suspend fun runScript(lines: String) = runCatching {
            readCodexLogin(lines.byteInputStream()) { opens++ }
        }.isSuccess
        assertTrue(runScript("START\nINSTALLED\nSUCCESS\n"))
        assertFalse(runScript("START\nAVAILABLE\nOPEN $address\nSUCCESS\n"))
        assertFalse(runScript("START\nINSTALLED\nOPEN https://example.com/\nSUCCESS\n"))
        assertEquals(0, opens)
        assertTrue(runScript("START\nINSTALLED\nOPEN $address\nSUCCESS\n"))
        assertFalse(runScript("START\nINSTALLED\nOPEN $address\nOPEN $address\nSUCCESS\n"))
        assertFalse(runScript("START\nINSTALLED\nOPEN $address\nFAILED\n"))
        assertEquals(3, opens)
    }

    @Test fun cancellationWhileWaitingForBrowserClosesPipe() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val pipe = object : AgentPipe {
            override val output = ByteArrayOutputStream()
            override val input = object : InputStream() {
                override fun read(): Int {
                    reading.complete(Unit)
                    released.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return -1
                }
            }
            override fun close() { released.countDown() }
        }
        var stopped = false
        val job = launch {
            try { authenticateCodex({ pipe }) { fail() } }
            catch (_: CancellationException) { stopped = true }
        }
        withTimeout(3_000) { reading.await(); job.cancelAndJoin() }
        assertTrue(stopped)
        assertEquals(0L, released.count)
    }
}
