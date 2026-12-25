package com.tanuki.chat

import android.content.Intent
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.usingPhone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/** 只由 FreshCliDeviceTest 在冷装 Codex 后调用。账号和历史均保存在内存，设备工具禁用。 */
internal suspend fun exerciseBoundCli(runtime: RuntimeManager) = withContext(Dispatchers.IO) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val args = InstrumentationRegistry.getArguments()
    check(args.getString("douyaFixture") == "isolated" && args.getString("douyaFreshCli") == "CODEX")
    val context = runtime.context
    check(context !== instrumentation.targetContext.applicationContext && context === context.applicationContext)
    check(runtime.paths.base.parentFile == instrumentation.targetContext.filesDir.canonicalFile)
    check(runtime.paths.base.name.startsWith("fc-") && context.noBackupFilesDir.parentFile == runtime.paths.base)
    // 夹具会拦截并统计启动。缺少覆写时连合成测试都不应尝试调用系统服务。
    check(context.javaClass.getDeclaredMethod("startForegroundService", Intent::class.java).declaringClass == context.javaClass)
    check(runtime.localAgentCount == 0 && runtime.state.value.remote.usingPhone && !runtime.hasLiveChild)
    val state = runtime.boundDshState()
    check(!state.installed && !state.canStart && !state.usable && state.service == ServiceState.STOPPED)

    val vault = BoundMemory()
    val profiles = AccountProfiles(vault, runtime.paths)
    val codex = AgentProgram.CODEX
    val oldId = profiles.account(ChannelAccess.DEEPSEEK, "旧本机账号", listOf("flash", "pro"))
    profiles.assign(codex, oldId, "pro")
    val old = checkNotNull(profiles.freshSelection(codex).pick)
    check(old.id == oldId && old.model == "pro" && profiles.launchBinding(codex, old)?.needsLocalDsh == true)
    val history = AgentThread(codex).apply {
        loading = false
        route = "managed|${old.revision}|${old.model}"
        activeModel = old.model
        models.pinned = CliSelection.launched(old)
        draft = "未发送草稿"
        restoreMessage(JSONObject().put("user", true).put("text", "归档问题"))
        restoreMessage(JSONObject().put("text", "归档回答"))
    }
    AgentArchive(vault::names, vault, "phone").snapshot(history).invoke()

    val turns = BoundTurns()
    ProjectEditHttp().use { http ->
        val id = profiles.saveFromEditor(mapOf(
            "name" to "独立回环", "provider" to "openai", "baseUrl" to http.url, "apiKey" to http.capability,
            "model" to turns.model, "models" to listOf(turns.model),
            "agents" to emptyList<String>(), "visible" to listOf(codex.name)
        ), false)
        val selected = AgentModelChoice(id, profiles.get(id).getString("revision"), turns.model)
        check(profiles.freshSelection(codex).pick == old)
        val server = launch(Dispatchers.IO) { http.serve(turns::answer) { turns.rejected.incrementAndGet() } }
        try {
            withTimeout(240_000L) {
                withContext(Dispatchers.Main.immediate) {
                    val pool = AgentPool(runtime, null, store = AgentSessionStore(vault, vault::names),
                        device = { _, _ -> null })
                    try {
                        pool.checkBoundChannels(runtime, history.id, old, selected, turns)
                    } finally {
                        val jobs = pool.threads.mapNotNull { it.job }
                        pool.close()
                        withContext(NonCancellable) {
                            withTimeout(30_000L) {
                                jobs.joinAll()
                                runtime.localAgentCounts.first { it == 0 }
                                withContext(agentStorageIo) { Unit }
                            }
                        }
                    }
                }
            }
        } finally {
            http.close()
            withContext(NonCancellable) { server.cancelAndJoin() }
        }
    }
    check(turns.calls.get() == 2 && turns.rejected.get() == 0)
    check(runtime.boundDshState() == state && !runtime.hasLiveChild && runtime.localAgentCount == 0)
}

private class BoundMemory : SecretVault {
    private val rows = ConcurrentHashMap<String, String>()
    override fun get(name: String) = rows[name]
    override fun put(name: String, value: String) { rows[name] = value }
    override fun remove(name: String) { rows.remove(name) }
    fun names(prefix: String) = rows.keys.filter { it.startsWith(prefix) }
}

private class BoundTurns {
    val model = "deepseek-test-code"
    val questions = List(2) { "Q" + UUID.randomUUID() }
    val replies = List(2) { "A" + UUID.randomUUID() + "。" }
    val calls = AtomicInteger()
    val rejected = AtomicInteger()

