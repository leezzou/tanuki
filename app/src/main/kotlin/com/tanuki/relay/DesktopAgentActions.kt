package com.tanuki.relay

import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

/** 每个已打开的电脑会话持有一个实例。页面只能回传本次展示的票据，不能指定会话、回合或操作参数。 */
internal class DesktopAgentActions(
    private val source: StateFlow<DesktopChatState>,
    private val agent: DesktopAgent,
    private val send: suspend (String) -> Unit,
    private val answer: suspend (DesktopAgentPrompt,Boolean) -> Unit,
    private val cancel: suspend () -> Unit,
    private val finish: suspend () -> Unit,
    private val preflight: (String) -> Unit = {}
) {
    constructor(chat: DesktopAgentChat, agent: DesktopAgent) : this(
        chat.state,agent,chat::send,chat::answer,chat::cancel,chat::finish,chat::preflight
    )

    private class Ticket<T : Any>(val target: T) {
        var id: String? = UUID.randomUUID().toString()

        fun consume(current: T?, supplied: Any?) {
            pairRequire(current === target && supplied is String && supplied == id,"操作已过期，请查看最新会话")
            id = null
        }
    }

    private val lock = Any()
    private var approval: Ticket<DesktopAgentPrompt>? = null
    private var cancellation: Ticket<DesktopChatMessage>? = null
    private var sending = false
    private var controlling = false
    private var retired = false
    private var lastSend: DesktopChatState? = null

    // 原生记录仅在本轮输入已经得到电脑确认时才追加用户消息，流式回答重用同一条用户消息对象。
    private fun turn(state: DesktopChatState): DesktopChatMessage? =
        if (state.busy && state.canCancel && !state.closed && !retired)
            state.messages.lastOrNull { it.user } else null

    private fun canAllow(prompt: DesktopAgentPrompt, state: DesktopChatState) =
        !state.sendBlocked && prompt.canAllow && agent == DesktopAgent.CLAUDE && state.mode == "default" && !prompt.detail.isNullOrBlank()

    fun snapshot(state: DesktopChatState = source.value): Map<String,Any?> = synchronized(lock) {
        // 旧的收集回调可能晚于新事件到达，不能让它重新给已过期的问题签发票据。
        val latest = source.value
        val value = if (state === latest) state else latest
        if (value.closed) retired = true
        val row = turn(value)
        if (cancellation?.target !== row) {
            cancellation = row?.let { Ticket(it) }
            approval = null
        }
        val stop = cancellation?.id
        val prompt = value.pending?.takeIf { stop != null }
        if (approval?.target !== prompt) approval = prompt?.let { Ticket(it) }
        val ticket = approval?.id
        val pending = if (prompt == null || ticket == null) null else mapOf(
            "ticket" to ticket,"tool" to prompt.tool,"detail" to prompt.detail,"canAllow" to canAllow(prompt,value)
        )
        mapOf(
            "agent" to agent.id,"model" to value.model,"mode" to value.mode,"cwd" to value.cwd,
            "busy" to (value.busy && !retired),"canCancel" to (stop != null),"cancelTicket" to stop,
            "messages" to value.messages.map { message ->
                buildMap<String,Any> {
                    put("user",message.user)
                    put("text",message.text)
                    if (message.interrupted) put("interrupted",true)
                }
            },
            "pending" to pending,"notice" to value.notice,"closed" to retired,"sendBlocked" to value.sendBlocked
        )
    }

    /** 先在本地占用操作，离开锁后才调用网络。提交等回执期间仍可停止已确认的回合。 */
    private fun prepare(method: String, args: Map<*,*>): suspend () -> Unit = synchronized(lock) {
        val current = source.value
        pairRequire(!retired && !current.closed,"电脑连接已关闭")
        pairRequire(!controlling,"正在处理上一次操作")
        when (method) {
            "send" -> {
                val text = args["text"] as? String ?: throw PairProblem("请输入普通文本")
                pairRequire(args.size == 1 && !sending && !current.busy && !current.sendBlocked && current !== lastSend,
                    "当前会话不可发送或仍在执行")
                DesktopAgentPolicy.input(text)
                // 被本地长度或上下文校验挡住的提问尚未提交，允许改短后再发。
                preflight(text)
                sending = true
                lastSend = current
                suspend { send(text) }
            }
            "answer" -> {
                val allow = args["allowOnce"] as? Boolean ?: throw PairProblem("请选择同意或拒绝")
                val prompt = current.pending ?: throw PairProblem("申请已失效")
                val row = turn(current)
                pairRequire(args.size == 2 && row != null && row === cancellation?.target &&
                    cancellation?.id != null && (!allow || canAllow(prompt,current)),"申请已变化或需要在电脑上确认")
                val ticket = approval ?: throw PairProblem("请查看当前申请")
                ticket.consume(prompt,args["ticket"])
                controlling = true
                suspend { answer(prompt,allow) }
            }
            "cancel" -> {
                pairRequire(args.size == 1,"请确认要停止的回合")
                val ticket = cancellation ?: throw PairProblem("当前没有可停止的回合")
                ticket.consume(turn(current),args["ticket"])
                approval = null
                controlling = true
                suspend { cancel() }
            }
            "finish" -> {
                pairRequire(args.isEmpty() && !sending && !current.busy,"请先等待本轮结束")
                // 在网络调用前独占操作，成功或确实断线后再关闭页面。
                // 后台任务可能恰好在这里出现，本地拒绝结束时会话仍能继续使用。
                controlling = true
                approval = null
                cancellation = null
                suspend {
                    finish()
                    synchronized(lock) { retired = true }
                }
            }
            else -> throw PairProblem("不支持此电脑操作")
        }
    }

    suspend fun run(method: String, args: Map<*,*>) {
        currentCoroutineContext().ensureActive()
        val execute = prepare(method,args)
        try {
            execute()
        } catch (e: DesktopWriteSkipped) {
            currentCoroutineContext().ensureActive()
            throw PairProblem(when (e.op) {
                "submit" -> "电脑任务已变化，消息未发送，请先核对会话"
                "close" -> "电脑上仍有任务，未结束会话"
                "cancel" -> "当前回合已结束，未发送停止请求"
                else -> "申请已变化，未发送本次答复"
            })
        } catch (_: Exception) {
            // 宿主协程被取消时保留结构化取消，其余异常都不能把连接详情带回页面。
            currentCoroutineContext().ensureActive()
            throw PairProblem(when (method) {
                "send" -> "发送结果未确认，请在电脑上检查，避免重复发送"
                "answer" -> "申请可能已处理，请在电脑上确认"
                "cancel" -> "停止结果未确认，请在电脑上检查"
                else -> "无法确认会话是否已结束，请在电脑上检查"
            })
        } finally {
            synchronized(lock) {
                if (method == "send") sending = false else controlling = false
            }
        }
    }
}
