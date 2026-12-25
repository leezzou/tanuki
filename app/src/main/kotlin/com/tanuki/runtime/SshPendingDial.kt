package com.tanuki.runtime

import java.net.Socket
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers

/** 每次未提交的连接只拥有自己的套接字，取消时不能触碰正在工作的旧隧道。 */
internal class SshPendingDial : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SshPendingDial>

    private val pending = mutableSetOf<Socket>()
    private var closed = false

    @Synchronized fun ensureOpen() {
        if (closed) throw CancellationException("已取消连接")
    }

    /** 登记前后都允许取消，包括 DNS 查询、认证、TLS 中继配对和 SSH 握手。 */
    fun register(socket: Socket) {
        synchronized(this) {
            if (!closed) {
                pending += socket
                return
            }
        }
        runCatching { socket.close() }
        throw CancellationException("已取消连接")
    }

    fun cancel() {
        val sockets = synchronized(this) {
            closed = true
            pending.toList().also { pending.clear() }
        }
        // TLS 关闭可能涉及写操作，不能让主线程等待网络退出。
        if (sockets.isNotEmpty()) Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            sockets.forEach { runCatching { it.close() } }
        }
    }
}
