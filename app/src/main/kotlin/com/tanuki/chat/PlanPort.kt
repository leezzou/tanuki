package com.tanuki.chat

import android.net.LocalSocket
import android.os.SystemClock
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.usingPhone
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

// 未核身的连接只得到拒绝。核身后只传递固定状态，不把渠道正文、路径或例外内容送入 CLI 或 DSH。
internal fun hostedFailure(error: Exception, verified: Boolean): Int {
    if (!verified) return 403
    return when (error) {
        is PlanApiFailure -> when (error.status) {
            400,401,402,403,404,408,409,413,422,429,500,502,503,504 -> error.status
            else -> 502
        }
        is java.net.SocketTimeoutException -> 504
        is java.io.IOException -> 502
        is kotlinx.coroutines.CancellationException, is IllegalStateException -> 409
        is IllegalArgumentException, is org.json.JSONException -> 422
        else -> 500
    }
}

// 只有协商后的本机桥认识来源标记。403R 是服务端拒绝，422L 是发出前的格式检查。
internal fun hostedStatus(error: Exception, verified: Boolean, negotiated: Boolean): String =
    if (negotiated && verified && error is PlanApiFailure && error.status == 403) "403R"
    else if (negotiated && verified && error is LocalDeepSeekFormat) "422L"
    else if (negotiated && verified && error is MagpieCodec.OutputCapConflict) "422C"
    else if (negotiated && verified && error is ModelSpecStore.Unavailable) "409C"
    else hostedFailure(error, verified).toString()

/** 随已核验的 DSH 连接失效。状态仅供同会话一次读取，不在会话历史中附加任何标记。 */
internal class DshAccountIssues(val scope: String, private val now: () -> Long) {
    private class Issue(val status: String, val until: Long)
    private val issues = linkedMapOf<String, Issue>()

    @Synchronized
    fun clear(tag: String) { issues.remove(tag) }

    @Synchronized
    fun record(tag: String, status: String, deepSeek: Boolean) {
        val at = now()
        issues.entries.removeAll { it.value.until <= at }
        if (issues.size >= 64) issues.remove(issues.keys.first())
        val suffix = if (status != "403R" && status != "429") "" else if (deepSeek) "-D" else "-P"
        issues[tag] = Issue(status + suffix, at + 15000)
    }

    @Synchronized
    fun consume(sessionId: String): String? {
        if (sessionId.length !in 1..128) return null
        val tag = MessageDigest.getInstance("SHA-256").digest("$scope/$sessionId".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return issues.remove(tag)?.takeIf { it.until > now() }?.status
    }
}

/** 与本机引擎既有的握手复用同一个 UID 校验入口。DSH 只能通过当前登记进程使用自己的模型。 */
internal object PlanPort {
    internal class Peer(val host: String, val socket: LocalSocket) {
        val pid = socket.peerCredentials.pid
        val issues = DshAccountIssues(UUID.randomUUID().toString(), SystemClock::elapsedRealtime)

        fun reply(record: String) =
            synchronized(this) {
                socket.outputStream.write((record + "\n").toByteArray())
                socket.outputStream.flush()
            }
    }

    private class Host(
        val scope: CoroutineScope,
        val state: StateFlow<Snapshot>,
        val broker: PlanBroker,
    )

    @Volatile private var host: Host? = null
    private val peer = AtomicReference<Peer?>()
    private val passes = PlanPasses(SystemClock::elapsedRealtime)
    private val publishing = Mutex()

    fun attach(owner: RuntimeManager, accounts: PlanBroker) {
        host = Host(owner.scope, owner.state, accounts)
    }

    fun connected(remote: Peer) {
        peer.set(remote)
        refresh()
    }

    fun disconnected(remote: Peer) {
        peer.compareAndSet(remote, null)
    }

    fun consumeIssue(sessionId: String): String? {
        val remote = peer.get() ?: return null
        val owner = host ?: return null
        val issue = remote.issues.consume(sessionId)
        return issue?.takeIf { host === owner && peer.get() === remote && owner.state.value.remote.usingPhone }
    }

    fun refresh() {
        val owner = host ?: return
        val service = owner.broker
        val remote = peer.get() ?: return
        owner.scope.launch {
            publishing.withLock {
                if (host !== owner || peer.get() !== remote) return@withLock
                val rows = runCatching { service.catalog() }.getOrElse { emptyList() }
                // 旧适配器会忽略该字段，保持原来的 dsh 请求。
                rows.forEach { it.put("failureScope", remote.issues.scope) }
                val data = JSONArray(rows).toString().toByteArray()
                if (host !== owner || peer.get() !== remote) return@withLock
                try {
                    check(data.size <= 1024 * 1024)
                    remote.reply(
                        "!" + android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP)
                    )
                } catch (_: Exception) {
                    runCatching { remote.socket.close() }
                }
            }
        }
    }

