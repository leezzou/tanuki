package com.tanuki.chat

import java.net.Socket
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** 仅模拟本机浏览器回调。不连接授权服务器。 */
class PlanLoopbackTest {
    private fun request(
        port: Int,
        path: String,
        host: String = "127.0.0.1:$port",
        method: String = "GET",
        extra: String = "",
    ) =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3500
            socket
                .getOutputStream()
                .write("$method $path HTTP/1.1\r\nHost: $host\r\n$extra\r\n".toByteArray())
            socket.getInputStream().bufferedReader().readText()
        }

    private fun target(attempt: PlanAuthorization): String {
        val state = URI(attempt.url).rawQuery.split('&').single { it.startsWith("state=") }
        return "$PLAN_PATH?$state&client_id=oaiapp_test&code=synthetic-response"
    }

    @Test
    fun invalidPagesAreIgnoredUntilTheExpectedBrowserReturns() = runBlocking {
        PlanLoopback().use { flow ->
            val attempt = PlanAuthorization("urn:uuid:${UUID.randomUUID()}", flow.port)
            val callback = async(Dispatchers.IO) { flow.await(attempt) }
            val path = target(attempt)
            val discarded =
                listOf(
                    request(flow.port, "/favicon.ico"),
                    request(flow.port, path, "localhost:${flow.port}"),
                    request(flow.port, path, method = "POST"),
                    request(flow.port, path, extra = "Host: 127.0.0.1:${flow.port}\r\n"),
                    request(flow.port, path, extra = "Content-Length: 10\r\n"),
                    request(flow.port, path.replace("state=", "state=other")),
                )
            assertTrue(
                discarded.all { it.startsWith("HTTP/1.1 400") && "synthetic-response" !in it }
            )
            assertFalse(callback.isCompleted)
            val page = request(flow.port, path)
            assertTrue(page.startsWith("HTTP/1.1 200"))
            assertTrue("Cache-Control: no-store" in page && "Referrer-Policy: no-referrer" in page)
            assertFalse("synthetic-response" in page || "oaiapp_test" in page)
            val result = withTimeout(5000) { callback.await() }
            assertEquals("oaiapp_test", result.clientId)
            assertEquals("synthetic-response", result.code)
            assertFalse(result.denied)
        }
    }

    @Test
    fun browserDenialEndsThisAttemptWithoutReflectingTheError() = runBlocking {
        PlanLoopback().use { flow ->
            val attempt = PlanAuthorization("urn:uuid:${UUID.randomUUID()}", flow.port)
            val callback = async(Dispatchers.IO) { flow.await(attempt) }
            val path = target(attempt).substringBefore("&client_id") + "&error=access_denied"
            val page = request(flow.port, path)
            assertTrue(page.startsWith("HTTP/1.1 200") && "access_denied" !in page)
            val result = withTimeout(5000) { callback.await() }
            assertTrue(result.denied)
            assertEquals("", result.code)
        }
    }
}
