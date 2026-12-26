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
    private suspend fun awaitIdle(m: RuntimeManager, layer: String = "") {
        // 完整卸载、解压和复核会处理大量小文件。仅为真实镜像回归留出慢速模拟器的等待时间。
        val started = android.os.SystemClock.elapsedRealtime()
        val deadline = if (layer.isEmpty()) 720_000L else 1_800_000L
        fun report(state: String) {
            if (layer.isEmpty()) return
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("componentStep", "$layer $state elapsedMs=$elapsed")
            })
        }
        report("start")
        withTimeout(deadline) {
            var nextReport = started + 60_000L
            while (m.hasActiveOperation) {
                delay(100)
                if (android.os.SystemClock.elapsedRealtime() >= nextReport) {
                    report("waiting")
                    nextReport += 60_000L
                }
            }
        }
        assertEquals("component failed: ${m.state.value.error}","",m.state.value.error)
        report("done")
    }
    private fun marker(file:File,text:String) { file.parentFile!!.mkdirs();file.writeText(text) }
    private suspend fun cleanup(m:RuntimeManager,directory:File) {
        m.cancel()
        withTimeout(30000) { while(m.hasActiveOperation)delay(50) }
        m.scope.cancel()
        (m.context as FixtureContext).clearProbePreferences()
        RuntimeManager.deleteTree(directory)
    }

    /** 损坏的原镜像不授予安装或启动资格，也不能触发替换、下载、改写回执或删除现有数据。 */
    @Test fun damagedImageCannotUseAnOlderInstallationReceipt(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "invalid-base-").toFile()
        val fixture = FixtureContext(context, directory)
        val paths = Paths(fixture)
        val old = File(paths.root, ".base-verified")
        val wrong = RuntimeManager.UBUNTU + " " + "0".repeat(64)
        marker(old, wrong)
        marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
        marker(File(paths.node, "bin/node"), "node-fixture")
        val project = File(paths.workspaces, "keep/project.txt")
        marker(project, "project-fixture")
        paths.atomic("base-verification","old-receipt")
        paths.atomic("required-tools.json", JSONObject().put("schema",RuntimeRequirements.PROFILE)
            .put("ubuntuMarker",wrong).put("missing",org.json.JSONArray()).put("checkedAt",1L).toString())
        val manager = RuntimeManager(fixture)
        try {
            check(manager.awaitInitialized())
            repeat(2) {
                assertEquals(EnvironmentState.REPAIR, manager.state.value.environment)
                val inventory = manager.components.state.value
                assertTrue(inventory.incompleteUbuntu)
                assertFalse(inventory.ubuntuInstalled || inventory.developmentReady)
                val backend = manager.backends.current
                assertFalse(backend.maintenance.clientInstalled || backend.maintenance.canRunNode())
                assertFalse(backend.maintenance.canRepair(false))
                val panel = manager.control.handle("read", null, null)
                assertEquals(false, panel["repairable"])
                assertEquals(true, panel["ubuntuReinstall"])
                val reinstall = ComponentChange(RuntimeComponent.UBUNTU, ComponentOperation.REINSTALL).bind(backend, inventory)
                assertNull(reinstall.refusal(backend, manager.state.value, inventory))
                assertEquals(UBUNTU_REPAIR_NOTICE, manager.control.handle("repair", null, null)["error"])
                assertFalse(manager.hasActiveOperation)
                assertFalse(manager.requiredTools.value.passed)
                assertNotEquals(BaseStatus.VERIFIED, manager.components.verification.status.value)
                for (component in RuntimeComponent.entries) {
                    val request = ComponentChange(component, ComponentOperation.INSTALL).bind(backend, inventory)
                    assertNotNull(request.refusal(backend,manager.state.value,inventory))
                }
                manager.components.refresh()
            }
            assertEquals(wrong, old.readText())
            assertEquals("node-fixture", File(paths.node,"bin/node").readText())
            assertEquals("project-fixture", project.readText())
            assertEquals("old-receipt", paths.read("base-verification"))
            assertNull(paths.read("transaction"))
            assertFalse(manager.hasLiveChild || manager.backends.rootAccess.allowed)
        } finally { cleanup(manager,directory) }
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

    /** 仅合成清单和回执。拒绝后不能修改 apt 策略、旧快照、失败记录和上次健康结果。 */
    @Test fun refusedMaintenanceDoesNotStartTransactions(): Unit = runBlocking(Dispatchers.IO) {
        val host = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(host.cacheDir.toPath(), "maintenance-").toFile()
        val fixture = FixtureContext(host, directory)
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized())
            val paths = m.paths
            val policy = File(paths.root, "etc/apt/apt.conf.d/90tanuki-minimal")
            marker(policy, "原配置")
            marker(File(paths.root, ".base-verified"), RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
            marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
            marker(File(paths.node, "bin/node"), "fixture")
            val npm = File(paths.node, "lib/node_modules/npm/bin/npm-cli.js")
            marker(npm, "fixture")
            check(npm.setExecutable(true, true))
            android.system.Os.symlink("../lib/node_modules/npm/bin/npm-cli.js", File(paths.node, "bin/npm").path)
            m.components.refresh(false)
            check(m.components.baseReady() && !m.backends.rootAccess.allowed)
            // 两个可切换的合成程序清单都不声明 Node 范围。没有客体命令可代替显式准入。
            for (version in listOf("1.0.0", "2.0.0")) {
                val engine = File(paths.engines, version)
                marker(File(engine, "node_modules/@deepseek-ai/dsh/lib/bin.js"), "fixture")
                val lock = File(engine, "package-lock.json")
                marker(lock, "{}")
                marker(File(engine, ".installed"), Downloader.hash(lock))
                check(DshVersions.isLockVerified(paths.engines, version))
            }
            paths.atomic("installed.json", JSONObject().put("ready", true).put("dsh", "1.0.0")
                .put("ubuntu", RuntimeManager.UBUNTU).put("node", RuntimeManager.NODE).toString())
            m.components.refresh(false)
            // 按合成文件身份恢复旧回执，不调用任何客体探针。
            val receipt = checkNotNull(baseFingerprint(paths.root, paths.node,
                File(paths.root, ".base-verified").readText(), RuntimeManager.NODE,
                AgentSetupRequest.bridgeProbe(fixture), RuntimeRequirements.PROFILE))
            paths.atomic("base-verification", receipt)
            m.publishRequiredTools(emptyList())
            m.components.verification.restore(m.requiredTools.value.passed)
            check(m.components.verification.status.value == BaseStatus.VERIFIED)
            val beforeTools = m.requiredTools.value
            val beforeStatus = m.components.verification.status.value
            val beforeMetadata = paths.read("installed.json")
            marker(File(paths.home, "marker"), "已有快照")
            val previousSnapshot = com.tanuki.storage.DataSnapshots.create(paths)
            val preserved = File(previousSnapshot, "userdata/home/marker")
            val snapshots = paths.backups.list()!!.sorted()
            val prefs = fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            for (stopped in listOf(true, false)) {
                check(prefs.edit().putBoolean("stopped", stopped).commit())
                EngineLaunchPreferences.store(fixture, if (stopped) "PROOT" else RootLaunch.COMPAT, automatic = false)
                check(stopped || m.backends.picker().fallback)
                val selection = EngineLaunchPreferences.snapshot(fixture)
                suspend fun checkDenied(action: () -> Unit) {
                    m.state.value = m.state.value.copy(environment = EnvironmentState.READY,
                        health = HealthState.HEALTHY, stage = "", error = "")
                    val previous = m.state.value
                    action()
                    withTimeout(10_000) { while (m.hasActiveOperation) delay(10) }
                    assertTrue(m.state.value.stage, m.state.value.stage.contains(if (stopped) "启动环境" else "运行方式"))
                    assertNull(paths.read("transaction"))
                    assertNull(paths.read("component-transaction"))
                    assertNull(paths.read("update-transaction"))
                    assertEquals(beforeMetadata, paths.read("installed.json"))
                    assertEquals(snapshots, paths.backups.list()!!.sorted())
                    assertEquals(previousSnapshot.name, paths.read("last-snapshot"))
                    assertEquals("已有快照", preserved.readText())
                    assertEquals(receipt, paths.read("base-verification"))
                    assertEquals(beforeTools, m.requiredTools.value)
                    assertEquals(beforeStatus, m.components.verification.status.value)
                    assertEquals("原配置", policy.readText())
                    assertEquals(previous.environment, m.state.value.environment)
                    assertEquals(previous.health, m.state.value.health)
                    assertEquals(previous.networkDiagnostic, m.state.value.networkDiagnostic)
                    assertEquals(previous.failureRevision, m.state.value.failureRevision)
                    assertEquals(previous.failedOperation, m.state.value.failedOperation)
                    assertEquals(selection, EngineLaunchPreferences.snapshot(fixture))
                    assertEquals(stopped, m.backends.stopped)
                    assertFalse(m.hasLiveChild)
                }
                checkDenied(m::installRequiredTools)
                checkDenied(m::healthCheck)
                checkDenied { m.switchDsh("2.0.0") }
            }
            // 恢复明确有效的选择，原切换仍应成功，并保留上一份快照。
            EngineLaunchPreferences.store(fixture, "PROOT", automatic = false)
            check(!m.backends.stopped && m.backends.picker().manualActive)
            m.switchDsh("2.0.0")
            withTimeout(10_000) { while (m.hasActiveOperation) delay(10) }
            assertEquals("", m.state.value.error)
            assertEquals("2.0.0", paths.metadata().getString("dsh"))
            assertNotEquals(previousSnapshot.name, paths.read("last-snapshot"))
            assertEquals("已有快照", preserved.readText())
            assertFalse(m.hasLiveChild)
        } finally { cleanup(m, directory) }
    }

    /** 合成组件、独立路径。拒绝时不换版本、不写日志，停机后仅执行已确认的卸载。 */
    @Test fun componentActionChecksCurrentBackendUnderLock(): Unit = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "component-host-").toFile()
        val fixture = FixtureContext(context, directory)
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized())
            val paths = m.paths
            marker(File(paths.root, ".base-verified"), RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
            marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
            val node = File(paths.node, "bin/node")
            marker(node, "fixture")
            val sentinel = File(paths.workspaces, "keep.txt")
            marker(sentinel, "project")
            EngineLaunchPreferences.select(fixture, EngineLaunchMode.PROOT)
            val prefs = fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE)
            check(prefs.edit().putBoolean("stopped", true).commit())
            m.components.refresh()
            val backend = m.backends.current
            assertEquals("PROOT", backend.id)
            assertTrue(backend.maintenance.canRunNode())
            assertFalse(backend.maintenance.baseReady())
            assertTrue(backend.maintenance.npmMissing)
            assertFalse(m.components.state.value.dshInstalled)
            val choice = EngineLaunchPreferences.snapshot(fixture)
            val remove = requireNotNull(ComponentChange.parse("NODE_UNINSTALL")).bind(backend, m.components.state.value)
            val original = m.state.value
            suspend fun rejected(request: ComponentChange) {
                m.changeComponent(request)
                withTimeout(10_000) { while (m.hasActiveOperation) delay(20) }
                assertTrue(m.state.value.stage.startsWith("组件操作未开始"))
                assertEquals(original.failedOperation, m.state.value.failedOperation)
                assertEquals("fixture", node.readText())
                assertNull(paths.read("component-versions.json"))
                assertNull(paths.read("transaction"))
                assertFalse(m.components.journalPending())
                assertTrue(m.backends.stopped)
                assertFalse(m.backends.rootAccess.allowed)
                assertFalse(m.hasLiveChild)
                m.state.value = original
            }
            rejected(remove.copy(backendId = "OTHER"))
            rejected(ComponentChange(RuntimeComponent.NODE, ComponentOperation.REINSTALL, "26.13.0", "OTHER"))
            rejected(ComponentChange(RuntimeComponent.NODE, ComponentOperation.INSTALL, "invalid", backend.id))
            m.state.value = original.copy(update = UpdateState.RECOVERY_REQUIRED)
            rejected(remove)
            m.registerBusySignal { true }
            rejected(remove)
            m.registerBusySignal { false }
            m.changeComponent(remove)
            awaitIdle(m)
            assertFalse(node.exists())
            assertFalse(backend.maintenance.canRunNode())
            assertFalse(m.components.state.value.nodeInstalled)
            assertTrue(m.components.state.value.ubuntuInstalled)
            assertEquals("project", sentinel.readText())
            assertEquals(choice, EngineLaunchPreferences.snapshot(fixture))
            assertTrue(m.backends.stopped)
            assertFalse(m.hasLiveChild)
            assertFalse(m.components.journalPending())
            assertNull(paths.read("transaction"))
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

    /** 只用临时组件标记和入口文件。缺失时的主动检测不得启动客体、改写安装记录或解除停机。 */
    @Test fun npmLauncherLossIsVisibleToInspectionAndRestorationToRead(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        assumeTrue("本机可用后端需要 ARM64", "arm64-v8a" in android.os.Build.SUPPORTED_64_BIT_ABIS)
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "npm-entry-").toFile()
        val fixture = FixtureContext(context, directory)
        val paths = Paths(fixture)
        marker(File(paths.root, ".base-verified"), RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
        marker(File(paths.node, ".component-version"), RuntimeManager.NODE)
        marker(File(paths.node, "bin/node"), "fixture")
        val cli = File(paths.node, "lib/node_modules/npm/bin/npm-cli.js")
        marker(cli, "fixture")
        check(cli.setExecutable(true, true))
        val npm = File(paths.node, "bin/npm").toPath()
        android.system.Os.symlink("../lib/node_modules/npm/bin/npm-cli.js", npm.toString())
        val saved = npm.resolveSibling("held-npm")
        EngineLaunchPreferences.select(fixture, EngineLaunchMode.PROOT)
        check(fixture.getSharedPreferences("douya-runtime", Context.MODE_PRIVATE).edit().putBoolean("stopped", true).commit())
        val m = RuntimeManager(fixture)
        try {
            check(m.awaitInitialized() && m.backends.stopped)
            val initial = m.components.state.value
            assertTrue(initial.developmentReady)
            val metadata = paths.read("installed.json")
            val selection = EngineLaunchPreferences.snapshot(fixture)
            assertEquals(true, m.control.handle("read", null, null)["ready"])
            m.mutation.withLock {
                java.nio.file.Files.move(npm, saved)
                // 组件更换中不能把瞬间缺失发布为一次损坏，也不能等待当前维护者。
                val blocked = withTimeout(5_000) { m.control.handle("read", null, null) }
                assertEquals(false, blocked["ready"])
                assertEquals(false, blocked["clientOnly"])
                assertEquals(initial, m.components.state.value)
            }
            val inspected = m.control.handle("inspect", null, null)
            assertEquals(true, inspected["stopped"])
            assertEquals(true, inspected["clientOnly"])
            assertEquals(true, inspected["npmMissing"])
            assertEquals(false, inspected["ready"])
            assertEquals(EnvironmentState.REPAIR, m.state.value.environment)
            assertEquals(initial.copy(npmMissing = true), m.components.state.value)
            java.nio.file.Files.move(saved, npm)
            val restored = m.control.handle("read", null, null)
            assertEquals(false, restored["clientOnly"])
            assertEquals(false, restored["npmMissing"])
            assertEquals(true, restored["ready"])
            assertEquals(initial, m.components.state.value)
            assertEquals(EnvironmentState.READY, m.state.value.environment)
            // 直接复核也要在就绪准入前同步入口。停机期间不执行合成客体。
            java.nio.file.Files.move(npm, saved)
            m.checkExistingBase(force = true)
            assertEquals(initial.copy(npmMissing = true), m.components.state.value)
            assertEquals(EnvironmentState.REPAIR, m.state.value.environment)
            java.nio.file.Files.move(saved, npm)
            m.checkExistingBase(force = true)
            assertEquals(initial, m.components.state.value)
            assertEquals(EnvironmentState.READY, m.state.value.environment)
            assertNotEquals(BaseStatus.VERIFIED, m.components.verification.status.value)
            assertEquals(metadata, paths.read("installed.json"))
            assertEquals(selection, EngineLaunchPreferences.snapshot(fixture))
            assertTrue(m.backends.stopped)
            assertFalse(m.hasLiveChild || m.backends.rootAccess.allowed)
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
            m.components.uninstall(RuntimeComponent.NODE)
            awaitIdle(m,"uninstall-node")
            assertFalse(m.components.state.value.nodeInstalled)
            assertTrue(m.components.state.value.ubuntuInstalled);assertData()
            m.components.install(RuntimeComponent.NODE)
            awaitIdle(m,"install-node")
            verifyStoppedAndResume()
            assertTrue(m.components.state.value.nodeInstalled);nodeVersion();assertData()
            assertFalse(m.components.state.value.dshInstalled)
            assertFalse(File(m.paths.pnpm, "${RuntimeManager.PNPM}/.verified").exists())
            val (pluginArchive, pluginHash) = archives.last()
            assertFalse(m.paths.downloads.list().orEmpty().any { it.startsWith(pluginArchive) })
            // 在无 DSH 的真实临时环境里只移走 npm 入口，不修改 Node.js 或工具回执。
            val npm = File(m.paths.node, "bin/npm").toPath()
            val saved = npm.resolveSibling("npm.fixture")
            java.nio.file.Files.move(npm, saved)
            try {
                assertFalse(m.components.state.value.npmMissing)
                suspend fun assertClientOnly(stopped: Boolean, enabled: Boolean? = null) {
                    val result = m.control.handle("read", null, enabled)
                    assertEquals(true, result["clientOnly"])
                    assertEquals(stopped, result["stopped"])
                    assertEquals(false, result["ready"])
                    assertEquals(true, result["npmMissing"])
                    assertEquals(EnvironmentState.REPAIR, m.state.value.environment)
                    assertNotEquals(BaseStatus.VERIFIED, m.components.verification.status.value)
                    assertFalse(m.components.state.value.dshInstalled)
                    assertFalse(m.hasLiveChild)
                    assertEquals(selection, EngineLaunchPreferences.snapshot(m.context))
                }
                assertClientOnly(false, enabled = true)
                owner.current.stop()
                assertClientOnly(true)
                assertTrue(runCatching { owner.current.restart() }.isFailure)
                assertTrue(owner.stopped)
                assertFalse(m.components.journalPending())
                m.paths.atomic("component-transaction", "fixture")
                try {
                    assertEquals(false, m.control.handle("read", null, null)["clientOnly"])
                    assertTrue(runCatching { owner.current.start() }.isFailure)
                    assertTrue(owner.stopped)
                    assertEquals("fixture", m.paths.read("component-transaction"))
                } finally {
                    m.paths.deleteState("component-transaction")
                }
                owner.current.start()
                assertClientOnly(false)
                nodeVersion()
                assertData()
            } finally {
                java.nio.file.Files.move(saved, npm)
            }
            suspend fun assertRestored() {
                val result = m.control.handle("read", null, null)
                assertEquals(true, result["ready"])
                assertEquals(false, result["npmMissing"])
                assertEquals(false, result["clientOnly"])
                assertEquals(EnvironmentState.READY, m.state.value.environment)
                assertFalse(m.components.state.value.npmMissing)
                assertEquals(selection, EngineLaunchPreferences.snapshot(m.context))
            }
            assertRestored()
            // 停机之后才丢失 npm。直接启动原后端，不得依赖先打开设置或手工刷新。
            owner.current.stop()
            java.nio.file.Files.move(npm, saved)
            try {
                assertTrue(owner.stopped)
                assertFalse(m.components.state.value.npmMissing)
                owner.current.start()
                assertFalse(owner.stopped)
                assertTrue(m.components.state.value.npmMissing)
                assertEquals(EnvironmentState.REPAIR, m.state.value.environment)
                assertFalse(owner.current.maintenance.baseReady())
                assertFalse(m.hasLiveChild)
                nodeVersion()
                assertData()
            } finally {
                java.nio.file.Files.move(saved, npm)
            }
            assertRestored()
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
            m.components.uninstall(RuntimeComponent.UBUNTU)
            awaitIdle(m,"uninstall-ubuntu")
            assertFalse(m.components.state.value.ubuntuInstalled)
            assertTrue(m.components.state.value.nodeInstalled)
            assertTrue(File(m.paths.pnpm,"${RuntimeManager.PNPM}/.verified").isFile)
            assertEquals(nodeHash,Downloader.hash(File(m.paths.node,"bin/node")));assertData()
            // 重装 Ubuntu 后复核独立的 Node、必要工具与用户数据。
            m.components.install(RuntimeComponent.UBUNTU)
            awaitIdle(m,"install-ubuntu")
            verifyStoppedAndResume()
            assertTrue(m.components.state.value.ubuntuInstalled);nodeVersion();assertData()
            val pnpm=m.launcher.run(m.paths.root,listOf("/opt/node/bin/node","/opt/pnpm/${RuntimeManager.PNPM}/package/bin/pnpm.cjs","--version"))
            assertEquals(pnpm.stderr,0,pnpm.exitCode)
            assertEquals(RuntimeManager.PNPM,pnpm.stdout.trim())
            assertEquals(nodeHash,Downloader.hash(File(m.paths.node,"bin/node")))
            assertFalse(File(m.paths.state,"component-transaction").exists())
            recoverBrokenUbuntuAndDsh(m)
            assertData()
            assertEquals(nodeHash, Downloader.hash(File(m.paths.node, "bin/node")))
            nodeVersion()
            android.util.Log.i("TANUKI_PROBE","REAL_COMPONENT_REINSTALL ubuntu=${RuntimeManager.UBUNTU} node=${RuntimeManager.NODE} pnpm=${RuntimeManager.PNPM} data_preserved=true")
        } finally {
            try { cleanup(m,directory) } finally { InstrumentationRegistry.getInstrumentation().runOnMainSync { foreground.finish() } }
        }
    }

    /** 两个组件同时损坏时，重装系统不执行有问题的助手，保留它的文件供后续独立修复。 */
    private suspend fun recoverBrokenUbuntuAndDsh(m: RuntimeManager) {
        val version = "0.3.0-rc.2"
        val engine = File(m.paths.engines, version)
        val bin = File(engine, "node_modules/@deepseek-ai/dsh/lib/bin.js")
        val js = "require('fs').writeFileSync(__dirname + '/started', 'unexpected')"
        assertFalse(engine.exists())
        assertNull(m.paths.read("installed.json"))
        marker(bin, js)
        marker(File(engine, ".installed"), "0".repeat(64))
        val image = File(m.paths.root, ".base-verified")
        assertTrue(image.isFile)
        image.writeText(RuntimeManager.UBUNTU + " " + "0".repeat(64))
        val meta = JSONObject().put("ready", true).put("dsh", version)
            .put("ubuntu", RuntimeManager.UBUNTU).put("node", RuntimeManager.NODE)
        m.paths.atomic("installed.json", meta.toString())
        m.components.refresh()
        check(m.components.state.value.incompleteUbuntu)
        check(!m.components.state.value.dshInstalled)
        m.backends.current.stop()
        m.components.install(RuntimeComponent.UBUNTU, force = true)
        awaitIdle(m,"repair-ubuntu")
        val state = m.components.state.value
        assertTrue(state.ubuntuInstalled && !state.incompleteUbuntu && state.nodeInstalled)
        assertFalse(state.dshInstalled)
        assertEquals(version, state.repairableDsh)
        assertEquals(version, m.paths.metadata().getString("dsh"))
        assertEquals(js, bin.readText())
        assertFalse(File(bin.parentFile, "started").exists())
        assertFalse(File(engine, "package-lock.json").exists())
        assertEquals("0".repeat(64), File(engine, ".installed").readText())
        assertNull(m.paths.read("component-transaction"))
        assertTrue(m.backends.stopped)
        m.backends.current.start()
        assertFalse(m.backends.stopped)
        assertFalse(m.hasLiveChild)
        assertTrue(m.components.state.value.needsDshRepair)

        // 恢复一个有效的合成锁，读取清单后再移走锁，复现点击和真正启动之间的状态变化。
        m.backends.selectAutomatic(includeRoot = false)
        val lock = File(engine, "package-lock.json").apply { writeText("{}") }
        File(engine, ".installed").writeText(Downloader.hash(lock))
        m.components.refresh()
        assertTrue(m.components.state.value.dshInstalled)
        assertFalse(m.components.state.value.needsDshRepair)
        val recovery = m.state.value.recovery
        val stored = m.paths.read("failure-state")
        val previous = m.state.value.failureRevision
        check(lock.delete())
        m.start()
        withTimeout(30_000) {
            while (m.state.value.failureRevision == previous) delay(25)
        }
        assertFalse(m.hasLiveChild || m.hasPendingAutoRestart)
        assertEquals(FailureCause.CHECKSUM, m.state.value.failure?.cause)
        assertEquals(FailureActionKind.VIEW_VERSIONS, m.state.value.failure?.primaryAction?.kind)
        assertEquals(recovery, m.state.value.recovery)
        assertEquals(stored, m.paths.read("failure-state"))
        assertTrue(m.components.state.value.needsDshRepair)
        assertEquals("未安装", m.state.value.dsh)
        assertFalse(File(bin.parentFile, "started").exists())
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("componentRepair", "ubuntu-restored dsh-retained inactive")
            putString("componentStart", "invalid-lock no-retry")
        })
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
