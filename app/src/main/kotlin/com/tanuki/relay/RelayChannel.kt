package com.tanuki.relay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal interface RelayCalls {
    suspend fun rpc(method: String, params: JSONObject): JSONObject
    fun stream(endpoint: String, args: JSONObject): Flow<JSONObject>
}

/** 一个配对连接只有一对收发协程。断线使所有等待者失败，绝不重发未确认的写入。 */
internal class RelayChannel(
    socket: ControlWire = RelaySocket(),
    private val timeout: Long = 35_000L
) : Closeable, RelayCalls {
    private val wire = RelayWire(socket)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val opening = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val ended = CompletableDeferred<String>()
    private val ready = CompletableDeferred<Unit>()
    private val outbound = Channel<Packet>(32)
    private val requests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val streams = ConcurrentHashMap<String, Channel<JSONObject>>()
    private class Packet(val id: String, val content: ByteArray)

    suspend fun connect(credentials: RelayCredentials, version: String) {
        check(!closed.get() && opening.compareAndSet(false, true))
        scope.launch {
            try {
                val keys = try {
                    wire.connect(credentials, version)
                } finally {
                    credentials.privateKey.fill(0)
                }
                keys.use { session ->
                    coroutineScope {
                        launch {
                            val chunks = RelayChunks()
                            try {
                                for (message in outbound) {
                                    if (message.id !in requests.keys) continue
                                    for (part in chunks.split(message.content)) wire.send(session.seal(part))
                                }
                            } finally {
                                wire.close()
                            }
                        }
                        ready.complete(Unit)
                        val chunks = RelayChunks()
                        while (isActive) {
                            val bytes = chunks.accept(session.open(wire.receive())) ?: continue
                            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                            process(PairJson.parse(text, 4 * 1024 * 1024, 96))
                        }
                    }
                }
            } catch (error: Exception) {
                stop((error as? PairProblem)?.message ?: "电脑连接已断开，请检查网络后重连")
            } finally {
                close()
            }
        }
        try {
            withTimeout(timeout) { ready.await() }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    suspend fun disconnected(): String = ended.await()

    override suspend fun rpc(method: String, params: JSONObject): JSONObject {
        check(ready.isCompleted && !closed.get())
        val id = relayId()
        val value = frame("rpc.request", JSONObject().put("method", method).put("params", params), id)
            .toString().toByteArray()
        pairRequire(value.size <= 4 * 1024 * 1024, "内容过大，请分开发送")
        val result = CompletableDeferred<JSONObject>()
        pairRequire(requests.size < 32, "请求过多，请稍后重试")
        requests[id] = result
        try {
            if (closed.get()) throw PairProblem("电脑连接已断开")
            return withTimeoutOrNull(timeout) {
                outbound.send(Packet(id, value))
                result.await()
            } ?: throw PairProblem("等待电脑回复超时，请刷新确认结果")
        } finally {
            requests.remove(id)
            result.cancel()
        }
    }

    override fun stream(endpoint: String, args: JSONObject): Flow<JSONObject> = flow {
        check(!closed.get() && streams.size < 16)
        val id = relayId()
        val queue = Channel<JSONObject>(64)
        streams[id] = queue
        try {
            // 电脑可能在 open 的 RPC 确认抵达之前发送首帧，先订阅。
            rpc("harness.remote.stream.open", JSONObject().put("streamId", id)
                .put("endpoint", endpoint).put("payload", JSONObject().put("args", args)))
            for (value in queue) emit(value)
        } finally {
            queue.cancel()
            if (streams.remove(id) != null && !closed.get()) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(2_000) {
                        try {
                            rpc("harness.remote.stream.close", JSONObject().put("streamId", id))
                        } catch (_: Exception) {
                            // 当前订阅已销毁，电脑端也会在会话关闭时回收其资源。
                        }
                    }
                }
            }
        }
    }

    private fun process(frame: JSONObject) {
        val payload = frame.framePayload()
        when (frame.text("type")) {
            "rpc.response" -> {
                val result = requests[payload.text("requestId")] ?: return
                val value = payload.opt("result")
                if (value == null || value === JSONObject.NULL) result.complete(JSONObject())
                else if (value is JSONObject) result.complete(value)
                else result.completeExceptionally(PairProblem("电脑返回的数据格式不兼容"))
            }
            "rpc.error" -> requests[payload.text("requestId")]?.completeExceptionally(
                relayFailure(payload.optString("code")))
            "event" -> {
                val kind = payload.text("event")
                if (kind != "harness.remote.frame" && kind != "harness.remote.stream.closed") return
                val data = payload.objectAt("data")
                val id = data.text("streamId")
                val queue = streams[id] ?: return
                if (kind == "harness.remote.stream.closed") {
                    streams.remove(id)
                    if (data.optString("reason") == "failed") queue.close(PairProblem("电脑上的订阅已中断"))
                    else queue.close()
                } else if (data.opt("hasValue") == true) {
                    // hasValue=true 且缺少 value 表示远端的 undefined，不代表流关闭。
                    if (!data.has("value") && !data.has("transfer")) return
                    val value = data.optJSONObject("value")
                    if (value == null || queue.trySend(value).isFailure) {
                        queue.close(PairProblem("实时消息未能同步，请重新打开会话"))
                    }
                }
            }
            else -> throw PairProblem("收到了不支持的远程消息")
        }
    }

    private fun stop(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        val cause = PairProblem(reason)
        ended.complete(reason)
        ready.completeExceptionally(cause)
        outbound.close(cause)
        requests.values.forEach { it.completeExceptionally(cause) }
        streams.values.forEach { it.close(cause) }
        wire.close()
        scope.cancel()
    }

    override fun close() = stop("连接已关闭")
}
