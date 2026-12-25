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
