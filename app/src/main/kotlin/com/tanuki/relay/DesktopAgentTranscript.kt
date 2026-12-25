package com.tanuki.relay

import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal class DesktopChatMessage(
    val user: Boolean, val text: String, private val streaming: Boolean = false, val interrupted: Boolean = false
) {
    fun incomplete() = if (streaming) DesktopChatMessage(false,"未完成的回复 · 仅临时显示\n\n$text") else this
}

internal class DesktopChatState(
    val messages: List<DesktopChatMessage>,
    val model: String?,
    val mode: String,
    val cwd: String,
    val busy: Boolean,
    val canCancel: Boolean,
    val pending: DesktopAgentPrompt?,
    val notice: String?,
    val closed: Boolean,
    val sendBlocked: Boolean = false,
)

/**
 * 会话只有一个写入点。仅认可本机提交且被对应回合原样确认的输入。
 * Codex 可能先回答再确认提交，Claude 也可能先确认再产生 turn.start。
 */
internal class DesktopAgentTranscript(private val agent: DesktopAgent, private val selected: String) {
    class Input(val text: String, val id: String = UUID.randomUUID().toString()) {
        val echo = CompletableDeferred<Unit>()
        var turn = 0L
        var token = 0L
        var confirmed = false
        var ended = false
        var cancelling = false
    }

    private class Question(val id: String, val prompt: DesktopAgentPrompt, val question: Boolean)
    private var identity: DesktopAgentIdentity? = null
    private var mode = ""
    private var model: String? = null
    private var initialModel: String? = null
    private var sawReady = false
    private var firstEnded = false
    private var stopUncertain = false
    private val background = mutableMapOf<String,String>()
    private var unnamedTasks = 0
    private val tasks: Int get() = background.size + unnamedTasks
    private var resolution: String? = null
    private var input: Input? = null
    private var lastRestored: Pair<String,String>? = null

    @Synchronized fun restoredMessage() = lastRestored.also { lastRestored = null }
    private var posting = false
    private var deciding = false
    private var finishing = false
    private var closed = false
    private var lastTurn = 0L
    private var lastToken = 0L
    private val prompts = mutableMapOf<String,Question>()
    private val seen = mutableSetOf<String>()
    private val messages = mutableListOf<DesktopChatMessage>()
    private var size = 0
    private var draft: StringBuilder? = null
    private var attempt: String? = null
    private var interrupted = false
    private val withdrawn = mutableSetOf<String>()
    private var lastDelta = 0L
    private var notice: String? = null
    private val flow = MutableStateFlow(snapshot())
    val state = flow.asStateFlow()

    private fun active() = input?.takeIf { !it.ended }
    private fun busy() = posting || deciding || finishing || active() != null || tasks != 0

    private fun snapshot(): DesktopChatState {
        val rows = messages.toMutableList()
        draft?.takeIf { it.isNotEmpty() }?.let {
            val row = DesktopChatMessage(false,it.toString(),streaming = true)
            rows += if (interrupted) row.incomplete() else row
        }
        val current = active()
        val canStop = current != null && current.token != 0L && current.confirmed && !current.cancelling && !deciding
        val status = when {
            closed -> notice
            stopUncertain -> "电脑未确认停止，暂时不能发消息。请在电脑上检查，空闲后可结束会话。"
            tasks != 0 && current == null -> "电脑上仍有后台任务，完成后可继续"
            else -> notice
        }
        return DesktopChatState(Collections.unmodifiableList(rows),model,mode,identity?.cwd ?: selected,
            !closed && busy(),!closed && canStop,
            if (!closed && !deciding && canStop) prompts.values.firstOrNull()?.prompt else null,status,closed,stopUncertain)
    }

    private fun update() { flow.value = snapshot() }

    @Synchronized fun open(view: JSONObject): PairProblem? {
        check(!closed && identity == null)
        identity = DesktopAgentPolicy.identity(agent,selected,view)
        // 只有原生主机已证明是刚创建、同一目录、没有任务的新空会话，才允许定向收尾。
        // 如果身份、历史或后续活动不确定，直接断开，不向电脑发结束命令。
        val caps = view.objectAt("capabilities")
        mode = try {
            DesktopAgentPolicy.mode(agent,caps)
        } catch (rejected: PairProblem) {
            return rejected
        }
        initialModel = DesktopAgentPolicy.model(caps)
        model = initialModel
        pairRequire(!view.has("syntheticBypass") || view.opt("syntheticBypass") == false,"电脑当前权限模式不可用")
        val events = view.getJSONArray("events")
        for (index in 0 until events.length()) {
            val row = events.getJSONObject(index)
            event(row,row.text("type"))
        }
        update()
        return null
    }

