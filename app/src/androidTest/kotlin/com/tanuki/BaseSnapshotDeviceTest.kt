package com.tanuki

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.storage.DataSnapshots
import com.tanuki.update.restorePrivateSnapshot
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 仅在独立临时目录中创建合成基础组件与配置，不接触已装程序、账号、项目或备份。 */
class BaseSnapshotDeviceTest {
    private class Fixture(val paths: Paths) {
        val changes = RuntimeChanges(FilesystemLeases(RuntimeLock::acquire), paths.root.absolutePath) {}
        val state = MutableStateFlow(Snapshot(environment = EnvironmentState.READY))
        val home = File(paths.home, "fixture").apply { writeText("一") }
        val project = File(paths.workspaces, "project").apply { writeText("原始项目") }
        val marker = File(paths.node, ".component-version")
        val login get() = DataSnapshots.cliSessionLogin(paths, "synthetic")

        init {
            check(paths.root.mkdir())
            File(paths.root, ".base-verified").writeText(RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
            File(paths.node, "bin/node").apply { check(parentFile!!.mkdirs()); writeText("合成程序") }
            marker.writeText(RuntimeManager.NODE)
        }

        suspend fun backup() = changes.withDataFiles { DataSnapshots.create(paths) }
        suspend fun restore() = restorePrivateSnapshot(paths, changes, state)
        fun verifyIndependent(engines: List<String> = emptyList()) {
            assertFalse(File(paths.state, "installed.json").exists())
            assertEquals(engines, paths.engines.list()!!.sorted())
            assertEquals(ServiceState.STOPPED, state.value.service)
            assertEquals("未安装", state.value.dsh)
            assertTrue(state.value.permitsLocalClient(ComponentInventory(), dshClaimed = false))
        }
    }

    private fun isolated(block: suspend Fixture.() -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val host = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(host.cacheDir.toPath(), "base-snapshot-").toFile()
        try {
            Fixture(Paths(object : ContextWrapper(host) {
                override fun getFilesDir() = root
            })).block()
        } finally { RuntimeManager.deleteTree(root) }
    }

    @Test fun independentRestoreReplacesHomeWithoutMergingOrRollingBackProjects() = isolated {
        val initial = login
        val first = backup()
        assertFalse(File(first, "installed.json").exists())
        val orphan = File(paths.base, "userdata.restore/keep").apply {
            check(parentFile!!.mkdir()); writeText("未提交暂存")
        }
        home.writeText("二")
        val newOnly = File(paths.home, "new-only").apply { writeText("只在新目录") }
        project.writeText("更新项目")
        restore()
        verifyIndependent()
        assertEquals("一", home.readText())
        assertFalse(newOnly.exists())
        assertEquals("更新项目", project.readText())
        assertEquals("未提交暂存", orphan.readText())
        val retained = File(paths.base, "userdata.before-restore/home/fixture")
        assertEquals("二", retained.readText())
        val generation = login
        assertNotEquals(initial, generation)
        assertEquals("verified", JSONObject(paths.read("restore-transaction")!!).getString("phase"))
        assertNull(DataSnapshots.recoverPreparedRestore(paths))
        home.writeText("三")
        restore()
        assertEquals("一", home.readText())
        assertEquals("二", retained.readText())
        assertNotEquals(generation, login)
        verifyIndependent()
    }

    @Test fun preflightFailuresPreserveThePreviousSnapshotAndLocalClientAdmission() = isolated {
        val before = state.value
        suspend fun rejected() {
            val engines = paths.engines.list()!!.sorted()
            assertTrue(runCatching { restore() }.isFailure)
            assertEquals(before, state.value)
            assertEquals("一", home.readText())
            assertNull(paths.read("restore-transaction"))
            assertFalse(File(paths.base, "userdata.before-restore").exists())
            verifyIndependent(engines)
        }
        rejected()
        val good = backup()
        marker.writeText("0.0.0")
        assertTrue(runCatching { backup() }.isFailure)
        assertEquals(good.name, paths.read("last-snapshot"))
        rejected()
        marker.writeText(RuntimeManager.NODE)
        val old = File(paths.backups, "snapshot-1").apply { check(mkdir()) }
        File(old, "complete").writeText("旧格式")
        File(old, "installed.json").writeText("{}")
        paths.atomic("last-snapshot", old.name)
        rejected()
        paths.atomic("last-snapshot", good.name)
        val fake = File(paths.engines, "1.0.0/.installed")
        check(fake.parentFile!!.mkdirs())
        fake.writeText("测试")
        rejected()
        assertEquals("测试", fake.readText())
    }

