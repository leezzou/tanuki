package com.tanuki

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.FilesystemLeases
import com.tanuki.runtime.Paths
import com.tanuki.runtime.RuntimeChanges
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.UpdateState
import com.tanuki.runtime.RuntimeLock
import com.tanuki.runtime.RuntimeWriter
import com.tanuki.runtime.UntrackedRuntimeChildren
import com.tanuki.runtime.WorkspaceActivity
import com.tanuki.runtime.appWorkspace
import com.tanuki.storage.DataSnapshots
import com.tanuki.storage.FileLocation
import com.tanuki.storage.WorkspaceFileManager
import com.tanuki.storage.WorkspaceTransferMode
import com.tanuki.storage.WorkspaceStorage
import com.tanuki.update.restorePrivateSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 每个用例自带临时目录、合成项目和环境锁。绝不读取应用实际工作区，也不需要运行 DSH。 */
class WorkspaceRuntimeGuardDeviceTest {
    private suspend fun isolated(block: suspend (Paths) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = Files.createTempDirectory(context.cacheDir.toPath(), "workspace-lease-").toFile()
        try {
            val paths = Paths(object : ContextWrapper(context) { override fun getFilesDir() = cache })
            check(paths.root.mkdir())
            block(paths)
        } finally {
            check(cache.deleteRecursively())
        }
    }

    private suspend fun blocked(block: suspend () -> Unit) {
        val result = runCatching { block() }.exceptionOrNull()
        assertTrue("仍有后台任务时普通文件修改必须停止", result is UntrackedRuntimeChildren)
    }

    @Test fun snapshotRestorePreservesDataAndStateUntilBothGuardsAllowIt(): Unit = runBlocking {
        isolated { paths ->
            val root = paths.root.absolutePath
            val leases = FilesystemLeases(RuntimeLock::acquire)
            val changes = RuntimeChanges(leases, root) {}
            val before = Snapshot(update = UpdateState.AVAILABLE, dsh = "1.0.1")
            val state = MutableStateFlow(before)
            fun metadata(version: String) = JSONObject().put("ready", true).put("dsh", version)
                .put("node", "synthetic-node").put("ubuntu", "synthetic-ubuntu").toString()
            File(paths.engines, "1.0.0/.installed").apply { check(parentFile!!.mkdirs()); writeText("合成程序") }
            File(paths.engines, "1.0.0/node_modules/@deepseek-ai/dsh/lib/bin.js").apply {
                check(parentFile!!.mkdirs()); writeText("合成入口")
            }
            paths.atomic("installed.json", metadata("1.0.0"))
            val data = File(paths.home, "fixture.txt").apply { writeText("快照内容") }
            changes.withDataFiles { DataSnapshots.create(paths) }
            data.writeText("当前内容")
            paths.atomic("installed.json", metadata(before.dsh))
            fun unchanged() {
                assertEquals(before, state.value)
                assertEquals("当前内容", data.readText())
                assertEquals(before.dsh, paths.metadata().getString("dsh"))
                assertNull(paths.read("restore-transaction"))
                assertFalse(File(paths.base, "userdata.restore").exists())
                assertFalse(File(paths.base, "userdata.before-restore").exists())
            }
            leases.acquire(root, RuntimeWriter("PROOT")).use { lease ->
                val error = runCatching { restorePrivateSnapshot(paths, changes, state) }.exceptionOrNull()
                assertTrue(error is IllegalStateException)
                unchanged()
                lease.withGuard { RuntimeLock.markUntracked(it, 70) }
            }
            blocked { restorePrivateSnapshot(paths, changes, state) }
            unchanged()
            RuntimeLock.reconcile(root, 71)
            restorePrivateSnapshot(paths, changes, state)
            assertEquals(UpdateState.RESTORED_PENDING_CHECK, state.value.update)
            assertEquals("1.0.0", state.value.dsh)
            assertEquals("快照内容", data.readText())
            assertEquals("当前内容", File(paths.base, "userdata.before-restore/home/fixture.txt").readText())
            assertEquals("switched", JSONObject(paths.read("restore-transaction")!!).getString("phase"))
        }
    }

    @Test fun restartedHostCannotOverwriteOrDeleteWhilePreviousGuestMayStillBeWriting(): Unit = runBlocking {
        isolated { paths ->
            val root = paths.root.absolutePath
            val original = File(paths.workspaces, "code.txt").apply { writeText("初始版本") }
            RuntimeLock.acquire(root, RuntimeWriter("PROOT")).use { RuntimeLock.markUntracked(it, 70) }
            RuntimeLock.reconcile(root, 70)
            val manager = WorkspaceFileManager(paths)
            val page = manager.readTextPage("code.txt")
            assertEquals("初始版本", page.text)
            assertEquals("初始版本", manager.inLocation(FileLocation.UBUNTU).readTextPage("workspaces/code.txt").text)
            val revision = checkNotNull(page.revision)
            blocked { manager.saveText("code.txt", "其他版本", revision) }
            blocked { manager.rename("code.txt", "moved.txt") }
            blocked { manager.copy("code.txt", "", "other.txt") }
            blocked { manager.createProject("new-project") }
            blocked { manager.createText("", "new.txt", "其他版本") }
            blocked { manager.delete("code.txt") }
            assertEquals(listOf("code.txt"), manager.list().map { it.name })
            assertEquals("初始版本", original.readText())
            RuntimeLock.reconcile(root, 71)
            manager.saveText("code.txt", "已保存", revision)
            assertEquals("已保存", original.readText())
            manager.delete("code.txt")
            assertFalse(original.exists())
        }
    }