    /** 只允许同一 Claude SDK 在首次 system/init 内确认默认值。切换会话或改变模式不能沿用原授权。 */
    private fun ready(event: JSONObject) {
        val target = checkNotNull(identity)
        val changed = "电脑会话、目录或权限已变化，请在电脑上确认"
        val actual = DesktopAgentPolicy.modelValue(event.opt("model"))
        pairRequire(!sawReady && !firstEnded && !event.has("parentCallId") &&
            event.opt("sessionId") == target.key.substringAfter('/') && event.opt("cwd") == target.cwd &&
            (event.has("permissionMode") || event.has("mode")) &&
            (!event.has("permissionMode") || event.opt("permissionMode") == mode) &&
            (!event.has("mode") || event.opt("mode") == mode) &&
            (!event.has("synthetic") || event.opt("synthetic") == false) &&
            (!event.has("syntheticBypass") || event.opt("syntheticBypass") == false),changed)
        if (actual != model) {
            pairRequire(DesktopAgentPolicy.resolves(agent,model,actual) && !event.has("provider") &&
                !event.has("source"),"电脑上的模型已变化，请重新确认")
            model = actual
            resolution = "Claude 已确认本次模型为 $actual"
            notice = resolution
        }
        sawReady = true
    }

    private fun changedModel(event: JSONObject) {
        pairRequire(event.opt("source") != "fallback" && !event.has("provider") &&
            DesktopAgentPolicy.modelValue(event.opt("model")) == model,
            "电脑报告模型或渠道变化，请在电脑上确认")
    }

    @Synchronized fun bookmark(pairingId: String, revision: String): DesktopAgentBookmark {
        check(!closed && mode.isNotEmpty())
        return DesktopAgentBookmark.created(pairingId,revision,checkNotNull(identity),mode,initialModel)
    }

    @Synchronized fun original(): DesktopAgentIdentity = checkNotNull(identity)

