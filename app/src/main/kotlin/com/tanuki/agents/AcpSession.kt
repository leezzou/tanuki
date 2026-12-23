package com.tanuki.agents

import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** ACP v1。每个实例只使用一条独立的标准输入输出管道和一个由对端分配的会话。 */
class AcpSession(
    private val program: AgentProgram,
    private val pipe: AgentPipe,
    private val remote: Boolean,
    private val emit: (Map<String, Any?>) -> Unit
) : Closeable {
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val mutex = Mutex()
    private var cwd = "/workspaces"
    private var session: String? = null
    private var sequence = 0L
    private var waiting = false
    private var cancelling = false
    private val approvals = mutableMapOf<String, Approval>()
    private val names = linkedMapOf<String, String>()

    // 仅允许本类生成的本地化错误传给界面，外部响应的 message 不得拼入。
    internal class Failure(message: String) : IllegalStateException(message)
    private class Approval(val wireId: Any, val options: Set<String>)

    suspend fun run() = withContext(Dispatchers.IO) {
        check(started.compareAndSet(false, true)) { "此 Agent 已启动" }
        if (closed.get()) return@withContext
        val timeout = AtomicBoolean()
        val timer = launch {
            delay(45_000L)
            timeout.set(true)
            runCatching { pipe.close() }
        }
        try {
            val input = pipe.input.buffered()
            if (remote) {
                cwd = input.readLineBounded(4096)
                if (!cwd.startsWith('/') || cwd.any { it.isISOControl() }) throw Failure("SSH 工作目录无效")
            }
            mutex.withLock {
                request("initialize", JSONObject().put("protocolVersion", 1).put("clientCapabilities", JSONObject()))
            }
            while (!closed.get()) {
                val frame = parse(input.readLineBounded(MAX_FRAME))
                mutex.withLock {
                    if (!closed.get()) {
                        dispatch(frame)
                        if (session != null) timer.cancel()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!closed.get()) throw when {
                timeout.get() -> Failure("${program.title} 启动超时，请检查适配器和登录状态")
                e is Failure -> e
                session == null -> Failure("${program.title} 未就绪，请检查 ACP v1 兼容性、安装和登录状态")
                else -> Failure("${program.title} 协议异常或连接中断")
            }
        } finally {
            timer.cancel()
            close()
        }
    }

    suspend fun prompt(text: String) = withContext(Dispatchers.IO) {
        require(text.isNotBlank() && text.length <= 64000) { "消息为空或过长" }
        mutex.withLock {
            check(session != null && !waiting && !closed.get()) { "Agent 未就绪或正在回复" }
            val content = JSONObject().put("type", "text").put("text", text)
            names.clear()
            cancelling = false
            request("session/prompt", JSONObject().put("sessionId", session).put("prompt", JSONArray().put(content)))
        }
    }

    suspend fun cancel() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (session != null && waiting && !cancelling && !closed.get()) {
                cancelling = true
                write(JSONObject().put("method", "session/cancel").put("params", JSONObject().put("sessionId", session)))
                cancelApprovals()
            }
        }
    }

    suspend fun permission(request: String, option: String?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val pending = checkNotNull(approvals[request]) { "授权已过期" }
            require(option == null || option in pending.options) { "无效授权选项" }
            check(!closed.get() && waiting && !cancelling) { "授权已过期" }
            approvals.remove(request)
            reply(pending.wireId, option)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) runCatching { pipe.close() }
    }

    // 所有管道写入与会话状态变化在同一互斥锁下完成。阻塞读永远不持锁。
    private fun request(method: String, params: JSONObject) {
        waiting = true
        write(JSONObject().put("id", ++sequence).put("method", method).put("params", params))
    }

    private fun write(frame: JSONObject) {
        val bytes = (frame.put("jsonrpc", "2.0").toString() + "\n").toByteArray()
        if (bytes.size > MAX_FRAME) throw Failure("ACP 请求过长")
        try {
            pipe.output.write(bytes)
            pipe.output.flush()
        } catch (_: Exception) {
            runCatching { pipe.close() }
            throw Failure("无法写入 Agent 管道")
        }
    }

    private fun dispatch(frame: JSONObject) {
        if (frame.opt("jsonrpc") != "2.0") throw Failure("Agent 未使用 JSON-RPC 2.0")
        val id = frame.opt("id")
        if (!frame.has("method")) {
            if (!waiting || (id !is Int && id !is Long) || (id as Number).toLong() != sequence) {
                throw Failure("Agent 响应与当前请求不匹配")
            }
            acceptResponse(frame)
            return
        }
        val params = frame.optJSONObject("params")
        val method = frame.opt("method")
        if (id == null) {
            if (method == "session/update" && session != null && waiting &&
                params?.opt("sessionId") == session
            ) params?.optJSONObject("update")?.let(::update)
            return
        }
        if (id !is Int && id !is Long && (id !is String || id.length > 512)) {
            throw Failure("无效的 ACP 请求编号")
        }
        when {
            method != "session/request_permission" -> reject(id, -32601)
            session == null || params == null || params.opt("sessionId") != session -> reject(id, -32602)
            !waiting || cancelling -> reply(id, null)
            approvals.values.any { it.wireId == id } -> throw Failure("重复的 ACP 授权请求")
            !ask(id, params) -> reject(id, -32602)
        }
    }

    private fun acceptResponse(frame: JSONObject) {
        waiting = false
        val result = frame.optJSONObject("result")
        val error = frame.optJSONObject("error")
        if (error != null) {
            val message = when (error.optInt("code")) {
                -32000 -> if (remote) "${program.title} 需要登录，请在远程主机完成认证"
                    else if (program == AgentProgram.CODEX) "请在选择 Agent 中点击 Codex 下的「用 ChatGPT 登录」"
                    else "${program.title} 需要登录，请在这台手机上完成认证"
                -32601 -> "${program.title} 不支持所需的 ACP 方法"
                else -> "${program.title} 请求失败，请检查适配器、模型和登录状态"
            }
            if (session == null) throw Failure(message)
            cancelApprovals()
            emit(mapOf("type" to "error", "message" to message))
            return
        }
        if (result == null || frame.has("error")) throw Failure("Agent 返回了无效的 ACP 响应")
        when (sequence) {
            1L -> {
                if (result.opt("protocolVersion") != 1) throw Failure("此 Agent 不支持 ACP v1")
                request("session/new", JSONObject().put("cwd", cwd).put("mcpServers", JSONArray()))
            }
            2L -> {
                session = result.label("sessionId", 1024) ?: throw Failure("Agent 未返回有效会话")
                emit(mapOf("type" to "ready"))
            }
            else -> {
                val reason = result.label("stopReason", 128) ?: throw Failure("Agent 未返回停止原因")
                cancelApprovals()
                emit(mapOf("type" to "done", "reason" to reason))
            }
        }
    }

    private fun update(update: JSONObject) {
        when (update.opt("sessionUpdate")) {
            "agent_message_chunk" -> update.optJSONObject("content")?.text()?.let {
                emit(mapOf("type" to "chunk", "text" to it))
            }
            "tool_call", "tool_call_update" -> {
                val call = update.label("toolCallId", 512) ?: return
                val name = update.label("title", 1024) ?: names[call] ?: "工具"
                names[call] = name
                if (names.size > 256) names.remove(names.keys.first())
                val content = update.optJSONArray("content")
                val output = buildString {
                    if (content != null) for (i in 0 until minOf(content.length(), 64)) {
                        val item = content.optJSONObject(i) ?: continue
                        if (item.opt("type") != "content") continue
                        val text = item.optJSONObject("content")?.text() ?: continue
                        append(text.take(8192 - length))
                        if (length >= 8192) break
                    }
                }
                emit(mapOf("type" to "tool", "callId" to call, "name" to name,
                    "status" to (update.label("status", 64) ?: "pending"), "output" to output))
            }
        }
    }

    // UI 只拿到一次性凭证。不同进程、不同轮次即使复用 JSON-RPC id 也不能复用授权。
    private fun ask(id: Any, params: JSONObject): Boolean {
        if (approvals.size >= 16) return false
        val tool = params.optJSONObject("toolCall") ?: return false
        val call = tool.label("toolCallId", 512) ?: return false
        val choices = params.optJSONArray("options") ?: return false
        if (choices.length() !in 1..16) return false
        val ids = mutableSetOf<String>()
        val options = (0 until choices.length()).map { i ->
            val item = choices.optJSONObject(i) ?: return false
            val key = item.label("optionId", 512) ?: return false
            val kind = item.label("kind", 64) ?: return false
            if (!ids.add(key) || kind !in OPTION_KINDS) return false
            mapOf("id" to key, "kind" to kind, "name" to (item.label("name", 256) ?: return false))
        }
        val token = UUID.randomUUID().toString()
        approvals[token] = Approval(id, ids)
        emit(mapOf("type" to "permission", "request" to token, "options" to options,
            "title" to (tool.label("title", 2048) ?: names[call] ?: "工具请求授权")))
        return true
    }

    private fun cancelApprovals() {
        approvals.values.forEach { reply(it.wireId, null) }
        approvals.clear()
    }

    private fun reply(id: Any, option: String?) {
        val result = if (option == null) JSONObject().put("outcome", "cancelled")
            else JSONObject().put("outcome", "selected").put("optionId", option)
        write(JSONObject().put("id", id).put("result", JSONObject().put("outcome", result)))
    }

    private fun reject(id: Any, code: Int) {
        val message = if (code == -32601) "Method not found" else "Invalid params"
        write(JSONObject().put("id", id).put("error", JSONObject().put("code", code).put("message", message)))
    }

    private fun JSONObject.label(key: String, limit: Int) =
        (opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= limit && !it.any(Char::isISOControl) }

    private fun JSONObject.text() = if (opt("type") == "text") opt("text") as? String else null

    private fun InputStream.readLineBounded(limit: Int): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val byte = read()
            if (byte < 0) throw Failure("${program.title} 已断开，请检查 ACP 适配器是否已安装并登录")
            if (byte == '\n'.code) break
            if (out.size() >= limit) throw Failure("ACP 行长度超限")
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
            c == '[' || c == '{' -> if (++depth > 64) throw Failure("ACP 消息嵌套过深")
            c == ']' || c == '}' -> if (--depth < 0) throw Failure("ACP 消息格式无效")
            c == '\'' || c == '/' || c == '#' || c == '\u0000' -> throw Failure("ACP 消息格式无效")
        }
        val tokener = JSONTokener(line)
        val frame = tokener.nextValue()
        if (frame !is JSONObject || tokener.nextClean() != '\u0000') throw Failure("ACP 消息格式无效")
        return frame
    }

    private companion object {
        const val MAX_FRAME = 1024 * 1024
        val OPTION_KINDS = setOf("allow_once", "allow_always", "reject_once", "reject_always")
    }
}