    fun answer(input: JSONObject): JSONObject {
        val n = calls.getAndIncrement()
        check(n in questions.indices && input.optString("model") == model && input.optBoolean("stream"))
        val messages = checkNotNull(input.optJSONArray("messages"))
        val last = checkNotNull(messages.optJSONObject(messages.length() - 1))
        check(last.optString("role") == "user" && questions[n] in last.toString())
        val body = messages.toString()
        check(replies[n] !in body && "未发送草稿" !in body && "归档问题" !in body)
        val reply = JSONObject().put("role", "assistant").put("content", replies[n])
        val choice = JSONObject().put("index", 0).put("finish_reason", "stop").put("message", reply)
        return JSONObject().put("id", "chatcmpl-bound-$n").put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice))
    }
}

private suspend fun AgentPool.checkBoundChannels(
    runtime: RuntimeManager, archiveId: String, old: AgentModelChoice, selected: AgentModelChoice, turns: BoundTurns
) {
    fun stage(name: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
        putString("boundCli", name)
    })
    val codex = AgentProgram.CODEX
    suspend fun rejected(thread: AgentThread) {
        checkNotNull(thread.job).join()
        check(current === thread && !thread.live && !thread.loading && thread.session == null)
        check(thread.error == DSH_SIGN_IN_NEEDED && thread.draft == "未发送草稿")
        check(runtime.localAgentCount == 0 && turns.calls.get() == 0)
    }

    // 真实归档加载和重试均不继承历史许可。未确认的新会话重试保留首次选择。
    changes.first { threads.any { it.id == archiveId } }
    val saved = threads.single()
    check(saved.archived && saved.models.pinned?.pick == old && saved.history.size == 2)
    repeat(2) {
        connect(saved)
        rejected(saved)
        check(saved.history.size == 2 && saved.models.pinned?.pick == old)
    }
    stage("archive-blocked")
    start(codex, "未发送草稿", choice = old)
    val retry = checkNotNull(current)
    rejected(retry)
    check(retry.pendingLaunch == old)
    connect(retry)
    rejected(retry)
    check(retry.pendingLaunch == old)
    stage("retry-blocked")

    start(codex, choice = selected)
    val live = checkNotNull(current)
    changes.first { !live.loading }
    val job = checkNotNull(live.job)
    val session = checkNotNull(live.session)
    val connection = live.connection
    val ids = threads.map { it.id }
    fun original() {
        check(current === live && live.live && !live.loading && !live.running && live.error.isEmpty())
        check(live.job === job && job.isActive && live.session === session && live.connection == connection)
        check(live.models.pinned?.pick == selected && live.activeModel == selected.model && live.channel?.id == selected.id)
        check(threads.map { it.id } == ids && runtime.localAgentCount == 1 && turns.rejected.get() == 0)
    }
    suspend fun ask(n: Int) {
        original()
        val question = turns.questions[n]
        live.draft = question
        live.edit++
        send(live, question).join()
        changes.first { !live.running || !live.live }
        original()
        check(live.latest.trim() == turns.replies[n] && turns.calls.get() == n + 1)
    }
    ask(0)
    stage("independent-reply")

    // 运行时无 DSH，但账号目录仍有默认分配。换模失败后原会话与进程必须完整保留。
    suspend fun blockedSwitch(unavailable: Boolean) {
        val history = live.history.toList()
        chooseModel(live.id, live.models.ticket, CliSelection.launched(old), keep = false)
        changes.first { live.models.pending == null || current !== live }
        original()
        val refusal = checkNotNull(live.models.frame())
        val issue = refusal["issue"] as String
        check(if (unavailable) issue.isNotEmpty() && issue != DSH_SIGN_IN_NEEDED else issue == DSH_SIGN_IN_NEEDED)
        check(live.history == history && turns.calls.get() == 1)
        cancelModel(live.id, refusal["ticket"] as String)
        check(!live.models.blocked)
        val failure = runCatching { startIndependent(live) }.exceptionOrNull()
        check(if (unavailable) failure is CliSelectionChanged else failure is CliServiceUnavailable)
        original()
    }
    blockedSwitch(false)
    stage("offline-blocked")
    // 再覆盖账号被用户暂停而未解除默认绑定的情况，不能静默回退到个人登录。
    withContext(agentStorageIo) {
        check(accounts.freshSelection(codex).pick == old)
        val row = accounts.changeAccess(old.id, mapOf("enabled" to false))
        check(!ChannelAccess.enabled(row) && row.getJSONArray("agents").strings() == listOf(codex.name))
    }
    blockedSwitch(true)
    stage("disabled-blocked")
    ask(1)
    stage("original-continued")
}
