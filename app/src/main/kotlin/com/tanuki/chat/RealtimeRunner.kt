package com.tanuki.chat

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal interface RealtimeDevice : RealtimeOutput, AutoCloseable {
    fun start()
    fun listen(enabled: Boolean)
    fun capture(bytes: ByteArray, offset: Int): Int
}

internal fun realtimeFrame(
    phase: String, message: String = "", level: Int = 0, muted: Boolean = false
): Frame = mapOf(
    "voice" to phase, "caption" to message, "micLevel" to level, "muted" to muted, "partial" to "",
    "duplex" to true, "hearing" to (!muted && phase in listOf("listening", "waiting", "speaking"))
)

/** 网络收、发独立阻塞，单一后台循环管理录放、设备缓冲及协议，不让慢写阻塞打断。 */
internal class RealtimeRunner(
    private val link: RealtimeLink,
    private val device: RealtimeDevice,
    private val permitted: () -> Boolean,
    private val emit: (Frame) -> Unit
) {
    // 代次变更后，写队列中来自上一次开麦的所有录音均失效。
    private val generation = AtomicInteger()
    private val interrupt = AtomicBoolean()

    fun toggleMute() { generation.incrementAndGet() }
    fun interrupt() { interrupt.set(true) }

    // 主动挂断会关闭套接字，等待中的阻塞读写此时抛出的异常不应覆盖正常取消。
    private fun CoroutineScope.network(block: suspend CoroutineScope.() -> Unit) = launch {
        try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            ensureActive()
            throw IOException("实时语音连接已断开")
        }
    }

    suspend fun run(credentials: RealtimeCredentials) = withContext(Dispatchers.IO) {
        check(permitted())
        val outbound = Channel<Pair<Int?, String>>(32)
        val inbound = Channel<JSONObject>(12)
        var microphone = 0
        val protocol = RealtimeProtocol(device) { event ->
            val stamp = microphone.takeIf { event.optString("type") == "input_audio_buffer.append" }
            check(outbound.trySend(stamp to event.toString()).isSuccess)
        }
        val opened = CompletableDeferred<Unit>()
        // 撤权时即使 TLS 握手或收发阻塞，也由独立协程先断开本次连接。
        val transport = streamTransport(link::close)
        val reader = network {
            ensureActive()
            check(permitted())
            link.open(credentials)
            ensureActive()
            check(permitted())
            opened.complete(Unit)
            while (isActive) {
                val text = link.receive()
                ModelChannel.checkDepth(text)
                inbound.send(JSONObject(text))
            }
        }
        val writer = network {
            opened.await()
            var lastPing = System.nanoTime()
            while (isActive) {
                val packet = withTimeoutOrNull(15_000L) { outbound.receive() }
                if (System.nanoTime() - lastPing >= 15_000_000_000L) {
                    link.ping()
                    lastPing = System.nanoTime()
                }
                if (packet != null && (packet.first == null || packet.first == generation.get())) {
                    ensureActive()
                    check(permitted())
                    link.send(packet.second)
                }
            }
        }
        try {
            withTimeoutOrNull(25_000L) {
                while (!protocol.ready) protocol.event(inbound.receive())
                true
            } ?: throw IOException("语音服务连接超时")
            ensureActive()
            check(permitted())
            device.start()
            ensureActive()
            check(permitted())
            device.listen(true)
            val block = ByteArray(REALTIME_FRAME)
            var offset = 0
            var lastTick = 0L
            var last: Frame = emptyMap()
            var level = 0
            while (isActive) {
                check(permitted())
                for (i in 0 until 8) protocol.event(inbound.tryReceive().getOrNull() ?: break)
                if (interrupt.getAndSet(false)) protocol.interrupt()
                val next = generation.get()
                if (next != microphone) {
                    device.listen(false)
                    protocol.mute(true)
                    microphone = next
                    offset = 0
                    level = 0
                    if (next % 2 == 0) {
                        device.listen(true)
                        protocol.mute(false)
                    }
                }
                if (!protocol.muted) {
                    val n = device.capture(block, offset)
                    check(n in 0..(block.size - offset) && n % 2 == 0)
                    offset += n
                    if (offset == block.size) {
                        if (microphone == generation.get()) protocol.input(block)
                        var peak = 0
                        for (i in 1 until block.size step 2) peak = maxOf(peak, kotlin.math.abs(block[i].toInt()))
                        level = maxOf(level, minOf(peak * 3, 100))
                        offset = 0
                    }
                }
                protocol.tick()
                val now = System.nanoTime()
                if (now - lastTick >= 100_000_000L || protocol.phase != last["voice"] || protocol.muted != last["muted"]) {
                    val frame = realtimeFrame(protocol.phase, level = level, muted = protocol.muted)
                    if (last != frame) emit(frame)
                    last = frame
                    level = 0
                    lastTick = now
                }
                delay(6)
            }
        } finally {
            reader.cancel()
            writer.cancel()
            generation.incrementAndGet()
            outbound.cancel()
            inbound.cancel()
            transport.close()
            runCatching { device.close() }
        }
    }
}
