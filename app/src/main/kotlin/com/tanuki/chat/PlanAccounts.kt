package com.tanuki.chat

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import com.tanuki.runtime.AndroidKeystoreVault
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.usingPhone
import io.flutter.plugin.common.MethodCall
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val PLAN_USAGE = "https://chatgpt.com/settings/usage"

/** 运行时持有同一条本机登录流程。界面旋转后可继续等候，授权过程不依赖某个对话的生命周期。 */
internal class PlanAccounts(private val runtime: RuntimeManager) {
    private val prefs = runtime.context.getSharedPreferences("douya-ui", Context.MODE_PRIVATE)
    private val vault = AndroidKeystoreVault(AgentFiles(runtime.context), "douya.cli.v1")
    val broker = PlanBroker(vault, OpenAiPlanApi, changed = { ChannelHost.refreshPlans() })
    private val profiles = AccountProfiles(vault)
    private val mutations = Mutex()
    private val state = AtomicReference<Frame>(mapOf("stage" to "idle"))
    private var job: Job? = null
    @Volatile private var retryClient: String? = null

    private fun local() = runtime.state.value.remote.usingPhone

    fun frame(): Frame =
        state.get() +
            mapOf(
                "welcome" to prefs.getBoolean("planWelcomePending", false),
                "canRetry" to (retryClient != null),
            )

    private fun publish(
        stage: String,
        id: String? = null,
        issue: String = "",
        cancel: Boolean = false,
    ) {
        state.set(
            mapOf(
                "stage" to stage,
                "profileId" to id.orEmpty(),
                "issue" to issue,
                "canCancel" to cancel,
            )
        )
    }

    private fun requireIdle() {
        check(job?.isCompleted != false)
    }

    private fun start(id: String?, activity: ComponentActivity, retry: Boolean): Frame {
        requireIdle()
        val screen = WeakReference(activity)
        if (!retry) retryClient = null
        val issued = retryClient.takeIf { id == null && retry }
        check(!retry || issued != null)
        publish("opening", id, cancel = true)
        job =
            runtime.scope
                .launch(start = CoroutineStart.LAZY) {
                    var profile = id
                    var client: String? = null
                    try {
                        PlanLoopback().use { loop ->
                            val attempt = broker.authorization(loop.port, id, issued)
                            val self = coroutineContext[Job]!!
                            val active = { self.isActive && local() }
                            AccountBrowser.open(
                                checkNotNull(screen.get()),
                                attempt.url,
                                plan = attempt,
                                current = active,
                            )
                            publish("pending", id, cancel = true)
                            val result = loop.await(attempt)
                            loop.close()
                            check(active())
                            if (result.denied) {
                                publish("failed", id, "未允许使用 ChatGPT 方案")
                                return@launch
                            }
                            client = result.clientId
                            publish("verifying", id)
                            profile = broker.complete(attempt, result, id, active)
                        }
                        retryClient = null
                        val selected = checkNotNull(profile)
                        val granted =
                            withContext(agentStorageIo) {
                                profiles.get(selected).optBoolean("signedIn")
                            }
                        if (!granted) {
                            publish("failed", selected, "已验证身份，尚未允许使用 ChatGPT 方案")
                            return@launch
                        }
                        if (!prefs.getBoolean("planWelcomed", false)) {
                            prefs.edit { putBoolean("planWelcomePending", true) }
                        }
                        publish("listing", selected)
                        val problem = broker.refresh(selected)
                        publish("connected", selected, problem)
                    } catch (_: TimeoutCancellationException) {
                        publish("failed", profile, "授权已超时，请重试")
                    } catch (_: CancellationException) {
                        publish("idle")
                    } catch (e: Exception) {
                        if (id == null && client != null && e is PlanApiFailure && e.status == 400)
                            retryClient = client
                        val message =
                            when (e) {
                                is PlanAccountMismatch -> "请选择之前登录的账号和工作区，或添加新账号"
                                is IOException -> "无法连接 ChatGPT，请检查网络"
                                is PlanApiFailure -> e.messageForUser()
                                else -> "登录未完成，请重试"
                            }
                        publish("failed", profile, message)
                    }
                }
                .also { it.start() }
        return frame()
    }

    suspend fun perform(activity: ComponentActivity, call: MethodCall): Frame {
        check(local())
        val id = call.argument<String>("profileId")?.takeIf(String::isNotBlank)
        if (id != null) require(validPlanId(id))
        if (call.method == "hubPlanState") return frame()
        if (call.method == "hubPlanUsage") {
            AccountBrowser.open(activity, PLAN_USAGE, current = ::local)
            return frame()
        }
        if (call.method == "hubPlanWelcomed") {
            prefs.edit {
                putBoolean("planWelcomed", true)
                remove("planWelcomePending")
            }
            return frame()
        }
        return mutations.withLock {
            check(local())
            when (call.method) {
                "hubPlanStart" -> start(id, activity, call.argument<Boolean>("retry") == true)
                "hubPlanCancel" -> {
                    check(state.get()["canCancel"] == true)
                    job?.cancel()
                    job?.join()
                    publish("idle")
                    frame()
                }
                "hubPlanRefresh" -> {
                    requireIdle()
                    val problem = broker.refresh(checkNotNull(id))
                    publish("connected", id, problem)
                    frame()
                }
                "hubPlanLogout" -> {
                    requireIdle()
                    val confirmed = broker.logout(checkNotNull(id))
                    publish("idle", id, if (confirmed) "" else "本机已退出。远端撤销未确认，请到 ChatGPT 设置断开连接")
                    frame()
                }
                "hubPlanRename" -> {
                    requireIdle()
                    val name = checkNotNull(call.argument<String>("name")).trim()
                    withContext(agentStorageIo) { profiles.renamePlan(checkNotNull(id), name) }
                    ChannelHost.refreshPlans()
                    frame()
                }
                else -> error("不支持的账号操作")
            }
        }
    }
}
