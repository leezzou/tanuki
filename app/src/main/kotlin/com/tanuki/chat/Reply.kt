package com.tanuki.chat

import android.content.Intent
import androidx.activity.ComponentActivity
import com.tanuki.ui.DshNativeController
import com.tanuki.web.DshTransport
import io.flutter.plugin.common.MethodCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/** 只接受当前投影中已完成的指定回答，不能直接重发或分享 Flutter 传来的任意文本。 */
private fun List<Frame>.answerIndex(seq: Int): Int {
    require(seq > 0)
    val pos = indexOfLast { it["seq"] == seq && it["text"] is String && it["user"] != true }
    require(pos >= 0)
    return pos
}

internal fun List<Frame>.retryPrompt(seq: Int): String {
    val pos = answerIndex(seq)
    require(this[pos]["partial"] != true)
    require(indexOfLast { it["text"] is String } == pos)
    val prompt = subList(0, pos).last { it["user"] == true }
    require(prompt["textOnly"] != false)
    return (prompt["text"] as String).also { require(it.isNotBlank() && it.length <= 64000) }
}

/** CLI 的继续令牌属于原对话。只在同一渠道创建新的文本上下文，不复制令牌、工具权限和草稿。 */
internal fun AgentThread.forkReply(seq: Int): AgentThread {
    val prefix = history.subList(0, history.answerIndex(seq) + 1)
    require(prefix.last()["partial"] != true && (prefix.last()["text"] as String).length <= 30000)
    val rows = AgentArchive.transcript(prefix, 30000)
    require(rows.length() > 0 && route.isNotBlank())
    return AgentThread(program).also { child ->
        child.route = route
        child.customIdentity = customIdentity
        child.models.pinned = models.pinned
        child.models.loseContext()
        child.activeModel = activeModel
        rows.objects().forEach(child::restoreMessage)
        child.title = "分支 · " + title.take(90)
    }
}

internal data class ReplyBranch(val id: String, val ready: Boolean)

/** 先取得真正的子会话，再处理它继承的排队消息。无法确定时停在原会话，避免误发旧任务。 */
internal suspend fun branchDsh(source: String, at: Int, title: String = "", call: suspend (String, JSONObject) -> Any?): ReplyBranch {
    require(source.isNotBlank() && at > 0)
    suspend fun request(method: String, data: JSONObject) =
        call("session/$method", JSONObject().put("request", data)) as JSONObject
    val id = request("fork", JSONObject().put("sessionId", source).put("atSeq", at)).getString("sessionId")
    require(id != source && id.isNotBlank() && id.length <= 128 && id.all { it.code in 0x21..0x7e } && id != "null")
    fun target() = JSONObject().put("sessionId", id)
    suspend fun queued(checkOrigin: Boolean): List<String> {
        val projection = request("projections", target())
        check(projection.optString("kind") == "sequenced")
        val inbox = projection.getJSONObject("values").getJSONObject("inbox")
        return listOf("next-turn","next-step").flatMap { lane ->
            inbox.getJSONArray(lane).objects().map { it.getString("id").also { key -> require(key.isNotBlank()) } }
        }.distinct().also { queued ->
            require(queued.size <= 64)
            if (queued.isNotEmpty() && checkOrigin) {
                // 只有在本次分支的收尾事件之后没有新写入时，才能安全地移除继承的队列。
                val through = projection.getInt("asOfSeq")
                check(through.toLong() - at in 1L..3L)
                val address = target().put("kind", "session")
                val records = request("page", JSONObject().put("address", address).put("throughSeq", through)
                    .put("maxMessages", 2)).getJSONArray("records")
                val tail = (0 until records.length()).map { records.getJSONObject(it).getJSONObject("event") }
                    .filter { it.getInt("seq") > at }
                check(tail.map { it.getInt("seq") } == (at + 1..through).toList())
                val kinds = tail.map { it.getString("type") }
                check(kinds.first() == "session/end-seed" && kinds.drop(1).all { it == "step/end" || it == "turn/end" })
            }
        }
    }
    return try {
        val inherited = queued(checkOrigin = true)
        for (item in inherited) {
            val removed = request("updateQueue", target().put("itemId",item)
                .put("action",JSONObject().put("kind","remove")))
            check(removed.optBoolean("accepted"))
        }
        val ready = inherited.isEmpty() || queued(checkOrigin = false).isEmpty()
        if (ready && title.isNotBlank()) {
            try {
                request("rename", target().put("title", "分支 · " + title.trim().take(60)))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* 名称设置失败不影响打开已建好的分支。 */ }
        }
        ReplyBranch(id, ready)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ReplyBranch(id, false) }
}

internal class ReplyController(
    private val activity: ComponentActivity, private val agents: AgentPool,
    private val controller: DshNativeController, private val transport: DshTransport,
) {
    private val busy = Mutex()

    suspend fun handle(call: MethodCall, connected: Boolean): String? {
        check(busy.tryLock())
        try {
            val seq = requireNotNull(call.argument<Int>("seq"))
            val current = agents.current
            val state = controller.state.value
            val id = requireNotNull(current?.id ?: state.selectedId)
            require(call.argument<String>("id") == id)
            val history = current?.history ?: chatHistory(state)
            val row = history[history.answerIndex(seq)]
            if (call.method == "shareReply") {
                val text = row["text"] as String
                require(text.length <= 64000)
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                activity.startActivity(Intent.createChooser(send, "分享回答"))
                return null
            }
            require(row["partial"] != true)
            if (current != null) {
                check(current.live && !current.running && !current.loading)
                if (!agents.remote) current.models.checkSend(requireNotNull(call.argument<String>("modelTicket")))
            }
            else check(connected && !state.loading && !state.running && !state.sending && !state.creating && !state.stopping)
            if (call.method == "retryReply") {
                val prompt = history.retryPrompt(seq)
                if (current == null) check(controller.send(prompt))
                else agents.send(current, prompt, clearDraft = false)
                return null
            }
            require(call.method == "forkReply")
            if (current != null) {
                agents.openBranch(current, seq)
                return null
            }
            val generation = controller.selectionGeneration
            val child = branchDsh(id, seq, state.selectedSession?.displayTitle ?: "新对话", transport::call)
            if (!child.ready) return "分支已创建，未能核对排队消息。请检查后再发送。"
            if (generation != controller.selectionGeneration || agents.current != null) return "分支已创建，请在对话列表中查看"
            controller.openSession(child.id)
            return null
        } finally {
            busy.unlock()
        }
    }
}
