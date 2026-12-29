// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.relay.PairJson
import com.tanuki.relay.desktopText
import org.json.JSONObject

/** v1 仅允许固定方法和标量参数。请求标识始终由调用方持有，本层不重试。 */
internal object HostProtocol {
    const val MAX_RESPONSE = 2 * 1024 * 1024
    private const val MAX_REQUEST = 400 * 1024
    private const val MAX_SEQ = 9_007_199_254_740_991L
    private val cursor = Regex("[0-9a-f]{64}")
    private val publicEvents = setOf(
        "user", "delta", "tool", "tool.result", "file", "progress", "approval", "question",
        "approval.result", "complete", "cancelled", "error",
    )
    private val fileFields = mapOf(
        "files.list" to setOf("workspaceId", "path", "limit", "cursor"),
        "files.read" to setOf("workspaceId", "path", "offset", "limit", "version"),
        "files.upload.begin" to setOf("workspaceId", "path", "size", "sha256"),
        "files.upload.status" to setOf("workspaceId", "uploadId"),
        "files.upload.chunk" to setOf("workspaceId", "uploadId", "offset", "data"),
        "files.upload.finish" to setOf("workspaceId", "uploadId"),
        "files.upload.cancel" to setOf("workspaceId", "uploadId"),
    )

    private fun valid(ok: Boolean) = hostCheck(ok, "invalid_request")
    private fun JSONObject.only(vararg names: String) = keys().asSequence().all { it in names }
    private fun JSONObject.inRange(key: String, min: Long = 0, max: Long = MAX_SEQ): Boolean {
        val value = opt(key)
        return (value is Int || value is Long) && (value as Number).toLong() in min..max
    }

    class Outbound(val call: HostCall, val bytes: ByteArray)

    fun request(target: HostEndpoint, call: HostCall): Outbound {
        valid(hostFieldPattern.matches(call.id) && call.seq in 0..MAX_SEQ &&
            listOf(call.agentId, call.sessionId, call.taskId).all { it.isEmpty() || hostFieldPattern.matches(it) })
        val fieldLimit = if (call.method == "terminal.resize") 6 else 5
        valid(call.params.length() <= fieldLimit && call.method.length in 1..64)
        val params = JSONObject()
        // 复制后才核对字段和编码，避免上层同时改写可变的 JSONObject 改变已验证的请求。
        for (key in call.params.keys()) {
            val value = call.params.opt(key)
            valid(key.length <= 32 && (value is String || value is Int || value is Long ||
                value is Boolean && key == "archived" && call.method == "sessions.page"))
            if (value is String) {
                valid(value.length <= MAX_REQUEST && Charsets.UTF_8.newEncoder().canEncode(value))
            }
            params.put(key, value)
        }
        validate(target, call, params)
        val bytes = JSONObject().put("v", 1).put("hostId", target.hostId).put("agentId", call.agentId)
            .put("sessionId", call.sessionId).put("taskId", call.taskId).put("id", call.id)
            .put("seq", call.seq).put("method", call.method).put("params", params).toString().toByteArray()
        hostCheck(bytes.size <= if (call.method in fileFields) 128 * 1024 else MAX_REQUEST, "capacity")
        val snapshot = HostCall(call.method, params, call.agentId, call.sessionId, call.taskId, call.seq, call.id)
        return Outbound(snapshot, bytes)
    }