    @Test fun blockedPhoneMoveKeepsSourceAndDoesNotPublishWhileConflictsRemainReadable(): Unit = runBlocking {
        isolated { paths ->
            val source = File(paths.base, "sample-volume").apply { check(mkdir()) }
            val data = File(source, "input.txt").apply { writeText("合成内容") }
            var permissions = 0
            val manager = WorkspaceFileManager(paths, phoneRoots = { mapOf("mock" to source) },
                requirePhoneWrite = { permissions++ }).inLocation(FileLocation.PHONE)
            RuntimeLock.acquire(paths.root.absolutePath, RuntimeWriter("DIRECT")).use { RuntimeLock.markUntracked(it, 80) }
            val input = listOf("mock/input.txt")
            assertTrue(manager.workspaceConflicts(input, "").isEmpty())
            blocked { manager.transferToWorkspace(input, "", WorkspaceTransferMode.MOVE) }
            assertEquals(0, permissions)
            assertEquals("合成内容", data.readText())
            assertTrue(paths.workspaces.list().orEmpty().isEmpty())
        }
    }

    @Test fun unverifiedGuestSurvivesReopenAndAllowsOnlyReadingUntilReboot(): Unit = runBlocking {
        isolated { paths ->
            val root = paths.root.absolutePath
            val manager = WorkspaceFileManager(paths)
            manager.createText("", "before.txt", "保留的项目")
            val file = RuntimeLock.path(root)
            file.writeBytes(java.nio.ByteBuffer.allocate(8).putInt(80).putInt(80.inv()).array())
            RuntimeLock.reconcile(root, 80)
            val next = WorkspaceFileManager(paths)
            assertEquals("保留的项目", next.readTextPage("before.txt").text)
            assertThrows(UntrackedRuntimeChildren::class.java) {
                RuntimeLock.acquire(root, null).close()
            }
            assertTrue(runCatching { next.createText("", "blocked.txt", "拒绝写入") }.isFailure)
            RuntimeLock.reconcile(root,81)
            next.createText("", "after.txt", "已重启")
            assertEquals("已重启",next.readTextPage("after.txt").text)
        }
    }

    @Test fun verifiedSharedIpcAllowsManualWritingButBlocksAssistedEdits(): Unit = runBlocking {
        isolated { paths ->
            val root = paths.root.absolutePath
            // 已确认仅剩共享 IPC 时，仍维持原有手工管理能力。助手审批落盘使用更严格的检查。
            val file = RuntimeLock.path(root)
            file.writeBytes(ByteArray(16) + java.nio.ByteBuffer.allocate(8).putInt(80).putInt(80.inv()).array())
            val manager = WorkspaceFileManager(paths)
            manager.createText("", "manual.txt", "手工操作")
            assertEquals("手工操作", manager.readTextPage("manual.txt").text)
            assertEquals(24L, file.length())
            assertThrows(UntrackedRuntimeChildren::class.java) {
                RuntimeLock.acquire(root, null).use { RuntimeLock.requireTracked(root) }
            }
        }
    }

    @Test fun activeGuestPreservesMappedReadsAndIndependentNewProjectImport(): Unit = runBlocking {
        isolated { paths ->
            val view = paths.appWorkspace { WorkspaceActivity(clients = true) }
            val storage = WorkspaceStorage(paths) { view }
            val manager = WorkspaceFileManager(paths, storage = storage)
            val source = File(paths.workspaces, "original").apply { check(mkdir()) }
            val original = File(source, "code.txt").apply { writeText("原始内容") }
            RuntimeLock.acquire(paths.root.absolutePath, RuntimeWriter("TAWCROOT")).use {
                val edits = runCatching { manager.delete("original/code.txt") }
                assertTrue(edits.exceptionOrNull() is IllegalStateException)
                val imported = storage.importFiles(listOf("code.txt"), "original") {
                    "独立导入".byteInputStream()
                }
                assertNotEquals(source, imported)
                assertEquals("独立导入", File(imported, "code.txt").readText())
                assertEquals("原始内容", original.readText())
                assertEquals("原始内容", manager.inLocation(FileLocation.UBUNTU)
                    .readTextPage("workspaces/original/code.txt").text)
            }
        }
    }
}
