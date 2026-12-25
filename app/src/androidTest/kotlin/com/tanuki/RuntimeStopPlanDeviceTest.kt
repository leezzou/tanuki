package com.tanuki

import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.chat.AgentPool
import com.tanuki.chat.AgentSessionStore
import com.tanuki.chat.RuntimeStopPlan
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.usingPhone
import com.tanuki.tools.LocalTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅在空闲的隔离验证包运行。只打开一个本机空白 PTY，不发送命令，不启动任何助手。 */
class RuntimeStopPlanDeviceTest {
    private object EmptyStore : SecretVault {
        override fun get(name: String): String? = null
        override fun put(name: String, value: String) = error("空会话不应写入凭据")
        override fun remove(name: String) = error("空会话不应移除凭据")
    }

    @Test fun confirmOnlyTheReviewedIdleTerminalAndRestoreRuntime(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("douyaStopPlan") == "idle-terminal")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val runtime = (context.applicationContext as TanukiApp).runtime
        val owner = runtime.backends
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val backend = owner.current
        check(owner.picker().let { !it.fallback && it.decision.active == backend.id })
        // 不改变后端、不申请 Root。免 Root 用例也不能误触已授权设备的特权操作。
        check(!backend.getCapabilities().privileged)
        val host = runtime.state.value.remote
        val generation = owner.workspaceGeneration.value
        check(host.usingPhone && !owner.stopped && runtime.state.value.service == ServiceState.STOPPED)
        check(!runtime.localStopBusy && !runtime.hasLiveChild && !runtime.hasActiveOperation)
        check(runtime.terminals.stopSet()?.operations?.isEmpty() == true)
        check(runtime.fileTransfers.state.value.isEmpty() && runtime.extensions.projectTools.state.value.isEmpty())
        owner.requireIdle()

        val pool = withContext(Dispatchers.Main.immediate) {
            AgentPool(runtime, null, store = AgentSessionStore(EmptyStore) { emptyList() }, device = { _, _ -> null })
        }
        val plan = RuntimeStopPlan(runtime, pool) { true }
        var mine: LocalTerminal? = null
        var stoppedByTest = false
        var confirmationMs = 0L
        try {
            withTimeout(90_000) {
                val terminal = runtime.terminals.create(80,24)
                mine = terminal
                val first = terminal.attach()
                // 只确认客体确实产生了首屏，不记录或比对提示符内容。
                withTimeout(15_000) {
                    val snapshot = first.receive()
                    check(snapshot["type"] == "snapshot" && snapshot["writable"] == true)
                    if ((snapshot["screen"] as? String).isNullOrBlank()) check(first.receive()["type"] == "output")
                }

                fun onlyMine() = checkNotNull(runtime.terminals.stopSet()).also {
                    check(it.operations.keys == setOf(terminal.id) && runtime.localAgentCount == 1)
                    check(!owner.stopped && owner.current === backend && owner.workspaceGeneration.value == generation)
                    check(runtime.state.value.remote === host)
                }

                suspend fun call(action: String, ticket: String? = null) =
                    plan.handle(action, buildMap<String, String> {
                        put("id","")
                        put("action",action)
                        if (ticket != null) put("ticket",ticket)
                    })

                suspend fun offer(): String {
                    val original = onlyMine()
                    val result = call("stop")
                    check(result["occupied"] == true && result["blocker"] == "TERMINAL")
                    val pending = result["stopPlan"] as? Map<*, *> ?: error("本机终端未产生待确认清单")
                    check(pending.keys == setOf("ticket","terminals","agents","running"))
                    check(pending["terminals"] == 1 && pending["agents"] == 0 && pending["running"] == 0)
                    check(onlyMine() == original && !runtime.mutation.isLocked)
                    return pending["ticket"] as String
                }

                suspend fun refused(ticket: String) {
                    check(call("confirmStop",ticket)["error"] is String)
                    onlyMine()
                    check(!runtime.mutation.isLocked)
                }

                val cancelled = offer()
                call("discardStop",cancelled)
                refused(cancelled)
                val background = offer()
                withContext(Dispatchers.Main.immediate) { plan.invalidate() }
                refused(background)
                val previous = offer()
                check(terminal.attach().receive()["writable"] == true)
                refused(previous)
                val accepted = offer()
                onlyMine()
                val start = SystemClock.elapsedRealtime()
                val receipt = call("confirmStop",accepted)
                confirmationMs = SystemClock.elapsedRealtime() - start
                stoppedByTest = receipt["stopped"] == true && owner.stopped
                check(stoppedByTest && receipt["ready"] == true && receipt["occupied"] == false)
                check(runtime.localAgentCount == 0 && !runtime.hasLiveChild && !runtime.mutation.isLocked)
                check(runtime.terminals.stopSet()?.operations?.isEmpty() == true)
                check(owner.workspaceGeneration.value == generation + 1)
                owner.requireIdle()
                check(call("confirmStop",accepted)["error"] is String && owner.stopped)
            }
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { plan.invalidate(); pool.close() }
                mine?.let { terminal ->
                    if (runCatching { runtime.terminals.find(terminal.id) }.getOrNull() === terminal)
                        runtime.terminals.close(terminal.id)
                }
                withTimeout(20_000) { runtime.localAgentCounts.first { it == 0 } }
                // 只恢复收到成功回执的这次停止，不对已切换的主机、后端或工作区操作。
                if (stoppedByTest && owner.stopped) {
                    check(runtime.state.value.remote === host && backend === owner.current)
                    check(owner.workspaceGeneration.value == generation + 1 && !runtime.localStopBusy)
                    withTimeout(75_000) { backend.start() }
                }
                owner.requireIdle()
                check(!owner.stopped && backend === owner.current)
            }
        }
        Log.i("DOUYA_STOP", "idlePty=1 replayRejected=true restored=true confirmationMs=$confirmationMs")
    }
}
