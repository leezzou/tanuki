// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.host.net.HostWireFixture.HOST
import com.tanuki.host.net.HostWireFixture.SESSION
import com.tanuki.host.net.HostWireFixture.checkRedacted
import com.tanuki.host.net.HostWireFixture.credential
import com.tanuki.host.net.HostWireFixture.failure
import com.tanuki.host.net.HostWireFixture.link
import com.tanuki.host.net.HostWireFixture.paired
import com.tanuki.host.net.HostWireFixture.pin
import com.tanuki.host.net.HostWireFixture.reply
import com.tanuki.host.net.HostWireFixture.summary
import com.tanuki.host.net.HostWireFixture.workspace
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostProtocolTest {
    @Test fun onlyExactNumericInvitationsAreAccepted() = runBlocking {
        for (address in listOf("127.0.0.1", "192.168.10.3", "[::1]", "[2001:db8::1234]",
            "[2001:db8:0:0:0:0:0:1]", "[::ffff:127.0.0.1]")) {
            val target = HostInvitation.parse(link(address))
            assertEquals(address.removeSurrounding("[", "]"), target.address)
            assertEquals(HOST, target.hostId)
            assertEquals(pin, target.fingerprint)
            assertEquals(48428, target.port)
            checkRedacted(target.toString())
        }
        for (address in listOf("localhost", "127.1", "127.0.01.1", "0x7f000001", "0.0.0.0",
            "127.0.0.256", "u@127.0.0.1", "127.0.0.1.", "[127.0.0.1]", "::1", "[::]",
            "[0:0:0:0:0:0:0:0]", "[fe80::1%25en0]", "[::1::2]", "[1:2:3:4:5:6:7:8::]",
            "[:::1]", "[1:2:3:4]", "[12345::1]", "[::ffff:127.0.0.999]")) {
            failure("invalid_request") { HostInvitation.parse(link(address)) }
        }
        for (url in listOf(link(port = 0), link(port = 65536), link() + "\n", link() + "&extra=1",
            link().replace(":48428", ":048428"), link().replace("/v1/", "/v1/../"),
            link().replace("douya-host:", "https:"), link().replace("/v1/", "/v1%2f"),
            link().replace("#", "?p=1#"), link().replace(HOST, "bad"), link().dropLast(1),
            link().replace(pin, "noncanonical"), "x".repeat(50000))) {
            failure("invalid_request") { HostInvitation.parse(url) }
        }
    }

    @Test fun secretsAndErrorsAreNeverPrintable() = runBlocking {
        val agents = mutableListOf("CODEX")
        val host = credential(agents = agents)
        agents.clear()
        assertEquals(listOf("CODEX"), host.agents)
        checkRedacted(host.toString())
        checkRedacted(HostCall("task.send", JSONObject().put("text", link())).toString())
        checkRedacted(HostFailure("sensitive-fixture").toString())
        val target = HostInvitation.parse(link())
        val joined = HostCredential.fromPair(target, paired())
        assertEquals(host.hostId, joined.hostId)
        assertEquals(host.deviceId, joined.deviceId)
        assertEquals(host.cwd, joined.cwd)
        assertEquals(host.label, joined.label)
        assertEquals(host.permissions, joined.permissions)
        failure("identity") { HostCredential.fromPair(target, paired().put("hostId", SESSION)) }
        for ((name, value) in listOf("deviceId" to "invalid", "name" to "name\nx", "secret" to "invalid",
            "platform" to "browser", "revision" to "", "cwd" to "relative", "version" to "1",
            "agents" to JSONArray().put("CODEX").put("CODEX"), "permissions" to JSONArray().put("terminal"))) {
            failure("protocol") { HostCredential.fromPair(target, paired().put(name, value)) }
        }
        val win = HostCredential.fromPair(target, paired().put("platform", "win32").put("cwd", "D:\\工程\\豆芽"))
        assertEquals("D:\\工程\\豆芽", win.cwd)
    }

    private fun response(call: HostCall, envelope: JSONObject, status: Int = 200) =
        HostProtocol.response(credential(), call, status, envelope.toString().toByteArray())

    @Test fun createReturnsNewIdAndSummariesEchoTargetsAndActualSeq() = runBlocking {
        val create = HostCall("session.create", JSONObject().put("workspaceId", workspace), "CODEX")
        val start = reply(create, summary()).put("sessionId", SESSION)
        assertEquals(SESSION, response(create, start).getString("sessionId"))
        failure("protocol") { response(create, reply(create, summary())) }
        failure("protocol") { response(create, reply(create, summary()).put("sessionId", HOST)) }
        val send = HostCall("task.send", JSONObject().put("text", "你好"), "CODEX", SESSION, "t1")
        val accepted = reply(send, summary(1, "t1")).put("seq", 1)
        assertEquals(1, response(send, accepted).getInt("seq"))
        for ((name, value) in listOf("v" to "1", "id" to "other", "agentId" to "CLAUDE",
            "sessionId" to HOST, "taskId" to "t2", "seq" to 2, "seq" to "1", "seq" to -1,
            "seq" to 9007199254740992L)) {
            failure("protocol") { response(send, JSONObject(accepted.toString()).put(name, value)) }
        }
        failure("identity") { response(send, JSONObject(accepted.toString()).put("hostId", SESSION)) }
        failure("protocol") { response(send, reply(send, summary(1, "t2")).put("seq", 1)) }
        failure("protocol") {
            response(send, reply(send, summary(1, "t1").put("workspaceId", "other")).put("seq", 1))
        }
        val closed = HostCall("session.close", agentId = "CODEX", sessionId = SESSION)
        val last = summary(2, "t1").put("state", "completed").put("closed", true).put("requiresNewSession", true)
        assertTrue(response(closed, reply(closed, last).put("seq", 2)).getBoolean("closed"))
    }

    @Test fun eventPageUsesLatestButDoesNotSkipAnyDeliveredEvent() = runBlocking {
        val call = HostCall("session.events", JSONObject().put("limit", 2).put("waitMs", 20000),
            "CODEX", SESSION, seq = 3)
        fun item(n: Int) = JSONObject().put("v", 1).put("hostId", HOST).put("agentId", "CODEX")
            .put("sessionId", SESSION).put("taskId", "t1").put("id", "e$n").put("seq", n)
            .put("type", "delta").put("at", 10).put("data", JSONObject().put("text", "测试"))
        fun page(first: JSONObject = item(4), latest: Int = 8, more: Boolean = true) =
            reply(call, JSONObject().put("events", JSONArray().put(first).put(item(5)))
                .put("more", more).put("latest", latest)).put("seq", latest)
        assertTrue(response(call, page()).getBoolean("more"))
        assertEquals(5, response(call, page(latest = 5, more = false)).getInt("latest"))
        for (bad in listOf(page(item(3)), page(item(4).put("sessionId", HOST)),
            page(item(4).put("hostId", SESSION)), page(item(4).put("taskId", "")),
            page(item(4).put("type", "native.session")), page(item(4).put("id", "e5")),
            page(latest = 4), page(more = false), page().put("seq", 7))) {
            failure("protocol") { response(call, bad) }
        }
    }

    @Test fun errorsRequireMatchingEnvelopesAndKnownHttpStatuses() = runBlocking {
        val call = HostCall("host.info")
        fun denied(code: String) = reply(call).apply {
            remove("result")
            put("error", JSONObject().put("code", code))
        }
        failure("forbidden") { response(call, denied("forbidden"), 403) }
        failure("protocol") { response(call, denied("forbidden"), 200) }
        failure("protocol") { response(call, denied("forbidden").put("id", "other"), 403) }
        failure("protocol") { response(call, denied("sensitive-fixture"), 500) }
        failure("protocol") { response(call, denied("forbidden").put("result", paired()), 403) }
        failure("protocol") {
            HostProtocol.response(credential(), call, 200, """{"id":"1","id":"2"}""".toByteArray())
        }
        failure("protocol") { HostProtocol.response(credential(), call, 200, byteArrayOf(-1)) }
        failure("protocol") { response(call, reply(call, paired())) }
    }

    @Test fun neverUseTheGenericPortForPairingOrSendFreeFields() = runBlocking {
        for (bad in listOf(HostCall("host.pair", JSONObject().put("invite", HostWireFixture.invite)),
            HostCall("host.info", JSONObject().put("env", "sensitive-fixture")),
            HostCall("sessions.list", seq = 1), HostCall("host.revoke", id = "bad\n"),
            HostCall("task.send", JSONObject().put("text", "a").put("model", "other"), "CODEX", SESSION, "t"),
            HostCall("task.send", JSONObject().put("text", "中".repeat(22000)), "CODEX", SESSION, "t"),
            HostCall("session.events", JSONObject().put("waitMs", 20001), "CODEX", SESSION),
            HostCall("approval.respond", JSONObject().put("approvalId", "a").put("decision", "always"),
                "CODEX", SESSION, "t"))) {
            failure("invalid_request") { HostProtocol.request(credential(), bad) }
        }
        failure("unsupported") { HostProtocol.request(credential(), HostCall("shell")) }
        failure("forbidden") {
            HostProtocol.request(credential(), HostCall("session.create", JSONObject()
                .put("workspaceId", workspace), "PI"))
        }
        val upload = HostCall("files.upload.chunk", JSONObject().put("workspaceId", workspace)
            .put("uploadId", "up").put("offset", 0).put("data", "dGVzdA=="))
        failure("forbidden") { HostProtocol.request(credential(), upload) }
        val sender = credential(permissions = listOf("chat", "files.write"))
        val body = HostProtocol.request(sender, upload).bytes
        val request = JSONObject(body.toString(Charsets.UTF_8))
        assertEquals(9, request.length())
        assertEquals(upload.id, request.getString("id"))
        assertEquals(HOST, request.getString("hostId"))
        assertTrue(!body.toString(Charsets.UTF_8).contains(HostWireFixture.secret))
    }

    @Test fun acceptsLongPollingCursorsAndPreservesTheDisplayedSequence() = runBlocking {
        val cursor = "d".repeat(64)
        val list = HostCall("sessions.list", JSONObject().put("cursor", cursor).put("waitMs", 20000))
        val payload = JSONObject(HostProtocol.request(credential(), list).bytes.toString(Charsets.UTF_8))
        assertEquals(cursor, payload.getJSONObject("params").getString("cursor"))
        val page = JSONObject().put("sessions", JSONArray().put(summary())).put("cursor", cursor)
        assertEquals(cursor, response(list, reply(list, page)).getString("cursor"))
        for (params in listOf(JSONObject().put("waitMs", 1), JSONObject().put("cursor", "wrong"),
            JSONObject().put("cursor", cursor).put("waitMs", 20001))) {
            failure("invalid_request") { HostProtocol.request(credential(), HostCall("sessions.list", params)) }
        }
        fun send(seq: Any) = HostCall("task.send", JSONObject().put("text", "继续")
            .put("expectedSeq", seq), "CODEX", SESSION, "t")
        for (n in listOf(0L, 7L, 9007199254740991L)) {
            val body = JSONObject(HostProtocol.request(credential(), send(n)).bytes.toString(Charsets.UTF_8))
            assertEquals(n, body.getJSONObject("params").getLong("expectedSeq"))
        }
        for (invalid in listOf(-1, "0", 3.2, 9007199254740992L)) {
            failure("invalid_request") { HostProtocol.request(credential(), send(invalid)) }
        }
    }

    @Test fun taskReceiptsMustCorrespondToTheDisplayedPositionAndOperation() = runBlocking {
        val send = HostCall("task.send", JSONObject().put("text", "继续").put("expectedSeq", 5),
            "CODEX", SESSION, "t1")
        assertEquals(6, response(send, reply(send, summary(6, "t1")).put("seq", 6)).getInt("seq"))
        failure("protocol") { response(send, reply(send, summary(7, "t1")).put("seq", 7)) }
        val stop = HostCall("task.cancel", agentId = "CODEX", sessionId = SESSION, taskId = "t1")
        failure("protocol") { response(stop, reply(stop, summary(6, "t1")).put("seq", 6)) }
        for (state in listOf("cancelling", "cancelled")) {
            val row = summary(6, "t1").put("state", state)
            assertEquals(state, response(stop, reply(stop, row).put("seq", 6)).getString("state"))
        }
        val approve = HostCall("approval.respond", JSONObject().put("approvalId", "a1")
            .put("decision", "allow"), "CODEX", SESSION, "t1")
        val waiting = summary(7, "t1").put("state", "waiting")
        failure("protocol") { response(approve, reply(approve, waiting).put("seq", 7)) }
        failure("stale") {
            val stale = reply(send).apply { remove("result"); put("error", JSONObject().put("code", "stale")) }
            response(send, stale, 410)
        }
    }

    @Test fun pairingCanNeverSilentlyChangeTheScannedEndpoint() {
        val target = HostInvitation.parse(link())
        val overridden = paired().put("address", "other.invalid").put("port", 8443).put("fingerprint", "bad")
        val device = HostCredential.fromPair(target, overridden)
        assertEquals(target.address, device.address)
        assertEquals(target.port, device.port)
        assertEquals(target.fingerprint, device.fingerprint)
    }
}
