package com.tanuki.runtime

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 维护命令可以借用当前独占事务。并发任务、后续任务和重建的管理器都不能继承。 */
class RuntimeRepairAccessTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun onlyInstallationTransactionsMayRunMaintenanceWhileStopped() = runBlocking {
        val gate = BaseInstallation()
        val mutation = Mutex()
        for (action in listOf("initialize", "component-ubuntu", "component-node")) {
            val owner = gate.ownerFor(action)
            assertSame(gate, owner)
            mutation.withLock(owner) {
                gate.during(mutation) {
                    for (kind in CommandKind.entries)
                        assertEquals(kind == CommandKind.MAINTENANCE, gate.permits(mutation, kind))
                }
                assertFalse(gate.permits(mutation, CommandKind.MAINTENANCE))
            }
        }
        for (action in listOf("component-tools", "component-install-dsh", "component-uninstall-ubuntu",
            "component-uninstall-node", "background-probe", "health", "component-node-bogus", ""))
            assertNull(action, gate.ownerFor(action))
    }

    @Test fun successFailureCancellationAndRecreationLeaveNoPermit() = runBlocking {
        val mutation = Mutex()
        val gate = BaseInstallation()
        val outsider = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            for (ending in listOf("success","error","cancel")) {
                val running = CompletableDeferred<Unit>()
                val job = async {
                    runCatching {
                        mutation.withLock(gate) {
                            gate.during(mutation) {
                                withContext(Dispatchers.IO) {
                                    for (kind in CommandKind.entries)
                                        assertEquals(kind == CommandKind.MAINTENANCE,gate.permits(mutation,kind))
                                    assertFalse(outsider.async { gate.permits(mutation, CommandKind.MAINTENANCE) }.await())
                                    assertFalse(BaseInstallation().permits(mutation, CommandKind.MAINTENANCE))
                                    running.complete(Unit)
                                    if (ending == "cancel") awaitCancellation()
                                    if (ending == "error") error("合成安装失败")
                                }
                            }
                            assertFalse(gate.permits(mutation, CommandKind.MAINTENANCE))
                        }
                    }
                }
                withTimeout(8000) { running.await() }
                if (ending == "cancel") job.cancelAndJoin() else {
                    val result = job.await()
                    if (ending == "error") assertEquals("合成安装失败",result.exceptionOrNull()?.message)
                    else result.getOrThrow()
                }
                assertFalse(mutation.isLocked)
                assertFalse(gate.permits(mutation, CommandKind.MAINTENANCE))
                assertFalse(BaseInstallation().permits(mutation, CommandKind.MAINTENANCE))
            }
        } finally { outsider.cancel() }
    }

    @Test fun cancelledAndFailedRepairsUseActualSurvivingComponents() {
        val full = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true)
        for (status in listOf(EnvironmentState.CANCELLED,EnvironmentState.FAILED)) {
            val failed = Snapshot(environment = status, error = "本次维护未完成")
            fun restore(inventory: ComponentInventory, before: Boolean = true, after: Boolean = true,
                blocked: Boolean = false) = failed.afterMaintenance(before, after, inventory, blocked)
            val recovered = restore(full)
            assertEquals(EnvironmentState.READY, recovered.environment)
            assertTrue(recovered.permitsLocalClient(full,false))
            assertEquals(failed.error,recovered.error)
            val damaged = full.copy(npmMissing = true)
            assertEquals(EnvironmentState.REPAIR, restore(damaged).environment)
            assertTrue(restore(damaged).permitsLocalClient(damaged,false))
            assertFalse(restore(damaged).copy(operation="initialize").permitsLocalClient(damaged,false))
            assertFalse(restore(full, blocked=true).permitsLocalClient(full,false))
            assertFalse(restore(full, after=false).permitsLocalClient(full,false))
            assertSame(failed, restore(full, before=false))
            assertFalse(restore(full.copy(incompleteNode=true)).permitsLocalClient(full,false))
            assertFalse(recovered.copy(update=UpdateState.RECOVERY_REQUIRED).permitsLocalClient(full,false))
            assertFalse(recovered.copy(update=UpdateState.RESTORED_PENDING_CHECK).permitsLocalClient(full,false))
        }
    }

    @Test fun trackingFailureStopsPreparationBeforeAnyGuestOrDownload() {
        var operations = 0
        var probes = 0
        fun prepare(tracker: RuntimeTracking) {
            tracker.requireAvailable()
            operations++
        }
        repeat(2) {
            val denied = RuntimeTracking { probes++; 78 }
            assertNotNull(denied.inspect())
            repeat(2) {
                val failed = assertThrows(IllegalStateException::class.java) { prepare(denied) }
                assertTrue(failed.message.orEmpty().contains("追踪"))
                assertFalse(failed.message.orEmpty().contains("重启"))
            }
        }
        assertEquals(2,probes)
        assertEquals(0,operations)
        var transient = true
        val retry = RuntimeTracking { probes++; if (transient) -1 else 0 }
        assertThrows(IllegalStateException::class.java) { prepare(retry) }
        assertEquals(0,operations)
        transient = false
        repeat(2) { prepare(retry) }
        assertEquals(4,probes)
        assertEquals(2,operations)
    }

    @Test fun otherOperationHoldingTheMutexCannotStartAnInstallation() = runBlocking {
        val gate = BaseInstallation()
        val mutation = Mutex()
        mutation.withLock(Any()) {
            assertFalse(gate.permits(mutation, CommandKind.MAINTENANCE))
            assertTrue(runCatching { gate.during(mutation) { fail() } }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test fun missingPackageManagerOrUnexpectedLinksAreNotAnInstalledToolchain() {
        val node = directory.newFolder("node")
        fun file(name:String) = File(node,name).apply { parentFile!!.mkdirs(); writeText("fixture"); setExecutable(true) }
        file("bin/node")
        assertFalse(npmLauncherReady(node))
        val cli = file("lib/node_modules/npm/bin/npm-cli.js")
        val npm = File(node,"bin/npm")
        Files.createSymbolicLink(npm.toPath(),npm.parentFile!!.toPath().relativize(cli.toPath()))
        assertTrue(npmLauncherReady(node))
        assertTrue(cli.delete())
        assertFalse(npmLauncherReady(node))
        file("lib/node_modules/npm/bin/npm-cli.js")
        assertTrue(npm.delete())
        val other=directory.newFile("other").apply { writeText("test"); setExecutable(true) }
        Files.createSymbolicLink(npm.toPath(),other.toPath())
        assertFalse(npmLauncherReady(node))
        assertTrue(npm.delete())
        Files.createSymbolicLink(npm.toPath(),npm.parentFile!!.toPath().relativize(cli.toPath()))
        val original=File(node,"lib/node_modules")
        val moved=File(node,"moved")
        assertTrue(original.renameTo(moved))
        Files.createSymbolicLink(original.toPath(),moved.toPath())
        assertFalse(npmLauncherReady(node))
    }

    @Test fun packageManagerGateOnlyAppliesToOperationsThatUseIt() {
        for (program in AgentProgram.entries) {
            val npm = program.name in setOf("CODEX","CLAUDE","GEMINI","OPENCODE","QWEN")
            for (action in listOf("", "PTY", "CHECK", "INVENTORY", "UPDATES", "LOGIN", "INSTALL", "UPDATE")) {
                assertEquals(npm && action in setOf("UPDATE","INSTALL"),requiresNpm(program,action))
            }
        }
    }

    @Test fun launcherLossAndReturnOnlyChangeNpmOnAnExistingBase() {
        val node = directory.newFolder("node")
        val cli = File(node, "lib/node_modules/npm/bin/npm-cli.js").apply {
            parentFile!!.mkdirs()
            writeText("synthetic")
            check(setExecutable(true))
        }
        val npm = File(node, "bin/npm").apply { parentFile!!.mkdirs() }.toPath()
        Files.createSymbolicLink(npm, npm.parent.relativize(cli.toPath()))
        val saved = npm.resolveSibling("held-npm")
        val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, dshInstalled = true,
            ubuntuVersion = "fixture", nodeVersion = "fixture", installedDshVersions = setOf("1.0.0"),
            nodeSource = "selected", nodeAutomatic = false)
        val ready = Snapshot(environment = EnvironmentState.READY)
        assertNull(installed.recheckNpm(ready, node))
        Files.move(npm, saved)
        val unavailable = checkNotNull(installed.recheckNpm(ready, node))
        assertEquals(installed.copy(npmMissing = true), unavailable)
        assertTrue(unavailable.clientInstalled)
        assertFalse(unavailable.developmentReady)
        val repair = ready.copy(environment = unavailable.baseEnvironment(false))
        assertEquals(EnvironmentState.REPAIR, repair.environment)
        assertTrue(repair.permitsLocalClient(unavailable, false))
        assertNull(unavailable.recheckNpm(repair, node))
        // 安装器已记录缺少 npm 时，完整读取仍须同步环境状态。
        assertEquals(unavailable, unavailable.recheckNpm(ready, node))
        assertNull(installed.recheckNpm(repair, node))
        Files.move(saved, npm)
        assertEquals(installed, unavailable.recheckNpm(repair, node))
        assertEquals(installed, unavailable.recheckNpm(ready, node))
        for (other in listOf(ready.copy(operation = "component-node"),
            ready.copy(environment = EnvironmentState.FAILED),
            ready.copy(environment = EnvironmentState.ABSENT),
            repair.copy(update = UpdateState.RECOVERY_REQUIRED),
            repair.copy(update = UpdateState.RESTORED_PENDING_CHECK))) {
            assertNull(unavailable.recheckNpm(other, node))
        }
        for (other in listOf(unavailable.copy(incompleteUbuntu = true), unavailable.copy(incompleteNode = true),
            unavailable.copy(ubuntuInstalled = false), unavailable.copy(nodeInstalled = false))) {
            assertNull(other.recheckNpm(repair, node))
        }
    }

    @Test fun onlyAnIntactExistingClientMayResumeWithoutNpm() {
        val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, npmMissing = true)
        val snapshot = Snapshot(environment = EnvironmentState.REPAIR)
        var intact = true
        val backend = object : BackendMaintenance {
            override val clientInstalled = true
            override val npmMissing = true
            override fun canRunNode() = intact
        }
        fun eligible(state: Snapshot = snapshot, inventory: ComponentInventory = installed,
                     blocked: Boolean = false) = backend.clientOnly(state, inventory, blocked)
        assertTrue(eligible())
        assertTrue(eligible(snapshot.copy(environment = EnvironmentState.READY)))
        assertFalse(backend.baseReady())
        assertFalse(BackendMaintenance.Unsupported.clientOnly(snapshot, installed, false))
        assertFalse(eligible(blocked = true))
        assertFalse(eligible(snapshot.copy(environment = EnvironmentState.ABSENT)))
        assertFalse(eligible(snapshot.copy(update = UpdateState.RECOVERY_REQUIRED)))
        assertFalse(eligible(snapshot.copy(operation = "initialize", environment = EnvironmentState.READY)))
        for (mode in RecoveryMode.entries) {
            val history = snapshot.copy(recovery = RuntimeRecoveryState(mode = mode))
            assertTrue(eligible(history))
            assertFalse(eligible(history, blocked = true))
            assertEquals(mode, history.recovery.mode)
        }
        assertFalse(eligible(inventory = installed.copy(npmMissing = false)))
        assertFalse(eligible(inventory = installed.copy(incompleteNode = true)))
        assertFalse(eligible(inventory = installed.copy(incompleteUbuntu = true)))
        intact = false
        assertFalse(eligible())
    }

    @Test fun missingNpmKeepsTheTerminalSeparateFromSetupAndDsh() {
        val inventory = ComponentInventory(ubuntuInstalled=true,nodeInstalled=true,ubuntuVersion=RuntimeManager.UBUNTU,npmMissing=true)
        val snapshot = Snapshot(environment = EnvironmentState.READY)
        assertTrue(snapshot.copy(environment=EnvironmentState.REPAIR).permitsLocalClient(inventory,false))
        assertFalse(snapshot.copy(environment=EnvironmentState.REPAIR).permitsLocalClient(inventory.copy(npmMissing=false),false))
        assertFalse(inventory.developmentReady)
        val action = localPreparationAction(snapshot,inventory,RequiredToolsStatus(true, emptyList(), "${RuntimeManager.UBUNTU} ${RuntimeManager.UBUNTU_SHA}", 1))
        assertNotEquals(LocalPreparationAction.CHOOSE_AGENT,action)
        assertNotEquals(LocalPreparationAction.START,action)
        assertEquals(LocalPreparationAction.CHOOSE_AGENT,localPreparationAction(snapshot,
            inventory.copy(npmMissing=false),RequiredToolsStatus(true,emptyList(),"${RuntimeManager.UBUNTU} ${RuntimeManager.UBUNTU_SHA}",1)))
    }
}