    /** 恢复只导入有本机回执和完整轮次证据的正文，不还原待批操作、输入框或取消票据。 */
    @Synchronized fun restore(owner: DesktopAgentBookmark, view: JSONObject) {
        check(!closed && identity == null && owner.agent == agent && owner.cwd == selected)
        val deliveries = DesktopAgentPolicy.receipts(owner,view,true)
        val ids = deliveries.accepted
        identity = DesktopAgentIdentity(agent,owner.key,owner.instance,owner.cwd)
        mode = owner.mode
        initialModel = owner.model
        model = initialModel
        val history = view.getJSONArray("events")
        val invalid = "电脑记录已变化或不完整，无法安全恢复，请在电脑上检查"
        pairRequire(history.length() <= 8192,invalid)
        val inputs = mutableMapOf<String,String>()
        for (index in 0 until history.length()) {
            val row = history.getJSONObject(index)
            if (row.opt("type") != "user.message" || !row.isNull("parentCallId")) continue
            val id = row.text("id")
            val text = row.text("text")
            pairRequire(row.opt("source") == "user" && id in ids && id !in inputs,invalid)
            DesktopAgentPolicy.input(text)
            inputs[id] = text
        }
        pairRequire(inputs.keys.toList() == ids,invalid)
        var turns = 0
        var queued = 0
        val finalized = mutableSetOf<String>()
        val received = mutableSetOf<String>()
        for (index in 0 until history.length()) {
            val row = history.getJSONObject(index)
            val type = row.text("type")
            if (type == "session.reset") throw PairProblem(invalid)
            if (!row.isNull("parentCallId") && !backgroundEvent(type)) continue
            when (type) {
                "turn.start" -> {
                    val id = row.text("userMessageId")
                    pairRequire(active() == null && ids.getOrNull(turns) == id,invalid)
                    input = Input(inputs.getValue(id),id)
                    event(row,type)
                }
                "turn.end" -> {
                    pairRequire(prompts.isEmpty(),invalid)
                    event(row,type,replay = true)
                    turns++
                }
                "input.delivery" -> {
                    val id = row.text("clientMessageId")
                    pairRequire(row.opt("placement") == "turn" && !row.has("error") && id !in finalized,invalid)
                    when (row.opt("state")) {
                        "received" -> pairRequire(!row.has("result") && received.add(id) &&
                            (id in ids || id in deliveries.dropped),invalid)
                        "accepted" -> pairRequire(id in ids && finalized.add(id) &&
                            row.optJSONObject("result")?.let(DesktopAgentPolicy::accepted) == true,invalid)
                        "refused" -> pairRequire(id in deliveries.dropped && finalized.add(id) &&
                            DesktopAgentPolicy.dropped(row),invalid)
                        else -> throw PairProblem(invalid)
                    }
                }
                "pending.changed" -> queued = row.getJSONArray("items").length()
                // Codex 的 running 可在 turn.start 之前出现，最终空闲状态由主机快照另行核对。
                "session.status" -> pairRequire(row.opt("status") in setOf("idle","running","requires-action"),invalid)
                else -> event(row,type)
            }
        }
        pairRequire(turns == ids.size && active() == null && prompts.isEmpty() && tasks == 0 && queued == 0,invalid)
        verify(view.objectAt("capabilities"))
        if (ids.size + deliveries.dropped.size != owner.submissions.size)
            notice = "部分输入未在电脑上确认，未补发，请先核对会话"
        else if (deliveries.dropped.isNotEmpty()) notice = "电脑曾拒绝接收消息，已恢复确认过的对话，未补发"
        // 仅在完整校验历史和回执后向重连流程提供一次核对，不持久化消息正文。
        lastRestored = owner.submissions.lastOrNull()?.let { id -> inputs[id]?.let { id to it } }
        input = null
        update()
    }

    private fun checkMode(event: JSONObject) {
        pairRequire(event.opt("modeId") == mode && (!event.has("synthetic") || event.opt("synthetic") == false),
            "电脑权限模式已变化，已断开本次连接")
    }

    @Synchronized fun verify(caps: JSONObject) {
        check(!closed)
        pairRequire(DesktopAgentPolicy.mode(agent,caps) == mode && DesktopAgentPolicy.model(caps) == model,
            "电脑上的模型或权限已变化，请重新确认")
    }

    @Synchronized fun confirmActive(view: JSONObject) {
        val own = active()
        val turn = view.objectAt("activeTurn")
        pairRequire(!closed && own != null && own.confirmed &&
            turn.number("turn") == own.turn && turn.number("turnToken") == own.token,
            "电脑上的回合已变化，请在电脑上检查")
    }

    @Synchronized fun request(): JSONObject {
        pairRequire(!closed,"电脑连接已关闭")
        return JSONObject().put("key",checkNotNull(identity).key)
    }

    @Synchronized fun preflight(text: String) {
        pairRequire(!stopUncertain,"电脑未确认停止，请检查电脑上的任务")
        pairRequire(!closed && !busy() && mode.isNotEmpty(),"当前会话不可发送或仍在执行")
        DesktopAgentPolicy.input(text)
        pairRequire(messages.size < 250 && size + text.length <= 450000,"会话已较长，请结束后新建会话")
    }

    @Synchronized fun begin(text: String): Input {
        preflight(text)
        posting = true
        notice = null
        return Input(text).also { input = it; update() }
    }

    // 以下复核只撤回尚未写入的本机操作。已登记的消息号仍保留在书签中，
    // 避免状态不同步时回收或重用消息号。未发送的正文留给用户自行决定是否重试。
    @Synchronized fun maySubmit(own: Input): Boolean {
        check(!closed && posting && input === own && own.turn == 0L && !own.confirmed && !own.ended)
        if (tasks == 0 && !stopUncertain) return true
        posting = false
        input = null
        update()
        return false
    }

    @Synchronized fun mayFinish(): Boolean {
        check(!closed && finishing)
        if (tasks == 0 && active() == null && !posting && !deciding) return true
        finishing = false
        update()
        return false
    }

