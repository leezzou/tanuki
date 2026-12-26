package com.tanuki

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.browser.BrowserService
import com.tanuki.runtime.*
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 仅供已安装测试版 DSH 的独立模拟器。整个流程没有 Activity，客体只检查浏览器连接状态。 */
class BrowserSessionDeviceTest {
    @Test fun firstSessionWithoutAWindowPublishesBrowserBeforeLaunch(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("sessionBrowser") == "yes")
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext.applicationContext as TanukiApp
        val runtime = app.runtime
        check(benchmarkDevice("isolated", app.packageName, app.applicationInfo.flags and
            android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0, android.os.Build.TYPE,
            android.os.Build.HARDWARE, android.os.Build.SUPPORTED_ABIS.firstOrNull()))
        check(runtime.awaitInitialized() && runtime.components.state.value.dshInstalled)
        val initial = runtime.state.value
        check(initial.environment == EnvironmentState.READY && initial.service == ServiceState.STOPPED)
        check(initial.remote.usingPhone && !initial.remote.connected && !runtime.hasPendingAutoRestart)
        check(!runtime.hasActiveOperation && !runtime.hasLiveChild && !initial.update.protectsData)
        check(!runtime.backends.stopped && !runtime.backends.rootAccess.allowed && app.browserController == null)
        runtime.backends.requireIdle()
        val started = SystemClock.elapsedRealtime()
        val generation = runtime.startRequestGeneration()
        runtime.start(expectedGeneration = generation)
        val mine = runtime.startRequestGeneration()
        check(mine == generation + 1)
        try {
            withTimeout(160_000) {
                while (runtime.state.value.service == ServiceState.STARTING) delay(100)
            }
            val state = runtime.state.value
            check(state.service == ServiceState.RUNNING && state.webHealthy)
            val controller = checkNotNull(app.browserController)
            check(!controller.state.value.closed && !controller.state.value.visible)
            val program = """
                (async () => {
                    const { callBrowser } = await import('/opt/tanuki/tanuki-browser.mjs')
                    const status = await callBrowser('status')
                    if (!status.ok || typeof status.result.authorized !== 'boolean') process.exit(3)
                    process.stdout.write('SESSION_BROWSER_READY')
                })().catch(() => process.exit(4))
            """.trimIndent()
            val backend = runtime.backends.current
            val paths = runtime.paths
            val command = GuestCommand(paths.root, listOf("/opt/node/bin/node", "-e", program),
                paths.home, paths.dshData, backend.workspace.projectsRoot(), paths.engines,
                phoneFiles = true, kind = CommandKind.SESSION)
            val result = backend.execute(command, 30_000)
            check(result.exitCode == 0 && result.stdout.trim() == "SESSION_BROWSER_READY")
            check(controller === app.browserController && !controller.state.value.visible)
            runner.sendStatus(2, Bundle().apply {
                putString("sessionBrowser", "verified ms=${SystemClock.elapsedRealtime() - started}")
            })
        } finally {
            withContext(NonCancellable) {
                runtime.stopServiceRequest(mine)
                withTimeout(25_000) {
                    while (runtime.hasLiveChild || runtime.hasActiveOperation) delay(100)
                }
                runtime.backends.requireIdle()
                if (app.browserController != null) app.stopService(Intent(app, BrowserService::class.java))
            }
        }
    }
}