    @Test fun unmatchedUpdateTransactionRemainsBlockedAndCannotReplaceItsBackup() = isolated {
        val backup = backup()
        val journal = JSONObject().put("phase", "switching").put("snapshot", "snapshot-1").toString()
        paths.atomic("update-transaction", journal)
        home.writeText("必须保留")
        assertTrue(runCatching { restore() }.isFailure)
        assertEquals(UpdateState.RECOVERY_REQUIRED, state.value.update)
        assertTrue(runCatching { backup() }.isFailure)
        assertEquals(backup.name, paths.read("last-snapshot"))
        assertEquals(journal, paths.read("update-transaction"))
        assertEquals("必须保留", home.readText())
    }

    @Test fun malformedOrPendingJournalBlocksNewRestoreAndPreservesAllCopies() = isolated {
        val snapshot = backup()
        home.writeText("二")
        val stage = File(paths.base, "userdata.restore").apply { check(mkdir()) }
        val pending = File(stage, "keep").apply { writeText("未确认数据") }
        for (value in listOf("{", JSONObject().put("snapshot", snapshot.name).put("phase", "prepared")
                .put("token", "test-token").toString())) {
            paths.atomic("restore-transaction", value)
            assertTrue(runCatching { restore() }.isFailure)
            assertTrue(runCatching { backup() }.isFailure)
            assertEquals(UpdateState.RECOVERY_REQUIRED, state.value.update)
            assertEquals("二", home.readText())
            assertEquals("未确认数据", pending.readText())
            assertEquals(value, paths.read("restore-transaction"))
            assertEquals(snapshot.name, paths.read("last-snapshot"))
            assertTrue(runCatching { login }.isFailure)
        }
    }

    @Test fun interruptionWritingTheFinalPhaseReplaysOnlyTheCommittedRestore() = isolated {
        val snapshot = backup()
        val token = "synthetic-overwrite"
        home.writeText("原目录")
        val previous = File(paths.base,"userdata.before-restore")
        val journal = File(paths.state, "restore-transaction")
        paths.atomic(journal.name, JSONObject().put("phase","prepared").put("token",token)
            .put("snapshot",snapshot.name).put("baseOnly",true).toString())
        check(paths.data.renameTo(previous))
        DataSnapshots.copy(File(snapshot, "userdata"), paths.data, paths.base)
        File(paths.data, ".tanuki-restore-token").writeText(token)
        val pending = File(paths.state, "restore-transaction.new").apply { writeText("{") }
        val old = journal.readText()
        assertThrows(IllegalStateException::class.java) { login }
        changes.withDataFiles {
            assertThrows(IllegalStateException::class.java) { DataSnapshots.recoverAtStartup(paths, changes) }
        }
        assertEquals("{", pending.readText())
        assertEquals(old, journal.readText())
        assertNotNull(DataSnapshots.recoverAtStartup(paths, changes))
        assertFalse(pending.exists())
        assertEquals("verified", DataSnapshots.restorePhase(paths))
        assertEquals("一", home.readText())
        assertEquals("原目录", File(previous, "home/fixture").readText())
        val restored = login
        assertNotEquals("synthetic", restored)
        assertNull(DataSnapshots.recoverAtStartup(paths, changes))
        assertEquals(restored, login)
        verifyIndependent()
    }

