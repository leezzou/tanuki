package com.tanuki.chat

import com.tanuki.agents.CliSession
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.BackendProbe
import com.tanuki.runtime.FilesystemLeases
import com.tanuki.runtime.FileTransfers
import com.tanuki.runtime.LaunchChoice
import com.tanuki.runtime.LocalAgentLeases
import com.tanuki.runtime.RemoteHostStatus
import com.tanuki.runtime.RootKernel
import com.tanuki.runtime.RootSession
import com.tanuki.runtime.RuntimeLock
import com.tanuki.runtime.RuntimeStopSelection
import com.tanuki.runtime.RuntimeSupervisor
import com.tanuki.runtime.RuntimeWriter
import com.tanuki.runtime.launchTarget
import com.tanuki.runtime.stopSelection
import com.tanuki.tools.TerminalStopSet
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class RuntimeStopPlanTest {
    @Test fun backgroundOrReplacedActionCannotStartAnAdditionalGuestCheck() {
        val gate = StopConfirmations()
        val click = gate.invalidate()
        assertFalse(gate.activeRequest(null, true)())
        assertFalse(gate.activeRequest(click, false)())
        val active = gate.activeRequest(click, true)
        assertTrue(active())
        val resumed = gate.invalidate()
        assertFalse(active())
        assertFalse(gate.activeRequest(click, true)())
        assertTrue(gate.activeRequest(resumed, true)())
    }

    private val host = RemoteHostStatus()
    private val grant = RootKernel(16383)
    private fun scope(
        backend: String = "DIRECT", requested: String? = null, page: String = "page",
        phone: RemoteHostStatus = host, workspace: Long = 1, service: Long = 2, requests: Long = 3, transfers: Long = 0,
        permission: RootKernel? = grant, status: RootSession.Status = RootSession.Status.AVAILABLE,
        selection: RuntimeStopSelection = RuntimeStopSelection(backend, backend, LaunchChoice(requested, requested == null)),
    ) = StopScope(selection, page, phone, workspace, service, requests, transfers, permission, status)
    private val targets = StopTargets(TerminalStopSet(5,mapOf("term" to 8L)),
        mapOf("cli" to StopConversation("old:1","selection",true,0,1)), "cli")

    private inner class Fixture(timeout: Long = 5000L) {
        var now = 1L
        val gate = StopConfirmations({ now }, timeout)
        val mutex = Mutex()
        val counts = MutableStateFlow(2)
        var current: StopScope? = scope()
        var enabled = true
        var closeCalls = 0
        var pauseCalls = 0
        var drain = true
        var onPause: (() -> Unit)? = null
        var onCheck: suspend () -> Unit = {}
        fun issue(): String {
            val view = checkNotNull(gate.offer(gate.invalidate(), scope(), targets, counts.value))
            assertEquals(setOf("ticket", "terminals", "agents", "running"), view.keys)
            assertEquals(listOf(1,1,1), listOf(view["terminals"], view["agents"], view["running"]))
            assertFalse(mutex.isLocked)
            return view["ticket"] as String
        }
        suspend fun confirm(ticket: String) = gate.confirm(ticket, mutex, counts, {
            onCheck()
            current
        }, { enabled }, { expected, valid ->
            assertTrue(mutex.isLocked)
            assertEquals(targets, expected)
            assertTrue(valid())
            closeCalls++
            if (drain) counts.value = 0
            true
        }, { selected, token, valid ->
            assertTrue(scope().matches(selected))
            assertTrue(mutex.holdsLock(token))
            assertEquals(0, counts.value)
            onPause?.invoke()
            check(valid())
            pauseCalls++
        })
    }

    @Test fun exactlyOneConfirmationWaitsForTheLastLease() = runBlocking {
        val f = Fixture()
        val ticket = f.issue()
        f.drain = false
        val result = async(start = CoroutineStart.UNDISPATCHED) { f.confirm(ticket) }
        assertTrue(f.mutex.isLocked)
        assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
        f.counts.value = 1
        yield()
        assertEquals(0, f.pauseCalls)
        f.counts.value = 0
        assertEquals(StopOutcome.STOPPED, result.await())
        assertEquals(1, f.pauseCalls)
        assertEquals(1, f.closeCalls)
        assertFalse(f.mutex.isLocked)
        assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
    }

    @Test fun foreignOrMalformedTicketDoesNotAuthorizeAReplacement() = runBlocking {
        val f = Fixture()
        val previous = f.issue()
        val current = f.issue()
        f.gate.discard(previous)
        for (ticket in listOf(previous,"",current+"invalid")) {
            assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
        }
        assertEquals(0,f.closeCalls)
        assertEquals(StopOutcome.STOPPED,f.confirm(current))
    }

    @Test fun hiddenClientsEmptyOffersAndConcurrentReentriesAreRejected() {
        val f = Fixture()
        val old = f.gate.invalidate()
        for (count in listOf(0,1,3)) assertNull(f.gate.offer(old,scope(),targets,count))
        assertNull(f.gate.offer(old,scope(),StopTargets(TerminalStopSet(0, emptyMap()),emptyMap(),null),0))
        f.gate.invalidate()
        assertNull(f.gate.offer(old,scope(),targets,2))
    }

    @Test fun hostPageBackendGrantOrNewTaskCannotReuseApproval() = runBlocking {
        for (updated in listOf(null,scope(backend="CHROOT"),scope(requested="DIRECT"),
            scope(phone=host.copy()),scope(page="other"),scope(workspace=3),scope(service=3),
            scope(requests=4),scope(transfers=1),scope(permission=grant.copy()),scope(permission=null),scope(status=RootSession.Status.REVOKED))) {
            val f = Fixture()
            val ticket = f.issue()
            f.current = updated
            assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
            assertEquals(0,f.closeCalls)
            assertFalse(f.mutex.isLocked)
        }
    }

    @Test fun cancelledExpiredBusyOrSupersededTicketNeverClosesAnything() = runBlocking {
        for (scenario in 0..7) {
            val f = Fixture()
            val ticket = f.issue()
            when (scenario) {
                0 -> f.gate.discard(ticket)
                1 -> f.gate.invalidate()
                2 -> f.issue()
                3 -> f.now += 61_000_000_000L
                4 -> f.mutex.lock()
                5 -> f.counts.value++
                6 -> f.onCheck = { f.gate.invalidate() }
                7 -> f.onCheck = { f.enabled = false }
            }
            assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
            if (scenario == 4) f.mutex.unlock()
            assertFalse(f.mutex.isLocked)
            assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
            assertEquals(0,f.closeCalls)
        }
    }

    @Test fun timeoutBackgroundAndCancellationAlwaysReleaseOwnershipWithoutRetry() = runBlocking {
        for (scenario in 0..3) {
            val f = Fixture(timeout = if (scenario==0) 35L else 5000L)
            val ticket = f.issue()
            f.drain = false
            val result = async(start = CoroutineStart.UNDISPATCHED) { f.confirm(ticket) }
            when (scenario) {
                1 -> f.gate.invalidate()
                2 -> result.cancelAndJoin()
                3 -> { f.onPause = { f.enabled = false }; f.counts.value = 0 }
            }
            if (scenario != 2) assertEquals(StopOutcome.UNCONFIRMED, result.await())
            f.counts.value = 0
            assertEquals(1,f.closeCalls)
            assertEquals(0,f.pauseCalls)
            assertFalse(f.mutex.isLocked)
            assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
        }
    }

    @Test fun automaticFallbackCanPauseAfterBothTheAgentAndTerminalExit() = runBlocking {
        val options = listOf(BackendProbe("TAWCROOT", true, 33, privileged = false),
            BackendProbe("DIRECT", true, 44, privileged = false), BackendProbe("PROOT", true, 83, privileged = false))
        val leases = FilesystemLeases()
        var choice = LaunchChoice("TAWCROOT", true)
        fun route() = choice.stopSelection(options, false, leases.activeWork("phone"), "PROOT")
        // 覆盖最后一份进程租约在交互计数清零之前释放、在独占转换时回收两种顺序。
        for (scenario in 0..3) {
            choice = LaunchChoice("TAWCROOT", true)
            val preferred = choice.picker(options, false, null).launchTarget(1)
            val fallback = preferred.checked("TAWCROOT", "PROOT", null, { 1 }) { false }
            val agent = leases.acquire("phone", RuntimeWriter(fallback), work = true)
            val terminal = leases.acquire("phone", RuntimeWriter(fallback), work = true)
            val gate = StopConfirmations()
            val lock = Mutex()
            val counts = MutableStateFlow(2)
            val selected = checkNotNull(route())
            assertEquals("PROOT", selected.active)
            assertEquals("TAWCROOT", selected.idle)
            val ticket = gate.offer(gate.invalidate(), scope(selection = selected), targets, 2)!!["ticket"] as String
            if (scenario == 2) choice = LaunchChoice("DIRECT", true)
            val outcome = gate.confirm(ticket, lock, counts,
                current = { scope(selection = checkNotNull(route())) }, active = { true },
                close = { _, valid ->
                    assertTrue(valid())
                    agent.close()
                    if (scenario == 0) terminal.close()
                    counts.value = 0
                    true
                }, pause = { approved, owner, valid ->
                    assertTrue(lock.holdsLock(owner))
                    if (scenario != 0) terminal.close()
                    if (scenario == 3) choice = LaunchChoice("TAWCROOT", false)
                    leases.transition("phone") {
                        check(approved.selection.drained(route()) && valid())
                    }
                })
            if (scenario == 2) {
                assertEquals(2, leases.count("phone"))
                agent.close()
                terminal.close()
            }
            assertEquals(when (scenario) {
                2 -> StopOutcome.CHANGED
                3 -> StopOutcome.UNCONFIRMED
                else -> StopOutcome.STOPPED
            }, outcome)
            assertEquals(0, leases.count("phone"))
            assertFalse(lock.isLocked)
        }
    }

    @Test fun stoppingCannotTreatPrivilegeOrAChangedSelectionAsAnAutomaticFallback() {
        val options = listOf(BackendProbe("CHROOT", true, 10, privileged = true),
            BackendProbe("DIRECT", true, 44, privileged = false), BackendProbe("PROOT", true, 83, privileged = false))
        val work = RuntimeWriter("PROOT")
        fun route(choice: LaunchChoice, writer: RuntimeWriter? = work) =
            choice.stopSelection(options, true, writer, "PROOT")
        assertNull(route(LaunchChoice("CHROOT", true)))
        assertNull(route(LaunchChoice("DIRECT", false)))
        assertNull(route(LaunchChoice("PROOT", true, uncertain = true)))
        assertNull(route(LaunchChoice("PROOT", true), RuntimeWriter("DIRECT")))
        assertNull(route(LaunchChoice("PROOT", false), work.copy(compatibilityLoader = "DIRECT")))
        assertNull(route(LaunchChoice("CHROOT", false), RuntimeWriter("CHROOT")))
        assertNull(route(LaunchChoice("OLD", false)))
        assertNotNull(route(LaunchChoice("PROOT", false)))
        val root = RuntimeWriter("CHROOT", RuntimeSupervisor.privileged(1))
        assertNotNull(route(LaunchChoice("CHROOT", false), root))
    }

    @Test fun physicalLockOrUnverifiedChildBlocksPauseEvenWithZeroClients() = runBlocking {
        val dir = Files.createTempDirectory("stop-check").toFile()
        val root = dir.resolve("usr/linux").absolutePath
        val leases = FilesystemLeases(RuntimeLock::acquire)
        try {
            for (case in 0..2) {
                val f = Fixture()
                val ticket = f.issue()
                val occupied = if (case == 0) RuntimeLock.acquire(root, RuntimeWriter("PROOT")) else null
                if (case == 1) RuntimeLock.path(root).writeBytes(byteArrayOf(1))
                if (case == 2) assertTrue(RuntimeLock.path(root).delete())
                try {
                    f.onPause = { leases.transition(root) { RuntimeLock.requireTracked(root) } }
                    val expected = if (case == 2) StopOutcome.STOPPED else StopOutcome.UNCONFIRMED
                    assertEquals(expected,f.confirm(ticket))
                    assertEquals(if (case==2) 1 else 0,f.pauseCalls)
                    assertFalse(f.mutex.isLocked)
                } finally { occupied?.close() }
            }
        } finally { dir.deleteRecursively() }
        Unit
    }

    @Test fun completedTransferDoesNotRestoreAnEarlierApproval() = runBlocking {
        val files = FileTransfers { 0L }
        val f = Fixture()
        val ticket = f.issue()
        files.finish(files.begin("示例"))
        assertTrue(files.state.value.isEmpty())
        f.current = scope(transfers = files.generation)
        assertEquals(StopOutcome.CHANGED, f.confirm(ticket))
        assertEquals(0, f.closeCalls)
    }

    @Test fun failedOrTransientAdmissionAlsoChangesTheEpoch() = runBlocking {
        val leases = LocalAgentLeases(Mutex(),this) { fail() }
        val previous = leases.requestGeneration
        assertTrue(runCatching { leases.open({ error("busy") }) { error("not admitted") } }.isFailure)
        assertEquals(0,leases.count)
        assertNotEquals(previous, leases.requestGeneration)
    }

    @Test fun conversationPinCoversReconnectNextTurnDraftAndToolButNotStreamingText() {
        val pipe = object : AgentPipe {
            override val input = ByteArrayInputStream(byteArrayOf())
            override val output = ByteArrayOutputStream()
            override fun close() = Unit
        }
        val thread = AgentThread(AgentProgram.CODEX)
        fun capture() = stopConversations(listOf(thread))
        assertNull(capture())
        thread.connection = "first"
        thread.job = Job()
        thread.session = CliSession(thread.program, pipe, false) { }
        thread.update(mapOf("type" to "ready"))
        val idle = checkNotNull(capture())
        thread.begin("合成任务")
        val responding = checkNotNull(capture())
        assertNotEquals(idle,responding)
        thread.update(mapOf("type" to "chunk","text" to "合成进度"))
        assertEquals(responding,capture())
        thread.update(mapOf("type" to "tool","callId" to "synthetic"))
        assertNull(capture())
        thread.update(mapOf("type" to "tool","callId" to "parallel","status" to "completed"))
        assertNull(capture())
        thread.update(mapOf("type" to "tool","callId" to "synthetic","status" to "completed"))
        assertNotEquals(responding,checkNotNull(capture()))
        thread.update(mapOf("type" to "done"))
        val done = capture()
        thread.draft = "待发送"
        thread.edit++
        assertNotEquals(done,capture())
        val previous = capture()
        thread.connection = "replacement"
        assertNotEquals(previous,capture())
        thread.endConnection()
        assertTrue(thread.archived)
        assertEquals("待发送",thread.draft)
        assertTrue(thread.history.any { it["text"] == "合成任务" })
        assertEquals(emptyMap<String, StopConversation>(),capture())
    }
}