    private fun validate(target: HostEndpoint, call: HostCall, p: JSONObject) {
        val method = call.method
        val noTarget = call.agentId.isEmpty() && call.sessionId.isEmpty() &&
            call.taskId.isEmpty() && call.seq == 0L
        if (target is HostInvitation) {
            valid(noTarget && method == "host.pair" && p.length() == 2 && p.only("name", "invite"))
            return
        }
        val device = target as HostCredential
        if (method.startsWith("terminal.")) {
            valid(noTarget)
            return PtyProtocol.validate(device,method,p,call.ptyPermit)
        }
        if (call.agentId.isNotEmpty()) hostCheck(call.agentId in device.agents, "forbidden")
        val hasSession = call.agentId.isNotEmpty() && call.sessionId.isNotEmpty()
        val hasTask = hasSession && call.taskId.isNotEmpty()
        val wait = !p.has("waitMs") || p.inRange("waitMs", max = 20_000)
        when (method) {
            "host.pair" -> throw HostFailure("invalid_request")
            "host.info", "host.agents", "host.revoke" -> valid(noTarget && p.length() == 0)
            "agents.request", "agents.cancel", "agents.status" -> {
                hostCheck("install" in device.permissions, "forbidden")
                valid(call.agentId.isNotEmpty() && call.sessionId.isEmpty() && call.taskId.isEmpty() &&
                    call.seq == 0L && p.length() == 1)
                if (method == "agents.request") valid(p.opt("action") in setOf("install","update"))
                else valid(hostIdPattern.matches(p.opt("jobId") as? String ?: ""))
            }
            "sessions.page" -> {
                valid(noTarget && p.only("archived","after","limit") && p.opt("archived") is Boolean &&
                    (!p.has("after") || hostIdPattern.matches(p.opt("after") as? String ?: "")) &&
                    (!p.has("limit") || p.inRange("limit",1,64)))
            }
            "session.archive", "session.restore" -> valid(hasSession && call.taskId.isEmpty() &&
                call.seq == 0L && p.length() == 1 && p.inRange("expectedSeq"))
            "sessions.list" -> {
                valid(noTarget && p.only("cursor", "waitMs") && wait)
                if (p.length() > 0) valid(cursor.matches(p.opt("cursor") as? String ?: ""))
            }
            "session.create" -> {
                valid(call.agentId.isNotEmpty() && call.sessionId.isEmpty() && call.taskId.isEmpty() &&
                    call.seq == 0L && p.length() == 1 && p.has("workspaceId"))
                hostCheck(p.opt("workspaceId") == device.workspaceId, "forbidden")
            }
            "session.events" -> valid(hasSession && call.taskId.isEmpty() && p.only("waitMs", "limit") &&
                wait && (!p.has("limit") || p.inRange("limit", 1, 256)))
            "task.send" -> {
                val text = p.opt("text") as? String
                valid(hasTask && p.only("text", "expectedSeq") && text != null && text.isNotBlank() &&
                    text.none { (it.code < 32 && it !in "\t\r\n") || it.code in 127..159 && it.code != 133 } &&
                    text.toByteArray().size <= 65_536 &&
                    (!p.has("expectedSeq") || p.inRange("expectedSeq")))
            }
            "task.cancel" -> valid(hasTask && p.length() == 0)
            "session.close" -> valid(hasSession && p.length() == 0)
            "approval.respond" -> valid(hasTask && p.only("approvalId", "decision") &&
                hostFieldPattern.matches(p.opt("approvalId") as? String ?: "") &&
                p.opt("decision") in listOf("allow", "deny"))
            in fileFields -> {
                valid(noTarget && p.keys().asSequence().all { it in fileFields.getValue(method) })
                val permission = if (method.startsWith("files.upload.")) "files.write" else "files.read"
                hostCheck(permission in device.permissions && p.opt("workspaceId") == device.workspaceId, "forbidden")
            }
            else -> throw HostFailure("unsupported")
        }
    }

