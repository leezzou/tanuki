package com.tanuki

import com.tanuki.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class AgentLaunchTest {
    private fun starting(attempt: Long = 15) = Snapshot(
        environment = EnvironmentState.READY, service = ServiceState.STARTING,
        startup = StartupProgress(attempt, StartupStage.QUEUED, 1, 1)
    )

    @Test fun dshRecoveryNeverOwnsAnIdleHealthyBase() {
        val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true)
        for (mode in listOf(RecoveryMode.SAFE, RecoveryMode.PROBATION)) {
            val local = Snapshot(environment = EnvironmentState.READY,
                recovery = RuntimeRecoveryState(mode = mode))
            assertTrue(local.permitsLocalClient(installed, dshClaimed = false))
            assertTrue(local.copy(remote = RemoteHostStatus(phase = RemotePhase.FALLBACK)).permitsLocalClient(installed, dshClaimed = false))
            assertFalse(local.copy(remote = RemoteHostStatus(phase = RemotePhase.FALLBACK,
                agentConnectionId = 7)).permitsLocalClient(installed, dshClaimed = false))
            // 无 DSH、停用、旧版本残留、所选版本损坏时留下的其他版本均不得绑定基础环境。
            val versions = setOf("1.0.0")
            for (inventory in listOf(installed.copy(dshInstalled = true, installedDshVersions = versions),
                installed.copy(installedDshVersions = versions), installed.copy(dshInstalled = true), installed)) {
                for (service in listOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) {
                    val idle = local.copy(service = service)
                    assertTrue("$mode $service $inventory", idle.permitsLocalClient(inventory, dshClaimed = false))
                    assertFalse(idle.permitsLocalClient(inventory, dshClaimed = true))
                    assertFalse(idle.permitsLocalClient(inventory.copy(ubuntuInstalled = false), dshClaimed = false))
                    assertFalse(idle.permitsLocalClient(inventory.copy(nodeInstalled = false), dshClaimed = false))
                    assertFalse(idle.copy(operation = "initialize").permitsLocalClient(inventory, dshClaimed = false))
                    assertFalse(idle.copy(update = UpdateState.RECOVERY_REQUIRED).permitsLocalClient(inventory, dshClaimed = false))
                    assertFalse(idle.copy(update = UpdateState.RESTORED_PENDING_CHECK).permitsLocalClient(inventory, dshClaimed = false))
                }
                for (service in listOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING))
                    assertFalse(local.copy(service = service).permitsLocalClient(inventory, dshClaimed = false))
            }
            assertFalse(local.permitsLocalClient(installed.copy(ubuntuInstalled = false), dshClaimed = false))
            assertFalse(local.permitsLocalClient(installed.copy(nodeInstalled = false), dshClaimed = false))
            for (state in EnvironmentState.entries - EnvironmentState.READY)
                assertFalse(local.copy(environment = state).permitsLocalClient(installed, dshClaimed = false))
            for (phase in listOf(RemotePhase.CONNECTING, RemotePhase.SSH_ONLY, RemotePhase.REMOTE))
                assertFalse(local.copy(remote = RemoteHostStatus(phase = phase)).permitsLocalClient(installed, dshClaimed = false))
            for (update in listOf(UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK,
                UpdateState.RESTORING, UpdateState.SWITCHING, UpdateState.WAITING, UpdateState.STAGING,
                UpdateState.CHECKING, UpdateState.TESTING, UpdateState.BACKUP))
                assertFalse(local.copy(update = update).permitsLocalClient(installed, dshClaimed = false))
            assertFalse(local.copy(operation = "initialize").permitsLocalClient(installed, dshClaimed = false))
        }
    }

    @Test fun independentAdmissionStillHonoursHostAndRestoreBoundaries() {
        val installed = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true, dshInstalled = true)
        val local = Snapshot(environment = EnvironmentState.READY, service = ServiceState.RUNNING)
        assertTrue(local.permitsLocalClient(installed, dshClaimed = true))
        assertFalse(local.copy(update = UpdateState.RECOVERY_REQUIRED).permitsLocalClient(installed, dshClaimed = false))
        assertFalse(local.copy(update = UpdateState.RESTORED_PENDING_CHECK).permitsLocalClient(installed, dshClaimed = false))
        assertFalse(local.copy(environment = EnvironmentState.REPAIR).permitsLocalClient(installed, dshClaimed = false))
        assertFalse(local.copy(remote = RemoteHostStatus(phase = RemotePhase.REMOTE)).permitsLocalClient(installed, dshClaimed = false))
    }

    @Test fun waitsOnlyForCurrentLaunchThenResumes() = runBlocking {
        val state = MutableStateFlow(starting())
        val resumed = async(start = CoroutineStart.UNDISPATCHED) { awaitAgentLaunch(state) }
        assertTrue(resumed.isActive)
        state.value = state.value.copy(stage = "下一阶段")
        yield()
        assertTrue(resumed.isActive)
        state.value = state.value.copy(service = ServiceState.RUNNING)
        assertTrue(resumed.await())
        // 未启动本机服务时，独立 CLI 仍可直接打开。
        assertTrue(awaitAgentLaunch(MutableStateFlow(Snapshot(service = ServiceState.STOPPED))))
    }

    @Test fun staleLaunchHostSwitchAndStopNeverHandOff() = runBlocking {
        for (changed in listOf(
            starting(16),
            starting().copy(remote = RemoteHostStatus(phase = RemotePhase.CONNECTING)),
            starting().copy(service = ServiceState.STOPPING),
            starting().copy(service = ServiceState.FAILED),
            starting().copy(service = ServiceState.INTERRUPTED)
        )) {
            val state = MutableStateFlow(starting())
            val request = async(start = CoroutineStart.UNDISPATCHED) { awaitAgentLaunch(state) }
            state.value = changed
            assertFalse(withTimeout(2000) { request.await() })
        }
    }

    @Test fun timeoutAndCancellationCannotReopenClosedAgent() = runBlocking {
        val state = MutableStateFlow(starting())
        assertFalse(awaitAgentLaunch(state, 20))
        var opened = false
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { opened = awaitAgentLaunch(state) }
        waiting.cancelAndJoin()
        state.value = state.value.copy(service = ServiceState.RUNNING)
        yield()
        assertFalse(opened)
        assertEquals(0, state.subscriptionCount.value)
    }
}
