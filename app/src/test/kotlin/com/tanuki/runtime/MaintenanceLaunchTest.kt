package com.tanuki.runtime

import com.tanuki.chat.AgentThread
import com.tanuki.tools.LocalTerminals
import com.tanuki.ui.TanukiUiCallbacks
import com.tanuki.ui.performFailureAction
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** 真正获取两种租约，只替换子进程与输入输出，不访问设备。 */
class MaintenanceLaunchTest {
    private val root = "fixture"
    private val leases = FilesystemLeases()
    private val access = AgentAccess()
    private val guest = BackendRegistration("guest", RuntimeSupervisor.privileged(8))
    private val compat = BackendRegistration("compat", RuntimeSupervisor.APP)
    private val maintenance = guest.leaseOwner(compat)
    private val session = guest.leaseOwner(guest)

    private fun pipe(writer: RuntimeWriter): AgentPipe {
        val lease = leases.acquire(root, writer, work = writer == session)
        return object : AgentPipe {
            override val input = ByteArrayInputStream(byteArrayOf())
            override val output = ByteArrayOutputStream()
            override fun close() = lease.close()
        }
    }

    private fun selected(backend: BackendRegistration = guest) = runtimePicker(
        listOf(BackendProbe(backend.id, true, 5, privileged = true), BackendProbe(compat.id, true, 3, privileged = false)),
        backend.id, manual = true, rootAllowed = true, activeWork = leases.activeWork(root)
    ).launchTarget(11)

    @Test fun incompleteDshMustNotBecomeAnAutomaticRestartOrHideAnActualFailure() {
        val damaged = DshRepairRequired()
        val feedback = checkNotNull(damaged.localStartupBlock(false, false, 10L))
        assertEquals(FailureCause.CHECKSUM, feedback.cause)
        assertEquals(FailureActionKind.VIEW_VERSIONS, feedback.primaryAction.kind)
        assertEquals("dsh", feedback.componentId)
        assertTrue(feedback.reason.contains("修复"))
        assertNull(feedback.retryCommand)
        assertNull(damaged.localStartupBlock(true, false, 11L))
        assertNull(damaged.localStartupBlock(false, true, 12L))
        assertNull(IllegalStateException(damaged.message).localStartupBlock(false, false, 13L))
    }

    @Test fun cliProbePreservesTheActualConflictWithoutAskingToSwitchBackend() = runBlocking {
        leases.acquire(root, maintenance).use {
            val error = runCatching {
                selected().forAgent(CommandKind.BRIDGE, guest, compat, null, { 11 }) {
                    leases.acquire(root, session).use { true }
                }
            }.exceptionOrNull()
            assertTrue(error.toString(), error is RuntimeWriterConflict)
            assertEquals(LOCAL_MAINTENANCE_NOTICE, error?.localLaunchNotice)
            assertEquals(1, leases.count(root))
        }
        val retried = selected().forAgent(CommandKind.BRIDGE, guest, compat, null, { 11 }) {
            leases.acquire(root, session).use { true }
        }
        assertSame(guest, retried)
    }

    @Test fun chatWaitsForOtherAgentsInstallationAndWorksAfterRelease() = runBlocking {
        suspend fun chat() = access.open(null, AgentProgram.CLAUDE, null) { pipe(session) }
        access.open(null, AgentProgram.CODEX, true) { pipe(maintenance) }.use {
            val failure = runCatching { chat() }.exceptionOrNull()
            assertTrue(failure.toString(), failure is AgentBusy && failure !is AgentMaintenanceBusy)
            val thread = AgentThread(AgentProgram.CLAUDE)
            val owner = Job()
            thread.job = owner
            assertTrue(thread.finishConnection(owner, failure?.message))
            val frame = thread.frame()
            assertEquals("请等本机安装、更新或登录结束后重试。", frame["error"])
            assertFalse(frame["errorAccounts"] == true || frame["cliReselect"] == true)
            owner.complete()
            assertEquals(guest.id, selected().id)
            assertEquals(1, leases.count(root))
        }
        assertEquals(0, leases.count(root))
        chat().use { assertEquals(session, leases.activeWork(root)) }
        assertEquals(0, leases.count(root))
    }

