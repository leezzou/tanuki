package com.tanuki

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.agents.CliSession
import com.tanuki.chat.AgentThread
import com.tanuki.chat.ParallelPeer
import com.tanuki.chat.ParallelRounds
import com.tanuki.runtime.*
import com.tanuki.tools.SshTerminalPages
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 脚本提供独立 SSH 服务。实际连接、桥、会话和协作状态机，合成 CLI，不访问真实账号或 UI。 */
class SshTeamDeviceTest {
    private class Memory : KeyValueStore {
        private val values = ConcurrentHashMap<String, String>()
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun clear() = values.clear()
        val empty get() = values.isEmpty()
    }

    @Test fun splitSummarizeAndDisconnect(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("sshFixtureTeam") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val port = requireNotNull(args.getString("sshFixturePort")).toInt()
        val code = requireNotNull(args.getString("sshFixtureFingerprint"))
        val password = requireNotNull(args.getString("sshFixturePassword"))
        require(port in 1024..65535 && code.matches(Regex("[a-zA-Z0-9_-]{43}")))
        require(password.matches(Regex("[a-zA-Z0-9_-]{32}")))
        val fingerprint = "SHA256:" + code.replace('-', '+').replace('_', '/')
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(runtime.awaitInitialized() && runtime.state.value.remote.usingPhone &&
            !runtime.hasLiveChild && !runtime.hasActiveOperation && !runtime.state.value.operationActive)

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encrypted = Memory()
        val store = RemoteHostStorage(Memory(), Memory(), AesGcmSecretVault(key, encrypted))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = RemoteHostController(store, JschSshTransport(timeoutMs = 7000), scope,
            RemoteHostMachine(), httpProbe = { error("不应访问 DSH") })
        try {
            withTimeout(60_000) {
                val cfg = RemoteHostConfig("127.0.0.1", port, "fixture", auth = RemoteAuthType.PASSWORD,
                    password = password, sshOnly = true)
                val pending = controller.attempt(cfg, true)
                check(pending is RemoteAttemptResult.HostKeyConfirmation && pending.fingerprint == fingerprint)
                check(encrypted.empty && store.load() == null && store.knownFingerprint(cfg.host, port) == null)
                check(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
                val host = controller.ui.value.status
                check(host.phase == RemotePhase.SSH_ONLY && host.localPort == null && host.fingerprint == fingerprint)
                check(!encrypted.empty && store.knownFingerprint(cfg.host, port) == fingerprint)
                exercise(context, controller, host)
                // 断开保留已确认的资料。只有显式忘记才清理本用例的内存存储。
                check(!encrypted.empty && store.load() == cfg && store.knownFingerprint(cfg.host, port) == fingerprint)
                controller.forgetNow()
                check(encrypted.empty && store.load() == null && store.knownFingerprint(cfg.host, port) == null)
                check(controller.ui.value.saved == null && !controller.ui.value.busy)
            }
        } finally {
            controller.close()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun exercise(context: Context, controller: RemoteHostController, host: RemoteHostStatus) =
        coroutineScope {
            val connection = checkNotNull(host.agentConnectionId)
            val scope = UUID.randomUUID().toString()
            fun current() = controller.keeps(host)
            fun displayed() = controller.ui.value.status.let {
                it.phase == RemotePhase.SSH_ONLY && it.agentConnectionId == connection &&
                    it.fingerprint == host.fingerprint && it.agentScope == host.agentScope
            }
            val members = listOf(AgentThread(AgentProgram.CODEX), AgentThread(AgentProgram.CLAUDE))
            val byId = members.associateBy { it.id }
            val ids = byId.keys.toList()
            val access = AgentAccess()
            val roles = mapOf(ids.first() to "检查接口", ids.last() to "核对文案")
            val answers = listOf("接口通过 🌱", "文案通过 🐾")
            val summary = "两项均通过"
            val dispatcher = currentCoroutineContext().minusKey(Job)
            var disconnecting = false
            var lostPages = 0
            val pages = SshTerminalPages(this,
                owner = { token -> connection.takeIf { token == scope && displayed() } },
                open = controller::openSshPty,
                onEnd = { _, lost -> if (lost) lostPages++ })
            val rounds = ParallelRounds(::current, peer = { id ->
                byId[id]?.let { t ->
                    ParallelPeer(id, t.connection, t.attempt, t.program.title, t.title, t.activeModel,
                        t.live && !t.running && !t.models.blocked && t.session != null && t.job?.isActive == true)
                }
            }, send = { id, message ->
                val t = byId.getValue(id)
                val cli = checkNotNull(t.session)
                check(current() && t.live && !t.running)
                t.stageSend(message, clearDraft = false)
                launch(start = CoroutineStart.UNDISPATCHED) { cli.prompt(message.trim()) }
            }, cancel = { error("意外取消") })

            try {
                for (member in members) {
                    val program = member.program
                    val request = AgentSetupRequest.launch(context, program)
                    val pipe = access.open(connection, program, null) {
                        controller.openAgentSetup(request, connection)
                    }
                    member.connection = UUID.randomUUID().toString()
                    val session = CliSession(program, pipe, remote = true) { event ->
                        withContext(dispatcher) {
                            check(current() && !disconnecting)
                            member.receive(event, rounds) {}
                        }
                    }
                    member.session = session
                    member.job = launch(start = CoroutineStart.LAZY) {
                        val job = currentCoroutineContext().job
                        try {
                            session.run()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            check(disconnecting && (e is CliSession.Failure || e is IOException))
                        } finally {
                            session.close()
                            check(member.finishConnection(job, null, remote = true))
                        }
                    }
                    member.job!!.start()
                }
                while (!members.all { it.live }) delay(10)
                for (t in members) {
                    // 所有权和安装互斥都在实际管道的租约上检查，不发送任何安装请求。
                    val busy = runCatching { access.open(connection, t.program, true) { error("租约失效") } }
                    check(busy.exceptionOrNull() is AgentBusy)
                }
                val markers = members.associate { it.id to it.marker }
                val token = rounds.token
                fun start(share: Boolean, tickets: Map<String, String> = markers) = rounds.start(
                    token, ids, "双助手离线自检", "split", roles, tickets, ids.first(), share
                )
                check(runCatching { start(false) }.isFailure)
                check(runCatching { start(true, markers + (ids.last() to "expired")) }.isFailure)
                check(rounds.frames.isEmpty() && members.all { it.attempt == 0 })
                start(true)
                check(rounds.active && members.all { it.running })
                // 电脑上的两个助手仍在等待输入。临时切回手机不能关闭任务，旧主机也不能领取页面终端。
                check(controller.selectConnected(connection, null))
                check(!displayed() && current() && controller.activeHosts.value.single() == host)
                check(rounds.active && members.all { it.live && it.running })
                check(runCatching { controller.openSshPty(connection, 80, 24) { true }.close() }.isFailure)
                check(controller.selectConnected(null, connection))
                check(displayed() && current() && members.all { it.live && it.running })
                val page = pages.bind("fixture-page", scope, register = true)
                check(runCatching { pages.bind("fixture-page", "stale", false) }.isFailure)
                val tab = page.tabs.create(80, 24)
                val feed = tab.attach()
                check(feed.receive()["type"] == "snapshot")
                tab.resize(feed, 101, 36)
                tab.write(feed, "\t")
                // 两个进程和终端必须同时存在。服务端仅在两侧启动并收到指定按键、尺寸后解锁。
                val terminal = StringBuilder()
                while (terminal.length < "终端通过 🌱".length) {
                    val frame = feed.receive()
                    check(frame["type"] == "output" && page.event("fixture", frame)?.get("sshScope") == scope)
                    terminal.append(frame["data"] as String)
                }
                check(terminal.toString() == "终端通过 🌱")
                while (rounds.active) delay(10)
                val round = rounds.frames.single()
                check(round["id"] == token && round["stopped"] == false && round["active"] == false)
                val rows = round["members"] as List<*>
                check(rows.size == 2)
                for ((i, t) in members.withIndex()) {
                    val row = rows[i] as Map<*, *>
                    check(row["id"] == t.id && row["state"] == "done" && row["answer"] == answers[i])
                    check(row["assignment"] == roles[t.id] && row["clipped"] == false)
                    check(t.live && !t.running && t.error.isEmpty() && t.continuation == "fixture-" + t.program.name)
                    check(t.history.size == if (i == 0) 4 else 2)
                }
                val merged = round["summary"] as Map<*, *>
                check(merged["id"] == ids.first() && merged["state"] == "done" && merged["answer"] == summary)
                check(members.first().latest == summary && members.last().latest == answers.last())
                check(runCatching { start(true) }.isFailure)
                check(current())
                disconnecting = true
                controller.disconnectNow()
                check(!current() && controller.ui.value.status.agentConnectionId == null &&
                    controller.ui.value.status.phase == RemotePhase.LOCAL)
                check(!page.current() && page.event("fixture", emptyMap()) == null)
                check(runCatching { tab.write(feed, "\t") }.isFailure)
                pages.prune()
                check(lostPages == 1 && page.tabs.list().isEmpty())
                members.map { checkNotNull(it.job) }.joinAll()
                check(members.none { it.live || it.running || it.session != null })
                check(members.first().latest == summary && members.last().latest == answers.last())
                check(runCatching { controller.openSshPty(connection, 80, 24) { true }.close() }.isFailure)
                for (t in members) {
                    val request = AgentSetupRequest.launch(context, t.program)
                    check(runCatching { controller.openAgentSetup(request, connection).close() }.isFailure)
                    val sentinel = IllegalStateException("已释放")
                    val released = runCatching { access.open(connection, t.program, true) { throw sentinel } }
                    check(released.exceptionOrNull() === sentinel)
                }
            } finally {
                disconnecting = true
                pages.close()
                members.forEach { it.session?.close(); it.job?.cancel() }
            }
        }
}
