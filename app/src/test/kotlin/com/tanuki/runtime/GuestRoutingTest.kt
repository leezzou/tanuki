package com.tanuki.runtime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GuestRoutingTest {
    private fun LinuxRoutes.requireRoute(kind: CommandKind) =
        loader(kind, GuestRoute.SELF, GuestRoute.COMPATIBLE)

    @Test fun supportedLoadersKeepTheirActualExecutionPaths() {
        for (kind in CommandKind.entries) {
            val managed = kind == CommandKind.MAINTENANCE || kind == CommandKind.CLIENT
            val direct = managed || kind.isInventory || kind == CommandKind.TERMINAL
            for ((routes, compatible) in listOf(
                PRootBackend.routes to managed,
                TawcrootBackend.routes to (managed || kind == CommandKind.ONLINE_INVENTORY),
                DirectBackend.routes to direct,
                PrivilegedBackend.routes to !kind.inPrivilegedGuest,
            )) {
                assertEquals(kind.name, if (compatible) GuestRoute.COMPATIBLE else GuestRoute.SELF,
                    routes.requireRoute(kind))
            }
        }
    }

    @Test fun noPlanMayClaimTheMaintenanceScriptOrBorrowACompatibilityDiagnostic() {
        for (kind in listOf(CommandKind.MAINTENANCE, CommandKind.CLIENT)) {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxRoutes { if (it == kind) GuestRoute.SELF else PRootBackend.routes.requireRoute(it) }
            }
        }
        for (kind in listOf(CommandKind.PROBE, CommandKind.DIAGNOSTIC, CommandKind.SESSION, CommandKind.BRIDGE)) {
            assertThrows(IllegalArgumentException::class.java) {
                LinuxRoutes { if (it == kind) GuestRoute.COMPATIBLE else DirectBackend.routes.requireRoute(it) }
            }
        }
    }

    @Test fun unavailableMaintenanceRefusesBeforeDownloadAndLeavesReadAccess() = runBlocking {
        var writes = 0
        val full = object : BackendMaintenance {
            override val controls = ComponentControls.UBUNTU_NODE
            override val supportsBaseInstallation = true
            override val supportsFixedHealth = true
            override val completeTools: suspend () -> Unit = { writes++ }
            override fun canRepair(ready: Boolean) = true
            override val clientInstalled = true
            override fun canRunNode() = true
            override fun baseReady() = true
            override suspend fun execute(change: ComponentChange) { writes++ }
            override val dshInstaller = object : DshInstaller {
                override suspend fun prepareTools() { writes++ }
                override suspend fun prepare(range: String?, upgradeNode: Boolean) { writes++ }
                override fun installedBase() = DshPackageBase("image","node")
            }
        }
        val restricted = LinuxRoutes { kind ->
            when (kind) {
                CommandKind.MAINTENANCE, CommandKind.CLIENT, CommandKind.TERMINAL -> GuestRoute.UNSUPPORTED
                else -> GuestRoute.SELF
            }
        }
        for (kind in listOf(CommandKind.MAINTENANCE, CommandKind.CLIENT, CommandKind.TERMINAL)) {
            assertThrows(LaunchSelectionRequired::class.java) { restricted.requireRoute(kind) }
        }
        assertEquals(GuestRoute.SELF, restricted.requireRoute(CommandKind.BRIDGE))
        assertSame(full, PRootBackend.routes.maintenance(full))
        val allowed = restricted.maintenance(full)
        assertFalse(allowed.supportsBaseInstallation)
        assertFalse(allowed.canRepair(false))
        assertEquals(ComponentControls(), allowed.controls)
        assertNull(allowed.dshInstaller)
        assertNull(allowed.completeTools)
        assertThrows(DshInstallUnavailable::class.java) { selectDshInstaller(false) { allowed } }
        assertTrue(runCatching {
            allowed.execute(ComponentChange(RuntimeComponent.UBUNTU, ComponentOperation.INSTALL))
        }.isFailure)
        assertTrue(allowed.clientInstalled && allowed.canRunNode() && allowed.baseReady())
        assertTrue(allowed.supportsFixedHealth)
        assertEquals(0,writes)
    }
}
