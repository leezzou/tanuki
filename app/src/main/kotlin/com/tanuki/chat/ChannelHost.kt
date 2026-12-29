package com.tanuki.chat

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.os.SystemClock
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 只在内存保留短时、单次、绑定模型的调用许可。账号凭据始终由官方 DSH 持有。 */
internal class ChannelPasses(private val now: () -> Long) {
    private data class Pass(val host: String, val provider: String, val model: String, val until: Long)
    private val active = mutableMapOf<String, Pass>()

    @Synchronized fun issue(host: String, provider: String, model: String): String {
        val time = now()
        active.entries.removeAll { it.value.until <= time }
        require(active.size < 128 && ChannelAccess.valid(model))
        val key = UUID.randomUUID().toString()
        active[key] = Pass(host, provider, model, time + 15_000)
        return key
    }

    @Synchronized fun consume(host: String, key: String, model: String): String? {
        val p = active.remove(key) ?: return null
        return p.provider.takeIf { p.host == host && p.model == model && p.until > now() }
    }
}

/** 本机引擎向同 UID 的宿主登记抽象套接字，不开放 TCP 管理端口。 */
internal object ChannelHost {
    private val current = MutableStateFlow("")
    private val passes = ChannelPasses(SystemClock::elapsedRealtime)
    private val slots = Semaphore(12)
    fun refreshPlans() = PlanPort.refresh()
    private val addressPattern = Regex("douya-llm-[a-f0-9-]{36}")
    val address: String by lazy {
        val name = "douya-host-${UUID.randomUUID()}"
        val listener = LocalServerSocket(name)
        thread(isDaemon = true, name = "douya-llm") {
            while (true) {
                val socket = try { listener.accept() } catch (_: Exception) { break }
                if (!slots.tryAcquire()) {
                    runCatching { socket.close() }
                    continue
                }
                thread(isDaemon = true, name = "douya-host") {
                    try { socket.use(::serve) } catch (_: Exception) {
                        // 连接关闭即收回权限，不回显线路上的数据。
                    } finally { slots.release() }
                }
            }
        }
        name
    }

    suspend fun ready(timeout: Long): Boolean =
        withTimeoutOrNull(timeout) { current.first { it.isNotBlank() } } != null

    fun grant(provider: String, model: String): JSONObject {
        val host = current.value
        require(host.isNotBlank() && (provider in ChannelAccess.accounts || provider.matches(Regex("douya-[a-z0-9-]{1,64}"))))
        return JSONObject().put("provider","dsh").put("address",host)
            .put("ticket",passes.issue(host,provider,model))
    }

    private fun serve(socket: LocalSocket) {
        require(socket.peerCredentials.uid == Process.myUid())
        socket.soTimeout = 15_000
        val input = socket.inputStream.buffered()
        val host = input.record()
        if (host.startsWith("plan ")) return PlanPort.serve(socket,host,input)
        if (host.startsWith("key ")) return KeyPort.serve(socket,host,input)
        require(host.matches(addressPattern))
        val peer=PlanPort.Peer(host,socket)
        socket.soTimeout = 0
        current.value = host
        try {
            PlanPort.connected(peer)
            while (true) {
                val request = input.record().split(' ',limit=2)
                require(request.size == 2 && request[0].matches(Regex("[a-f0-9-]{36}")))
                val provider = passes.consume(host,request[0],request[1]).takeIf { current.value == host }
                peer.reply("${request[0]} ${provider ?: "-"}")
            }
        } finally {
            PlanPort.disconnected(peer)
            current.compareAndSet(host,"")
        }
    }

    private fun InputStream.record(): String = buildString {
        while (length < 256) {
            val value = read()
            if (value == 10) return@buildString
            require(value in 32..126)
            append(value.toChar())
        }
        error("invalid_request")
    }
}
