package com.tanuki.relay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PairingTest {
    private var now = 1_800_000_000_000L
    private val origin = "https://relay.example"
    private val ticket = PairCrypto.encode(ByteArray(32) { it.toByte() })
    private val qr = "$origin/pair#v1.$ticket"
    private val host = JSONObject().put("deviceId", UUID.randomUUID().toString())
        .put("name", "合成主机").put("role", "host").put("platform", "linux")
        .put("identityKey", PairCrypto.encode(PairCrypto.generate().publicKey))
    private val session = JSONObject().put("v", 1).put("host", host)
        .put("sessionId", UUID.randomUUID().toString()).put("expiresAt", now + 180_000)
        .put("serverPublicKey", PairCrypto.encode(PairCrypto.generate().publicKey)).put("scanSecret", ticket)

    // 官方公开的固定互操作向量，仅限测试。不得用于设备身份。
    @Test fun matchesPublicMobileStatusVector() {
        val id = "019a0000-0000-7000-8000-000000000001"
        val key = PairCrypto.proofKey(
            PairCrypto.decode("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"),
            PairCrypto.decode("WGmv9FBUlzLLqu1eXfmzCm2jHLDldCutWtShp2jxpns"), id
        )
        assertEquals("ODTTY63GYngXCFPEeyAxH0CBCHSisdMUYwzkVSlv_HI", PairCrypto.encode(key))
        val path = "/api/v1/device-pairing/sessions/$id/mobile/status"
        assertEquals("3izg2tEapIkukkVFqJc7cPhHHtGLUEgHzs8f_O0r-Ag", PairCrypto.proof(key, path, "{}"))
        assertNotEquals(PairCrypto.proof(key, path, "{}"), PairCrypto.proof(key, path, "{ }"))
    }

    @Test fun scansStrictlyAndNeverEchoesSecrets() {
        assertEquals(origin, PairCode.read(qr, now).origin)
        assertFalse(PairCode.read(qr, now).toString().contains(ticket))
        for (value in listOf(qr + "=", qr + " ", qr.replace("https:", "http:"),
            qr.replace("relay", "evil@relay"), qr.replace("/pair", "/pair?x"),
            qr.replace("/pair", "/other/../pair"), qr.replace("/pair", "/pair/"),
            qr.replace("v1.", "v2."), qr.dropLast(1) + "x", "x".repeat(2050))) {
            val failure = runCatching { PairCode.read(value, now) }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(failure.toString().contains(ticket))
        }
        val legacy = JSONObject(session.toString()).put("type", "dsh.remote.pairing").put("serverUrl", origin)
        assertEquals(64, PairCode.read(legacy.toString(), now).legacy!!.host.fingerprint.length)
        assertThrows(Exception::class.java) { PairCode.read(legacy.toString(), now + 181_000) }
        assertThrows(Exception::class.java) { PairCode.read("""{"v":1,${legacy.toString().drop(1)}""", now) }
        legacy.getJSONObject("host").put("identityKey", PairCrypto.encode(ByteArray(32)))
        assertThrows(Exception::class.java) { PairCode.read(legacy.toString(), now) }
    }

    private class Memory : PairDisk {
        private var value: String? = null
        var broken = false
        override fun read() = value
        override fun write(text: String) { check(!broken); value = text }
    }

    private inner class MockServer : PairServer {
        val calls = mutableListOf<String>()
        val claims = mutableListOf<Pair<String, String?>>()
        var account = "synthetic"
        var capable = true
        var changed = false
        var failClaim = false
        var rotate: suspend () -> JSONObject = { tokens("renewed") }

        fun tokens(version: String) = JSONObject()
            .put("accessToken", "synthetic-access-$version")
            .put("refreshToken", "synthetic-refresh-$version")
            .put("accessTokenExpiresAt", now + 90_000)
            .put("refreshTokenExpiresAt", now + 900_000)

        override suspend fun call(origin: String, path: String, body: String?, proof: String?): JSONObject {
            calls += path
            assertFalse(path.contains(ticket))
            return when {
                path.endsWith("/providers") -> JSONObject().put("items", org.json.JSONArray())
                    .put("capabilities", JSONObject().put("devicePairingQr", "fragment-ticket-v1")
                        .put("devicePairing", if (capable) "dsh-pairing-v1" else "unknown"))
                path.endsWith("/resolve") -> {
                    assertEquals(ticket, JSONObject(body!!).getString("ticket"))
                    assertNull(proof)
                    JSONObject(session.toString())
                }
                path.endsWith("/claim") -> {
                    assertNotNull(proof)
                    claims += body!! to proof
                    if (failClaim) throw PairProblem("请求超时", retry = true)
                    JSONObject().put("state", "claimed").put("verificationCode", "00123456")
                        .put("expiresAt", session.getLong("expiresAt"))
                }
                path.endsWith("/mobile/status") -> {
                    assertEquals("{}", body)
                    assertNotNull(proof)
                    val mobile = JSONObject(claims.last().first).getJSONObject("device")
                    val peer = JSONObject(host.toString())
                    if (changed) peer.put("identityKey", PairCrypto.encode(PairCrypto.generate().publicKey))
                    JSONObject().put("v", 1).put("sessionId", session.getString("sessionId"))
                        .put("host", peer).put("mobile", mobile).put("state", "completed")
                        .put("recoverUntil", session.getLong("expiresAt") + 300_000)
                        .put("expiresAt", session.getLong("expiresAt"))
                        .put("credentials", JSONObject().put("device", mobile).put("account", account)
                            .put("accountKind", "standard").put("inboundOnly", false)
                            .put("pairingRestricted", true).put("tokens", tokens("initial")))
                }
                path.endsWith("/mobile/cancel") -> {
                    assertNotNull(proof)
                    assertEquals("{}", body)
                    JSONObject().put("state", "cancelled")
                }
                path.endsWith("/auth/refresh") -> rotate()
                else -> error("未预期的请求")
            }
        }
    }

    private val server = MockServer()
    private val disk = Memory()
    private val hosts = PairedHosts(disk, server) { now }
    private suspend fun latest(): PairAttempt =
        hosts.begin(hosts.resolve(PairCode.read(qr, now)))
    private suspend fun complete(): String {
        val attempt = latest()
        hosts.claim(attempt)
        return hosts.status(attempt).connectedId!!
    }

    @Test fun verifyHostBeforeOpeningAndRefreshOnlyOnce() = runBlocking {
        val id = complete()
        var requests = 0
        val authorized = JSONObject(host.toString()).put("membershipId", "synthetic-membership")
        val credentials = authorizedPeer(hosts, id) {
            if (++requests == 1) throw PairProblem("过期", code = "RELAY_UNAUTHORIZED")
            authorized
        }
        assertEquals(2, requests)
        assertEquals(1, server.calls.count { it.endsWith("/refresh") })
        assertTrue(hosts.isCurrent(id, credentials))
        for ((key, value) in listOf("deviceId" to "other", "membershipId" to "", "role" to "client",
            "identityKey" to "unexpected", "online" to false)) {
            assertTrue(runCatching {
                authorizedPeer(hosts, id) { JSONObject(authorized.toString()).put(key, value) }
            }.isFailure)
        }
        assertEquals(1, server.calls.count { it.endsWith("/refresh") })
    }

    @Test fun discoveryClaimRecoveryAndPinnedIdentities() = runBlocking {
        server.capable = false
        assertTrue(runCatching { latest() }.isFailure)
        assertEquals(1, server.calls.size)
        server.capable = true
        val attempt = latest()
        assertTrue(server.claims.isEmpty())
        server.failClaim = true
        assertTrue(runCatching { hosts.claim(attempt) }.isFailure)
        server.failClaim = false
        assertEquals("00123456", hosts.claim(attempt))
        assertEquals(server.claims.first(), server.claims.last())
        server.changed = true
        assertTrue(runCatching { hosts.status(attempt) }.isFailure)
        assertTrue(hosts.list().isEmpty())
        server.changed = false
        disk.broken = true
        assertTrue(runCatching { hosts.status(attempt) }.isFailure)
        disk.broken = false
        assertTrue(hosts.list().isEmpty())
        val id = hosts.status(attempt).connectedId!!
        assertTrue(hosts.isCurrent(id, hosts.credentials(id)))
        assertFalse(hosts.credentials(id).toString().contains("synthetic"))
        assertTrue(runCatching { hosts.status(attempt) }.isFailure)
        server.account = "another"
        assertTrue(runCatching { complete() }.isFailure)
        assertEquals(id, hosts.list().single().id)
    }

    @Test fun refreshExpiryAndForgetRejectLateResults() = runBlocking {
        val id = complete()
        val original = hosts.credentials(id)
        now += 100_000
        assertFalse(hosts.isCurrent(id, original))
        val rotated = hosts.credentials(id)
        assertNotEquals(original.accessToken, rotated.accessToken)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        server.rotate = { started.complete(Unit); resume.await(); server.tokens("late") }
        val result = async { runCatching { hosts.credentials(id, refresh = true) } }
        started.await()
        hosts.forget(id)
        resume.complete(Unit)
        assertTrue(result.await().isFailure)
        assertFalse(hosts.isCurrent(id, rotated))
        assertTrue(runCatching { hosts.credentials(id) }.isFailure)
        assertTrue(hosts.list().isEmpty())
    }

    @Test fun originIsolationAndCancellation() = runBlocking {
        val first = latest()
        hosts.claim(first)
        first.closed = true
        assertTrue(runCatching { hosts.status(first) }.isFailure)
        val a = hosts.credentials(complete())
        val other = PairCode.read(qr.replace("relay.example", "another.example"), now)
        val second = hosts.begin(hosts.resolve(other))
        hosts.claim(second)
        val b = hosts.credentials(hosts.status(second).connectedId!!)
        assertNotEquals(a.origin, b.origin)
        assertNotEquals(a.deviceId, b.deviceId)
        assertFalse(a.publicKey.contentEquals(b.publicKey))
    }

    @Test fun expiredSuccessorIsPersistedBeforeNextRotation() = runBlocking {
        val id = complete()
        var count = 0
        server.rotate = {
            if (++count == 1) server.tokens("expired").put("accessTokenExpiresAt", now - 1)
            else {
                assertTrue(disk.read()!!.contains("synthetic-refresh-expired"))
                server.tokens("current")
            }
        }
        val next = hosts.credentials(id, refresh = true)
        assertEquals(2, count)
        assertEquals("synthetic-access-current", next.accessToken)
        assertTrue(hosts.isCurrent(id, next))
    }

    @Test fun malformedRejectionCannotEraseCredentialsButVerifiedRevocationDoes() = runBlocking {
        val id = complete()
        val first = hosts.credentials(id)
        server.rotate = { PairHttps.reply(401, """{"error":{"code":"AUTH_INVALID"}}""") }
        assertTrue(runCatching { hosts.credentials(id, refresh = true) }.isFailure)
        assertTrue(hosts.isCurrent(id, first))
        server.rotate = {
            PairHttps.reply(403, """{"error":{"code":"DEVICE_REVOKED","message":"sensitive","requestId":"test","retryable":false}}""")
        }
        val revoked = runCatching { hosts.credentials(id, refresh = true) }.exceptionOrNull()
        assertTrue(revoked is PairProblem)
        assertFalse(revoked.toString().contains("sensitive"))
        assertFalse(hosts.isCurrent(id, first))
        assertTrue(hosts.list().single().expired)
    }

    @Test fun stalePollCannotReplaceRenewedCredentials() = runBlocking {
        val id = complete()
        val attempt = latest()
        hosts.claim(attempt)
        val fresh = hosts.credentials(id, refresh = true)
        assertTrue(runCatching { hosts.status(attempt) }.isFailure)
        assertTrue(hosts.isCurrent(id, fresh))
        now += 1_000_000L
        assertTrue(runCatching { hosts.credentials(id) }.isFailure)
        assertTrue(hosts.list().single().expired)
    }

    @Test fun retryRulesAndLocalCancellation() = runBlocking {
        val limit = runCatching { PairHttps.reply(429, null) }.exceptionOrNull() as PairProblem
        assertTrue(limit.retry && limit.waitMs >= 5_000)
        val attempt = latest()
        hosts.claim(attempt)
        val cancel = hosts.cancellation(attempt)
        assertTrue(attempt.closed)
        assertTrue(attempt.proofKey.all { it == 0.toByte() })
        cancel()
        assertTrue(server.calls.last().endsWith("/mobile/cancel"))
        assertTrue(runCatching { hosts.status(attempt) }.isFailure)
        assertTrue(hosts.list().isEmpty())
    }

    @Test fun resolveCannotChangeTicketOrServer() = runBlocking {
        session.put("serverUrl", "https://attacker.example")
        assertTrue(runCatching { latest() }.isFailure)
        session.remove("serverUrl")
        session.put("scanSecret", PairCrypto.encode(ByteArray(32)))
        assertTrue(runCatching { latest() }.isFailure)
        assertTrue(server.claims.isEmpty())
    }
}
