package com.tanuki.agents

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** 每个 CLI 有独立的标准管道，密钥只在本机首帧发送，禁止作为进程参数或错误内容回传。 */
internal class CliSession(
    private val program: AgentProgram, private val pipe: AgentPipe,
    private val remote: Boolean,
    private val authorize: (suspend () -> JSONObject)? = null,
    private val tools: DeviceTools? = null,
    private val verifyTools: (suspend () -> Boolean)? = null,
    private val emit: suspend (Map<String, Any?>) -> Unit
) : Closeable {
    internal class Failure(message: String) : IllegalStateException(message)
    companion object {
        const val AGY_VERSION = "请在豆芽中安装或更新官方 Antigravity CLI 至 1.6.4 或更高版本，再重新检测"
    }

    private val agy get() = program == AgentProgram.ANTIGRAVITY
    private suspend fun allowedTools(): Boolean {
        if (agy && (remote || authorize == null || verifyTools == null)) return false
        return verifyTools?.invoke() ?: true
    }
    private fun agyVersion(frame: JSONObject) = agy && !remote && authorize != null &&
        frame.optString("type") == "error" && frame.optString("reason") == "agyVersion"
    private val closed = AtomicBoolean()
    private val waiting = AtomicBoolean()
    private val stopping = AtomicBoolean()
    @Volatile private var permitted: Set<String> = emptySet()
    private val commands = Mutex()
    @Volatile private var ready = false

    @Synchronized private fun write(data: JSONObject) {
        check(!closed.get())
        pipe.output.write((data.toString() + "\n").toByteArray())
        pipe.output.flush()
    }
    // 先在调用方排队，再切 IO 写管道。紧随发送的停止不能越过发送，也不能被当作空闲操作。
    suspend fun prompt(text: String, trustWorkspace: Boolean = false) = commands.withLock {
        require(!trustWorkspace || (!remote && program == AgentProgram.GEMINI))
        require(text.isNotBlank() && text.length <= 64000)
        check(ready && waiting.compareAndSet(false, true))
        try {
            stopping.set(false)
            permitted = if (remote || tools == null || !allowedTools()) emptySet() else tools.beginTurn()
            val frame = JSONObject().put("type", "prompt").put("text", text)
            if (permitted.isNotEmpty()) frame.put("deviceTools", org.json.JSONArray(permitted))
            if (trustWorkspace) frame.put("trustWorkspace", true)
            withContext(Dispatchers.IO) { write(frame) }
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { close() }
            throw e
        }
    }

    suspend fun cancel() = commands.withLock {
        if (waiting.get()) {
            stopping.set(true)
            withContext(Dispatchers.IO) { write(JSONObject().put("type", "cancel")) }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) pipe.close()
    }

    suspend fun run(config: JSONObject = JSONObject()) = withContext(Dispatchers.IO) {
        require((authorize != null) == config.optBoolean("managed"))
        require(!remote || (authorize == null && tools == null))
        if (agy) {
            require(listOf("apiKey","baseUrl","noAuth","provider").none(config::has))
            if (authorize == null) require(!config.has("model") && !config.has("profileRevision"))
            else {
                val model = config.optString("model")
                val revision = config.optString("profileRevision")
                require(model.isNotBlank() && revision.substringBefore('|').isNotBlank() && revision.substringAfter('|', "") == model)
            }
        }
        require(!remote || config.keys().asSequence().all { it == "history" || it == "sessionId" })
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { close() }
        }
        val timer = launch { delay(45_000); if (!ready) close() }
        try {
            write(config.put("type", "init"))
            val stream = pipe.input.buffered()
            var authorized = false
            while (isActive && !closed.get()) {
                val line = stream.readLineBounded(1024 * 1024)
                if (!ready && line == "START") throw Failure("请在主机上安装 Node.js")
                val frame = parse(line)
                val kind = frame.getString("type")
                if (!ready) {
                    if (agyVersion(frame)) throw Failure(AGY_VERSION)
                    if (kind != "ready") throw Failure("无法启动 ${program.title}，请先检测或安装官方 CLI")
                    ready = true
                    timer.cancel()
                    emit(mapOf("type" to "ready"))
                    continue
                }
                check(waiting.get())
                when (kind) {
                    "device" -> device(frame, authorize == null || authorized)
                    "channel" -> {
                        check(!remote && authorize != null)
                        val request = frame.getString("request")
                        check(request.matches(Regex("[a-f0-9-]{36}")))
                        val route = try {
                            if (stopping.get()) null else authorize.invoke()
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        // 查密钥时允许用户立即停止。与停止串行提交，不能把迟到的许可交给已取消的回合。
                        val granted = commands.withLock {
                            val access = route?.takeIf { !stopping.get() } ?: JSONObject.NULL
                            write(JSONObject().put("type","access").put("request",request).put("route",access))
                            access !== JSONObject.NULL
                        }
                        if (!granted) permitted = emptySet()
                        // 只通知第一次有效授权，绝不把临时凭据发给聊天界面。
                        if (!authorized && granted) {
                            authorized = true
                            emit(mapOf("type" to "authorized"))
                        }
                    }
                    "text" -> emit(mapOf("type" to "chunk", "text" to frame.getString("text")))
                    "session" -> {
                        val id = frame.getString("id")
                        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,199}")))
                        emit(mapOf("type" to kind, "id" to id))
                    }
                    "tool" -> emit(mapOf("type" to kind, "callId" to frame.getString("callId").take(100),
                        "name" to frame.optString("name").take(80), "status" to frame.optString("status").take(24)))
                    "error", "done" -> {
                        val limited = !remote && kind == "error" && !authorized && program == AgentProgram.CLAUDE &&
                            frame.optString("reason") == "workspaceProc"
                        authorized = false
                        permitted = emptySet()
                        tools?.finishTurn()
                        waiting.set(false)
                        val reason = frame.optString("reason")
                        val gemini = program == AgentProgram.GEMINI && kind == "error"
                        val request = gemini && !remote && reason == "workspaceTrust"
                        val message = when {
                            agyVersion(frame) -> AGY_VERSION
                            !remote && authorize != null && reason == "channel" ->
                                "此渠道不可用，请检查账号、模型和可见范围"
                            limited -> "Claude Code 无法打开工作区，当前环境缺少进程目录。请在设置 → 运行环境选择免 Root 方式"
                            request -> "Gemini 需要确认本机工作区的信任设置"
                            gemini && reason in setOf("workspaceTrust", "workspaceDenied") ->
                                "请在${if (remote) "远程主机" else "本机"}终端运行 gemini，检查目录信任设置"
                            else -> "本轮未完成，请检查 ${program.title} 的登录、模型或网络"
                        }
                        emit(mapOf("type" to kind, "reason" to when {
                            agyVersion(frame) -> "agyVersion"
                            limited -> "workspaceProc"
                            request -> "workspaceTrust"
                            !remote && authorize != null && reason == "channel" -> reason
                            reason == "cancelled" -> reason
                            else -> ""
                        }, "message" to message))
                    }
                    else -> throw Failure("CLI 消息格式无效")
                }
            }
        } catch (error: Exception) {
            // 主动停止时 close 会唤醒阻塞读取。保留原取消原因，不能把 EOF 当成新故障。
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            timer.cancel()
            closer.cancel()
            tools?.finishTurn()
        }
    }
    /** 回包只交还原请求，不进入聊天、历史、诊断或模型渠道。截图分段转交，允许取消打断。 */
    private suspend fun device(frame: JSONObject, authorized: Boolean) {
        check(!remote && tools != null)
        val request = frame.getString("request")
        require(request.matches(Regex("[a-f0-9-]{36}")))
        val name = frame.getString("tool")
        val method = frame.getString("method")
        val params = frame.getJSONObject("params")
        val job = currentCoroutineContext().job
        fun alive() = job.isActive && !closed.get() && waiting.get() && !stopping.get() &&
            name in permitted && name in tools.names()
        fun response() = JSONObject().put("type", "deviceResult").put("request", request)
        fun reject() = write(response().put("denied", true))
        if (!authorized || params.toString().toByteArray().size > 65536 || !alive() || !allowedTools()) return reject()
        val result = tools.invoke(name, method, params, ::alive)
        val bytes = result.toString().toByteArray()
        if (bytes.size > 12 * 1024 * 1024 || !allowedTools()) return reject()
        var start = 0
        while (start < bytes.size) {
            if (!alive()) return reject()
            val end = minOf(bytes.size, start + 49152)
            val data = java.util.Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end))
            write(response().put("chunk", data).put("last", end == bytes.size))
            start = end
        }
    }

    private fun InputStream.readLineBounded(limit: Int): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val byte = read()
            if (byte < 0) throw Failure("${program.title} 已断开，请检查官方 CLI 是否已安装并登录")
            if (byte == '\n'.code) break
            if (out.size() >= limit) throw Failure("CLI 行长度超限")
            out.write(byte)
        }
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString().removeSuffix("\r")
    }

    private fun parse(line: String): JSONObject {
        // Android JSONTokener 递归解析；在进入解析器前限制嵌套深度。
        var depth = 0
        var quote = false
        var escaped = false
        for (c in line) when {
            escaped -> escaped = false
            quote && c == '\\' -> escaped = true
            c == '"' -> quote = !quote
            quote -> Unit
            c == '[' || c == '{' -> if (++depth > 64) throw Failure("CLI 消息嵌套过深")
            c == ']' || c == '}' -> if (--depth < 0) throw Failure("CLI 消息格式无效")
            c == '\'' || c == '/' || c == '#' || c == '\u0000' -> throw Failure("CLI 消息格式无效")
        }
        val tokener = JSONTokener(line)
        val frame = tokener.nextValue()
        if (frame !is JSONObject || tokener.nextClean() != '\u0000') throw Failure("CLI 消息格式无效")
        return frame
    }

}
