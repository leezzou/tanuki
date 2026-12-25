package com.tanuki

import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅在没有用户数据、没有 DSH 的专用模拟器运行。全部启停都通过实际管理器执行。 */
class RuntimeRepairDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val context get() = instrumentation.targetContext
    private val manager get() = (context.applicationContext as TanukiApp).runtime
    private val owner get() = manager.backends

    private suspend fun prepared() {
        assumeTrue(args.getString("douyaRepair") == "empty-agent-host" &&
            benchmarkDevice(args.getString("douyaFixture"), context.packageName,
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
                Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        check(manager.awaitInitialized() && manager.components.baseReady() && manager.requiredTools.value.passed)
        check(!owner.current.getCapabilities().privileged && !owner.rootAccess.allowed && owner.project == null)
        check(!manager.hasLiveChild && !manager.hasActiveOperation && !manager.localStopBusy)
        check(manager.terminals.list().isEmpty() && manager.fileTransfers.state.value.isEmpty())
        check(manager.state.value.let { it.remote.usingPhone && !it.remote.connected && it.service == ServiceState.STOPPED })
        check(!manager.components.state.value.dshInstalled && !File(manager.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(manager.paths.engines).isEmpty())
        owner.requireIdle()
    }

    private suspend fun done() = withTimeout(480_000) {
        while (manager.hasActiveOperation || manager.state.value.operationActive) delay(25)
    }

    private suspend fun terminal() {
        val tab = manager.terminals.create(80,24)
        try {
            withTimeout(30_000) {
                val stream = tab.attach()
                check(stream.receive()["writable"] == true)
                tab.write(stream, "printf '\\036running\\036'\n")
                val read = StringBuilder()
                while (!read.contains("\u001erunning\u001e")) {
                    val event = stream.receive()
                    check(event["type"] == "output" && read.length < 65536)
                    read.append(event["data"])
                }
            }
        } finally {
            manager.terminals.close(tab.id)
            withTimeout(20_000) { manager.localAgentCounts.first { it == 0 } }
        }
    }

    /** 只在上一轮测试退出时尚未将启动状态持久化的隔离夹具上单独执行。 */
    @Test fun resumePreviousStopFixture(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(args.getString("restorePreviousStop") == "confirmed")
        prepared()
        check(owner.stopped)
        owner.current.start()
        check(!owner.stopped)
    }

    @Test fun stoppedRepairAndInterruptedRepairPreserveAccess(): Unit = runBlocking(Dispatchers.IO) {
        prepared()
        check(!owner.stopped)
        check(RuntimeTracking.checkNative(context.applicationInfo.nativeLibraryDir) == 0)
        val host = manager.state.value.remote
        val previous = owner.current
        val manual = EngineLaunchPreferences.manual(context)
        try {
            for (cancel in listOf(true,false)) {
                val waiting = CompletableDeferred<Unit>()
                manager.launchExclusive("initialize") {
                    owner.beforeInstall()
                    manager.phase("合成修复中断", EnvironmentState.VERIFYING)
                    waiting.complete(Unit)
                    if (cancel) awaitCancellation() else throw IOException("合成断网")
                }
                withTimeout(10_000) { waiting.await() }
                if (cancel) manager.cancel()
                done()
                val state = manager.state.value
                check(state.environment == EnvironmentState.READY && state.failedOperation?.cancelled == cancel)
                check(!owner.stopped && !owner.changes.recoveryPending && state.remote === host)
                terminal()
            }
            owner.current.stop()
            check(owner.stopped)
            owner.current.repair()
            done()
            check(owner.stopped && owner.current.getCapabilities().privileged == false)
            check(manager.state.value.run { environment == EnvironmentState.READY && error.isEmpty() && failedOperation == null })
            check(manager.components.baseReady() && manager.requiredTools.value.passed)
            check(!manager.components.state.value.dshInstalled && !manager.hasLiveChild)
            check(!File(manager.paths.state,"installed.json").exists())
            check(owner.project == null && manager.state.value.remote === host)
            check(runCatching { manager.terminals.create(80,24) }.isFailure)
            check(!manager.hasLiveChild && owner.stopped)
            owner.current.start()
            terminal()
        } finally {
            withContext(NonCancellable) {
                done()
                if (host === manager.state.value.remote && !manager.hasLiveChild && !owner.rootAccess.allowed) {
                    if (owner.stopped) owner.current.start()
                    if (manual) check(owner.current === previous)
                    else if (owner.current !== previous)
                        EngineLaunchPreferences.store(context, previous.id, automatic = true)
                }
            }
        }
        check(!owner.stopped && !manager.hasLiveChild)
        owner.requireIdle()
    }
}