    fun grant(binding: ChannelBinding, address: String, task: (() -> Boolean)? = null): JSONObject {
        val ticket =
            passes.issue(
                PlanSelection(binding.id, binding.revision, binding.model, binding.agent.name), task
            )
        val deepSeek = validDeepSeekId(binding.id)
        return JSONObject().put("provider", if (deepSeek) DEEPSEEK_PROVIDER else "plan")
            .put("address", address).put("ticket", ticket).put("statusOrigin",true).apply {
                // 票据只消费一次。另用本次账号授权的随机版本隔离桥内思考记录。
                if (deepSeek && binding.agent == AgentProgram.CODEX) put("reasoningRevision", binding.revision)
            }
    }

    fun serve(socket: LocalSocket, header: String, input: InputStream) {
        var started = false
        var verified = false
        var negotiated = false
        var recordIssue: ((String) -> Unit)? = null
        fun status(code: String) {
            check(!started)
            started = true
            socket.outputStream.write("$code\n".toByteArray())
            socket.outputStream.flush()
        }
        try {
            val owner = checkNotNull(host)
            val service = owner.broker
            fun local() = host === owner && owner.state.value.remote.usingPhone
            var grant: PlanPasses.Entry? = null
            val fields = header.split(' ')
            val size = fields.last().toInt()
            require(size in 1..8 * 1024 * 1024)
            val remote = peer.get()
            val access =
                when {
                    (fields.size == 4 && fields[1] == "cli") ||
                        (fields.size in 4..5 && fields[1] == "cli2") -> {
                        negotiated = fields[1] == "cli2"
                        checkNotNull(passes.redeem(fields[2])).also { grant = it }.choice
                    }
                    (fields.size == 6 && fields[1] == "dsh") ||
                        (fields.size == 7 && fields[1] == "dsh2") -> {
                        require(
                            local() && remote != null &&
                                remote.host == fields[2] &&
                                remote.pid > 0 &&
                                remote.pid == socket.peerCredentials.pid &&
                                validHostedId(fields[3])
                        )
                        if (fields[1] == "dsh2") {
                            val tag = fields[5]
                            require(tag.matches(Regex("[0-9a-f]{64}")))
                            remote.issues.clear(tag)
                            recordIssue = { code ->
                                if (local() && peer.get() === remote) {
                                    remote.issues.record(tag, code, validDeepSeekId(fields[3]))
                                }
                            }
                        }
                        null
                    }
                    else -> error("无效的请求")
                }
            // 单次凭据只归属本机已启动的 CLI 回合。DSH 继续核对前台、连接标识和对端进程。
            fun allowed() = host === owner && (grant?.valid(local()) ?: local())
            check(allowed())
            val payload = ByteArray(size)
            val deadline = SystemClock.elapsedRealtime() + 15000
            var offset = 0
            while (offset < size) {
                check(SystemClock.elapsedRealtime() < deadline)
                val count = input.read(payload, offset, size - offset)
                check(count > 0)
                offset += count
            }
            val selection =
                access
                    ?: run {
                        check(remote != null && remote === peer.get())
                        val body = payload.toString(Charsets.UTF_8)
                        ModelChannel.checkDepth(body)
                        PlanSelection(
                            fields[3],
                            fields[4],
                            JSONObject(body).getString("model"),
                            ChannelAccess.DSH,
                        )
                    }
            check(allowed())
            val budget = if (negotiated) RebuiltBudget.read(fields, 4) else null
            require(budget == null || validDeepSeekId(selection.id))
            verified = true
            // 请求体已收完，之后不能用握手超时误杀等待首字的长推理。
            socket.soTimeout = 0
            runBlocking {
                ActiveModelRequests.watchPeer(input, {
                    runCatching { socket.shutdownInput() }.onFailure { socket.close() }
                }) {
                    service.stream(selection, payload, { status("200") }, socket.outputStream, budget)
                }
            }
        } catch (failure: Exception) {
            if (!started) {
                // 在通知 DSH 之前留存状态。细分来源不经过会话事件或模型历史。
                recordIssue?.invoke(hostedStatus(failure, verified, negotiated = true))
                status(hostedStatus(failure, verified, negotiated))
            }
        }
    }
}