    @Synchronized fun mayCancel(target: JSONObject): Boolean {
        check(!closed && target.opt("instanceId") == checkNotNull(identity).instance)
        val current = active() ?: return false
        return current.cancelling && current.confirmed && current.token == target.number("turnToken")
    }

    @Synchronized fun mayAnswer(prompt: DesktopAgentPrompt, allow: Boolean): Boolean {
        check(!closed && deciding)
        val current = active()
        if (current != null && current.confirmed && !current.cancelling &&
            prompts.values.firstOrNull()?.prompt === prompt &&
            (!allow || !stopUncertain && mode == "default" && prompt.canAllow)) return true
        deciding = false
        update()
        return false
    }

    @Synchronized fun submitted(own: Input, result: JSONObject) {
        check(input === own && !closed && posting)
        pairRequire(DesktopAgentPolicy.accepted(result),
            "电脑未接受本次输入，请在电脑上确认")
        posting = false
        update()
    }

    @Synchronized fun cancellation(): JSONObject {
        val own = active()
        pairRequire(!closed && own != null && state.value.canCancel,"当前没有可停止的回合")
        checkNotNull(own).cancelling = true
        notice = "正在请求电脑停止"
        update()
        return JSONObject().put("instanceId",checkNotNull(identity).instance).put("turnToken",own.token)
    }

    @Synchronized fun cancelled(target: JSONObject, result: JSONObject) {
        val actual = result.objectAt("target")
        check(actual.text("instanceId") == target.text("instanceId") &&
            actual.number("turnToken") == target.number("turnToken"))
        // 结束事件与停止回执可以任意先后到达。上游未确认停止时，该实例仍会拒绝后续输入。
        if (closed || input?.token != target.number("turnToken")) return
        stopped(result)
        if (active() != null) notice = when (result.opt("outcome")) {
            "confirmed" -> "电脑已接收停止请求"
            "skipped" -> "停止请求已失效，请检查电脑上的任务"
            else -> notice
        }
        update()
    }

    private fun stopped(receipt: JSONObject) {
        val target = receipt.objectAt("target")
        check(target.text("instanceId") == checkNotNull(identity).instance && target.number("turnToken") > 0)
        if (receipt.opt("outcome") !in setOf("confirmed","skipped")) stopUncertain = true
    }

    @Synchronized fun decision(prompt: DesktopAgentPrompt, allow: Boolean): Pair<String,JSONObject> {
        val next = prompts.values.firstOrNull()
        pairRequire(!closed && state.value.pending === prompt && next?.prompt === prompt &&
            (!allow || prompt.canAllow && mode == "default"),"申请已变化或需要在电脑上确认")
        deciding = true
        update()
        val args = request().put("requestId",checkNotNull(next).id)
        return if (next.question) "question" to args.put("answers",JSONObject.NULL)
        else "permission" to args.put("decision",JSONObject().put("kind",if (allow) "allow-once" else "reject"))
    }

    @Synchronized fun decided(prompt: DesktopAgentPrompt, result: JSONObject) {
        prompts.entries.removeAll { it.value.prompt === prompt }
        deciding = false
        if (result.has("already")) notice = "该请求已在其他位置处理"
        update()
    }

    @Synchronized fun finish(): JSONObject {
        pairRequire(!closed && !busy() && tasks == 0,"请先停止当前回合或后台任务，等电脑确认后再结束会话")
        finishing = true
        update()
        return request()
    }

    @Synchronized fun stop(reason: String) {
        if (closed) return
        closed = true
        notice = reason
        input?.echo?.completeExceptionally(PairProblem(reason))
        input = null
        prompts.clear()
        // 异常帧可能在中途失败，关闭时只保留已经整批验证并发布过的 UI 快照。
        val previous = flow.value
        val rows = Collections.unmodifiableList(previous.messages.map { it.incomplete() })
        flow.value = DesktopChatState(rows,previous.model,previous.mode,previous.cwd,
            false,false,null,reason,true)
        messages.clear()
        clearDraft()
        withdrawn.clear()
        identity = null
    }

    private fun add(user: Boolean, text: String, incomplete: Boolean = false) {
        if (text.isEmpty()) return
        pairRequire(messages.size < 256 && text.length <= 524288 - size,"会话内容过多，请在电脑上继续查看")
        messages += DesktopChatMessage(user,text,interrupted = incomplete)
        size += text.length
    }

