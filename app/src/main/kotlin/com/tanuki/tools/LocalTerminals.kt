package com.tanuki.tools

import com.tanuki.runtime.AgentPipe
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal typealias TerminalFeed = Channel<Map<String, Any?>>

/** 属于本机工作区。页面关闭只断开显示，用户结束标签才会关闭管道。 */
internal class LocalTerminals(
    private val scope: CoroutineScope,
    private val open: suspend () -> AgentPipe
) {
    private val tabs = linkedMapOf<String, LocalTerminal>()
    private val creation = Mutex()

    @Synchronized fun list() = tabs.values.map { it.info() }
    @Synchronized fun find(id: String) = checkNotNull(tabs[terminalId(id)]) { "终端已关闭" }

    suspend fun create(cols: Int, rows: Int) = creation.withLock {
        check(list().size < 6) { "最多打开 6 个本机终端，请先关闭不用的标签" }
        scope.ensureActive()
        val pipe = open()
        try {
            currentCoroutineContext().ensureActive()
            val tab = LocalTerminal(scope, pipe, cols, rows)
            synchronized(this) { tabs[tab.id] = tab }
            tab
        } catch (e: Throwable) {
            pipe.close()
            throw e
        }
    }

    fun close(id: String) {
        synchronized(this) { tabs.remove(terminalId(id)) }?.close()
    }
}

/** 接收器使用一次性凭据。重连时只重放有限的屏幕输出，绝不重发输入或将内容写入诊断。 */
internal class LocalTerminal(
    private val scope: CoroutineScope, private val pipe: AgentPipe, cols: Int, rows: Int
) : Closeable {
    val id = UUID.randomUUID().toString()
    private var title = "Bash"
    private var size = dimensions(cols, rows)
    private val screen = StringBuilder()
    private var current: TerminalFeed? = null
    private val writes = Channel<JSONObject>(128)
    @Volatile private var typedAt = 0L
    private val echoBudget = java.util.concurrent.atomic.AtomicInteger()
    private var running = true
    private var exitCode: Int? = null
    private val reader: Job
    private val writer: Job

    init {
        check(writes.trySend(dimensions(cols, rows).put("type","open")).isSuccess)
        writer = scope.launch(Dispatchers.IO) {
            try {
                for (frame in writes) {
                    pipe.output.write((frame.toString() + "\n").toByteArray())
                    pipe.output.flush()
                }
            } catch (_: java.io.IOException) { pipe.close() }
        }
        reader = scope.launch(Dispatchers.IO) {
            val output = TerminalOutput(this) { emit(it) }
            var code: Int? = null
            try {
                pipe.input.bufferedReader(Charsets.UTF_8).use { input ->
                    while (isActive) {
                        val line = input.readLine() ?: break
                        check(line.length < 256 * 1024)
                        val event = JSONObject(line)
                        if (event.has("ok")) {
                            code = event.optInt("exit", if (event.getBoolean("ok")) 0 else 1)
                            break
                        }
                        val text = event.getString("data")
                        output.append(text)
                        // 提示符、回显与命令结果可能分多次抵达。仅在输入后短暂直发少量文字。
                        if (echoBudget.get() > 0 && System.nanoTime() - typedAt in 0L..120_000_000L &&
                            echoBudget.getAndAdd(-text.length) > 0) output.flush()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // 管道意外断开时保留已收到的输出和未知退出状态。
            } finally {
                withContext(NonCancellable) {
                    output.flush()
                    val last = finish(code)
                    try {
                        writes.cancel()
                        writer.cancel()
                        pipe.close()
                    } finally {
                        if (last != null) {
                            try { deliver(last, exited()) } finally { last.close() }
                        }
                    }
                }
            }
        }
    }

    @Synchronized fun info(): Map<String,Any?> = mapOf(
        "id" to id, "title" to title, "state" to if (running) "running" else "exited",
        "cwd" to "/workspaces", "cols" to size.getInt("cols"), "rows" to size.getInt("rows"),
        "exitCode" to exitCode
    )

    @Synchronized fun rename(value: String) {
        require(value.isNotBlank() && value.length <= 120 && value.none(Char::isISOControl))
        title = value
    }

    @Synchronized fun attach(): TerminalFeed {
        current?.cancel()
        val feed = Channel<Map<String,Any?>>(32)
        check(feed.trySend(mapOf("type" to "snapshot", "info" to info(), "screen" to screen.toString(),
            "writable" to running)).isSuccess)
        if (running) current = feed else feed.close()
        return feed
    }

    @Synchronized fun write(feed: TerminalFeed, data: String) {
        require(data.isNotEmpty() && data.toByteArray().size <= 4096)
        typedAt = System.nanoTime()
        echoBudget.set(1024)
        enqueue(feed, JSONObject().put("type","write").put("data",data))
    }

    @Synchronized fun resize(feed: TerminalFeed, cols: Int, rows: Int) {
        val value = dimensions(cols, rows)
        enqueue(feed, value.put("type","resize"))
        size = value
    }

    private fun enqueue(feed: TerminalFeed, request: JSONObject) {
        check(current === feed && running && writes.trySend(request).isSuccess) { "请重新连接终端" }
    }

    private suspend fun emit(frame: Map<String,Any?>) {
        val feed = synchronized(this) {
            if (!running) return
            screen.append(frame["data"] as String)
            val excess = screen.length - 65536
            if (excess > 0) {
                val offset = if (screen[excess].isLowSurrogate()) excess + 1 else excess
                screen.delete(0, offset)
            }
            current
        } ?: return
        deliver(feed, frame)
    }

    // 等待显示端腾出位置时不能持锁阻塞输入、切换或关闭。短暂停顿向 PTY 施加背压，
    // 长时间无读者只断开该接收器；读取进程继续保留有限快照，重连不补发任何输入。
    private suspend fun deliver(feed: TerminalFeed, frame: Map<String,Any?>) {
        if (feed.trySend(frame).isSuccess) return
        try {
            if (withTimeoutOrNull(3000) { feed.send(frame) } != null) return
        } catch (_: ClosedSendChannelException) {
            // 连接已被替换。
        } catch (_: CancellationException) {
            // 通道被页面取消不能连带关闭 PTY；读取协程本身被取消则正常退出。
            currentCoroutineContext().ensureActive()
        }
        synchronized(this) {
            if (current === feed) current = null
            feed.close()
        }
    }

    @Synchronized private fun finish(code: Int?): TerminalFeed? {
        if (!running) return null
        running = false
        exitCode = code
        return current.also { current = null }
    }

    private fun exited() = mapOf("type" to "state", "info" to info(), "writable" to false)

    override fun close() {
        reader.cancel()
        writer.cancel()
        pipe.close()
        synchronized(this) {
            screen.clear()
            finish(exitCode)?.let { it.trySend(exited()); it.close() }
        }
    }
}