    @Test fun oldAtomicBackupWinsAndUncommittedWritesCannotSelectAnotherHome() = isolated {
        backup()
        restore()
        val previous = login
        val record = File(paths.state, "restore-transaction")
        val bak = File(paths.state, "restore-transaction.bak")
        check(record.renameTo(bak))
        record.writeText("{")
        assertThrows(IllegalStateException::class.java) { login }
        assertNull(DataSnapshots.recoverAtStartup(paths, changes))
        assertFalse(bak.exists())
        assertEquals(previous, login)
        val committed = record.readText()
        val next = File(paths.state, "restore-transaction.new")
        next.writeText(JSONObject(committed).put("token","never-committed").toString())
        assertNull(DataSnapshots.recoverAtStartup(paths, changes))
        assertEquals(committed, record.readText())
        assertFalse(next.exists())
        assertEquals(previous, login)
        val victim = File(paths.base,"unrelated").apply { writeText("保留") }
        Files.createSymbolicLink(next.toPath(), victim.toPath())
        assertThrows(IllegalStateException::class.java) { DataSnapshots.recoverAtStartup(paths, changes) }
        assertTrue(Files.isSymbolicLink(next.toPath()))
        assertEquals("保留", victim.readText())
        assertEquals(committed, record.readText())
        verifyIndependent()
    }

    @Test fun firstJournalWriteWithoutACommitNeverReplaysTheStagingDirectory() = isolated {
        val snapshot = backup()
        home.writeText("当前目录")
        val next = File(paths.state, "restore-transaction.new")
        next.writeText(JSONObject().put("phase","prepared").put("token","first")
            .put("snapshot",snapshot.name).put("baseOnly",true).toString())
        val abandoned = File(paths.base,"userdata.restore")
        DataSnapshots.copy(File(snapshot,"userdata"),abandoned,paths.base)
        File(abandoned,".tanuki-restore-token").writeText("first")
        assertNull(DataSnapshots.recoverAtStartup(paths, changes))
        assertNull(DataSnapshots.restorePhase(paths))
        assertEquals("synthetic", login)
        assertEquals("当前目录", home.readText())
        assertEquals("一", File(abandoned,"home/fixture").readText())
        assertFalse(next.exists())
        verifyIndependent()
    }

    @Test fun restoreOnlyUsesTheCommittedSnapshotPointer() = isolated {
        val selected = backup()
        home.writeText("二")
        val next = File(paths.state, "last-snapshot.new").apply { writeText("snapshot-0") }
        restore()
        assertEquals(selected.name, paths.read("last-snapshot"))
        assertEquals("一", home.readText())
        assertFalse(next.exists())
        verifyIndependent()
    }

    @Test fun damageWithoutAValidCommittedRecordPreservesBothFiles() = isolated {
        val file = File(paths.state, "restore-transaction").apply { writeText("损坏") }
        val next = File(paths.state, "restore-transaction.new").apply { writeText("暂存") }
        assertThrows(IllegalStateException::class.java) { DataSnapshots.recoverAtStartup(paths, changes) }
        assertEquals("损坏", file.readText())
        assertEquals("暂存", next.readText())
        assertTrue(file.delete())
        check(File(paths.base,"userdata.before-restore").mkdir())
        assertThrows(IllegalStateException::class.java) { DataSnapshots.recoverAtStartup(paths, changes) }
        assertEquals("暂存", next.readText())
        assertEquals("一", home.readText())
    }

    @Test fun finishInterruptedIndependentRestoreWithAnEmptyStartupScaffold() = isolated {
        val backup = backup()
        val stage = File(paths.base, "userdata.restore")
        DataSnapshots.copy(File(backup, "userdata"), stage, paths.base)
        home.writeText("切换前")
        val token = "synthetic-transaction"
        File(stage, ".tanuki-restore-token").writeText(token)
        paths.atomic("restore-transaction", JSONObject().put("phase", "prepared").put("snapshot", backup.name)
            .put("token", token).put("baseOnly", true).toString())
        check(paths.data.renameTo(File(paths.base, "userdata.before-restore")))
        check(paths.home.mkdirs())
        check(paths.dshData.mkdir())
        assertNotNull(DataSnapshots.recoverPreparedRestore(paths))
        assertEquals("一", home.readText())
        assertEquals("切换前", File(paths.base, "userdata.before-restore/home/fixture").readText())
        assertEquals("verified", JSONObject(paths.read("restore-transaction")!!).getString("phase"))
        assertNotEquals("synthetic", login)
        verifyIndependent()
    }
}