    private fun owned(): Input = checkNotNull(active()).also { check(it.confirmed) }

    private fun clearDraft() {
        draft = null
        attempt = null
        interrupted = false
    }

    private fun withdraw(id: String) {
        require(id.length in 1..512 && (id in withdrawn || withdrawn.size < 512))
        withdrawn += id
        if (id == attempt) clearDraft()
    }

    private fun answer(event: JSONObject, type: String) {
        val own = owned()
        if (event.has("turn")) check(event.number("turn") == own.turn)
        val source = event.opt("attemptId") as? String
        if (source != null && source in withdrawn) return
        if (type == "assistant.delta") {
            val delta = event.objectAt("delta")
            if (source != null && source != attempt) attempt?.let(::withdraw)
            if (delta.opt("kind") != "text") return
            val id = event.text("attemptId")
            if (attempt != id) { attempt = id; draft = StringBuilder() }
            val text = delta.text("text")
            require(text.length <= 524288 - size - checkNotNull(draft).length)
            draft?.append(text)
        } else {
            if (event.opt("canonical") != true) return
            val blocks = event.getJSONArray("blocks")
            // Claude 在缺少最后一条完整消息时也可能先发空正文，再通知中断。
            // 仅同次尝试、没有任何正文块时等到回合结束。显式空文本、工具和撤回都不能补回。
            var noBody = !source.isNullOrBlank() && source == attempt
            val text = buildString {
                for (index in 0 until blocks.length()) {
                    val block = blocks.getJSONObject(index)
                    if (block.opt("type") != "reasoning") noBody = false
                    if (block.opt("type") == "text") append(block.text("text"))
                }
            }
            if (!noBody) clearDraft()
            // 桌面端有时会保留已中断的正式正文。标识跟随该消息，不能因下一轮开始而消失。
            add(false,text,incomplete = event.opt("interrupted") == true)
        }
    }

    private fun prompt(event: JSONObject, question: Boolean) {
        val current = owned()
        val req = event.objectAt("request")
        for (source in listOf(event,req)) {
            if (source.has("turn")) require(source.number("turn") == current.turn)
            if (source.has("turnToken")) require(current.token > 0 && source.number("turnToken") == current.token)
        }
        val id = req.text("requestId")
        require(id.length in 1..512 && seen.size < 512 && prompts.size < 8 && seen.add(id))
        val offered = DesktopAgentPolicy.prompt(agent,checkNotNull(identity).cwd,req,question)
        val prompt = if (offered.canAllow && mode != "default") DesktopAgentPrompt(offered.tool,null,false)
            else offered
        prompts[id] = Question(id,prompt,question)
    }

    private fun backgroundEvent(type: String) = type == "task.start" || type == "task.end" ||
        type == "subagent.start" || type == "subagent.end"

    private fun taskKey(id: String) = id.also { require(it.isNotBlank() && it.length <= 512) }

    // Claude 可能只通知任务起止，子助手会带父调用号。未收到相应结束或完整快照时不能关闭电脑实例。
    private fun backgroundEvent(row: JSONObject, type: String) {
        val kind = type.substringBefore('.')
        val starting = type.endsWith(".start")
        if (starting && row.opt("background") != true) return
        val id = taskKey(row.text(if (kind == "task") "taskId" else "agentId"))
        val previous = background[id]
        require(previous == null || previous.isEmpty() || previous == kind)
        if (starting) {
            require(previous != null || background.size < 512)
            background[id] = kind
        } else if (row.opt("status") in setOf("completed","failed","stopped","cancelled")) {
            background.remove(id)
        }
    }

    private fun tasksSnapshot(row: JSONObject) {
        val count = DesktopAgentPolicy.tasks(row)
        require(count <= 512)
        val entries = row.optJSONArray("taskIds")
        val active = mutableSetOf<String>()
        if (entries != null) for (i in 0 until entries.length()) {
            require(active.add(taskKey(entries.get(i) as String)))
        }
        background.keys.retainAll(active)
        active.forEach { background.putIfAbsent(it,"") }
        unnamedTasks = count - active.size
    }

