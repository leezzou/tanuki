package com.tanuki.relay

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** 一次连接只服务本机创建的一个实例。断开不会结束电脑上的会话，恢复必须由用户明确发起。 */
internal class DesktopAgentChat private constructor(
    private val tunnel: DesktopTunnel,
    private val transcript: DesktopAgentTranscript,
    private val save: suspend (DesktopAgentBookmark) -> Unit,
    disconnect: () -> Unit
) : Closeable {
    val state: StateFlow<DesktopChatState> = transcript.state
    private val watcher = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wire = DesktopAgentWire(tunnel,transcript::receive) { reason ->
        watcher.cancel()
        transcript.stop(reason)
        disconnect()
    }
    private val observing = Mutex()
    private val submitting = Mutex()
    private val answering = Mutex()

    private lateinit var owner: DesktopAgentBookmark

    private suspend fun clients(target: DesktopAgentIdentity, attached: Boolean, idle: Boolean) {
        try {
            DesktopAgents.owner(DesktopHttp(tunnel).agentSnapshot(false,target.agent),target,attached,idle)
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: Exception) {
            val reason = (e as? PairProblem)?.message ?: "无法核实电脑上的会话归属，连接已断开"
            wire.stop(reason)
            throw PairProblem(reason)
        }
    }

    /** v1 没有跨客户端互斥锁。轮询用于发现新增客户端，不能消除最后一次核对之后的竞态。 */
    private fun observe() {
        watcher.launch {
            while (isActive) {
                delay(8000)
                try {
                    observing.withLock {
                        if (isActive) clients(owner.identity,attached = true,idle = false)
                    }
                } catch (_: PairProblem) {
                    return@launch
                }
            }
        }
    }

    private suspend fun persist(next: DesktopAgentBookmark) {
        try {
            save(next)
            owner = next
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (_: Exception) {
            val reason = "本机未能保存会话归属，已断开。请在电脑上检查"
            wire.stop(reason)
            throw PairProblem(reason)
        }
    }

    /** 只取该 key 的状态及投递回执，不启动进程、不接收历史正文、不替换现有订阅。 */
    private suspend fun verify(idle: Boolean = true) {
        val expected = owner
        wire.call("attach",transcript.request().put("feed",true)) {
            DesktopAgentPolicy.receipts(expected,it,idle)
            transcript.verify(it.objectAt("capabilities"))
            if (!idle) transcript.confirmActive(it)
        }
        clients(expected.identity,attached = true,idle = idle)
    }

    fun restoredMessage() = transcript.restoredMessage()

    fun preflight(text: String) {
        transcript.preflight(text)
        pairRequire(owner.submissions.size < DesktopAgentBookmark.LIMIT,"会话已较长，请结束后新建会话")
    }

    suspend fun send(text: String) {
        pairRequire(submitting.tryLock(),"正在发送，请稍候")
        try {
            preflight(text)
            val input = transcript.begin(text)
            try {
                // 先登记新号，之后即使回执丢失也不会猜测是否送达或自动重发。
                persist(owner.next(input.id))
                verify()
                val body = JSONObject().put("text",input.text).put("clientMessageId",input.id)
                wire.call("submit",transcript.request().put("input",body).put("placement","turn"),
                    beforeWrite = { transcript.maySubmit(input) }) {
                    transcript.submitted(input,it)
                }
                if (withTimeoutOrNull(45000) { input.echo.await() } == null) {
                    val error = "电脑未返回本次输入，请在电脑上确认，不要重复发送"
                    wire.stop(error)
                    throw PairProblem(error)
                }
            } catch (e: CancellationException) {
                close()
                throw e
            }
        } finally {
            submitting.unlock()
        }
    }

    suspend fun cancel() {
        val target = transcript.cancellation()
        wire.call("cancel",transcript.request().put("cause","user").put("target",target),
            beforeWrite = { transcript.mayCancel(target) }) {
            transcript.cancelled(target,it)
        }
    }

    suspend fun answer(prompt: DesktopAgentPrompt, allowOnce: Boolean) {
        pairRequire(answering.tryLock(),"正在处理上一条申请")
        try {
            pairRequire(state.value.pending === prompt && (!allowOnce || prompt.canAllow),"申请已变化或需要在电脑上确认")
            verify(idle = false)
            val (op,args) = transcript.decision(prompt,allowOnce)
            wire.call(op,args,beforeWrite = { transcript.mayAnswer(prompt,allowOnce) }) {
                transcript.decided(prompt,it)
            }
        } finally {
            answering.unlock()
        }
    }

    /** 明确结束当前空闲会话。断开或从手机移除设备本身不等于电脑停止了任务。 */
    suspend fun finish() = observing.withLock {
        // 电脑会先将会话移出列表，再等待进程退出。不能让轮询在此期间抢先断开回执通道。
        val args = transcript.finish()
        verify()
        wire.call("close",args,beforeWrite = transcript::mayFinish)
        wire.stop("电脑会话已结束")
    }

    override fun close() = wire.stop()

    companion object {
        /** 显式绑定仍在运行的同一实例。绝不通过启动接口重建会话，也不重放旧输入或审批。 */
        internal suspend fun resume(
            tunnel: DesktopTunnel, owner: DesktopAgentBookmark,
            save: suspend (DesktopAgentBookmark) -> Unit, disconnect: () -> Unit
        ): DesktopAgentChat {
            val transcript = DesktopAgentTranscript(owner.agent,owner.cwd)
            val chat = DesktopAgentChat(tunnel,transcript,save,disconnect)
            try {
                chat.owner = owner
                chat.clients(owner.identity,attached = false,idle = true)
                chat.wire.connect()
                fun request() = JSONObject().put("key",owner.key)
                // 第一次核对不读日志；只有原实例、原模式、已知回执与允许的模型才可取得正文。
                chat.wire.call("attach",request().put("feed",true)) {
                    DesktopAgentPolicy.receipts(owner,it,true)
                    val caps = it.objectAt("capabilities")
                    val current = DesktopAgentPolicy.model(caps)
                    pairRequire(owner.mode == DesktopAgentPolicy.mode(owner.agent,caps) &&
                        (owner.model == current || DesktopAgentPolicy.resolves(owner.agent,owner.model,current)),
                        "电脑上的模型或权限已变化，请在电脑上检查")
                }
                chat.wire.call("attach",request()) { transcript.restore(owner,it) }
                chat.clients(owner.identity,attached = true,idle = true)
                pairRequire(tunnel.usable() && !chat.state.value.closed,"电脑连接已关闭")
                chat.observe()
                return chat
            } catch (e: Exception) {
                chat.close()
                throw e
            }
        }

        internal suspend fun open(
            tunnel: DesktopTunnel, agent: DesktopAgent, cwd: String, pairingId: String,
            revision: String, save: suspend (DesktopAgentBookmark) -> Unit, disconnect: () -> Unit
        ): DesktopAgentChat {
            DesktopAgentPolicy.directory(cwd)
            val transcript = DesktopAgentTranscript(agent,cwd)
            val chat = DesktopAgentChat(tunnel,transcript,save,disconnect)
            try {
                chat.wire.connect()
                DesktopAgents.beforeOpen(DesktopHttp(tunnel).agentSnapshot(full = true,only = agent),agent)
                val target = JSONObject().put("kind","create").put("cwd",cwd)
                val args = JSONObject().put("backend",agent.id).put("target",target).put("lang","zh")
                // mode、model 等参数会改动电脑端持久设置。这里只核对实际返回的权限。
                var rejected: PairProblem? = null
                chat.wire.call("open",args,75000) { rejected = transcript.open(it) }
                rejected?.let { problem ->
                    try {
                        chat.clients(transcript.original(),attached = true,idle = true)
                        chat.wire.call("close",transcript.finish(),5000,beforeWrite = transcript::mayFinish)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        throw PairProblem("电脑权限模式不符合要求，请在电脑上核对新会话")
                    }
                    throw problem
                }
                val record = transcript.bookmark(pairingId,revision)
                chat.persist(record)
                chat.clients(record.identity,attached = true,idle = true)
                pairRequire(tunnel.usable() && !chat.state.value.closed,"电脑连接已关闭")
                chat.observe()
                return chat
            } catch (e: Exception) {
                chat.close()
                throw e
            }
        }
    }
}
