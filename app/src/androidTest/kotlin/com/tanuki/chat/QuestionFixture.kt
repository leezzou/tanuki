package com.tanuki.chat

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.tanuki.ui.DshApprovalController
import com.tanuki.web.*
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue

/**
 * 隔离 DSH 连接一个仅回环可见、无需密钥的合成聊天服务。实际提问工具、事件流、回答和消息落盘都由 DSH 处理。
 * 仅读取本测试的合成正文，不输出请求、响应、连接参数或用户数据。
 */
internal suspend fun exerciseQuestion(client: DshNativeClient, target: DshEndpoint) = coroutineScope {
    val admin = DshSessionAdminClient(DshAdminTransportAdapter(client::call, client::reset))
    val probe = client.call("mcpManager/probe", JSONObject().put("name", "douya")) as JSONObject
    val names = probe.optJSONArray("toolNames")?.strings().orEmpty()
    assertTrue("豆芽工具 MCP 不可用", probe.optBoolean("ok") && names.size >= 6)
    val session = admin.createSession().getOrThrow()
    val controller = DshApprovalController({ target }, this)
    QuestionFixture().use { fixture ->
        try {
            val profile = JSONObject().put("id", UUID.randomUUID().toString().replace("-", ""))
                .put("name", "提问验证").put("provider", "openai").put("baseUrl", fixture.url)
                .put("noAuth", true).put("model", "question-fixture")
            ModelChannel.applyDsh(client, profile, session, remove = false)
            checkSharedModel("douya-${profile.getString("id")}")
            val permissions = SessionPermissions(client::call)
            val preset = permissions.read(session)["current"] as String
            if (preset != "read-only") permissions.select(session,preset,"read-only",false) { true }
            controller.start()
            assertTrue("回答通道未就绪", withTimeoutOrNull(25_000) { controller.state.first { it.ready } } != null)
            client.send(session, "DOUYA_ASK_FIXTURE").getOrThrow()
            val inbox = controller.questions
            val item = withTimeoutOrNull(35_000) {
                inbox.state.first { it.pending.any { row -> row.request.session == session } }
                    .pending.single { row -> row.request.session == session }
            } ?: throw AssertionError("未收到提问，已请求模型=${fixture.requested}，有提问工具=${fixture.toolOffered}")
            assertTrue("模型未看到手机和浏览器工具", fixture.deviceTools.get())
            assertTrue("题目数量不符", item.request.items.size == 3)
            assertTrue("多选标记不符",item.request.items[1].multiple)
            assertTrue("不能误触普通权限审批",controller.state.value.pending.isEmpty())
            inbox.reply(session, item.key, listOf(
                mapOf("checked" to listOf(1), "custom" to ""),
                mapOf("checked" to listOf(0,1), "custom" to ""),
                mapOf("checked" to emptyList<Int>(), "custom" to "DOUYA_CUSTOM"),
            ), false, false, client::call)
            assertTrue("主机未按原始标签提交三题",withTimeoutOrNull(25_000) {
                while (!fixture.accepted.get()) delay(100)
                true
            } == true)
            assertTrue("主机未继续原对话",withTimeoutOrNull(25_000) {
                while (client.messages(session).getOrThrow().messages.none {
                    it.role == DshMessageRole.ASSISTANT && "DOUYA_QUESTION_OK" in it.text
                }) delay(250)
                true
            } == true)
            assertTrue("回答后旧卡片未清理",inbox.state.value.pending.isEmpty())
            val saved = client.messages(session).getOrThrow().timeline
                .filterIsInstance<DshTimelineItem.Tool>().map { it.tool }
            val receipts = saved.flatMap { it.questionReceipts(session, SettledQuestions()) }
            assertTrue("重新加载历史后未恢复三个答案",
                receipts.map { it["answer"] } == listOf("Dark", "Phone、Tablet", "DOUYA_CUSTOM"))
        } finally { controller.close() }
    }
}

// 以本轮专用的合成供应商代替真实账号。验证官方流式 API、连续授权、单次消费与重放拒绝。
private suspend fun checkSharedModel(provider: String) {
    assertTrue("账号桥未登记",ChannelHost.ready(9_000))
    val grant=ChannelHost.grant(provider,"question-fixture")
    val modelBody="""{"model":"question-fixture","messages":[{"role":"user","content":[{"type":"text","text":"DOUYA_CHANNEL"}]}]}"""
    fun send()=LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(grant.getString("address"),LocalSocketAddress.Namespace.ABSTRACT))
        socket.soTimeout=15000
        val body=modelBody.toByteArray()
        val request="POST /generate HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nConnection: close\r\n"+
            "Authorization: Bearer ${grant.getString("ticket")}\r\nContent-Length: ${body.size}\r\n\r\n"
        socket.outputStream.write(request.toByteArray()+body)
        socket.inputStream.bufferedReader().readText()
    }
    val result=send()
    assertTrue("本机账号桥未接受合成渠道",result.startsWith("HTTP/1.1 200"))
    assertTrue("未从官方模型接口取到正文", "合成对话" in result && "finish" in result)
    assertTrue("重放许可未拒绝",send().startsWith("HTTP/1.1 403"))
}

