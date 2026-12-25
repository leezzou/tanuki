package com.tanuki.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.tanuki.TanukiApp
import com.tanuki.runtime.usingPhone
import kotlinx.coroutines.*

/** 通话只与当前手机上的显式选择关联，不提供项目、工具、历史或其他 Agent 的权限。 */
internal class RealtimeCall(
    private val activity: ComponentActivity,
    private val scope: CoroutineScope,
    private val agents: AgentPool,
    private val selected: () -> String?,
    private val emit: (Frame) -> Unit
) {
    private val local get() = !agents.remote && (activity.application as TanukiApp).runtime.state.value.remote.usingPhone
    private var job: Job? = null
    @Volatile private var live: RealtimeRunner? = null

    suspend fun options(id: String): List<Frame> {
        require(local && id.isNotBlank() && id == selected())
        val options = withContext(agentStorageIo) { agents.accounts.list().mapNotNull(::realtimeOption) }
        require(local && id == selected())
        return options
    }

    fun start(session: String, pick: RealtimeSelection) {
        check(job == null)
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                check(local && selected() == session)
                val owner = coroutineContext.job
                ActiveModelRequests.voice(agents.accounts, pick) { credentials ->
                    val grant = coroutineContext.job
                    check(owner === job && local && selected() == session &&
                        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    val audio = RealtimeAudio(activity.applicationContext)
                    val runner = RealtimeRunner(RealtimeSocket(), audio, {
                        grant.ensureActive()
                        local && audio.hasFocus &&
                            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    }) { frame ->
                        scope.launch {
                            if (grant.isActive && owner === job) {
                                if (selected() == session && local) emit(frame) else hangup()
                            }
                        }
                    }
                    live = runner
                    runner.run(credentials)
                }
            } catch (_: VoiceChannelChanged) {
                if (isActive && job === coroutineContext.job && selected() == session && local) {
                    emit(realtimeFrame("error", "语音渠道已变更或暂停，请点「实时语音」重新选择"))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                // 网络和厂商错误可能含原请求，统一转换为本地提示。
                if (isActive && selected() == session) emit(realtimeFrame("error",
                    "实时语音已断开，请检查麦克风、渠道凭据及 Realtime 模型支持后重试"))
            } finally {
                if (job === coroutineContext.job) {
                    live = null
                    job = null
                }
            }
        }
        job?.start()
    }

    val active get() = job != null
    fun mute() { live?.toggleMute() }
    fun interrupt() { live?.interrupt() }
    fun hangup() {
        live = null
        job?.cancel()
        job = null
    }
}
