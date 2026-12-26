// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.host.net.HostWireFixture.DEVICE
import com.tanuki.host.net.HostWireFixture.credential
import com.tanuki.host.net.HostWireFixture.failure
import com.tanuki.host.net.HostWireFixture.invite
import com.tanuki.host.net.HostWireFixture.link
import com.tanuki.host.net.HostWireFixture.paired
import com.tanuki.host.net.HostWireFixture.reply
import com.tanuki.host.net.HostWireFixture.secret
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 仅生成临时测试身份，绑定数值回环地址，不导入系统信任库，不调用外部服务。 */
class TlsHostWireTest {
    @Test fun slowVersionDiscoveryGetsThePollingBudgetOnlyForTheInventory() {
        assertEquals(35_000, HostCall("host.agents").readTimeoutMs())
        assertEquals(35_000, HostCall("sessions.list").readTimeoutMs())
        assertEquals(35_000, HostCall("session.events").readTimeoutMs())
        for (method in listOf("task.send", "approval.respond", "task.cancel", "host.info", "host.revoke")) {
            assertEquals(15_000, HostCall(method).readTimeoutMs())
        }
    }

    companion object {
        @ClassRule @JvmField val privateDir = TemporaryFolder()
        private lateinit var tls: SSLContext
        private lateinit var fingerprint: String

        @BeforeClass @JvmStatic fun prepare() {
            val (context, pin) = certificate(false)
            tls = context
            fingerprint = pin
        }

        private fun certificate(expired: Boolean): Pair<SSLContext, String> {
            val dir = privateDir.root
            val storeFile = File(dir, if (expired) "expired.p12" else "synthetic.p12")
            val password = UUID.randomUUID().toString()
            val bin = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
            val program = File(System.getProperty("java.home"), "bin/$bin")
            val process = ProcessBuilder(
                program.absolutePath, "-J-Duser.home=$dir", "-J-Djava.io.tmpdir=$dir",
                "-J-XX:ActiveProcessorCount=1", "-J-XX:+UseSerialGC", "-J-XX:-UsePerfData",
                "-genkeypair", "-alias", "synthetic", "-keyalg", "RSA", "-keysize", "2048",
                "-startdate", if (expired) "-7d" else "-1H", "-validity", "1",
                "-dname", "CN=Douya Test", "-storetype", "PKCS12",
                "-keystore", storeFile.absolutePath, "-storepass:env", "TEST_PASSWORD",
                "-keypass:env", "TEST_PASSWORD", "-noprompt",
            ).directory(dir).apply {
                environment().clear()
                environment()["TEST_PASSWORD"] = password
            }.start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            val keys = KeyStore.getInstance("PKCS12")
            storeFile.inputStream().use { keys.load(it, password.toCharArray()) }
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            km.init(keys, password.toCharArray())
            val pin = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("synthetic").encoded))
            return SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, null) } to pin
        }
    }

    private val wire = TlsHostWire()

    private fun loop(
        count: Int = 1,
        handler: (Int, SSLSocket) -> Unit,
        context: SSLContext = tls,
        ipv6: Boolean = false,
        timeoutMs: Long = 15_000L,
        client: suspend (Int) -> Unit,
    ) {
        val executor = Executors.newSingleThreadExecutor()
        val loopback = InetAddress.getByAddress(
            if (ipv6) ByteArray(16).apply { this[15] = 1 } else byteArrayOf(127, 0, 0, 1)
        )
        val server = context.serverSocketFactory.createServerSocket(0, 4, loopback) as SSLServerSocket
        server.soTimeout = 8000
        try {
            val work = executor.submit {
                repeat(count) { index ->
                    (server.accept() as SSLSocket).use {
                        it.soTimeout = 5000
                        handler(index, it)
                    }
                }
            }
            runBlocking { withTimeout(timeoutMs) { client(server.localPort) } }
            work.get(8, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    private class Received(val headers: Map<String, String>, val call: HostCall)

    private fun receive(socket: SSLSocket): Received {
        val input = DataInputStream(socket.inputStream)
        fun line(): String = buildString {
            while (true) {
                check(length <= 8192)
                val value = input.readUnsignedByte()
                if (value == 13) {
                    check(input.readUnsignedByte() == 10)
                    break
                }
                append(value.toChar())
            }
        }
        assertEquals("POST /v1 HTTP/1.1", line())
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            val key = header.substringBefore(':').lowercase()
            check(headers.put(key, header.substringAfter(':').trim()) == null)
        }
        val host = if (socket.localAddress.address.size == 16) "[::1]" else "127.0.0.1"
        assertEquals("$host:${socket.localPort}", headers["host"])
        assertEquals("close", headers["connection"])
        assertTrue(headers["cookie"] == null && headers["transfer-encoding"] == null)
        val bytes = ByteArray(headers.getValue("content-length").toInt())
        input.readFully(bytes)
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        return Received(headers, HostCall(
            json.getString("method"), json.getJSONObject("params"), json.getString("agentId"),
            json.getString("sessionId"), json.getString("taskId"), json.getLong("seq"), json.getString("id"),
        ))
    }

    private fun send(socket: SSLSocket, frame: JSONObject, status: Int = 200) {
        val body = frame.toString().toByteArray()
        val head = "HTTP/1.1 $status Reply\r\nContent-Length: ${body.size}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\nSet-Cookie: unused=ignored\r\n\r\n"
        socket.outputStream.apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
    }

    @Test fun solveOnlyTheScannedInvitationAndNeverInheritResponseCookies() {
        loop(2, { index, peer ->
            val (headers, call) = receive(peer).let { it.headers to it.call }
            if (index == 0) {
                assertTrue(headers["authorization"] == null)
                assertEquals("host.pair", call.method)
                assertTrue(call.params.getString("invite") == invite)
                assertEquals("我的手机", call.params.getString("name"))
                send(peer, reply(call, paired()))
            } else {
                assertTrue(headers["authorization"] == "Bearer $DEVICE.$secret")
                assertEquals("host.info", call.method)
                val info = paired().apply {
                    remove("deviceId")
                    remove("secret")
                }
                send(peer, reply(call, info))
            }
        }) { port ->
            val invitation = HostInvitation.parse(link(port = port, fingerprint = fingerprint))
            failure("invalid_request") { wire.pair(invitation, "bad\nname") }
            val joined = wire.pair(invitation, "我的手机")
            assertEquals(DEVICE, joined.deviceId)
            assertEquals(port, joined.port)
            failure("stale") { wire.pair(invitation, "我的手机") }
            val info = wire.request(joined, HostCall("host.info"))
            assertEquals(joined.revision, info.getString("revision"))
        }
    }

    @Test fun anUnknownCertificateCannotReceivePairingOrDeviceAuthorization() {
        val bytes = AtomicInteger()
        loop(2, { _, peer ->
            try {
                peer.startHandshake()
                if (peer.inputStream.read() >= 0) bytes.incrementAndGet()
            } catch (_: IOException) {
                // 指纹不符时在握手阶段断开。
            }
        }) { port ->
            val invitation = HostInvitation.parse(link(port = port))
            failure("identity") { wire.pair(invitation, "我的手机") }
            failure("stale") { wire.pair(invitation, "我的手机") }
            failure("identity") { wire.request(credential(port = port), HostCall("host.info")) }
        }
        assertEquals(0, bytes.get())
    }

    @Test fun cancellationClosesThePollingStreamAndDoesNotSendTaskCancel() {
        val accepted = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        loop(handler = { _, peer ->
            val call = receive(peer).call
            assertEquals("sessions.list", call.method)
            assertEquals(20000, call.params.getInt("waitMs"))
            accepted.complete(Unit)
            val eof = try { peer.inputStream.read() == -1 } catch (_: IOException) { true }
            if (eof) disconnected.complete(Unit)
        }) { port ->
            kotlinx.coroutines.coroutineScope {
                val device = credential(port = port, fingerprint = fingerprint)
                val wait = launch {
                    wire.request(device, HostCall("sessions.list",
                        JSONObject().put("cursor", "a".repeat(64)).put("waitMs", 20000)))
                }
                accepted.await()
                withTimeout(2000) {
                    wait.cancelAndJoin()
                    disconnected.await()
                }
                assertTrue(wait.isCancelled)
            }
        }
    }

    @Test fun onlyMatchedServerErrorsAreExposed() {
        loop(2, { index, peer ->
            val frame = reply(receive(peer).call).apply {
                remove("result")
                put("error", JSONObject().put("code", if (index == 0) "forbidden" else "sensitive-fixture"))
            }
            send(peer, frame, 403)
        }) { port ->
            val host = credential(port = port, fingerprint = fingerprint)
            failure("forbidden") { wire.request(host, HostCall("host.agents")) }
            failure("protocol") { wire.request(host, HostCall("host.agents")) }
        }
    }

    @Test fun rejectRedirectsAmbiguousFramesAndOversizeOrInvalidBodies() {
        val headers = "Content-Type: application/json\r\n"
        val frames = listOf(
            "HTTP/1.1 302 Found\r\nLocation: /ignored\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\n${headers}Content-Length: 2097153\r\n\r\n",
            "HTTP/1.1 200 OK\r\n${headers}Content-Length: 2\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\n${headers}Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            "HTTP/1.1 200 OK\r\n${headers}Content-Encoding: gzip\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 2\r\n\r\n{}",
            "HTTP/1.1 200 OK\r\n${headers}Content-Length: 17\r\n\r\nsensitive-fixture",
        )
        loop(frames.size, { index, peer ->
            receive(peer)
            peer.outputStream.write(frames[index].toByteArray())
            peer.outputStream.flush()
        }) { port ->
            val device = credential(port = port, fingerprint = fingerprint)
            repeat(frames.size) { failure("protocol") { wire.request(device, HostCall("host.info")) } }
        }
    }

    @Test fun ipv6IsPinnedAndOnlyTheHttpAuthorityGetsBrackets() {
        loop(handler = { _, peer ->
            send(peer, reply(receive(peer).call, paired()))
        }, ipv6 = true) { port ->
            val scanned = HostInvitation.parse(link("[::1]", port, fingerprint))
            val joined = wire.pair(scanned, "IPv6 手机")
            assertEquals("::1", joined.address)
            assertEquals(port, joined.port)
        }
    }

    @Test fun bothLongPollMethodsAllowTheFullServerWait() {
        // 手工复测可让两次请求真正等满 20 秒。常规回归保留同一套请求和回包，不拖慢整组构建。
        val delay = if (java.lang.Boolean.getBoolean("douya.test.hostLongPoll")) 20_200L else 20L
        val cursor = "a".repeat(64)
        loop(2, { index, peer ->
            val call = receive(peer).call
            assertEquals(20000, call.params.getInt("waitMs"))
            val result = if (index == 0) {
                assertEquals("sessions.list", call.method)
                JSONObject().put("cursor", cursor).put("sessions", JSONArray())
            } else {
                assertEquals("session.events", call.method)
                JSONObject().put("events", JSONArray()).put("latest", 5).put("more", false)
            }
            Thread.sleep(delay)
            send(peer, reply(call, result))
        }, timeoutMs = 15_000 + 2 * delay) { port ->
            val device = credential(port = port, fingerprint = fingerprint)
            val index = wire.request(device, HostCall("sessions.list",
                JSONObject().put("cursor", cursor).put("waitMs", 20000)))
            assertEquals(cursor, index.getString("cursor"))
            val page = wire.request(device, HostCall("session.events",
                JSONObject().put("waitMs", 20000), "CODEX", HostWireFixture.SESSION, seq = 5))
            assertEquals(5L, page.getLong("latest"))
        }
    }

    @Test fun aDisconnectedHandshakeIsReportedAsOffline() {
        loop(handler = { _, socket -> socket.close() }) { port ->
            val device = credential(port = port, fingerprint = fingerprint)
            failure("offline") { wire.request(device, HostCall("host.info")) }
        }
    }

    @Test fun twoPairAttemptsUsingOneInvitationOnlyReachTheServerOnce() {
        val sent = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        loop(handler = { _, peer ->
            val request = receive(peer)
            sent.complete(Unit)
            check(release.await(3, TimeUnit.SECONDS))
            send(peer, reply(request.call, paired()))
        }) { port ->
            kotlinx.coroutines.coroutineScope {
                val scanned = HostInvitation.parse(link(port = port, fingerprint = fingerprint))
                val first = launch { wire.pair(scanned, "第一部手机") }
                try {
                    sent.await()
                    failure("stale") { wire.pair(scanned, "重复触发") }
                } finally {
                    release.countDown()
                }
                first.join()
                assertTrue(!first.isCancelled)
            }
        }
    }

    @Test fun oneMessageOneTransportAttemptAndItsOriginalReceipt() {
        val text = JSONObject().put("text", "消息").put("expectedSeq", 7L)
        val call = HostCall("task.send", text, "CODEX", HostWireFixture.SESSION, "turn-1")
        loop(2, { index, peer ->
            val request = receive(peer).call
            check(request.method == "task.send" && request.id == call.id)
            check(request.params.getLong("expectedSeq") == 7L)
            if (index == 1) {
                // 请求已上网后，调用方修改自己的 JSON 也不能改变回执校验所用的序号。
                text.put("expectedSeq", 100L)
                send(peer, reply(request, HostWireFixture.summary(8L, "turn-1")).put("seq", 8))
            }
        }) { port ->
            val device = credential(port = port, fingerprint = fingerprint)
            failure("offline") { wire.request(device, call) }
            val verified = wire.request(device, call)
            assertEquals(8L, verified.getLong("seq"))
        }
    }

    @Test fun matchingFingerprintDoesNotAllowAnExpiredCertificate() {
        val (expired, pin) = certificate(true)
        loop(context = expired, handler = { _, peer ->
            val sent = try {
                peer.startHandshake()
                peer.inputStream.read() >= 0
            } catch (_: IOException) {
                false
            }
            assertTrue(!sent)
        }) { port ->
            failure("identity") { wire.request(credential(port = port, fingerprint = pin), HostCall("host.info")) }
        }
    }
}