    fun response(target: HostEndpoint, call: HostCall, status: Int, payload: ByteArray): JSONObject {
        val frame = try {
            hostCheck(payload.size in 1..MAX_RESPONSE)
            PairJson.parse(desktopText(payload), MAX_RESPONSE, 16)
        } catch (_: Exception) {
            throw HostFailure("protocol")
        }
        val resultField = if (status == 200) "result" else "error"
        hostCheck(frame.length() == 8 && frame.only("v", "hostId", "agentId", "sessionId", "taskId",
            "id", "seq", resultField))
        hostCheck(frame.hostString("hostId") == target.hostId, "identity")
        hostCheck(frame.hostNumber("v") == 1L && frame.hostString("id") == call.id &&
            frame.hostString("agentId") == call.agentId && frame.hostString("taskId") == call.taskId)
        val session = frame.hostString("sessionId")
        val seq = frame.hostNumber("seq")
        if (status != 200) {
            hostCheck(session == call.sessionId && seq == call.seq)
            val error = frame.optJSONObject("error") ?: throw HostFailure("protocol")
            val code = error.hostString("code")
            hostCheck(error.length() == 1 && hostStatuses[code] == status)
            throw HostFailure(code)
        }
        val result = frame.optJSONObject("result") ?: throw HostFailure("protocol")
        if (call.method == "session.create") {
            hostCheck(hostFieldPattern.matches(session) && seq == 0L)
        } else {
            hostCheck(session == call.sessionId)
        }
        if (target is HostInvitation) {
            hostCheck(call.method == "host.pair" && seq == 0L)
            return result
        }
        hostCheck(!result.has("secret") && !result.has("invite"))
        val device = target as HostCredential
        if (call.method.startsWith("terminal.")) {
            hostCheck(seq == 0L)
            PtyProtocol.decode(call,result)
            return result
        }
        when (call.method) {
            "session.events" -> verifyEvents(device, call, seq, result)
            "agents.request","agents.status","agents.cancel" -> {
                val job = DesktopInstall.parse(result,call.agentId)
                hostCheck(seq == 0L && if (call.method == "agents.request") job.action == call.params.opt("action")
                    else job.id == call.params.opt("jobId"))
            }
            "session.archive","session.restore" -> {
                val item = device.session(result)
                hostCheck(item.agent == call.agentId && item.id == session && !item.active &&
                    result.flag("archived") == (call.method == "session.archive") && item.seq == seq &&
                    seq == call.params.number("expectedSeq"))
            }
            "sessions.page" -> {
                hostCheck(seq == 0L)
                val list = result.rows("sessions",call.params.optInt("limit",32))
                val more = result.flag("more")
                val ids = mutableSetOf<String>()
                for (entry in list) {
                    val item = device.session(entry)
                    val archived = entry.flag("archived")
                    hostCheck(ids.add(item.id) && archived == call.params.flag("archived") &&
                        (!archived || !item.active) && item.id != call.params.opt("after"))
                }
                val next = result.atom("next",true)
                hostCheck(if (more) next.isNotEmpty() && next == list.lastOrNull()?.opt("sessionId") else next.isEmpty())
            }
            "session.create", "session.close", "task.send", "task.cancel", "approval.respond" -> {
                verifySummary(device, result)
                hostCheck(result.hostString("agentId") == call.agentId &&
                    result.hostString("sessionId") == session && result.hostNumber("seq") == seq)
                // 关闭空闲会话时顶层任务号留空，摘要仍可保留上一回合的任务号。
                if (call.method != "session.close" || call.taskId.isNotEmpty()) {
                    hostCheck(result.hostString("taskId") == call.taskId)
                }
                val state = result.hostString("state")
                when (call.method) {
                    "session.close" -> hostCheck(result.opt("closed") == true)
                    "session.create" -> hostCheck(state == "idle")
                    "task.cancel" -> hostCheck(state == "cancelling" || state == "cancelled")
                    "approval.respond" -> hostCheck(state == "running")
                    "task.send" -> {
                        hostCheck(state == "running")
                        // 受理时只追加当前用户输入。后续事件不会改变这份持久回执。
                        if (call.params.has("expectedSeq")) hostCheck(seq == call.params.hostNumber("expectedSeq") + 1)
                    }
                }
                if (call.taskId.isNotEmpty()) hostCheck(seq > 0L)
            }
            "sessions.list" -> {
                hostCheck(seq == 0L)
                val rows = result.optJSONArray("sessions") ?: throw HostFailure("protocol")
                hostCheck(rows.length() <= 128)
                val ids = mutableSetOf<String>()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: throw HostFailure("protocol")
                    verifySummary(device, row)
                    hostCheck(ids.add(row.hostString("sessionId")))
                }
                hostCheck(cursor.matches(result.hostString("cursor")))
            }
            "host.info" -> {
                hostCheck(seq == 0L && result.hostNumber("version") == 1L)
                hostCheck(result.hostString("hostId") == device.hostId, "identity")
            }
            else -> hostCheck(seq == call.seq)
        }
        return result
    }

    private fun verifySummary(device: HostCredential, summary: JSONObject) {
        val task = summary.hostString("taskId")
        hostCheck(summary.hostString("agentId") in device.agents &&
            summary.hostString("workspaceId") == device.workspaceId &&
            hostFieldPattern.matches(summary.hostString("sessionId")) &&
            (task.isEmpty() || hostFieldPattern.matches(task)))
        summary.hostNumber("seq")
    }

    private fun verifyEvents(device: HostCredential, call: HostCall, latest: Long, result: JSONObject) {
        val events = result.optJSONArray("events") ?: throw HostFailure("protocol")
        val limit = (call.params.opt("limit") as? Number)?.toInt() ?: 128
        hostCheck(result.hostNumber("latest") == latest && latest >= call.seq &&
            events.length() <= minOf(limit, 256))
        val ids = mutableSetOf<String>()
        var received = call.seq
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: throw HostFailure("protocol")
            val eventId = event.hostString("id")
            hostCheck(event.hostNumber("v") == 1L && event.hostString("hostId") == device.hostId &&
                event.hostString("sessionId") == call.sessionId && event.hostString("agentId") == call.agentId &&
                hostFieldPattern.matches(event.hostString("taskId")) &&
                hostFieldPattern.matches(eventId) && ids.add(eventId) &&
                event.hostNumber("seq") == ++received && received <= latest &&
                event.hostString("type") in publicEvents && event.optJSONObject("data") != null)
            event.hostNumber("at")
        }
        // 外层表示已提交位置。分页时只能推进到本页最后实际收到的事件。
        hostCheck(result.opt("more") == (received < latest) && (received == latest || events.length() > 0))
    }
}
