package com.tanuki.agents

import com.tanuki.runtime.AgentPipe
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** 会话只属于发起调用的这一轮消息，不与其他助手共享服务器状态。配置通过管道发送。 */
internal class McpLink(private val pipe: AgentPipe, private val timeoutMs: Long = 20_000) : Closeable {
    private val input = pipe.input.buffered()
    private val closed = AtomicBoolean()
    private val usage = AtomicBoolean()
    private var initialized = false

    suspend fun open(server: String, active: () -> Boolean): JSONObject {
        check(!initialized)
        val response = exchange(JSONObject().put("type","open").put("server",JSONObject(server)),active)
        initialized = true
        return response
    }

    suspend fun call(name: String, args: JSONObject, active: () -> Boolean): JSONObject {
        check(initialized)
        return exchange(JSONObject().put("type","call").put("name",name).put("args",args),active)
    }

    private suspend fun exchange(message: JSONObject, active: () -> Boolean): JSONObject = withContext(Dispatchers.IO) {
        check(!closed.get() && usage.compareAndSet(false,true))
        // 原生管道读取可能阻塞，取消、超时或撤权都要从另一协程主动终止命令进程。
        val watching = AtomicBoolean(true)
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withTimeoutOrNull(timeoutMs) { while (isActive && active()) delay(120L) }
            } finally {
                if (watching.get()) this@McpLink.close()
            }
        }
        try {
            check(active() && !closed.get())
            if (!initialized) check(input.packet().getBoolean("ready"))
            check(active() && !closed.get())
            val data = (message.toString()+"\n").toByteArray()
            require(data.size < 131072)
            pipe.output.write(data)
            pipe.output.flush()
            val response = input.packet()
            check(active() && !closed.get() && response.optBoolean("ok"))
            response.getJSONObject("result")
        } catch (failure: Exception) {
            close()
            ensureActive()
            throw failure
        } finally {
            watching.set(false)
            watch.cancel()
            usage.set(false)
        }
    }

    private fun InputStream.packet(): JSONObject {
        val out = ByteArrayOutputStream()
        while (true) {
            val next = read()
            check(next >= 0 && out.size() < 1024*1024)
            if (next == 10) break
            out.write(next)
        }
        return JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString())
    }

    override fun close() {
        if (closed.compareAndSet(false,true)) pipe.close()
    }

    /** 正常结束先送 EOF，给远端会话 DELETE 和标准输入输出子进程清理留出时间。 */
    suspend fun finish() {
        if (!closed.compareAndSet(false,true)) return
        withContext(NonCancellable + Dispatchers.IO) {
            val guard = launch { delay(2300); pipe.close() }
            try {
                pipe.output.close()
                input.read()
            } catch (_: Exception) {
                // 另一端可以在收到 EOF 后立即退出。
            } finally {
                guard.cancel()
                pipe.close()
            }
        }
    }
}