    @Test fun loginMustActuallyExitBeforeATerminalCanStart() = runBlocking {
        val existing = pipe(maintenance)
        val login = object : TrackedLocalPipe, AgentPipe by existing {
            lateinit var stopped: () -> Unit
            override fun onStopped(callback: () -> Unit) { stopped = callback }
            override fun close() = Unit
        }
        val connection = access.open(null, AgentProgram.CODEX, true) { login }
        val tabs = LocalTerminals(this) { pipe(session) }
        try {
            repeat(2) {
                val failure = runCatching { tabs.create(80, 24) }.exceptionOrNull()
                assertEquals(LOCAL_MAINTENANCE_NOTICE, failure?.localLaunchNotice)
                assertTrue(tabs.list().isEmpty())
                assertEquals(1, leases.count(root))
                connection.close()
            }
            existing.close()
            login.stopped()
            assertEquals(guest.id, selected().id)
            val terminal = tabs.create(80, 24)
            assertEquals(terminal.id, tabs.list().single()["id"])
        } finally { tabs.closeAll() }
        assertEquals(0, leases.count(root))
    }

    @Test fun localDshWaitIsRetryableAndNotASelectionOrProcessFailure() {
        for (entry in NativeRootMode.entries) {
            val registered = entry.registration
            fun launch() = dshLaunch(false, false, false, false) { selected(registered) }
            val selection = launch()
            assertEquals(registered.id, selection?.id)
            val writer = registered.leaseOwner(registered)
            leases.acquire(root, registered.leaseOwner(compat)).use {
                val rejected = assertThrows(RuntimeWriterConflict::class.java) {
                    leases.acquire(root, writer, work = true).close()
                }
                assertTrue(rejected.launchBlockedByMaintenance)
                assertFalse(rejected.maintenanceBlockedByWork)
                val blocked = checkNotNull(rejected.localStartupBlock(false, false, 951L))
                assertEquals(FailureDomain.RUNTIME, blocked.domain)
                assertEquals(FailureCause.BUSY, blocked.cause)
                assertEquals(LOCAL_MAINTENANCE_NOTICE, blocked.reason)
                assertEquals(FailureActionKind.RETRY, blocked.primaryAction.kind)
                assertNull(blocked.secondaryAction)
                val commands = mutableListOf<String>()
                val callbacks = TanukiUiCallbacks(command = { commands += it }, install = {}, checkUpdates = {},
                    importFiles = {}, measureStorage = {}, showNotices = {}, updateWebView = {},
                    webViewSettings = {}, appSettings = {}, notifications = {})
                performFailureAction(blocked, blocked.primaryAction.kind, callbacks, {}, {})
                assertEquals(listOf("START"), commands)
                assertEquals(selection, launch())
                assertNull(rejected.localStartupBlock(true, false, 951L))
                assertNull(rejected.localStartupBlock(false, true, 951L))
            }
            assertEquals(selection, launch())
            leases.acquire(root, writer, work = true).use { assertEquals(writer, leases.activeWork(root)) }
        }
    }

    @Test fun unrelatedFailuresRemoteSessionsAndTheReverseDirectionStayDistinct() = runBlocking {
        val reverse = RuntimeWriterConflict(session, maintenance)
        assertTrue(reverse.maintenanceBlockedByWork)
        val errors = listOf(
            reverse, RuntimeWriterConflict(maintenance.copy(id = "other"), session),
            RuntimeWriterConflict(RuntimeWriter(guest.id), session),
            RuntimeWriterConflict(maintenance.copy(compatibilityLoader = " "), session),
            RuntimeWriterConflict(maintenance.copy(compatibilityLoader = guest.id), session),
            RuntimeWriterConflict(maintenance, session.copy(compatibilityLoader = compat.id)),
            RuntimeWriterConflict(maintenance, RuntimeWriter(guest.id)),
            IllegalStateException(LOCAL_MAINTENANCE_NOTICE), IllegalStateException(reverse.message)
        )
        for (error in errors) {
            assertNull(error.localLaunchNotice)
            assertNull(error.localStartupBlock(false, false, 1L))
            assertSame(error, runCatching { access.open(null, AgentProgram.CLAUDE, null) { throw error } }.exceptionOrNull())
        }
        val wait = RuntimeWriterConflict(maintenance, session)
        assertSame(wait, runCatching { access.open(5, AgentProgram.CLAUDE, null) { throw wait } }.exceptionOrNull())
        assertSame(wait, runCatching { access.open(null, AgentProgram.CODEX, true) { throw wait } }.exceptionOrNull())
        val blocked = runCatching { access.update(null, AgentProgram.CODEX) { throw reverse } }.exceptionOrNull()
        assertTrue(blocked is AgentMaintenanceBusy)
        for (project in listOf(false, true)) {
            val original = LaunchSelectionRequired(project)
            val problem = checkNotNull(original.localStartupBlock(false, false, 2L))
            assertEquals(original.notice, problem.reason)
            assertEquals(FailureCause.COMPATIBILITY, problem.cause)
            assertEquals(FailureActionKind.OPEN_SETTINGS, problem.primaryAction.kind)
            assertNull(original.localStartupBlock(false, true, 2L))
        }
    }
}
