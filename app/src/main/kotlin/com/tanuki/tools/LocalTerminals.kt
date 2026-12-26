package com.tanuki.tools

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.SshPty
import com.tanuki.runtime.finalStatus
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal typealias TerminalFeed = Channel<Map<String, Any?>>

// 只绑定标签、输入代次和显示连接。不保存屏幕、命令或标题。
internal data class TerminalStopSet(val revision: Long, val operations: Map<String, Long>)

/** 本机终端归工作区所有，SSH 终端归单个已绑定的页面所有。两者不共用标签表。 */
internal class LocalTerminals(
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val open: suspend (Int, Int) -> AgentPipe
) {
    constructor(scope: CoroutineScope, open: suspend () -> AgentPipe) : this(scope, { true }, { _, _ -> open() })

    @Volatile private var closed = false
    private val tabs = linkedMapOf<String, LocalTerminal>()
    private val creation = Mutex()
    private var revision = 0L

    @Synchronized internal fun stopSet(): TerminalStopSet? {
        if (creation.isLocked) return null
        return snapshotForStop()
    }

    private fun snapshotForStop(): TerminalStopSet? {
        if (closed || !current()) return null
        val operations = mutableMapOf<String,Long>()
        for (tab in tabs.values) {
            val operation = tab.stopOperation() ?: return null
            if (operation >= 0) operations[tab.id] = operation
        }
        return TerminalStopSet(revision, operations)
    }

    // 最多六个标签。同一次同步复核覆盖所有标签的输入、重连和关闭，不在这里等待进程退出。
    @Synchronized internal fun closeConfirmed(expected: TerminalStopSet, closeAgents: () -> Boolean): Boolean {
        if (!creation.tryLock()) return false
        try {
            val active = tabs.values.toList()
            fun checkAll(index: Int): Boolean {
                if (index < active.size) return synchronized(active[index]) { checkAll(index + 1) }
                if (expected != snapshotForStop() || !closeAgents()) return false
                expected.operations.keys.forEach(::close)
                return true
            }
            return checkAll(0)
        } finally { creation.unlock() }
    }

    @Synchronized fun list() = tabs.values.map { it.info() }
    @Synchronized fun find(id: String) = checkNotNull(tabs[terminalId(id)]) { "终端已关闭" }

    suspend fun create(cols: Int, rows: Int) = creation.withLock {
        check(!closed && current())
        check(list().size < 6) { "最多打开 6 个终端，请先关闭不用的标签" }
        scope.ensureActive()
        val size = dimensions(cols, rows)
        val pipe = open(size.getInt("cols"), size.getInt("rows"))
        try {
            currentCoroutineContext().ensureActive()
            synchronized(this) {
                scope.ensureActive()
                check(!closed && current())
                LocalTerminal(scope, pipe, cols, rows, current).also { tabs[it.id] = it; revision++ }
            }
        } catch (e: Throwable) {
            pipe.close()
            throw e
        }
    }

    fun close(id: String) {
        synchronized(this) { tabs.remove(terminalId(id))?.also { revision++ } }?.close()
    }

    fun closeAll() {
        val active = synchronized(this) {
            closed = true
            tabs.values.toList().also { tabs.clear() }
        }
        active.forEach { it.close() }
    }
}

