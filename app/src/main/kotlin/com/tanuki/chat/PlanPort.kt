package com.tanuki.chat

import android.net.LocalSocket
import android.os.SystemClock
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.usingPhone
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 与本机引擎既有的握手复用同一个 UID 校验入口。DSH 只能通过当前登记进程使用自己的模型。 */
internal object PlanPort {
    internal class Peer(val host: String, val socket: LocalSocket) {
        val pid = socket.peerCredentials.pid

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

    fun refresh() {
        val owner = host ?: return
        val service = owner.broker
        val remote = peer.get() ?: return
        owner.scope.launch {
            publishing.withLock {
                if (host !== owner || peer.get() !== remote) return@withLock
                val rows = runCatching { service.catalog() }.getOrElse { emptyList() }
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

    fun grant(binding: ChannelBinding, address: String): JSONObject {
        val ticket =
            passes.issue(
                PlanSelection(binding.id, binding.revision, binding.model, binding.agent.name)
            )
        return JSONObject().put("provider", if (validDeepSeekId(binding.id)) DEEPSEEK_PROVIDER else "plan").put("address", address).put("ticket", ticket)
    }

    fun serve(socket: LocalSocket, header: String, input: InputStream) {
        var started = false
        fun status(code: Int) {
            check(!started)
            started = true
            socket.outputStream.write("$code\n".toByteArray())
            socket.outputStream.flush()
        }
        try {
            val owner = checkNotNull(host)
            val service = owner.broker
            fun local() = host === owner && owner.state.value.remote.usingPhone
            check(local())
            val fields = header.split(' ')
            val size = fields.last().toInt()
            require(size in 1..8 * 1024 * 1024)
            val remote = peer.get()
            val access =
                when {
                    fields.size == 4 && fields[1] == "cli" ->
                        checkNotNull(passes.consume(fields[2]))
                    fields.size == 6 && fields[1] == "dsh" -> {
                        require(
                            remote != null &&
                                remote.host == fields[2] &&
                                remote.pid > 0 &&
                                remote.pid == socket.peerCredentials.pid &&
                                validHostedId(fields[3])
                        )
                        null
                    }
                    else -> error("无效的请求")
                }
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
            check(local())
            // 请求体已收完，之后不能用握手超时误杀等待首字的长推理。
            socket.soTimeout = 0
            runBlocking {
                ActiveModelRequests.watchPeer(input, {
                    runCatching { socket.shutdownInput() }.onFailure { socket.close() }
                }) {
                    service.stream(selection, payload, { status(200) }, socket.outputStream)
                }
            }
        } catch (failure: Exception) {
            if (!started)
                status(
                    if (failure is PlanApiFailure && failure.status in setOf(400, 401, 403, 429))
                        failure.status
                    else 403
                )
        }
    }
}
