package com.tanuki.chat

import android.os.Build
import androidx.activity.ComponentActivity
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import io.flutter.plugin.common.MethodCall
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Android 宿主持有登录尝试。切换对话不丢登录，切换主机、超时或取消后不能再写入凭据。 */
internal class DeepSeekAccounts(
    private val runtime: RuntimeManager,
    private val broker: DeepSeekBroker,
    private val api: DeepSeekApi = OfficialDeepSeekApi
) {
    private val profiles = AccountProfiles(AndroidKeystoreVault(AgentFiles(runtime.context),"douya.cli.v1"))
    private val state = AtomicReference<Frame>(mapOf("stage" to "idle"))
    private val gate = Mutex()
    private var login: Job? = null
    private fun local() = runtime.state.value.remote.usingPhone
    fun frame(): Frame = state.get()

    private fun publish(stage: String, id: String = "", issue: String = "", cancel: Boolean = false) {
        state.set(mapOf("stage" to stage,"profileId" to id,"issue" to issue,"canCancel" to cancel))
    }

    private fun start(screen: WeakReference<ComponentActivity>, renewal: DeepSeekRenewal?) {
        check(login?.isCompleted != false)
        val generation = runtime.state.value.remote
        publish("opening",cancel=true)
        login = runtime.scope.launch(Dispatchers.IO) {
            var flow: DeepSeekAuthorization? = null
            var complete = false
            try {
                withContext(agentStorageIo) {
                    if (renewal != null) renewal.expected(profiles)
                    else check(profiles.list().count { it["provider"] == DEEPSEEK_PROVIDER } < 32)
                }
                PlanLoopback().use { loop ->
                    val attempt = DeepSeekAuthorization(loop.port)
                    flow = attempt
                    val endpoint = attempt.accept(api.initialize(attempt.initialize(OfficialDeepSeekApi.locale())))
                    val self = currentCoroutineContext().job
                    val valid = { self.isActive && local() && runtime.state.value.remote == generation }
                    withTimeout(attempt.remaining) {
                        AccountBrowser.open(checkNotNull(screen.get()),endpoint,current=valid)
                        publish("pending",cancel=true)
                        val answer = loop.await(attempt::callback)
                        loop.close()
                        check(valid())
                        publish("verifying")
                        val request = attempt.exchange(answer,broker.deviceId(),"android-${Build.SUPPORTED_ABIS.first()}",
                            "Android ${Build.VERSION.RELEASE}")
                        val reply = api.exchange(request)
                        val token = attempt.grant(reply)
                        // 兑换后由账号管理层统一检查目标和处理未入库的授权。
                        complete = true
                        publish("listing")
                        val id = broker.connect(token, deepSeekSubject(reply.optJSONObject("user")), renewal, valid)
                        val row = withContext(agentStorageIo) { profiles.get(id) }
                        publish("connected",id,row.optString("issue"))
                    }
                }
            } catch (_: TimeoutCancellationException) {
                publish("failed",issue="授权已超时，请重试")
            } catch (_: CancellationException) {
                publish("idle")
            } catch (error: Exception) {
                val message = when (error) {
                    is DeepSeekAccountMismatch -> "账号不匹配，原渠道未更改。请使用原账号登录或添加新账号"
                    is DeepSeekSubjectMissing -> "无法核对账号，原渠道未更改。请重试或添加新账号"
                    is java.io.IOException -> "无法连接 DeepSeek，请检查网络"
                    is PlanApiFailure -> if (error.status == 429) "请求太频繁，请稍后再试" else "DeepSeek 暂未完成授权"
                    else -> "登录未完成，请重试"
                }
                publish("failed",issue=message)
            } finally {
                if (!complete) flow?.cancellation()?.let { data ->
                    runtime.scope.launch(Dispatchers.IO) { runCatching { api.cancel(data) } }
                }
            }
        }
    }

    suspend fun perform(activity: ComponentActivity, call: MethodCall): Frame {
        check(local())
        if (call.method == "hubDeepSeekState") return frame()
        return gate.withLock {
            check(local())
            if (call.method == "hubDeepSeekStart") {
                val renewal = if (call.hasArgument("profileId") || call.hasArgument("revision")) DeepSeekRenewal(
                    requireNotNull(call.argument<String>("profileId")),
                    requireNotNull(call.argument<String>("revision"))
                ) else null
                start(WeakReference(activity), renewal)
            } else if (call.method == "hubDeepSeekCancel") {
                check(frame()["canCancel"] == true)
                login?.cancelAndJoin()
                publish("idle")
            } else {
                check(login?.isCompleted != false)
                val id = requireNotNull(call.argument<String>("profileId"))
                require(validDeepSeekId(id))
                when (call.method) {
                    "hubDeepSeekRefresh" -> publish("connected",id,broker.refresh(id))
                    "hubDeepSeekLogout" -> {
                        val confirmed = broker.logout(id)
                        publish("idle",id,if (confirmed) "" else "本机已退出，平台尚未确认撤销")
                    }
                    "hubDeepSeekRename" -> {
                        val name = requireNotNull(call.argument<String>("name")).trim()
                        withContext(agentStorageIo) { profiles.renamePlan(id,name) }
                        ChannelHost.refreshPlans()
                        publish("idle")
                    }
                    "hubDeepSeekRemove" -> {
                        withContext(agentStorageIo) { profiles.removeSignedOut(id) }
                        ChannelHost.refreshPlans()
                        publish("idle")
                    }
                    else -> error("不支持的账号操作")
                }
            }
            frame()
        }
    }
}
