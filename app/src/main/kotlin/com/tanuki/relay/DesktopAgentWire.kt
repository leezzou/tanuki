package com.tanuki.relay

import com.tanuki.web.DshWebSocketClient
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 已在本机阻止写入，对端没有收到本次指令；不得按网络错误断开或自动重试。 */
internal class DesktopWriteSkipped(val op: String) : Exception()

/**
 * 独立对接 DSH Go agent-host v1，参考
 * https://github.com/ccch1mneyyy/dsh-Go 的 runtime/agent-host/lib/agents/{routes,commands}.js。
 * 只通过已配对的 agents 服务传送固定路径和有限操作，无任意转发、自动重连或重发。
 */
internal class DesktopAgentWire(
    private val tunnel: DesktopTunnel,
    private val push: (JSONObject) -> Unit,
    private val stopped: (String) -> Unit
) : DshWebSocketClient.Listener {
    private class Pending(
        val accept: (JSONObject) -> Unit,
        val done: CompletableDeferred<Unit> = CompletableDeferred()
    )

    private val lock = Any()
    private val pending = mutableMapOf<Long,Pending>()
    // 先发布关闭原因。断开底层连接会同时唤醒读线程和写线程，不能让随后的通用断线覆盖原始原因。
    private val stopReason = AtomicReference<String?>()
    private val closed get() = stopReason.get() != null
    private val ready = CompletableDeferred<Unit>()
    private var counter = 0L
    private val socket = DshWebSocketClient(this,socketFactory = {
        tunnel.pipe("agents",80).also {
            stopReason.get()?.let { reason -> it.close(); throw PairProblem(reason) }
        }
    })

    private suspend fun bounded(timeout: Long, block: suspend () -> Unit) {
        try {
            withTimeoutOrNull(timeout) { block() } ?: throw PairProblem("电脑响应超时，请在电脑上核对结果")
        } catch (e: DesktopWriteSkipped) {
            throw e
        } catch (e: CancellationException) {
            stop(DISCONNECTED)
            throw e
        } catch (e: PairProblem) {
            stop(e.message ?: DISCONNECTED)
            throw e
        } catch (_: Exception) {
            stop(DISCONNECTED)
            throw PairProblem(stopReason.get() ?: DISCONNECTED)
        }
    }

    suspend fun connect() = bounded(15000) {
        desktopIo({ stop(DISCONNECTED) }) {
            socket.connect("http://127.0.0.1:80",tunnel.agentsCookie(),"/dsh-go/v1/agent-backends/channel")
        }
        ready.await()
    }

    suspend fun call(
        op: String, args: JSONObject, timeout: Long = 30000,
        beforeWrite: (() -> Boolean)? = null, accept: (JSONObject) -> Unit = {}
    ) = bounded(timeout) {
        require(op in setOf("open","attach","submit","capabilities","cancel","permission","question","close"))
        require(!args.has("id") && !args.has("op"))
        // 禁止通过 open 恢复已退出的进程，上游可能为此驱逐其他会话。
        if (op == "open") require(args.objectAt("target").opt("kind") == "create")
        if (op == "attach") {
            args.fields("key","feed")
            require(!args.has("feed") || args.opt("feed") == true)
        }
        val waiter = Pending(accept)
        val id = synchronized(lock) {
            check(!closed && ready.isCompleted && pending.size < 4)
            (++counter).also { pending[it] = waiter }
        }
        val sent = desktopIo({ stop(DISCONNECTED) }) {
            val message = args.put("op",op).put("id",id).toString()
            check(!closed && tunnel.usable())
            // 切换 IO 线程、核实电脑归属和编码消息期间可能有新推送。写入前最后一次同步核对，
            // 不在锁内等待网络。v1 不支持跨端原子提交，写入后的结果仍以电脑回执为准。
            if (beforeWrite?.invoke() == false) false else {
                check(!closed && socket.sendText(message))
                true
            }
        }
        if (!sent) {
            synchronized(lock) { pending.remove(id) }
            throw DesktopWriteSkipped(op)
        }
        waiter.done.await()
    }

    override fun onOpen() = Unit
    override fun onClosed(reason: String?) = stop(DISCONNECTED)
    override fun onFailure(message: String) = stop(DISCONNECTED)

    override fun onText(text: String) {
        if (closed) return
        try {
            val frame = PairJson.parse(text,1048576,32)
            if (!ready.isCompleted) {
                require(frame.opt("op") == "ready" && frame.number("v") == 1L && !frame.has("id"))
                ready.complete(Unit)
            } else if (frame.has("id")) {
                require(!frame.has("op"))
                val id = frame.number("id")
                val waiter = synchronized(lock) { checkNotNull(pending[id]) }
                pairRequire(frame.opt("ok") == true,"电脑未确认操作，请在电脑上核对会话和授权")
                // 必须在处理下一批推送前应用 open 的快照，不能让等待中的协程去竞速。
                waiter.accept(frame.objectAt("result"))
                synchronized(lock) { pending.remove(id) }
                waiter.done.complete(Unit)
            } else {
                push(frame)
            }
        } catch (error: Exception) {
            stop((error as? PairProblem)?.message ?: "电脑会话状态无法确认，已停止本次连接")
        }
    }

    fun stop(reason: String = DISCONNECTED) {
        if (!stopReason.compareAndSet(null,reason)) return
        val waiters = synchronized(lock) { pending.values.toList().also { pending.clear() } }
        // 一次连接只服务这一场聊天。先关闭专属隧道的底层套接字和全部流，解除 TCP 写入及
        // 流量窗口等待。否则 WebSocket.close 仍会在取消方的线程上等待发送者持有的写锁。
        tunnel.close()
        socket.close()
        try {
            stopped(reason)
        } finally {
            ready.completeExceptionally(PairProblem(reason))
            waiters.forEach { it.done.completeExceptionally(PairProblem(reason)) }
        }
    }

    private companion object {
        const val DISCONNECTED = "连接已断开，电脑任务可能仍在运行，请在电脑上确认"
    }
}