    private fun event(event: JSONObject, type: String, replay: Boolean = false) {
        if (type == "session.reset") throw PairProblem("电脑已切换会话，旧操作已失效")
        if (backgroundEvent(type)) return backgroundEvent(event,type)
        if (!event.isNull("parentCallId")) return
        when (type) {
            "tasks.snapshot" -> tasksSnapshot(event)
            "turn.cancel.receipt" -> stopped(event)
            "session.ready" -> ready(event)
            "mode.changed" -> checkMode(event)
            "model.changed" -> changedModel(event)
            "session.status" -> when (event.text("status")) {
                "disposed" -> throw PairProblem("电脑会话已结束")
                "running","requires-action" -> check(active() != null)
            }
            "input.delivery" -> {
                check(event.text("clientMessageId") == input?.id && event.opt("placement") == "turn")
                if (DesktopAgentPolicy.dropped(event)) throw PairProblem("电脑拒绝接收本次输入，确认账号后可重新连接")
                pairRequire(event.opt("state") in setOf("received","accepted"),"电脑未确认本次输入，请在电脑上检查")
            }
            "turn.start" -> {
                val own = checkNotNull(active())
                val number = event.number("turn")
                check(own.turn == 0L && number > lastTurn && event.opt("origin") == "user" &&
                    event.opt("userMessageId") == own.id)
                own.turn = number
                lastTurn = number
            }
            "user.message" -> {
                if (event.opt("source") != "user") return
                val own = checkNotNull(active())
                check(!own.confirmed && event.number("turn") == own.turn &&
                    event.opt("id") == own.id && event.opt("text") == own.text)
                // 收到下一条已核对的输入才清掉临时片段。发送前被阻止时仍可查看上一轮。
                clearDraft()
                withdrawn.clear()
                add(true,own.text)
                own.confirmed = true
            }
            "assistant.delta","assistant.message" -> answer(event,type)
            "assistant.attempt.start" -> {
                val id = event.text("attemptId")
                if (id !in withdrawn && id != attempt) attempt?.let(::withdraw)
            }
            "assistant.attempt.end" -> if (event.opt("outcome") != "committed") {
                withdraw(event.text("attemptId"))
            }
            "permission.request","question.request" -> prompt(event,type == "question.request")
            "permission.settled","question.settled" -> prompts.remove(event.text("requestId"))
            "turn.end" -> {
                val own = owned()
                check(event.number("turn") == own.turn)
                own.ended = true
                firstEnded = true
                prompts.clear()
                val kind = event.optJSONObject("reason")?.opt("kind")
                // 临时片段只在当前窗口展示，永远不写入 messages、恢复记录或下一轮请求。
                if (!replay && kind in setOf("aborted","interrupted","error") && !draft.isNullOrBlank()) {
                    interrupted = true
                } else clearDraft()
                notice = when {
                    own.cancelling -> "本轮已结束"
                    kind == "completed" -> resolution
                    else -> "本轮未正常完成，请在电脑上检查"
                }
                resolution = null
            }
        }
    }

    @Synchronized fun receive(frame: JSONObject) {
        if (closed) return
        check(mode.isNotEmpty())
        val id = checkNotNull(identity)
        check(frame.opt("key") == id.key)
        if (frame.opt("op") == "closed") throw PairProblem("电脑会话已结束")
        check(frame.opt("op") == "events" && frame.opt("instanceId") == id.instance && frame.has("activeTurn"))
        val events = frame.getJSONArray("events")
        require(events.length() <= 2048)
        var onlyDelta = true
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            val type = event.text("type")
            if (type != "assistant.delta") onlyDelta = false
            event(event,type)
        }
        val current = active()
        if (!frame.isNull("activeTurn")) {
            val turn = frame.objectAt("activeTurn")
            check(current != null && current.turn == turn.number("turn"))
            val token = turn.number("turnToken")
            if (current.token == 0L) {
                check(token > lastToken)
                current.token = token
                lastToken = token
            } else check(current.token == token)
        } else check(current == null || current.turn == 0L)
        // 合并密集的文字增量，结束与权限事件始终立即送到界面。
        val now = System.nanoTime()
        if (!onlyDelta || now - lastDelta >= 32000000L) {
            update()
            lastDelta = now
        }
        input?.takeIf { it.confirmed && !it.echo.isCompleted }?.echo?.complete(Unit)
    }
}
