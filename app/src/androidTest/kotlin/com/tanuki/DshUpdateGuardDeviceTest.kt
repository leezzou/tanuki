package com.tanuki

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import com.tanuki.update.Release
import com.tanuki.update.UpdateManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 使用临时安装清单、真实快照事务和内存里的发行列表，不联网，不启动手机上的服务。 */
class DshUpdateGuardDeviceTest {
    private val version = "1.0.0"
    private val release = Release(version, "sha512-synthetic", "https://registry.npmjs.org/dsh", "*", "", false)
    private fun registry() = JSONObject().put("dist-tags", JSONObject().put("latest", version))
        .put("versions", JSONObject().put(version, JSONObject().put("dist",
            JSONObject().put("tarball", release.source).put("integrity", release.integrity))))

    private fun isolated(block: suspend (RuntimeManager, UpdateManager) -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val host = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = Files.createTempDirectory(host.cacheDir.toPath(), "dsh-guard-").toFile()
        val preferences = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val fixture = object : ContextWrapper(host) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = dir
            override fun getCacheDir() = File(dir, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(dir, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(("${dir.name}-$name").also { preferences.add(it) }, mode)
            override fun startForegroundService(service: Intent): ComponentName =
                ComponentName(packageName, "SyntheticService")
        }
        val manager = RuntimeManager(fixture)
        try {
            withTimeout(20_000) { block(manager, UpdateManager(manager)) }
        } finally {
            manager.scope.coroutineContext.job.cancelAndJoin()
            preferences.forEach { host.deleteSharedPreferences(it) }
            RuntimeManager.deleteTree(dir)
        }
    }

    private suspend fun query(manager: RuntimeManager, updates: UpdateManager, guard: UpdateState) {
        suspend fun checked() {
            updates.awaitIdle()
            assertEquals(guard, manager.state.value.update)
            assertFalse(manager.state.value.operationActive)
            assertFalse(manager.state.value.permitsLocalClient(ComponentInventory(), false))
        }
        updates.checkVersions { registry() }
        checked()
        assertEquals(version, updates.releases.value.single().version)
        updates.checkVersions { throw IOException("合成断网") }
        checked()
        val started = CompletableDeferred<Unit>()
        updates.checkVersions { started.complete(Unit); awaitCancellation() }
        started.await()
        assertEquals(guard, manager.state.value.update)
        assertTrue(manager.state.value.operationActive)
        updates.cancel()
        checked()
        // 未装基础组件时备用程序会在写盘前失败。失败、重装和继续中断更新都不得放行。
        updates.stage(release)
        checked()
        updates.install(release, reinstall = true)
        checked()
        updates.repairProgram(release.copy(version = "2.0.0"))
        checked()
        updates.install(release)
        checked()
        updates.resumeInterrupted()
        checked()
    }

    @Test fun listingWhileRestoredKeepsThePendingCheckUntilVerified() = isolated { manager, updates ->
        val paths = manager.paths
        File(paths.engines, "$version/.installed").apply { check(parentFile!!.mkdirs()); writeText("test") }
        val bin = File(paths.engines, "$version/node_modules/@deepseek-ai/dsh/lib/bin.js")
        check(bin.parentFile!!.mkdirs())
        bin.writeText("合成入口")
        val meta = JSONObject().put("ready", true).put("dsh", version).put("ubuntu", "test").put("node", "test")
        paths.atomic("installed.json", meta.toString())
        val file = File(paths.home, "fixture").apply { writeText("一") }
        manager.backends.changes.withDataFiles { DataSnapshots.create(paths) }
        file.writeText("二")
        check(bin.delete())
        updates.restore()
        updates.awaitIdle()
        assertEquals("二", file.readText())
        assertNull(paths.read("restore-transaction"))
        assertFalse(manager.state.value.update.protectsData)
        assertFalse(File(paths.base, "userdata.before-restore").exists())
        bin.writeText("合成入口")
        updates.restore()
        updates.awaitIdle()
        assertEquals("一", file.readText())
        assertEquals("switched", DataSnapshots.restorePhase(paths))
        val journal = paths.read("restore-transaction")
        query(manager, updates, UpdateState.RESTORED_PENDING_CHECK)
        assertEquals(journal, paths.read("restore-transaction"))
        assertNull(paths.read("update-transaction"))
        assertEquals("一", file.readText())
        assertThrows(IllegalStateException::class.java) { DataSnapshots.verifyRestoredDsh(paths, "2.0.0") }
        assertEquals("switched", DataSnapshots.restorePhase(paths))
        val marker = File(paths.data, ".tanuki-restore-token")
        val original = marker.readText()
        marker.writeText("different")
        assertThrows(IllegalStateException::class.java) { DataSnapshots.verifyRestoredDsh(paths, version) }
        assertEquals("switched", DataSnapshots.restorePhase(paths))
        marker.writeText(original)
        DataSnapshots.verifyRestoredDsh(paths, version)
        assertEquals("verified", DataSnapshots.restorePhase(paths))
    }

    @Test fun coldStartAfterFirstInstallInterruptedBeforeMetadataLeavesTheProgramAsAStandby() = isolated { manager, _ ->
        val paths = manager.paths
        val engine = File(paths.engines, version)
        File(engine, "node_modules/@deepseek-ai/dsh/lib/bin.js").apply { check(parentFile!!.mkdirs()); writeText("test") }
        File(engine, ".installed").writeText("test")
        val home = File(paths.home, "fixture").apply { writeText("已有助手配置") }
        paths.atomic("update-transaction", JSONObject().put("candidate", version).put("phase","switching")
            .put("firstInstall", true).toString())
        val next = File(paths.state, "installed.json.new").apply { writeText("{") }
        manager.scope.coroutineContext.job.cancelAndJoin()
        val restarted = RuntimeManager(manager.context)
        try {
            assertEquals(UpdateState.FAILED, restarted.state.value.update)
            assertNull(paths.read("update-transaction"))
            assertFalse(next.exists())
            assertFalse(File(paths.state, "installed.json").exists())
            assertTrue(File(engine, ".installed").isFile)
            assertEquals("已有助手配置", home.readText())
            assertTrue(restarted.canActivateDsh())
        } finally { restarted.scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun anExistingTransactionIsProtectedEvenIfTheUiDoesNotYetKnowAboutIt() = isolated { manager, updates ->
        val paths = manager.paths
        val record = JSONObject().put("candidate", version).put("phase", "switching").put("snapshot", "snapshot-1").toString()
        paths.atomic("update-transaction", record)
        updates.install(release)
        updates.awaitIdle()
        assertEquals(record, paths.read("update-transaction"))
        assertEquals(UpdateState.RECOVERY_REQUIRED, manager.state.value.update)
        assertFalse(manager.canActivateDsh())
        assertFalse(File(paths.state, "installed.json").exists())
    }

    @Test fun failedInitialRecoveryCannotBeClearedByVersionOperations() = isolated { manager, updates ->
        manager.paths.atomic("restore-transaction", "{")
        manager.paths.atomic("update-transaction", "broken")
        updates.restore()
        updates.awaitIdle()
        query(manager, updates, UpdateState.RECOVERY_REQUIRED)
        assertEquals("{", manager.paths.read("restore-transaction"))
        assertEquals("broken", manager.paths.read("update-transaction"))
        assertThrows(IllegalStateException::class.java) { DataSnapshots.verifyRestoredDsh(manager.paths, version) }
    }
}
