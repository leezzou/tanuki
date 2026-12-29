package com.tanuki.chat

import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class VoiceChannelChanged : CancellationException()

/** 只登记在途请求的账号编号、版本、助手和模型。撤回不影响同账号其余已授权的请求。 */
internal object ActiveModelRequests {
    private val active = ConcurrentHashMap<Job, PlanSelection>()
    private data class VoiceGrant(val id: String, val revision: String)
    private val calls = ConcurrentHashMap<Job, VoiceGrant>()

    /** 复核与登记共用账号写入队列。网络、录音、扬声器都由可单独撤销的子任务负责。 */
    suspend fun voice(
        accounts: AccountProfiles, pick: RealtimeSelection, connect: suspend CoroutineScope.(RealtimeCredentials) -> Unit
    ) = coroutineScope {
        val owner = coroutineContext.job
        try {
            val credentials = withContext(agentStorageIo) {
                val checked = try { pick.authorize(accounts.get(pick.id)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { throw VoiceChannelChanged() }
                calls[owner] = VoiceGrant(pick.id, pick.revision)
                checked
            }
            ensureActive()
            connect(credentials)
            ensureActive()
        } finally {
            calls.remove(owner)
        }
    }

    suspend fun run(choice: PlanSelection, request: suspend () -> Unit) =
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            active[job] = choice
            try {
                request()
                ensureActive()
            } finally {
                active.remove(job)
            }
        }

    // 和账号写入在同一串行队列中处理。网络中断由各请求自己的 IO 协程完成。
    fun changed(rows: List<JSONObject>, removed: JSONObject? = null) {
        ModelProbes.changed(rows, removed)
        // 不同主机各自保存账号。只撤销明确删除或已换凭据的渠道，不以缺行或助手可见范围推断。
        for ((job, grant) in calls) {
            if (removed?.optString("id") == grant.id && removed.optString("revision") == grant.revision) {
                job.cancel(VoiceChannelChanged())
                continue
            }
            val row = rows.firstOrNull { it.optString("id") == grant.id } ?: continue
            if (row.optString("revision") != grant.revision ||
                !ChannelAccess.enabled(row) || !ChannelAccess.available(row)) job.cancel(VoiceChannelChanged())
        }
        if (active.isEmpty()) return
        for ((job, choice) in active) {
            if (removed?.optString("id") == choice.id && removed.optString("revision") == choice.revision) {
                job.cancel()
                continue
            }
            val row = rows.firstOrNull { it.optString("id") == choice.id } ?: continue
            if (row.optString("revision") != choice.revision ||
                !ChannelAccess.allowed(row, choice.agent, choice.model)) job.cancel()
        }
    }

    // 回环桥写完整个请求后只读取响应。EOF、额外数据或读取错误均结束这一次转发。
    suspend fun watchPeer(input: InputStream, release: () -> Unit, request: suspend () -> Unit) =
        coroutineScope {
            val owner = coroutineContext.job
            val monitor = launch(Dispatchers.IO) {
                runCatching { input.read() }
                if (isActive) owner.cancel()
            }
            try {
                request()
            } finally {
                monitor.cancel()
                release()
            }
        }
}

// 阻塞的 HTTP 读取不会因为协程标记取消而立即退出。由另一个 IO 协程立即断开连接。
internal fun CoroutineScope.streamTransport(disconnect: () -> Unit): Closeable {
    val done = AtomicBoolean(false)
    fun release() {
        if (done.compareAndSet(false, true)) runCatching(disconnect)
    }
    val monitor = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            release()
        }
    }
    return Closeable {
        release()
        monitor.cancel()
    }
}
