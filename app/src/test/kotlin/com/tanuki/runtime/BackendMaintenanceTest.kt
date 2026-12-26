package com.tanuki.runtime

import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackendMaintenanceTest {
    private class Synthetic(override val controls: ComponentControls) : BackendMaintenance {
        val launches = mutableListOf<ComponentChange>()
        var reads = 0
        override fun baseReady(): Boolean { reads++; return false }
        override fun canRunNode(): Boolean { reads++; return true }
        override suspend fun execute(change: ComponentChange) { launches += change }
    }

    // 故意不实现探测、进程启动或权限操作，读取组件能力不得触发这些入口。
    private fun backend(id: String, access: BackendMaintenance): RuntimeBackend =
        Proxy.newProxyInstance(RuntimeBackend::class.java.classLoader, arrayOf(RuntimeBackend::class.java)) { _, method, _ ->
            when (method.name) {
                "getId" -> id
                "getMaintenance" -> access
                else -> error("组件准入不应调用 ${method.name}")
            }
        } as RuntimeBackend

    private val inventory = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true,
        selectedUbuntuVersion = "24.04.5", selectedNodeVersion = "26.13.0")
    private val idle = Snapshot(environment = EnvironmentState.READY)
    private val operations = ComponentOperation.entries.toSet()

    @Test fun hostUnderstandsOnlyExactComponentCommandsAndPinsTheSelectedVersion() {
        val support = Synthetic(ComponentControls.UBUNTU_NODE)
        val owner = backend("PORTABLE", support)
        for (component in RuntimeComponent.entries) for (op in operations) {
            val command = "${component.name}_${op.name}"
            val change = requireNotNull(ComponentChange.parse(command)).bind(owner, inventory)
            assertEquals(component, change.component)
            assertEquals(op, change.operation)
            assertEquals(command, change.retry.command)
            assertEquals("PORTABLE", change.retry.backendId)
            val removal = op == ComponentOperation.UNINSTALL
            val version = if (component == RuntimeComponent.NODE) "26.13.0" else "24.04.5"
            assertEquals(if (removal) null else version, change.retry.version)
            val prefix = if (removal) "component-uninstall-" else "component-"
            assertEquals(prefix + component.name.lowercase(), change.label)
            assertNull(change.refusal(owner, idle, inventory))
        }
        for (command in listOf(null, "DSH_INSTALL", "node_install", "NODE_", "NODE_INSTALL ", "UBUNTU_DELETE", "NODE_REPAIR"))
            assertNull(ComponentChange.parse(command))
        assertEquals(0, support.reads)
    }

    @Test fun unsupportedAndPartialBackendsNeverFallBackToAnotherInstaller() = runBlocking {
        val support = Synthetic(ComponentControls(node = setOf(ComponentOperation.UNINSTALL)))
        val owner = backend("ALTERNATE", support)
        val unsupported = backend("ALTERNATE", BackendMaintenance.Unsupported)
        for (component in RuntimeComponent.entries) for (op in operations) {
            val change = ComponentChange(component, op).bind(owner, inventory)
            assertNotNull(change.refusal(unsupported, idle, inventory))
            if (change.refusal(owner, idle, inventory) == null) owner.maintenance.execute(change)
        }
        assertEquals("NODE_UNINSTALL", support.launches.single().retry.command)
        assertFalse(support.controls.canSelect(RuntimeComponent.NODE, inventory))
        assertFalse(support.controls.canSelect(RuntimeComponent.UBUNTU, inventory))
        assertEquals(0, support.reads)
        assertTrue(support.canRunNode())
        assertFalse(support.baseReady())
        assertFalse(unsupported.maintenance.canRunNode())
        assertFalse(unsupported.maintenance.baseReady())
        assertFalse(unsupported.maintenance.canRepair(true))
        assertTrue(runCatching { unsupported.maintenance.execute(support.launches.single()) }.isFailure)
    }

    @Test fun downloadChoicesExistOnlyForTheActionTheCardCanOffer() {
        val firstInstall = ComponentControls(node = setOf(ComponentOperation.INSTALL))
        val replace = ComponentControls(node = setOf(ComponentOperation.REINSTALL))
        val empty = ComponentInventory()
        assertTrue(firstInstall.canSelect(RuntimeComponent.NODE, empty))
        assertFalse(firstInstall.canSelect(RuntimeComponent.NODE, empty.copy(incompleteNode = true)))
        assertFalse(firstInstall.canSelect(RuntimeComponent.NODE, inventory))
        assertFalse(replace.canSelect(RuntimeComponent.NODE, empty))
        assertTrue(replace.canSelect(RuntimeComponent.NODE, empty.copy(incompleteNode = true)))
        assertTrue(replace.canSelect(RuntimeComponent.NODE, inventory))
    }

    @Test fun replayStaysBoundAcrossBackendAndVersionChangesAndRetainsForce() {
        val owner = backend("A", Synthetic(ComponentControls.UBUNTU_NODE))
        val change = requireNotNull(ComponentChange.parse("NODE_REINSTALL")).bind(owner, inventory)
        val other = backend("B", Synthetic(ComponentControls.UBUNTU_NODE))
        val changed = inventory.copy(selectedNodeVersion = "24.24.0")
        val replay = change.bind(other, changed)
        assertEquals(change, replay)
        assertEquals("26.13.0", replay.version)
        assertEquals(ComponentOperation.REINSTALL, replay.operation)
        assertNotNull(replay.refusal(other, idle, changed))
        assertNull(replay.refusal(owner, idle, changed))
        assertNotNull(change.copy(version = "not-a-version").refusal(owner, idle, changed))
    }

    @Test fun nodeRequiresUbuntuOnlyForInstallationOnHostsThatDeclareThisDependency() {
        val owner = backend("A", Synthetic(ComponentControls.UBUNTU_NODE))
        val alternate = backend("B", Synthetic(ComponentControls(node = operations)))
        val noUbuntu = inventory.copy(ubuntuInstalled = false)
        for (op in operations) {
            val change = ComponentChange(RuntimeComponent.NODE, op)
            assertEquals(op != ComponentOperation.UNINSTALL, change.bind(owner,noUbuntu).refusal(owner,idle,noUbuntu) != null)
            assertNull(change.bind(alternate,noUbuntu).refusal(alternate,idle,noUbuntu))
        }
    }

    @Test fun activeWorkAndRecoveryBlockBeforeAnyVersionOrDataChange() {
        val access = Synthetic(ComponentControls.UBUNTU_NODE)
        val owner = backend("A", access)
        for (op in operations) {
            val change = ComponentChange(RuntimeComponent.NODE, op).bind(owner, inventory)
            for (state in listOf(idle.copy(service = ServiceState.RUNNING), idle.copy(service = ServiceState.STARTING),
                idle.copy(operation = "initialize"), idle.copy(service = ServiceState.STOPPING),
                idle.copy(update = UpdateState.RECOVERY_REQUIRED), idle.copy(update = UpdateState.RESTORED_PENDING_CHECK)))
                assertNotNull(change.refusal(owner, state, inventory))
            assertNull(change.refusal(owner, idle.copy(environment = EnvironmentState.REPAIR), inventory.copy(npmMissing = true)))
        }
        assertTrue(access.launches.isEmpty())
        assertEquals(0, access.reads)
    }
}
