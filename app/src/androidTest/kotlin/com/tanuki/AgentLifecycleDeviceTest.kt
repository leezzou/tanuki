package com.tanuki

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.chat.readProgramInventory
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.ServiceState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只在预先装好 CLI 的合成环境运行。两个真实管道都不提交初始化数据或模型请求。 */
class AgentLifecycleDeviceTest {
    @Test fun installGateFollowsProcessExitAndNotJustTheCloseClick(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("douyaAgents") == "prepared")
        require(context.packageName.endsWith(".rewrite.workspacecheck"))
        val app = context.applicationContext as TanukiApp
        val runtime = app.runtime
        check(runtime.awaitInitialized())
        check(runtime.state.value.service == ServiceState.STOPPED && app.appUpdates.installAllowed())
        suspend fun expectCount(expected: Int) {
            withTimeout(30_000) { runtime.localAgentCounts.first { it == expected } }
            assertEquals(expected == 0, app.appUpdates.installAllowed())
        }
        runtime.openProgram(AgentProgram.CODEX, null).use {
            expectCount(1)
            runtime.openProgram(AgentProgram.QWEN, null).use {
                expectCount(2)
                withTimeout(40_000) {
                    runtime.openAgentInventory(null).use { pipe ->
                        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                            try { awaitCancellation() } finally { pipe.close() }
                        }
                        try {
                            val inventory = readProgramInventory(pipe.input)
                            for (program in listOf(AgentProgram.CODEX, AgentProgram.QWEN)) {
                                val row = inventory.getValue(program)
                                assertEquals("INSTALLED", row["state"])
                                assertEquals("LOCAL", row["source"])
                                assertNotNull(row["version"])
                            }
                        } finally { closer.cancel() }
                    }
                }
                expectCount(2)
            }
            expectCount(1)
        }
        expectCount(0)
        runtime.requireLocalAgentsIdle()
    }
}
