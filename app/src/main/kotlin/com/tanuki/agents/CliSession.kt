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
    internal class Failure(message: String, val browserInterrupted: Boolean = false) : IllegalStateException(message)
    companion object {
        fun interruptedPage(program: AgentProgram) =
            "浏览器已接收打开指令，${program.title} 回复未完成。可继续读取当前页，无需重复打开。"
        const val CODEX_COMMAND = "Codex 命令"
        const val AGY_VERSION = "请在豆芽中安装或更新官方 Antigravity CLI 至 1.6.4 或更高版本，再重新检测"
    }

    // 命令只接受单轮、有限编号和固定终态。卡片标识由宿主生成，不能覆盖已有 MCP 工具。
    private class CommandEvents {
        private val calls = mutableMapOf<Int,String?>()
        fun clear() = calls.clear()

        fun read(frame: JSONObject, stopping: Boolean): Map<String, Any?>? {
            if (frame.length() != 3) return null
            val slot = frame.opt("slot") as? Int ?: return null
            if (slot !in 0..255) return null
            val status = when (frame.opt("status")) {
                "running" -> "RUNNING"
                "completed" -> "SUCCESS"
                "nonzero" -> "NONZERO"
                "failed" -> "FAILED"
                "declined" -> "DENIED"
                "unconfirmed" -> "UNCONFIRMED"
                "interrupted" -> "CANCELLED"
                else -> return null
            }
            if (stopping && status != "CANCELLED") return null
            if (slot in calls && (calls[slot] == null || status == "RUNNING")) return null
            val id = calls[slot] ?: "command-" + java.util.UUID.randomUUID()
            calls[slot] = if (status == "RUNNING") id else null
            return mapOf("type" to "tool", "callId" to id, "name" to CODEX_COMMAND, "status" to status)
        }
    }

    // 仅从宿主刚签发的路由提取错误归属。DeepSeek 自定义地址走兼容网关，不保存地址或票据。
    private fun providerForError(route: JSONObject?): String {
        val provider = route?.opt("provider") as? String ?: return ""
        return if (provider == "deepseek" && route.opt("core") == 1 && route.opt("mode") == "chat")
            "compatible-gateway" else provider
    }

    // 状态来自当前已授权的本机请求，渠道身份和网页操作结果始终取自宿主。
    private fun modelSource(provider: String) = when (provider) {
        "deepseek-login","deepseek" -> "DeepSeek"
        "compatible-gateway" -> "兼容网关"
        "plan" -> "ChatGPT"
        else -> "模型渠道"
    }
    private fun modelFailure(code: Int, provider: String, navigated: Boolean): String? {
        val reason = when (code) {
            400,422 -> "请求格式或内容与模型接口不兼容"
            401 -> "授权未通过，请在「账号与模型」检查该渠道"
            402 -> "额度或余额不足，请检查该渠道"
            403 -> if (provider == "plan") "账号授权或模型请求被拒绝，请在「账号与模型」检查该渠道"
                else "模型请求被拒绝，请检查该渠道的调用权限"
            404 -> "模型或接口不存在，请检查地址和模型"
            408,504 -> "等待模型回复超时"
            409 -> "请求状态已变化，请核对当前渠道"
            413 -> "请求过大，请减少上下文或图片"
            429 -> "已达到调用限制，请稍后再试"
            500,502,503 -> "模型服务暂时不可用或连接中断"
            else -> return null
        }
        val step = if (navigated) "浏览器已接收打开指令。随后 " else ""
        return "$step${modelSource(provider)}（$code）$reason"
    }

    // 成功连接后收到的流内错误没有 HTTP 失败码，不猜测状态或展示未经核验的服务端正文。
    private fun incompleteModel(cause: String, provider: String, navigated: Boolean): String? {
        val step = if (navigated) "浏览器已接收打开指令。" else ""
        val reason = when (cause) {
            "localLimit" -> return "${step}后续请求过大，本机未发送给模型。请精简上下文或图片后重试"
            "outputCap" -> return "${step}本轮未完成。本机未发送请求，请核对模型输出上限和思考预算"
            "modelSettings" -> return "${step}本轮未完成。本机模型设置无法读取，请重新打开模型详情"
            "localFormat" -> return "${step}本机未发送这次请求，消息或工具结果格式不兼容，本轮未完成。请新建会话重试"
            "localChannel" -> return "${step}本机未能确认这次模型请求，本轮未完成。请核对渠道权限后重试"
            "toolHistory" -> return if (provider == "deepseek-login")
                "${step}工具调用与结果不匹配，本轮未完成。请新建会话继续" else null
            "toolReference" -> return "${step}本轮未完成，请检查工具权限或新建会话"
            "refusal" -> "模型拒绝继续生成"
            "pause_turn" -> "服务暂停了本轮生成"
            "max_tokens" -> "已达到输出长度限制"
            "model_context_window_exceeded" -> "已达到上下文长度限制"
            "permission_error" -> "请检查该渠道的调用权限"
            "authentication_error" -> "请在「账号与模型」检查此渠道的授权"
            "rate_limit_error" -> "已达到调用限制"
            "overloaded_error","api_error" -> "模型服务暂时不可用"
            "invalid_request_error" -> "请求格式或内容与接口不兼容"
            "stream" -> "响应中断或格式不完整"
            else -> return null
        }
        return "$step${modelSource(provider)} 回复未完成，$reason"
    }

    private val agy get() = program == AgentProgram.ANTIGRAVITY
    private suspend fun allowedTools(): Boolean {
        if (program == AgentProgram.CUSTOM) return false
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
    @Volatile private var canChooseEffort = false
    @Volatile private var trustChallenge = false

    @Synchronized private fun write(data: JSONObject) {
        check(!closed.get())
        pipe.output.write((data.toString() + "\n").toByteArray())
        pipe.output.flush()
    }
    // 先在调用方排队，再切 IO 写管道。紧随发送的停止不能越过发送，也不能被当作空闲操作。
    suspend fun prompt(text: String, trustWorkspace: Boolean = false, reasoningEffort: String? = null) = commands.withLock {
        require(!trustWorkspace || (!remote && program == AgentProgram.GEMINI && trustChallenge))
        require(reasoningEffort == null || canChooseEffort && reasoningEffort in setOf("none", "low", "high", "max"))
        require(text.isNotBlank() && text.length <= 64000)
        check(ready && waiting.compareAndSet(false, true))
        try {
            trustChallenge = false
            stopping.set(false)
            permitted = if (remote || tools == null || !allowedTools()) emptySet() else tools.beginTurn()
            val frame = JSONObject().put("type", "prompt").put("text", text)
            if (permitted.isNotEmpty()) frame.put("deviceTools", org.json.JSONArray(permitted))
            if (trustWorkspace) frame.put("trustWorkspace", true)
            if (reasoningEffort != null) frame.put("reasoningEffort", reasoningEffort)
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

    suspend fun run(config: JSONObject = JSONObject(), includeDirectory: Boolean = false) = withContext(Dispatchers.IO) {
        require((authorize != null) == config.optBoolean("managed"))
        if (config.has("customScript"))
            require(!remote && program == AgentProgram.CUSTOM && !config.has("apiKey") && tools == null)
        require(!remote || (authorize == null && tools == null))
        val requiresModelStart = !remote && authorize != null && program == AgentProgram.CODEX
        // 自定义程序可以只处理本机输入。输出不代表发生过推理，访问网关仍逐次向宿主请求授权。
        val waitForModelStart = !remote && program != AgentProgram.CUSTOM && authorize != null && config.optBoolean("managed")
        if (waitForModelStart) config.put("waitForModelStart",true).put("verifyPlainHistory",true)
        canChooseEffort = requiresModelStart &&
            config.optString("model") in setOf("deepseek-flash", "deepseek-v4-pro")
        if (agy) {
            require(listOf("apiKey","baseUrl","noAuth","provider").none(config::has))
            if (authorize == null) require(!config.has("model") && !config.has("profileRevision"))
            else {
                val model = config.optString("model")
                val revision = config.optString("profileRevision")
                require(model.isNotBlank() && revision.substringBefore('|').isNotBlank() && revision.substringAfter('|', "") == model)
            }
        }
        val sshChannel = remote && program.requiresModelChannel && config.has("sshRevision")
        if (sshChannel) require((config.opt("sshRevision") as? String)?.matches(Regex("[A-F0-9]{32}")) == true)
        require(!remote || config.keys().asSequence().all {
            it == "history" || if (sshChannel) it == "sshRevision" else it == "sessionId"
        })
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { close() }
        }
        val timer = launch { delay(45_000); if (!ready) close() }
        var navigated = false
        try {
            val commandEvents = if (!remote && program == AgentProgram.CODEX) CommandEvents() else null
            if (commandEvents != null) config.put("codexCommandEvents", true)
            if (includeDirectory) config.put("hostDetails", true)
            write(config.put("type", "init"))
            val stream = pipe.input.buffered()
            var authorized = false
            var pendingModel = false
            var startedModel = false
            var provider = ""
            while (isActive && !closed.get()) {
                val line = stream.readLineBounded(1024 * 1024)
                if (!ready && line == "START") throw Failure("请在主机上安装 Node.js")
                val frame = parse(line)
                val type = frame.getString("type")
                // 本机网关完成请求校验之前，不得把 CLI 的本地输出视为已经发送的回合。
                val beforeModel = (requiresModelStart || waitForModelStart) && !authorized
                if (type == "codexCommand") {
                    if (ready && waiting.get() && !beforeModel)
                        commandEvents?.read(frame, stopping.get())?.let { emit(it) }
                    continue
                }
                if (ready && beforeModel && (type == "text" || type == "tool" || type == "session")) continue
                val kind = if (beforeModel && type == "done" && frame.optString("reason") != "cancelled") "error" else type
                if (!ready) {
                    if (sshChannel && kind == "error" && frame.optString("reason") == "sshChannel")
                        throw Failure("SSH 主机专用渠道已变化或不可用，请重新检测并新建对话")
                    if (agyVersion(frame)) throw Failure(AGY_VERSION)
                    if (!remote && kind == "error" && program.requiresModelChannel &&
                        frame.optString("reason") == "channelRequired")
                        throw Failure("请在「账号与模型」为 ${program.title} 选择已授权的模型渠道")
                    if (kind != "ready" && program == AgentProgram.CUSTOM)
                        throw Failure(if (config.has("customScript")) "无法启动自定义 CLI，请检查脚本副本和本机解释器"
                            else "无法启动自定义 CLI，请检查 PATH 中的 douya-agent")
                    if (kind != "ready") throw Failure("无法启动 ${program.title}，请先检测或安装官方 CLI")
                    ready = true
                    timer.cancel()
                    val directory = frame.optString("cwd").takeIf { path ->
                        includeDirectory &&
                        path.length in 1..1024 && (path.startsWith('/') || path.matches(Regex("""[a-zA-Z]:[\\/].*"""))) &&
                            path.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    }
                    emit(if (directory == null) mapOf("type" to "ready")
                        else mapOf("type" to "ready", "cwd" to directory))
                    continue
                }
                check(waiting.get())
                when (kind) {
                    "device" -> device(frame, authorize == null || authorized) { navigated = true }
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
                        if (granted) provider = providerForError(route)
                        if (!authorized && granted) {
                            // 网关获票后仍会核验思考续接和最终请求大小。旧桥没有声明等待时仍按原协议处理。
                            pendingModel = pendingModel || requiresModelStart || (waitForModelStart && frame.optBoolean("pendingModel"))
                            if (!pendingModel) {
                                authorized = true
                                emit(mapOf("type" to "authorized"))
                            }
                        }
                    }
                    "modelStarted" -> {
                        check(pendingModel && !authorized && (requiresModelStart || waitForModelStart))
                        pendingModel = false
                        startedModel = true
                        authorized = true
                        emit(mapOf("type" to "authorized"))
                    }
                    "text" -> emit(mapOf("type" to "chunk", "text" to frame.getString("text")))
                    "session" -> {
                        val id = frame.getString("id")
                        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,199}")))
                        emit(mapOf("type" to kind, "id" to id))
                    }
                    "tool" -> {
                        val name = frame.optString("name").take(80)
                        val id = frame.getString("callId").take(100)
                        if (name == CODEX_COMMAND || id.startsWith("command-")) continue
                        emit(mapOf("type" to kind, "callId" to id,
                            "name" to name, "status" to frame.optString("status").take(24)))
                    }
                    "error", "done" -> {
                        commandEvents?.clear()
                        val limited = !remote && kind == "error" && !authorized && program == AgentProgram.CLAUDE &&
                            frame.optString("reason") == "workspaceProc"
                        val oversized = kind == "error" && !remote && authorize != null && !authorized &&
                            frame.optString("reason") == "requestTooLarge"
                        val failure = if (kind == "error" && !remote && authorize != null && authorized &&
                            frame.optString("reason") == "modelRequest" && frame.opt("status") is Int)
                            modelFailure(frame.getInt("status"),provider,navigated) else null
                        // 只让宿主复核真实请求所用的独立账号。桥发来的渠道名和复核标记都不能代替本机授权。
                        val checkDeepSeekLogin = failure != null && provider == "deepseek-login" && frame.opt("status") == 401
                        // 本机工具历史检查先于 modelStarted，不能为显示原因而提交草稿。
                        val invalidHistory = pendingModel && frame.optString("cause") in setOf("toolHistory","toolReference")
                        val incomplete = if (kind == "error" && !remote && authorize != null && (authorized || invalidHistory) &&
                            frame.optString("reason") == "modelIncomplete")
                            incompleteModel(frame.optString("cause"),provider,navigated) else null
                        // 只接受本机受管桥的固定回执。远端、脚本和旧桥均不能证明工具历史为空。
                        val historyKind = if (waitForModelStart && kind == "done" && authorized && !pendingModel &&
                            !frame.has("reason")) when (frame.opt("historyKind")) {
                            "text" -> if (startedModel) "text" else "unknown"
                            "tool" -> "tool"
                            else -> "unknown"
                        } else null
                        authorized = false
                        pendingModel = false
                        startedModel = false
                        provider = ""
                        val browserInterrupted = kind == "error" && navigated
                        navigated = false
                        permitted = emptySet()
                        tools?.finishTurn()
                        val reason = frame.optString("reason")
                        val gemini = program == AgentProgram.GEMINI && kind == "error"
                        // 只有真实的目录信任请求才可确认。认证冲突不能转成目录信任，原文仍由桥复核。
                        val request = gemini && !remote && reason == "workspaceTrust" && waiting.get() && !stopping.get()
                        trustChallenge = request
                        waiting.set(false)
                        val managedCodex = kind == "error" && program == AgentProgram.CODEX &&
                            !remote && authorize != null
                        val message = when {
                            sshChannel && reason in setOf("sshChannel", "channel") ->
                                "SSH 主机专用渠道已变化或不可用，请重新检测并新建对话"
                            sshChannel && reason == "modelRequest" ->
                                "远端模型请求未完成，请检查 SSH 主机配置的 API Key、模型和地址"
                            sshChannel && kind == "error" ->
                                "远端对话未完成，请检查 SSH 主机的 CLI 版本和豆芽专用渠道"
                            oversized -> "本机请求过大，未发送给模型。请精简上下文或图片后重试"
                            failure != null -> failure
                            incomplete != null -> incomplete
                            agyVersion(frame) -> AGY_VERSION
                            managedCodex && reason == "reasoningContext" -> "DeepSeek 思考上下文无法续接，请新建对话后重试"
                            managedCodex && reason == "reasoningUnsupported" -> "当前 Codex 或渠道不支持所选思考强度，请改用默认设置"
                            !remote && authorize != null && reason == "channel" ->
                                if (browserInterrupted) "浏览器已接收打开指令。后续请求未获本机授权，本轮未完成。请核对渠道权限"
                                else "此渠道不可用，请检查账号、模型和可见范围"
                            limited -> "Claude Code 无法打开工作区，当前环境缺少进程目录。请在设置 → 运行环境选择免 Root 方式"
                            request -> "Gemini 需要确认本机工作区的信任设置"
                            gemini && !remote && reason == "workspaceAuth" ->
                                "Gemini 的项目认证设置与所选渠道冲突，本次请求没有发送。请检查项目的 .gemini 配置或更换工作区"
                            gemini && reason in setOf("workspaceTrust", "workspaceDenied") ->
                                "请在${if (remote) "远程主机" else "本机"}终端运行 gemini，检查目录信任设置"
                            program == AgentProgram.CUSTOM -> "本轮未完成，请检查自定义 CLI 的输出、运行环境和所选模型"
                            browserInterrupted -> interruptedPage(program)
                            else -> "${program.title} 的回复未完成，请查看会话详情"
                        }
                        val result = mapOf("type" to kind, "reason" to when {
                            oversized -> "requestTooLarge"
                            failure != null -> "modelRequest"
                            incomplete != null -> "modelIncomplete"
                            agyVersion(frame) -> "agyVersion"
                            managedCodex && reason in setOf("reasoningContext", "reasoningUnsupported") -> reason
                            limited -> "workspaceProc"
                            request -> "workspaceTrust"
                            !remote && authorize != null && reason == "channel" -> reason
                            reason == "cancelled" -> reason
                            else -> ""
                        }, "message" to message)
                        // 只有这次真实执行过的本机工具和渠道判断能提供入口。忽略外部程序传入的入口、网址和错误原文。
                        emit(buildMap<String,Any?> {
                            putAll(result)
                            if (checkDeepSeekLogin) put("checkDeepSeekLogin", true)
                            if (historyKind != null) put("historyKind", historyKind)
                            if (!remote && kind == "error" && reason != "cancelled") {
                                if (browserInterrupted) put("errorBrowser", true)
                                val accountIssue = when (result["reason"]) {
                                    "modelRequest" -> frame.getInt("status") in setOf(401,402,403,404)
                                    "modelIncomplete" -> frame.optString("cause") in setOf(
                                        "localChannel","permission_error","authentication_error")
                                    "channel" -> true
                                    else -> false
                                }
                                if (accountIssue) put("errorAccounts", true)
                            }
                        })
                    }
                    else -> throw Failure("CLI 消息格式无效")
                }
            }
        } catch (error: Exception) {
            // 主动停止时 close 会唤醒阻塞读取。保留原取消原因，不能把 EOF 当成新故障。
            currentCoroutineContext().ensureActive()
            if (navigated && !closed.get() && !stopping.get() && error !is CancellationException) throw Failure(interruptedPage(program), browserInterrupted = true)
            throw error
        } finally {
            timer.cancel()
            closer.cancel()
            tools?.finishTurn()
        }
    }
    /** 回包只交还原请求，不进入聊天、历史、诊断或模型渠道。截图分段转交，允许取消打断。 */
    private suspend fun device(frame: JSONObject, authorized: Boolean, navigationAccepted: () -> Unit) {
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
        if (name == "browser_action" && (method == "navigate" || method == "new_tab") && result.optBoolean("ok"))
            navigationAccepted()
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
            if (byte < 0) throw Failure(when {
                !ready -> "${program.title} 未能启动，请在「选择 Agent」中检查安装状态"
                waiting.get() -> "${program.title} 已断开，本轮回复未完成"
                else -> "${program.title} 已断开连接"
            })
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
