package com.tanuki

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.download.Downloader
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class ComponentReinstallTest {
    private class FixtureContext(base:Context,private val directory:File):ContextWrapper(base) {
        override fun getFilesDir()=directory
        override fun getCacheDir()=File(directory,"cache").apply { mkdirs() }
        private val isolated = setOf("douya-runtime", "tanuki-engine-launch")
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences(if (name in isolated) "${directory.name}-$name" else name, mode)
        fun clearProbePreferences() {
            isolated.forEach { baseContext.deleteSharedPreferences("${directory.name}-$it") }
        }
    }
    private suspend fun awaitIdle(m:RuntimeManager) {
        withTimeout(720000) { while(m.hasActiveOperation)delay(100) }
        assertEquals("component failed: ${m.state.value.error}","",m.state.value.error)
    }
    private fun marker(file:File,text:String) { file.parentFile!!.mkdirs();file.writeText(text) }
    private suspend fun cleanup(m:RuntimeManager,directory:File) {
        m.cancel()
        withTimeout(30000) { while(m.hasActiveOperation)delay(50) }
        m.scope.cancel()
        (m.context as FixtureContext).clearProbePreferences()
        RuntimeManager.deleteTree(directory)
    }

    /** 合成组件标记只用于进入准入检查，不安装或执行客体，不改设备的运行方式。 */
    @Test fun refusedBackgroundCheckPreservesHealthAndReport(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "probe-refused-").toFile()
        val fixture = FixtureContext(context, directory)
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized())
            val paths = m.paths
            marker(File(paths.root, ".base-verified"), RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
            marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
            marker(File(paths.node, "bin/node"), "fixture")
            val npm = File(paths.node, "lib/node_modules/npm/bin/npm-cli.js")
            marker(npm, "fixture")
            check(npm.setExecutable(true, true))
            android.system.Os.symlink("../lib/node_modules/npm/bin/npm-cli.js", File(paths.node, "bin/npm").path)
            m.components.refresh(false)
            check(m.components.baseReady() && !m.backends.rootAccess.allowed)
            val original = """{"backend":"PROOT","count":60,"exit":0,"at":1234}"""
            val report = "background-diagnostics.json"
            paths.atomic(report, original)
            val prefs = fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            for (stopped in listOf(true, false)) {
                check(prefs.edit().putBoolean("stopped", stopped).commit())
                EngineLaunchPreferences.store(fixture, if (stopped) "PROOT" else RootLaunch.COMPAT, automatic = false)
                check(stopped || m.backends.picker().fallback)
                val hint = checkNotNull(m.backgroundProbeHint())
                assertTrue(hint.contains(if (stopped) "启动环境" else "运行方式"))
                m.state.value = m.state.value.copy(environment = EnvironmentState.READY, health = HealthState.HEALTHY)
                val previous = m.state.value
                val selection = EngineLaunchPreferences.snapshot(fixture)
                m.backgroundProbe()
                withTimeout(10_000) { while (m.hasActiveOperation) delay(10) }
                assertEquals(original, paths.read(report))
                assertEquals(previous.health, m.state.value.health)
                assertEquals(previous.environment, m.state.value.environment)
                assertEquals(previous.failedOperation, m.state.value.failedOperation)
                assertEquals(previous.failureRevision, m.state.value.failureRevision)
                assertNull(paths.read("transaction"))
                assertTrue(m.state.value.stage.contains(if (stopped) "启动环境" else "运行方式"))
                assertEquals(stopped, m.backends.stopped)
                assertEquals(selection, EngineLaunchPreferences.snapshot(fixture))
                assertFalse(m.hasLiveChild)
            }
        } finally { cleanup(m, directory) }
    }

    /** 从旧 DSH 记录冷启动。用临时组件标记核对列表和拒绝路径，不执行客体。 */
    @Test fun restoredDshSafetyKeepsHttpProbeIndependentOfNpm(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "mcp-safety-").toFile()
        val fixture = FixtureContext(context, directory)
        val paths = Paths(fixture)
        marker(File(paths.root, ".base-verified"), RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
        marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
        val node = File(paths.node, "bin/node")
        marker(node, "fixture")
        val record = RuntimeFailurePolicy().encode(RuntimeRecoveryState(mode = RecoveryMode.SAFE))
        paths.atomic("failure-state", record)
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized() && !m.backends.rootAccess.allowed)
            val restored = m.state.value
            assertEquals(RecoveryMode.SAFE, restored.recovery.mode)
            assertEquals(EnvironmentState.REPAIR, restored.environment)
            assertFalse(m.components.state.value.dshInstalled)
            val tools = McpProbeScenario(m)
            tools.checkList(http = true)
            val prefs = fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            check(prefs.edit().putBoolean("stopped", true).commit())
            tools.checkList(http = false)
            assertTrue(m.backends.stopped)
            check(prefs.edit().putBoolean("stopped", false).commit())
            m.registerBusySignal { true }
            tools.checkList(http = false)
            m.registerBusySignal { false }
            for (blocked in listOf(restored.copy(service = ServiceState.RUNNING),
                restored.copy(operation = "component-ubuntu"),
                restored.copy(update = UpdateState.RECOVERY_REQUIRED),
                restored.copy(update = UpdateState.RESTORED_PENDING_CHECK))) {
                m.state.value = blocked
                tools.checkList(http = false)
            }
            m.state.value = restored
            tools.checkList(http = true)
            check(node.delete())
            tools.checkList(http = false)
            assertEquals(record, paths.read("failure-state"))
            assertFalse(m.backends.rootAccess.allowed)
            assertFalse(m.hasLiveChild)
        } finally { cleanup(m, directory) }
    }

    /** 只验证临时环境的事务与偏好。未安装任何客体，不下载组件或运行命令。 */
    @Test fun recoveredComponentReplacementDropsOldResultsButKeepsUserChoice(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "score-journal-").toFile()
        val fixture = FixtureContext(context, directory)
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized() && !m.components.baseReady())
            val owner = m.backends
            val prefs = fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            EngineLaunchPreferences.select(fixture, EngineLaunchMode.PROOT)
            val choice = EngineLaunchPreferences.snapshot(fixture)
            for (component in listOf("node", "ubuntu")) {
                owner.inspect()
                val previous = owner.results
                check(previous.isNotEmpty())
                check(prefs.edit().putBoolean("stopped", true).putStringSet("probeFailures", setOf("PROOT")).commit())
                m.mutation.withLock { m.components.replaceEngine("0.0.1") { } }
                assertEquals(previous, owner.results)
                assertTrue(prefs.contains("deviceProfile"))
                assertEquals(setOf("PROOT"), prefs.getStringSet("probeFailures", null))

                val journal = JSONObject().put("component", component).put("phase", "committed")
                m.paths.atomic("component-transaction", journal.toString())
                RuntimeCoordinator.reserveWorkspaceWrite(m.paths).use {
                    // 拿不到独占租约时不能提前使结果失效或消费恢复日志。
                    assertTrue(runCatching { m.components.recover() }.isFailure)
                    assertEquals(previous, owner.results)
                    assertTrue(prefs.contains("deviceProfile"))
                    assertTrue(m.components.journalPending())
                }
                m.mutation.withLock { m.components.recover() }
                assertTrue(owner.results.isEmpty())
                assertFalse(m.components.journalPending())
                for (name in listOf("deviceProfile","probeTimes","probeFailures")) assertFalse(prefs.contains(name))
                assertTrue(owner.stopped)
                assertEquals(choice, EngineLaunchPreferences.snapshot(fixture))
            }
        } finally { cleanup(m, directory) }
    }

    /** Real Ubuntu/Node archives and real PRoot; all installed files belong to a disposable fixture. */
    @Test fun actualLayersSurviveIndependentUninstallAndReinstall():Unit=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val downloads=File(context.filesDir,"downloads")
        val archives=listOf(
            "ubuntu-${RuntimeManager.UBUNTU}-arm64.tar.gz" to RuntimeManager.UBUNTU_SHA,
            "node-${RuntimeManager.NODE}-arm64.tar.gz" to RuntimeManager.NODE_SHA,
            "pnpm-${RuntimeManager.PNPM}.tgz" to RuntimeManager.PNPM_SHA)
        assumeTrue("requires verified public Ubuntu and Node archive caches",
            archives.take(2).all { File(downloads,it.first).isFile })
        assumeTrue("requires 2 GB free for disposable Ubuntu",context.filesDir.usableSpace>2L*1024*1024*1024)
        val foreground=InstrumentationRegistry.getInstrumentation().startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val directory=File(context.cacheDir,"component-real-${System.nanoTime()}").apply { mkdirs() }
        val m=RuntimeManager(FixtureContext(context,directory))
        try {
            assertTrue(m.awaitInitialized())
            for((name,sha) in archives.take(2)) {
                val source=File(downloads,name)
                if(source.isFile) {
                    assertEquals("public archive integrity: $name",sha,Downloader.hash(source))
                    source.copyTo(File(m.paths.downloads,name))
                }
            }
            val sentinels=listOf(File(m.paths.home,"keep-home"),File(m.paths.dshData,"keep-config"),File(m.paths.workspaces,"keep-project"))
            sentinels.forEach { marker(it,"preserve-${it.name}") }
            fun assertData()=sentinels.forEach { assertEquals("preserve-${it.name}",it.readText()) }
            m.mutation.withLock { m.ensureBase();m.components.ensureNode();m.components.refresh() }
            suspend fun nodeVersion() {
                val result=m.launcher.run(m.paths.root,listOf("/opt/node/bin/node","--version"))
                assertEquals(result.stderr,0,result.exitCode)
                assertEquals("v${RuntimeManager.NODE}",result.stdout.trim())
            }
            nodeVersion()
            val nodeHash=Downloader.hash(File(m.paths.node,"bin/node"))
            val owner = m.backends
            val prefs = m.context.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            EngineLaunchPreferences.select(m.context, EngineLaunchMode.PROOT)
            val selection = EngineLaunchPreferences.snapshot(m.context)
            // npm 入口仍可执行，但组件内部模块缺失。只操作本次新装的临时副本。
            m.checkExistingBase(retry = true)
            assertEquals(BaseStatus.VERIFIED, m.components.verification.status.value)
            val module = File(m.paths.node, "lib/node_modules/npm/lib/cli.js")
            val held = File(directory, "held-npm-cli.js")
            check(module.renameTo(held))
            try {
                assertTrue(m.components.baseReady())
                val result = m.control.handle("inspect", null, null) { true }
                assertNull(result["error"])
                assertEquals("FAILED", result["baseStatus"])
                assertTrue(m.paths.read("base-verification").isNullOrBlank())
            } finally { check(held.renameTo(module)) }
            check(owner.results.any { it.available && it.elapsedMillis != null })
            check(owner.terminalStatus("PROOT") != null)
            check(prefs.contains("deviceProfile"))
            m.mutation.withLock { m.components.replaceEngine("0.0.1") { } }
            assertNotNull(owner.terminalStatus("PROOT"))
            // 在当前版本留下失败记录，单独重装相同版本的 Node 后不得恢复这条记录。
            check(prefs.edit().putStringSet("probeFailures", setOf("PROOT")).commit())
            m.mutation.withLock { m.components.ensureNode(true);m.components.refresh() }
            assertTrue(owner.results.isEmpty())
            assertNull(owner.terminalStatus("PROOT"))
            for (name in listOf("deviceProfile","probeTimes","probeFailures")) assertFalse(prefs.contains(name))
            owner.restoreMeasurements()
            assertTrue(owner.results.isEmpty())
            assertEquals(selection, EngineLaunchPreferences.snapshot(m.context))
            m.checkExistingBase(retry = true)
            assertEquals(BaseStatus.VERIFIED, m.components.verification.status.value)
            assertEquals(nodeHash,Downloader.hash(File(m.paths.node,"bin/node")))
            nodeVersion();assertData()
            suspend fun verifyStoppedAndResume() {
                assertTrue(owner.stopped)
                assertEquals(selection, EngineLaunchPreferences.snapshot(m.context))
                assertEquals(0, m.localAgentCount)
                assertFalse(m.hasLiveChild)
                assertFalse(m.components.state.value.dshInstalled)
                val denied = runCatching { m.launcher.run(m.paths.root, listOf("/bin/true")) }.exceptionOrNull()
                assertTrue(denied is IllegalStateException && denied.message.orEmpty().contains("已停止"))
                assertTrue(owner.stopped)
                owner.current.start()
                assertFalse(owner.stopped)
            }
            owner.current.stop()
            m.components.uninstall(RuntimeComponent.NODE);awaitIdle(m)
            assertFalse(m.components.state.value.nodeInstalled)
            assertTrue(m.components.state.value.ubuntuInstalled);assertData()
            m.components.install(RuntimeComponent.NODE);awaitIdle(m)
            verifyStoppedAndResume()
            assertTrue(m.components.state.value.nodeInstalled);nodeVersion();assertData()
            assertFalse(m.components.state.value.dshInstalled)
            assertFalse(File(m.paths.pnpm, "${RuntimeManager.PNPM}/.verified").exists())
            val (pluginArchive, pluginHash) = archives.last()
            assertFalse(m.paths.downloads.list().orEmpty().any { it.startsWith(pluginArchive) })
            repairNpmWithoutStartingDsh(m)
            assertEquals(nodeHash, Downloader.hash(File(m.paths.node, "bin/node")))
            nodeVersion(); assertData()
            // 另行请求插件工具，保留旧用例对 pnpm 可执行性和 Ubuntu 重装后数据保留的核对。
            File(downloads, pluginArchive).takeIf { it.isFile }?.let { archive ->
                assertEquals(pluginHash, Downloader.hash(archive))
                archive.copyTo(File(m.paths.downloads, pluginArchive))
            }
            m.mutation.withLock { m.ensurePnpm() }
            owner.current.stop()
            m.components.uninstall(RuntimeComponent.UBUNTU);awaitIdle(m)
            assertFalse(m.components.state.value.ubuntuInstalled)
            assertTrue(m.components.state.value.nodeInstalled)
            assertTrue(File(m.paths.pnpm,"${RuntimeManager.PNPM}/.verified").isFile)
            assertEquals(nodeHash,Downloader.hash(File(m.paths.node,"bin/node")));assertData()
            // Reinstall Ubuntu again; required-tool checks must preserve the independent Node and user data.
            m.components.install(RuntimeComponent.UBUNTU);awaitIdle(m)
            verifyStoppedAndResume()
            assertTrue(m.components.state.value.ubuntuInstalled);nodeVersion();assertData()
            val pnpm=m.launcher.run(m.paths.root,listOf("/opt/node/bin/node","/opt/pnpm/${RuntimeManager.PNPM}/package/bin/pnpm.cjs","--version"))
            assertEquals(pnpm.stderr,0,pnpm.exitCode)
            assertEquals(RuntimeManager.PNPM,pnpm.stdout.trim())
            assertEquals(nodeHash,Downloader.hash(File(m.paths.node,"bin/node")))
            assertFalse(File(m.paths.state,"component-transaction").exists())
            android.util.Log.i("TANUKI_PROBE","REAL_COMPONENT_REINSTALL ubuntu=${RuntimeManager.UBUNTU} node=${RuntimeManager.NODE} pnpm=${RuntimeManager.PNPM} data_preserved=true")
        } finally {
            try { cleanup(m,directory) } finally { InstrumentationRegistry.getInstrumentation().runOnMainSync { foreground.finish() } }
        }
    }

    /** 只删除本用例刚安装的 npm 入口。用户已选另一版时，修复仍应使用原有官方版本。 */
    private suspend fun repairNpmWithoutStartingDsh(m: RuntimeManager) {
        val version = "0.3.0-rc.2"
        val engine = File(m.paths.engines, version)
        val bin = File(engine, "node_modules/@deepseek-ai/dsh/lib/bin.js")
        val js = "require('fs').writeFileSync(__dirname + '/started', 'unexpected'); require('./missing-fixture-module')"
        val lock = File(engine, "package-lock.json")
        assertFalse(engine.exists())
        assertNull(m.paths.read("installed.json"))
        marker(bin, js)
        marker(lock, "{}")
        marker(File(engine, ".installed"), Downloader.hash(lock))
        val metadata = JSONObject().put("ready", true).put("dsh", version)
            .put("ubuntu", RuntimeManager.UBUNTU).put("node", RuntimeManager.NODE)
        m.paths.atomic("installed.json", metadata.toString())
        m.components.selectVersion(RuntimeComponent.NODE, "26.13.0")
        try {
            val npm = File(m.paths.node, "bin/npm")
            java.nio.file.Files.delete(npm.toPath())
            assertFalse(npm.exists())
            m.components.refresh()
            assertTrue(m.components.canRunNode())
            assertFalse(m.components.baseReady())
            assertTrue(m.components.state.value.npmMissing)
            assertEquals(EnvironmentState.REPAIR, m.state.value.environment)
            McpProbeScenario(m).checkLoopback()
            val npmrc = File(m.paths.node, "etc/npmrc")
            check(npmrc.parentFile!!.mkdir() && npmrc.createNewFile())
            val setting = "registry=https://example.invalid/"
            npmrc.writeText(setting)
            m.mutation.withLock {
                val failed = runCatching { m.components.ensureNode(preparedTools = m.requiredTools.value, repair = true) }
                assertTrue(failed.exceptionOrNull()?.message.orEmpty().contains("备份"))
                assertEquals(setting,npmrc.readText())
                assertFalse(npm.exists())
                check(npmrc.delete() && npmrc.parentFile!!.delete())
                m.components.ensureNode(preparedTools = m.requiredTools.value, repair = true)
                m.components.refresh()
            }
            val result = m.launcher.run(m.paths.root, listOf("/bin/sh", "-c", "npm --version"))
            assertEquals(0, result.exitCode)
            assertTrue(result.stdout.trim().matches(DshVersions.VERSION))
            assertTrue(m.components.baseReady())
            assertFalse(m.components.state.value.npmMissing)
            assertEquals(RuntimeManager.NODE, m.components.installedNodeVersion())
            assertEquals("26.13.0", m.components.selected(RuntimeComponent.NODE).version)
            assertEquals(version, m.paths.metadata().getString("dsh"))
            assertTrue(DshVersions.isLockVerified(m.paths.engines, version))
            assertEquals(js, bin.readText())
            assertFalse(File(bin.parentFile, "started").exists())
            assertFalse(m.paths.downloads.list().orEmpty().any { it.startsWith("pnpm-") })
            assertFalse(File(m.paths.pnpm, "${RuntimeManager.PNPM}/.verified").exists())
            assertNull(m.paths.read("component-transaction"))
            assertFalse(File(m.paths.runtime, "node.previous").exists())
            assertFalse(File(m.paths.runtime, "node.install").exists())
            android.util.Log.i("TANUKI_PROBE", "NODE_REPAIR_OK original=${RuntimeManager.NODE} npm=true preserved=true")
        } finally {
            RuntimeManager.deleteTree(engine)
            m.paths.deleteState("installed.json")
            m.components.selectVersion(RuntimeComponent.NODE, RuntimeManager.NODE)
        }
    }

    /** 合成归档只走隔离缓存。哈希拒绝或候选完成时取消都必须恢复原程序和用户数据。 */
    @Test fun failedDownloadAndLastMomentCancellationRollBackTheSameTransaction(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "component-retry-").toFile()
        val runtime = RuntimeManager(FixtureContext(context, directory))
        try {
            assertTrue(runtime.awaitInitialized())
            val paths = runtime.paths
            val version = "1.2.3"
            val engine = File(paths.engines, version)
            val original = File(engine, "fixture-old")
            val candidate = File(engine, "fixture-new")
            val retained = listOf(original, File(paths.workspaces, "fixture/keep.txt"),
                File(paths.data, "fixture-account/marker"), File(paths.home, "fixture-settings"),
                File(paths.state, "fixture-history"))
            retained.forEach { marker(it, "keep-" + it.name) }
            fun checkRollback() {
                retained.forEach { assertEquals("keep-" + it.name, it.readText()) }
                assertFalse(candidate.exists())
                assertFalse(File(paths.runtime, "dsh-$version.previous").exists())
                assertNull(paths.read("component-transaction"))
            }
            val archive = File(paths.downloads, "fixture.tgz")
            val payload = "corrupt-test-archive".toByteArray()
            val download = Downloader({ url ->
                object : java.net.HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getContentLengthLong() = payload.size.toLong()
                    override fun getHeaderField(name: String?) = null
                    override fun getInputStream() = payload.inputStream()
                }
            }) { _, _ -> }
            val failure = runCatching {
                runtime.mutation.withLock {
                    runtime.components.replaceEngine(version) {
                        check(!original.exists())
                        download.fetch("https://nodejs.org/dist/component-fixture.tar.gz", archive,
                            "0".repeat(64), payload.size.toLong())
                        marker(candidate, "unverified")
                    }
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("SHA-256"))
            assertFalse(archive.exists())
            checkRollback()

            val job = launch {
                runtime.mutation.withLock {
                    runtime.components.replaceEngine(version) {
                        check(!original.exists())
                        marker(candidate, "cancelled")
                        currentCoroutineContext().job.cancel()
                    }
                }
            }
            job.join()
            assertTrue(job.isCancelled)
            checkRollback()
        } finally { cleanup(runtime, directory) }
    }

    /** Synthetic interrupted rename journal, not a simulated package installation. */
    @Test fun interruptedUbuntuSwapRestoresPreviousAndRetainsIndependentNode():Unit=runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(context.cacheDir,"component-journal-${System.nanoTime()}").apply { mkdirs() }
        val m=RuntimeManager(FixtureContext(context,directory))
        try {
            marker(File(m.paths.root,"new-image"),"new")
            marker(File(m.paths.runtime,"ubuntu.previous/old-image"),"old")
            marker(File(m.paths.node,"keep-node"),"node")
            marker(File(m.paths.workspaces,"keep-project"),"project")
            m.paths.atomic("component-transaction",JSONObject().put("component","ubuntu").put("phase","switching").put("hadPrevious",true).toString())
            m.components.recover()
            assertEquals("old",File(m.paths.root,"old-image").readText())
            assertFalse(File(m.paths.root,"new-image").exists())
            assertEquals("node",File(m.paths.node,"keep-node").readText())
            assertEquals("project",File(m.paths.workspaces,"keep-project").readText())
            assertFalse(File(m.paths.state,"component-transaction").exists())
        } finally { cleanup(m,directory) }
    }
}
