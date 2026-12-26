package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class LocalClientAdmissionTest {
    private val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, npmMissing = true)

    @Test fun idleDshRecoveryDoesNotRequireNpmForIndependentClients() {
        for (mode in listOf(RecoveryMode.SAFE, RecoveryMode.PROBATION)) {
            val state = Snapshot(environment = EnvironmentState.REPAIR, recovery = RuntimeRecoveryState(mode = mode))
            for (service in listOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) {
                val idle = state.copy(service = service)
                assertTrue("$mode $service", idle.permitsLocalClient(installed, false))
                assertTrue(idle.permitsLocalClient(installed.copy(dshInstalled = true), false))
                assertFalse(idle.permitsLocalClient(installed, true))
                assertFalse(idle.permitsLocalClient(installed.copy(ubuntuInstalled = false), false))
                assertFalse(idle.permitsLocalClient(installed.copy(nodeInstalled = false), false))
                assertFalse(idle.permitsLocalClient(installed.copy(incompleteNode = true), false))
                assertFalse(idle.permitsLocalClient(installed.copy(npmMissing = false), false))
                assertFalse(idle.copy(operation = "initialize").permitsLocalClient(installed, false))
                assertFalse(idle.copy(remote = RemoteHostStatus(phase = RemotePhase.SSH_ONLY)).permitsLocalClient(installed, false))
                for (update in listOf(UpdateState.CHECKING, UpdateState.STAGING, UpdateState.TESTING,
                    UpdateState.WAITING, UpdateState.BACKUP, UpdateState.SWITCHING, UpdateState.RESTORING,
                    UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK))
                    assertFalse(idle.copy(update = update).permitsLocalClient(installed, false))
            }
            for (service in listOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING))
                assertFalse(state.copy(service = service).permitsLocalClient(installed, false))
        }
    }
}
