package com.tanuki.tools

import com.tanuki.web.DshApiProtocol
import com.tanuki.web.DshEndpoint
import com.tanuki.web.DshMuxDownlink
import com.tanuki.web.DshMuxProtocol
import com.tanuki.web.DshMuxSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** 序号逐帧核对后才合并纯输出。单个定时器从首段计时，大量连续输出也不会推迟首屏。 */
internal class TerminalOutput(
    private val scope: CoroutineScope,
    private val publish: suspend (Map<String, Any?>) -> Unit,
) {
    private val lock = Mutex()
    private val text = StringBuilder()
    private var timer: Job? = null

    suspend fun append(data: String, immediate: Boolean = false) = lock.withLock {
        var offset = 0
        while (offset < data.length) {
            var end = minOf(data.length, offset + LIMIT - text.length)
            // Flutter 通道逐包编码为 UTF-8，不能把一个字符的代理对拆到不同的包。
            if (end < data.length && data[end - 1].isHighSurrogate()) end--
            text.append(data, offset, end)
            offset = end
            if (offset < data.length || text.length == LIMIT) flushLocked()
        }
        // 输入后的首批回显直接发出，不先创建一次等待 12ms 又立即取消的协程。
        if (immediate) flushLocked()
        else if (text.isNotEmpty() && timer == null) timer = scope.launch {
            delay(12)
            lock.withLock {
                timer = null
                flushLocked()
            }
        }
    }

    suspend fun flush() = lock.withLock { flushLocked() }

    private suspend fun flushLocked() {
        timer?.cancel()
        timer = null
        if (text.isEmpty()) return
        val data = text.toString()
        text.clear()
        // 保留发送背压，状态变更和断线消息必须排在已经收到的文字之后。
        publish(mapOf("type" to "output", "data" to data))
    }

    private companion object { const val LIMIT = 16 * 1024 }
}

/** 一次连接对应唯一的输入序列和有限队列。切换终端、控制转移、断线时不重发未确认的按键。 */
internal class TerminalConnection(
    private val session: String,
    val id: String,
    private val socket: DshMuxSocket,
    private val valid: () -> Boolean,
    private val publish: suspend (Map<String, Any?>) -> Unit,
) {
    private val stream = UUID.randomUUID().toString()
    private class Pending(val permit: Any, val command: JSONObject)
    private val pending = Channel<Pending>(capacity = 64)
    private val acks = Channel<Long>(capacity = 1)
    @Volatile private var permit: Any? = null
    @Volatile private var agentControlled = false
    @Volatile private var window = 0
    private var outputSequence: Long? = null

    fun write(data: String, typed: Boolean = true) {
        require(data.isNotEmpty() && data.toByteArray().size <= 4096)
        val command = JSONObject().put("type", "write").put("data", data)
        // 仅新版 DSH 的 Agent 终端需要显式移交控制，旧版继续使用原有帧格式。
        if (typed && agentControlled) command.put("typed", true)
        enqueue(command)
    }

    fun resize(cols: Int, rows: Int) = enqueue(dimensions(cols, rows).put("type", "resize"))

    private fun enqueue(value: JSONObject) {
        val current = checkNotNull(permit)
        check(valid())
        if (!pending.trySend(Pending(current, value)).isSuccess) throw IOException("终端输入队列已满")
    }

    // 等待 ACK 时也可能经历只读和再次授权。旧输入和旧尺寸均不能跨越这条边界。
    private fun revoke() {
        permit = null
        while (pending.tryReceive().isSuccess) { /* 清空队列，保留已经发出命令的 ACK */ }
    }

    suspend fun run(origin: String, cookie: String) = coroutineScope {
        try {
            check(valid())
            socket.connect(origin, cookie)
            check(valid())
            socket.send(DshMuxProtocol.openFrame(stream, "terminal/attach",
                JSONObject().put("agentId", session).put("id", terminalId(id))))
            val writer = launch {
                var sequence = 0L
                for (entry in pending) {
                    if (permit !== entry.permit) continue
                    check(valid())
                    val frame = DshMuxProtocol.itemFrame(stream, entry.command.put("sequence", ++sequence))
                    check(frame.toByteArray().size <= window)
                    socket.send(frame)
                    // 每次只交付一个命令，等 Host 确认才发送下一个，避免将键盘输入静默重放。
                    check(withTimeoutOrNull(15000) { acks.receive() } == sequence)
                }
            }
            val deadline = launch {
                delay(15000)
                if (outputSequence == null) throw IOException("终端没有返回初始画面")
            }
            val output = TerminalOutput(this, publish)
            try {
                socket.incoming().collect { data ->
                    check(valid())
                    when (val event = DshMuxProtocol.parseDownlink(data)) {
                        is DshMuxDownlink.Item -> if (event.streamId == stream) {
                            accept(event.value, output)
                            deadline.cancel()
                        }
                        is DshMuxDownlink.Failure -> throw IOException("终端请求失败")
                        is DshMuxDownlink.Ended -> throw IOException("终端连接结束")
                        null -> throw IOException("无法读取终端帧")
                    }
                }
            } finally {
                writer.cancel()
                deadline.cancel()
                output.flush()
            }
        } finally {
            revoke()
            pending.cancel()
            acks.cancel()
            socket.close()
        }
    }

    private suspend fun accept(frame: JSONObject, output: TerminalOutput) {
        val type = frame.getString("type")
        check((outputSequence == null) == (type == "snapshot"))
        when (type) {
            "snapshot", "state" -> {
                val rawInfo = frame.getJSONObject("info")
                val info = terminalInfo(rawInfo)
                check(info["id"] == id)
                val writable = frame.getBoolean("writable") && info["state"] == "running"
                if (!writable) revoke()
                output.flush()
                agentControlled = rawInfo.optString("control") == "agent"
                val screen = if (type == "snapshot") {
                    outputSequence = frame.getLong("sequence")
                    window = frame.optJSONObject("inputWindow")?.optInt("maxBytes", 65536) ?: 65536
                    frame.getString("screen")
                } else null
                if (writable && permit == null) permit = Any()
                publish(mapOf("type" to type, "info" to info, "screen" to screen, "writable" to writable))
            }
            "output" -> {
                val next = frame.getLong("sequence")
                check(next == checkNotNull(outputSequence) + 1)
                outputSequence = next
                output.append(frame.getString("data"))
            }
            "ack" -> {
                if (frame.has("refusal")) {
                    revoke()
                    output.flush()
                    publish(mapOf("type" to "refused"))
                }
                check(acks.trySend(frame.getLong("sequence")).isSuccess)
            }
            else -> throw IOException("未知终端帧")
        }
    }
}

/** 双向流单独使用非回答者连接，绝不订阅审批、不把凭据传给 Flutter。 */
internal fun terminalCookie(endpoint: DshEndpoint): String {
    val url = DshApiProtocol.connectUrl(endpoint, "none") ?: throw IOException("终端认证不可用")
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5000
        connection.readTimeout = 10000
        connection.setRequestProperty("Accept", "text/plain")
        if (connection.responseCode !in setOf(302, 303)) throw IOException("终端认证失败")
        val cookies = connection.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }
            .flatMap { it.value.orEmpty() }
        return DshApiProtocol.cookieFrom(cookies) ?: throw IOException("终端认证失败")
    } finally {
        connection.disconnect()
    }
}