private class QuestionFixture : Closeable {
    private val server = ServerSocket(0,4,InetAddress.getByName("127.0.0.1"))
    val url get() = "http://127.0.0.1:${server.localPort}/v1"
    val accepted = AtomicBoolean(false)
    val requested = AtomicBoolean(false)
    val toolOffered = AtomicBoolean(false)
    val deviceTools = AtomicBoolean(false)
    private val asks = """{"questions":[{"id":"theme","question":"模式","options":[{"label":"Light"},{"label":"Dark"}]},
        {"id":"targets","question":"设备","multi_select":true,"options":[{"label":"Phone"},{"label":"Tablet"}]},
        {"id":"note","question":"备注"}]}""".trimIndent()
    private val worker = thread(name="question-fixture", isDaemon=true) {
        repeat(24) {
            if (server.isClosed) return@thread
            try {
                server.accept().use { serve(it) }
            } catch (_: SocketException) {
                if (server.isClosed) return@thread
            } catch (_: Exception) { return@thread }
        }
    }

    override fun close() {
        server.close()
        worker.join(4_000)
    }

    private fun line(input: InputStream): String {
        val text = StringBuilder()
        while (text.length < 8192) {
            val next = input.read()
            if (next == -1 || next == 10) return text.toString().trimEnd('\r')
            text.append(next.toChar())
        }
        throw IllegalArgumentException()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 3_000
        val input = socket.getInputStream().buffered()
        val path = line(input)
        if (!path.startsWith("POST /v1/chat/completions ")) return
        var length = 0
        for (i in 0 until 80) {
            val header = line(input)
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:",ignoreCase=true)) length = header.substringAfter(':').trim().toInt()
        }
        require(length in 1..2_000_000)
        val body = ByteArray(length)
        java.io.DataInputStream(input).readFully(body)
        val request = JSONObject(String(body,Charsets.UTF_8))
        requested.set(true)
        val messages = request.getJSONArray("messages")
        val tools = request.optJSONArray("tools") ?: JSONArray()
        val hasQuestion = (0 until tools.length()).any {
            tools.optJSONObject(it)?.optJSONObject("function")?.optString("name") == "ask_user_question"
        }
        if (hasQuestion) toolOffered.set(true)
        val registered = (0 until tools.length()).mapNotNull {
            tools.optJSONObject(it)?.optJSONObject("function")?.optString("name")
        }.toSet()
        if (listOf("status","android_screen","browser_view","browser_action","shared_files")
            .all { "mcp__douya__$it" in registered }) deviceTools.set(true)
        val tool = (0 until messages.length()).mapNotNull { messages.optJSONObject(it) }
            .lastOrNull { it.optString("role")=="tool" && it.optString("tool_call_id")=="call_fixture" }
        if (tool!=null) {
            val text = tool.opt("content").toString()
            accepted.set(listOf("Dark","Phone","Tablet","DOUYA_CUSTOM","theme","targets","note").all { it in text })
        }
        val ask = hasQuestion && tool == null && "DOUYA_ASK_FIXTURE" in messages.toString()
        val value = JSONObject().put("role","assistant")
        if (ask) value.put("tool_calls", JSONArray().put(JSONObject().put("type","function").put("index",0)
            .put("id","call_fixture").put("function",JSONObject().put("name","ask_user_question").put("arguments",asks))))
        else value.put("content",if (accepted.get()) "DOUYA_QUESTION_OK" else "合成对话")
        val stream = request.optBoolean("stream")
        fun choice(delta: JSONObject,finish: String?): JSONObject = JSONObject()
            .put("id","chatcmpl-fixture").put("created",System.currentTimeMillis()/1_000)
            .put("object", if (stream) "chat.completion.chunk" else "chat.completion")
            .put("model","question-fixture").put("choices",JSONArray().put(JSONObject().put("index",0)
                .put(if (stream) "delta" else "message",delta).put("finish_reason",finish ?: JSONObject.NULL)))
        val end = if (ask) "tool_calls" else "stop"
        val content = if (stream) "data: ${choice(value,null)}\n\ndata: ${choice(JSONObject(),end)}\n\ndata: [DONE]\n\n"
            else choice(value,end).toString()
        val bytes = content.toByteArray()
        val mime = if (stream) "text/event-stream" else "application/json"
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nConnection: close\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }
}
