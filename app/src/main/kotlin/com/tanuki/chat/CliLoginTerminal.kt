package com.tanuki.chat

import com.tanuki.runtime.*
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 本机 CLI 授权使用单独的短时窗口。每次只允许一个，退出或换主机时销毁通道。 */
internal class CliLoginTerminal(
    private val runtime: RuntimeManager, messenger: BinaryMessenger
) : Closeable {
    private val channel = MethodChannel(messenger, "douya/cli-login")
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var active: Window? = null

    private class Window(val ticket: String) {
        lateinit var job: Job
        val stream = CompletableDeferred<AgentPipe>()
        val writer = Mutex()
        suspend fun send(data: JSONObject) = writer.withLock {
            val pipe = stream.await()
            withContext(Dispatchers.IO) {
                pipe.output.write((data.toString() + "\n").toByteArray())
                pipe.output.flush()
            }
        }
    }

    init {
        channel.setMethodCallHandler { call, result ->
            scope.launch {
                try {
                    val ticket = requireNotNull(call.argument<String>("ticket"))
                    require(ticket.length in 1..128)
                    val current = active?.takeIf { it.ticket == ticket }
                    when (call.method) {
                        "open" -> {
                            require(active == null && runtime.state.value.remote.usingPhone)
                            val program = AgentProgram.valueOf(requireNotNull(call.argument<String>("program")))
                            if (!program.allowsLoginTerminal) {
                                result.error("login", "此助手不支持登录终端，请在「账号与模型」选择模型", null)
                                return@launch
                            }
                            val init = dimensions(call)
                            val window = Window(ticket)
                            active = window
                            window.job = scope.launch { operate(window, program, init) }
                        }
                        "close" -> current?.job?.cancel()
                        "write" -> {
                            val input = requireNotNull(call.argument<String>("data"))
                            require(input.length in 1..8192)
                            checkNotNull(current).send(JSONObject().put("type", "write").put("data", input))
                        }
                        "resize" -> checkNotNull(current).send(dimensions(call))
                        else -> error("未知操作")
                    }
                    result.success(null)
                } catch (e: CancellationException) { throw e }
                catch (_: AgentMaintenanceBusy) { result.error(AgentMaintenanceBusy.CODE, null, null) }
                catch (_: Exception) { result.error("login", "请先在本机安装并关闭对应的 Agent 会话", null) }
            }
        }
    }

    private fun dimensions(call: MethodCall): JSONObject {
        fun size(name: String) = requireNotNull(call.argument<Int>(name)).coerceIn(1, 500)
        return JSONObject().put("type", call.method).put("cols", size("cols")).put("rows", size("rows"))
    }
    private suspend fun operate(window: Window, program: AgentProgram, init: JSONObject) {
        var success = false
        var blocked: AgentMaintenanceBusy? = null
        try {
            success = withTimeout(900000L) {
                val session = coroutineContext.job
                val watcher = launch {
                    runtime.state.first { !it.remote.usingPhone }
                    session.cancel()
                }
                try {
                    withContext(Dispatchers.IO) {
                        val pipe = runtime.openCliLogin(program)
                        runtime.rotateLogin(program)
                        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                            try { awaitCancellation() } finally { pipe.close() }
                        }
                        try {
                            // 终端布局可能已排队发送 resize，必须先提交 open 再允许其他写入。
                            pipe.output.write((init.toString() + "\n").toByteArray())
                            pipe.output.flush()
                            window.stream.complete(pipe)
                            val input = pipe.input.bufferedReader()
                            var result = false
                            while (isActive) {
                                val line = input.readLine() ?: break
                                require(line.length <= 524288)
                                val event = JSONObject(line)
                                if (event.has("ok")) { result = event.getBoolean("ok"); break }
                                val data = event.getString("data")
                                withContext(Dispatchers.Main) {
                                    if (active === window && runtime.state.value.remote.usingPhone) {
                                        channel.invokeMethod("output", mapOf("ticket" to window.ticket, "data" to data))
                                    }
                                }
                            }
                            result
                        } finally { closer.cancel() }
                    }
                } finally { watcher.cancel() }
            }
        } catch (busy: AgentMaintenanceBusy) {
            blocked = busy
        } catch (_: Exception) {
            // 登录输出可能包含授权链接，禁止回传异常正文。
        } finally {
            // 调整尺寸和输入可能正等待管道，先到达界面的回包也必须给出同一个固定原因。
            window.stream.completeExceptionally(blocked ?: IllegalStateException())
            if (active === window) {
                active = null
                channel.invokeMethod("exit", mapOf("ticket" to window.ticket, "ok" to success,
                    "issue" to if (blocked != null) AgentMaintenanceBusy.CODE else null))
            }
        }
    }

    override fun close() {
        active = null
        channel.setMethodCallHandler(null)
        scope.cancel()
    }
}