/** 接收器使用一次性凭据。重连时只重放有限的屏幕输出，绝不重发输入或将内容写入诊断。 */
internal class LocalTerminal(
    private val scope: CoroutineScope, private val pipe: AgentPipe, cols: Int, rows: Int,
    private val pageCurrent: () -> Boolean = { true }
) : Closeable {
    val id = UUID.randomUUID().toString()
    private val ssh = pipe as? SshPty
    private var title = if (ssh != null) "SSH" else "Bash"
    private var size = dimensions(cols, rows)
    private val screen = TerminalSnapshot()
    private var current: TerminalFeed? = null
    // 输出结束或断开显示后，仍需辨别最后一次连接是否已被其他窗口替换。
    private var latest: TerminalFeed? = null
    private data class Request(val feed: TerminalFeed?, val frame: JSONObject)
    private val writes = Channel<Request>(128)
    // SSH 的尺寸确认可能等待网络，绝不能阻塞按键。抖动时只需最后的窗口尺寸。
    private val sizes = if (ssh != null) Channel<Request>(Channel.CONFLATED) else null
    @Volatile private var typedAt = 0L
    private val echoBudget = java.util.concurrent.atomic.AtomicInteger()
    private var operation = 0L
    @Synchronized internal fun stopOperation(): Long? = when {
        ssh != null -> null
        !running -> -1L
        outputEnded -> null
        else -> operation
    }

    private var running = true
    @Volatile private var outputEnded = false
    private var exitCode: Int? = null
    private val reader: Job
    private val writer: Job
    private val resizer: Job?

    init {
        if (ssh == null) check(writes.trySend(Request(null, dimensions(cols, rows).put("type","open"))).isSuccess)
        resizer = sizes?.let { queue ->
            scope.launch(Dispatchers.IO) {
                try {
                    for ((feed, frame) in queue) if (maySend(feed)) {
                        ssh!!.resize(frame.getInt("cols"), frame.getInt("rows"))
                    }
                } catch (_: java.io.IOException) { pipe.close() }
            }
        }
        writer = scope.launch(Dispatchers.IO) {
            try {
                for ((feed, frame) in writes) {
                    val data = if (ssh == null) frame.toString() + "\n" else {
                        // 已入队但尚未发送的输入仍属于旧页面、旧连接、旧显示凭据。
                        if (!maySend(feed)) continue
                        frame.getString("data")
                    }
                    pipe.output.write(data.toByteArray())
                    pipe.output.flush()
                }
            } catch (_: java.io.IOException) { pipe.close() }
        }
        reader = scope.launch(Dispatchers.IO) {
            val output = TerminalOutput(this) { emit(it) }
            var code: Int? = null
            try {
                pipe.input.bufferedReader(Charsets.UTF_8).use { input ->
                    val buffer = if (ssh != null) CharArray(8192) else null
                    while (isActive) {
                        val text = if (buffer != null) {
                            // 直接读取提示符与控制序列，不等换行。拆包时代理对必须一起交给显示层。
                            val n = input.read(buffer)
                            if (n < 0) {
                                outputEnded = true
                                output.flush()
                                code = ssh?.finalStatus()
                                break
                            }
                            if (n > 0 && buffer[n-1].isHighSurrogate()) {
                                val next = input.read()
                                String(buffer, 0, n) + if (next < 0) "\uFFFD" else next.toChar()
                            } else String(buffer, 0, n)
                        } else {
                            val line = input.readLine() ?: break
                            check(line.length < 256 * 1024)
                            val event = JSONObject(line)
                            if (event.has("ok")) {
                                code = event.optInt("exit", if (event.getBoolean("ok")) 0 else 1)
                                break
                            }
                            event.getString("data")
                        }
                        // 提示符、回显与命令结果可能分多次抵达。仅在输入后短暂直发少量文字。
                        val echo = echoBudget.get() > 0 && System.nanoTime() - typedAt in 0L..120_000_000L &&
                            echoBudget.getAndAdd(-text.length) > 0
                        output.append(text, immediate = echo)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                // 读取抛错也可能已收到服务端的终态，缺失时保持未知。
                code = ssh?.exitCode
            } finally {
                withContext(NonCancellable) {
                    output.flush()
                    val last = finish(code)
                    try {
                        writes.cancel()
                        writer.cancel()
                        sizes?.cancel()
                        resizer?.cancel()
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
        "cwd" to (if (ssh == null) "/workspaces" else ""), "cols" to size.getInt("cols"), "rows" to size.getInt("rows"),
        "exitCode" to exitCode
    )

    @Synchronized fun rename(value: String) {
        require(value.isNotBlank() && value.length <= 120 && value.none(Char::isISOControl))
        title = value
        operation++
    }

    @Synchronized fun attach(): TerminalFeed {
        operation++
        current?.cancel()
        // 本机只在等待显示回执的一批之后预读一批。长日志把队列塞满时，
        // 让 PTY 生产者尽早减速，输入和窗口控制仍走独立通道。SSH 保留原网络缓冲。
        val feed = Channel<Map<String,Any?>>(if (ssh == null) 2 else 32)
        latest = feed
        check(feed.trySend(mapOf("type" to "snapshot", "info" to info(), "screen" to screen.snapshot(),
            "writable" to (running && !outputEnded))).isSuccess)
        if (running) current = feed else feed.close()
        return feed
    }

    // 后台显示超时立即收回输入权，已被替换的连接无权暂停新接收器。
    @Synchronized fun pauseDisplay(previous: TerminalFeed): Boolean {
        if (previous !== latest) return false
        operation++
        current = null
        return true
    }

    // 核对归属与换发接收器必须在同一把锁内。原进程已结束时只返回最后的只读快照。
    @Synchronized fun resumeDisplay(previous: TerminalFeed): TerminalFeed {
        check(previous === latest && current == null) { "终端已被其他窗口接管" }
        return attach()
    }

    @Synchronized fun write(feed: TerminalFeed, data: String) {
        require(data.isNotEmpty() && data.toByteArray().size <= 4096)
        typedAt = System.nanoTime()
        echoBudget.set(1024)
        enqueue(feed, JSONObject().put("type","write").put("data",data))
        operation++
    }

    @Synchronized fun resize(feed: TerminalFeed, cols: Int, rows: Int) {
        val value = dimensions(cols, rows)
        enqueue(feed, value.put("type","resize"), sizes ?: writes)
        size = value
        operation++
    }

    @Synchronized private fun maySend(feed: TerminalFeed?) =
        feed != null && current === feed && running && !outputEnded && pageCurrent()

    private fun enqueue(feed: TerminalFeed, request: JSONObject, queue: Channel<Request> = writes) {
        check(maySend(feed) && queue.trySend(Request(feed, request)).isSuccess) { "请重新连接终端" }
    }

    private suspend fun emit(frame: Map<String,Any?>) {
        val feed = synchronized(this) {
            if (!running) return
            screen.append(frame["data"] as String)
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
        synchronized(this) {
            screen.clear()
            latest = null
            finish(exitCode)?.let { it.trySend(exited()); it.close() }
        }
        reader.cancel()
        writer.cancel()
        resizer?.cancel()
        pipe.close()
    }
}
