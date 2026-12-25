package com.tanuki.relay

import com.tanuki.web.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** 单个远程 Harness。只允许会话相关 RPC，电脑不能向手机发出工具调用或请求手机凭据。 */
internal class RelayGateway(private val client: RelayCalls) : DshRemotePeer {
    private val events = MutableSharedFlow<DshEventFrame.Emit>()
    private val subscription = Mutex()
    private val allowed = setOf(
        "session/list", "session/create", "session/search", "session/rename", "session/fork",
        "session/projections", "session/page", "session/updateQueue", "session/attachment",
        "fileReferences/list", "fileUploads/upload", "session/prompt", "session/cancel", "session/selectModel", "session/modelCatalog",
        "workspace/archiveSession", "models/catalog", "permissionPresets/catalog",
        "userQuestions/answer", "commands/list", "commands/execute", "sessionReferenceResolver/candidates", "\$events/result"
    )
    private var modern: Boolean? = null
    private var archiveFilter = false

    suspend fun verify() {
        val description = client.rpc("harness.transport.describe", JSONObject())
        val capabilities = description.getJSONArray("capabilities")
        require(capabilities.length() in 1..256)
        val features = (0 until capabilities.length()).map { capabilities.get(it) as String }.toSet()
        pairRequire("dshgo.agents-only.v1" !in features &&
            (!description.has("hasDsh") || description.opt("hasDsh") == true),
            "电脑已配对，当前只提供外部 Agent。请用 SSH 连接，或在电脑启动 DSH 后重试")
        val v3 = "harness.remote.v3" in features
        pairRequire(v3 xor ("harness.remote.v1" in features),
            "这台电脑未提供 DSH 会话服务，请在 DSH 中启用最新的 Remote 插件")
        archiveFilter = "remote.session.list.archive-filter.v1" in features
        modern = v3
    }

    override suspend fun result(method: String, args: JSONObject): JSONObject {
        check(modern != null)
        require(method in allowed)
        val request = JSONObject().put("endpoint", method).put("payload", JSONObject().put("args", args))
        if (method == "session/list" && archiveFilter) request.put("archivedFilter", "active")
        return client.rpc("harness.remote.call", request).also { require(it.opt("ok") is Boolean) }
    }

    override fun live(sessionId: String): Flow<DshLiveEvent> = channelFlow {
        val args = DshMuxProtocol.followArgs(sessionId)
        if (!checkNotNull(modern)) args.getJSONObject("request").remove("assistantStream")
        val status = launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { event ->
                if (event.args.optString(0) != sessionId) return@collect
                when (event.event) {
                    "api-session/status" -> (event.args.opt(1) as? Boolean)?.let { send(DshLiveEvent.Running(it)) }
                    "api-session/error" -> send(DshLiveEvent.Failure("电脑端 · " + DshTurnFailure.describe(event.args.opt(1))))
                }
            }
        }
        val parser = DshFollowParser()
        var connected = false
        try {
            client.stream("session/follow", args).collect { value ->
                if (!connected) {
                    require(value.optString("type") == "snapshot")
                    connected = true
                    send(DshLiveEvent.Connected)
                }
                parser.toLiveEvents(value).forEach { send(it) }
            }
        } finally {
            status.cancel()
        }
    }

    /** 远端按连接绑定同一个回答者。复用唯一事件流，避免审批被另一个聊天订阅抢答。 */
    fun approvals(listener: DshApprovalSession.Listener): DshApprovalTransport = object : DshApprovalTransport {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val open = AtomicBoolean()
        private val ready = CompletableDeferred<String>()
        @Volatile private var owner: String? = null

        override fun connect() {
            check(scope.isActive && open.compareAndSet(false, true))
            scope.launch {
                try {
                    subscription.withLock {
                        client.stream("\$events", JSONObject()).collect { value ->
                            val frame = DshApprovalProtocol.parseValue(value)
                            if (owner != null) {
                                DshChatProtocol.parse(value, frame)?.let(listener::onChatSignal)
                                (DshMuxProtocol.parseEventFrame(value) as? DshEventFrame.Emit)?.let { events.emit(it) }
                            }
                            when (frame) {
                                is DshEventFrame.Ready -> {
                                    check(owner == null)
                                    owner = frame.clientId
                                    ready.complete(frame.clientId)
                                    listener.onReady()
                                }
                                is DshEventFrame.Approval -> if (owner != null) listener.onApproval(frame.request)
                                is DshEventFrame.Question -> if (owner != null) listener.onQuestion(frame.request)
                                is DshEventFrame.Cancelled -> listener.onCancel(frame.eventId)
                                is DshEventFrame.UnsupportedWaterfall -> if (owner != null) {
                                    listener.onUnsupportedWaterfall(frame.eventId)
                                }
                                else -> Unit
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 无论远程错误还是正常流结束，都不能沿用旧的回答者。
                } finally {
                    owner = null
                    ready.completeExceptionally(IOException("审批通道已断开"))
                    if (open.getAndSet(false)) listener.onDisconnected("电脑上的审批通道已断开")
                }
            }
            try {
                runBlocking { withTimeout(20_000L) { ready.await() } }
                check(open.get() && owner != null)
            } catch (_: Exception) {
                close()
                throw IOException("电脑上的审批通道未就绪")
            }
        }

        override fun answer(eventId: String, outcome: DshApprovalOutcome) = respond { id ->
            DshApprovalProtocol.answerBody(relayId(), id, eventId, outcome)
        }

        override fun answerQuestion(eventId: String, answer: DshUserAnswer) = respond { id ->
            DshApprovalProtocol.questionBody(relayId(), id, eventId, answer)
        }

        override fun answerNext(eventId: String) = respond { id ->
            DshApprovalProtocol.answerNextBody(relayId(), id, eventId)
        }

        private fun respond(body: (String) -> String): Result<Unit> = runCatching {
            val target = checkNotNull(owner)
            val args = JSONObject(body(target)).getJSONObject("payload").getJSONObject("args")
            // DshApprovalController 在 IO 线程调用同步接口。关闭后未发送的回答同时作废。
            runBlocking {
                scope.async {
                    check(open.get() && target == owner)
                    if (result("\$events/result", args).opt("ok") != true) throw IOException("电脑未接受此审批")
                }.await()
            }
        }

        override fun close() {
            open.set(false)
            owner = null
            ready.cancel()
            scope.cancel()
        }
    }
}
