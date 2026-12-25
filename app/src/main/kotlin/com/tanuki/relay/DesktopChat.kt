package com.tanuki.relay

import com.tanuki.web.DshApiProtocol
import com.tanuki.web.DshEndpoint
import com.tanuki.web.DshMuxDownlink
import com.tanuki.web.DshMuxProtocol
import com.tanuki.web.DshWebSocketClient
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray
import org.json.JSONObject

/**
 * 只在用户选择打开电脑聊天后，通过官方 /dsh-go/v1/dsh 请求启动该电脑已有的 DSH。
 * 不安装软件，不打开网页，不读取手机本地登录。原生会话、审批和工具限制由 RelayGateway 统一处理。
 */
internal class DesktopChat private constructor(
    private val tunnel: DesktopTunnel, private val http: DesktopHttp,
    private val port: Int, private val endpoint: DshEndpoint
) : RelayCalls {
    companion object {
        suspend fun open(tunnel: DesktopTunnel): RelayGateway {
            val http = DesktopHttp(tunnel)
            val started = http.start()
            if (started.code == 409) throw PairProblem("已配对。请在电脑上的 DSH Go 安装并启动 DSH 后再打开聊天")
            pairRequire(started.code == 200,"已配对，但电脑上的 DSH 未能启动")
            val body = PairJson.parse(started.body,131072)
            pairRequire(body.number("v") == 1L && body.opt("running") == true,"电脑上的 DSH 尚未运行")
            val port = body.number("port").also { require(it in 1..65535) }.toInt()
            val token = body.text("token").also { require(it.length in 1..1024) }
            val origin = "http://127.0.0.1:$port"
            val endpoint = DshEndpoint(origin,origin + "/?token=" + URLEncoder.encode(token,"UTF-8"))
            val adapter = DesktopChat(tunnel,http,port,endpoint)
            adapter.chat = adapter.login("none")
            return RelayGateway(adapter).also { it.verify() }
        }
    }

    private lateinit var chat: String
    private class Answerer(val client: String, val cookie: String)
    private val owner = AtomicReference<Answerer?>()

    private suspend fun login(mode: String): String {
        val path = requireNotNull(DshApiProtocol.connectUrl(endpoint,mode)).removePrefix(endpoint.origin)
        return http.login(port,path)
    }

    private suspend fun call(method: String, args: JSONObject): JSONObject {
        val cookie = if (method == DshMuxProtocol.EVENTS_RESULT_ENDPOINT) {
            val peer = owner.get() ?: throw IOException("电脑审批已断开")
            if (peer.client != args.opt("clientId")) throw IOException("电脑审批已失效")
            peer.cookie
        } else chat
        val id = DshApiProtocol.newRpcId()
        val text = http.call(port,method,cookie,DshApiProtocol.requestBody(id,method,args))
        try {
            DshApiProtocol.checkEnvelope(text,id)
            return JSONObject(text).getJSONObject("result").also { require(it.opt("ok") is Boolean) }
        } catch (_: Exception) {
            throw IOException("电脑会话响应无效")
        }
    }

    override suspend fun rpc(method: String, params: JSONObject): JSONObject = when (method) {
        "harness.transport.describe" -> {
            // 这是本地适配器实现的流协议能力。先实际核对电脑会话接口，不能仅凭握手声称可聊天。
            val verified = call("session/list",JSONObject().put("_request",JSONObject()))
            pairRequire(verified.opt("ok") == true && verified.optJSONObject("value")?.optJSONArray("items") != null,
                "电脑 DSH 未能提供会话列表，请检查其版本")
            JSONObject().put("capabilities",JSONArray().put("harness.remote.v3"))
        }
        "harness.remote.call" -> call(params.text("endpoint"),params.objectAt("payload").objectAt("args"))
        else -> throw IOException("电脑不支持此操作")
    }

    override fun stream(endpoint: String, args: JSONObject): Flow<JSONObject> = flow {
        val answering = endpoint == DshMuxProtocol.EVENTS_ENDPOINT
        require(answering || endpoint == DshMuxProtocol.FOLLOW_ENDPOINT)
        // 每条物理 WebSocket 各有自己的 API Peer。审批结果只能用收到事件的那份 Cookie。
        val cookie = login(if (answering) "answer" else "none")
        val id = UUID.randomUUID().toString()
        val queue = Channel<JSONObject>(2)
        val pipe = tunnel.pipe("dsh",port)
        val listener = object : DshWebSocketClient.Listener {
            override fun onOpen() = Unit
            override fun onText(text: String) {
                val frame = DshMuxProtocol.parseDownlink(text)
                when {
                    frame is DshMuxDownlink.Item && frame.streamId == id -> queue.trySendBlocking(frame.value)
                    frame is DshMuxDownlink.Ended && frame.streamId == id -> queue.close()
                    else -> queue.close(IOException("电脑实时消息格式无效"))
                }
            }
            override fun onClosed(reason: String?) { queue.close(IOException("电脑实时流已断开")) }
            override fun onFailure(message: String) { queue.close(IOException("电脑实时流不可用")) }
        }
        val socket = DshWebSocketClient(listener,socketFactory = { pipe })
        var responder: Answerer? = null
        try {
            desktopIo(pipe::close) {
                socket.connect(this@DesktopChat.endpoint.origin,cookie)
                check(socket.sendText(DshMuxProtocol.openFrame(id,endpoint,args)))
            }
            for (value in queue) {
                if (answering && value.opt("type") == "ready") {
                    val client = value.text("clientId")
                    val current = Answerer(client,cookie)
                    check(DshMuxProtocol.validEventId(client) && owner.compareAndSet(null,current))
                    responder = current
                }
                emit(value)
            }
        } finally {
            responder?.let { owner.compareAndSet(it,null) }
            queue.cancel()
            pipe.close()
            socket.close()
        }
    }.buffer(1).flowOn(Dispatchers.IO)
}
