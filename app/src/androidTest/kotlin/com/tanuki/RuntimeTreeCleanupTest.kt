package com.tanuki

import android.content.ContextWrapper
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.CommandKind
import com.tanuki.runtime.EnvironmentState
import com.tanuki.runtime.GuestCommand
import com.tanuki.runtime.RuntimeMount
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.runtime.Paths
import com.tanuki.runtime.RuntimeManager
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Regression for an interrupted PRoot bind leaving mode-000 directories in the discarded rootfs. */
class RuntimeTreeCleanupTest {
    private fun fixture(block: (File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = Files.createTempDirectory(context.cacheDir.toPath(), "tree-cleanup-").toFile()
        try { block(base) } finally { RuntimeManager.deleteTree(base) }
    }
    @Test fun removesUnreadableAndUnwritableDirectoriesIncludingTheRoot() = fixture { base ->
        val root = File(base, "discard").apply { mkdirs() }
        val parent = File(root, "data/user/0/app/files").apply { mkdirs() }
        val placeholder = File(parent, "link-store").apply { mkdirs() }
        File(placeholder, "partial").writeText("incomplete installation")
        Os.chmod(placeholder.path, 0)
        Os.chmod(parent.path, 256) // 0400: readable but not searchable/writable
        Os.chmod(root.path, 0)
        RuntimeManager.deleteTree(root)
        assertFalse(Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
    @Test fun neverChangesOrDeletesSymlinkTargetsAndDeletesDanglingRootLinks() = fixture { base ->
        val keep = File(base, "keep").apply { mkdirs() }
        File(keep, "data").writeText("preserve")
        Os.chmod(keep.path, 320) // 0500; target mode must not be changed by cleanup
        val root = File(base, "discard").apply { mkdirs() }
        Files.createSymbolicLink(File(root, "mounted-data").toPath(), keep.toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), File(base, "absent").toPath())
        Os.chmod(root.path, 0)
        RuntimeManager.deleteTree(root)
        assertEquals("preserve", File(keep, "data").readText())
        assertEquals(320, Os.lstat(keep.path).st_mode and 511)
        val rootLink = File(base, "root-link")
        Files.createSymbolicLink(rootLink.toPath(), File(base, "absent").toPath())
        RuntimeManager.deleteTree(rootLink)
        assertFalse(Files.exists(rootLink.toPath(), LinkOption.NOFOLLOW_LINKS))
    }
    @Test fun startupRecoversInterruptedFirstInstallWithoutDeletingPersistentData() = fixture { base ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wrapped = object : ContextWrapper(context) { override fun getFilesDir() = base }
        val paths = Paths(wrapped)
        val sentinels = listOf(File(paths.workspaces, "project"), File(paths.home, "config"),
            File(paths.dshData, "session"), File(paths.linkStore, "persistent-payload"), File(paths.downloads, "archive"))
        sentinels.forEach { it.parentFile!!.mkdirs(); it.writeText("keep-${it.name}") }
        val placeholder = File(paths.root, paths.linkStore.absolutePath.removePrefix("/")).apply { mkdirs() }
        Os.chmod(placeholder.path, 0)
        paths.atomic("component-transaction", JSONObject().put("component", "ubuntu")
            .put("phase", "switching").put("hadPrevious", false).toString())
        val manager = RuntimeManager(wrapped)
        try {
            assertEquals("", manager.state.value.error)
            assertFalse(paths.root.exists())
            assertNull(paths.read("component-transaction"))
            sentinels.forEach { assertEquals("keep-${it.name}", it.readText()) }
        } finally { manager.scope.cancel() }
    }
    /** 旧实例未退出时新宿主只声明待修复，锁释放后可按原日志恢复，不覆盖用户目录。 */
    @Test fun busyStartupDefersRealComponentRecoveryUntilOldOwnerExits() = fixture { base ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wrapped = object : ContextWrapper(context) { override fun getFilesDir() = base }
        val owner = RuntimeManager(wrapped)
        var recovering: RuntimeManager? = null
        try {
            val paths = owner.paths
            val candidate = File(paths.root, "new-image")
            val previous = File(paths.runtime, "ubuntu.previous/old-image")
            val keep = File(paths.workspaces, "sentinel")
            for (file in listOf(candidate, previous, keep)) {
                requireNotNull(file.parentFile).mkdirs()
                file.writeText(file.name)
            }
            val raw = JSONObject().put("component", "ubuntu").put("phase", "switching")
                .put("hadPrevious", true).toString()
            paths.atomic("component-transaction", raw)
            val next = owner.backends.changes.commit {
                RuntimeManager(wrapped).also {
                    recovering = it
                    assertEquals(EnvironmentState.REPAIR, it.state.value.environment)
                    assertTrue(it.backends.changes.recoveryPending)
                    assertThrows(IllegalStateException::class.java) { it.backends.changes.requireReady() }
                    assertEquals(raw, paths.read("component-transaction"))
                    assertEquals("new-image", candidate.readText())
                    assertEquals("old-image", previous.readText())
                    assertEquals("sentinel", keep.readText())
                }
            }
            next.components.recover()
            next.backends.changes.requireReady()
            assertFalse(candidate.exists() || previous.exists())
            assertEquals("old-image", File(paths.root, "old-image").readText())
            assertEquals("sentinel", keep.readText())
            assertNull(paths.read("component-transaction"))
        } finally {
            recovering?.scope?.cancel()
            owner.scope.cancel()
        }
    }

    /** 确认修改期间，审批者可重查 EDIT，但其他客体不能在同一个目录取得执行或连接租约。 */
    @Test fun projectCommitRejectsOtherOwnersAndBlocksAttachAndLaunchWithoutBlockingEdit() = fixture { base ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wrapped = object : ContextWrapper(context) { override fun getFilesDir() = base }
        val manager = RuntimeManager(wrapped)
        try {
            val owner = manager.backends
            val token = Any()
            val backend = owner.current
            val files = backend.workspace
            val paths = manager.paths
            val request = GuestCommand(paths.root, listOf("/bin/true"), paths.home, paths.dshData,
                paths.workspaces, paths.engines, kind = CommandKind.PROBE)
            runBlocking {
                manager.mutation.withLock(token) {
                    assertThrows(IllegalStateException::class.java) {
                        owner.withProjectEdit(Any()) { fail("不能借另一次审批的锁") }
                    }
                    val transfer = manager.fileTransfers.begin("fixture")
                    try {
                        assertThrows(IllegalStateException::class.java) {
                            owner.withProjectEdit(token) { fail("已有传输时不能提交") }
                        }
                    } finally { manager.fileTransfers.finish(transfer) }
                    val generation = owner.workspaceGeneration.value
                    val approved = owner.withProjectEdit(token) {
                        assertNull(files.refusal(WorkspaceUse.EDIT))
                        val attach = assertThrows(IllegalStateException::class.java) { owner.attach(backend) }
                        val launch = assertThrows(IllegalStateException::class.java) {
                            owner.launch(backend, backend, request) { error("不应创建任何进程") }
                        }
                        assertTrue(attach.message.orEmpty().contains("正在切换运行方式"))
                        assertEquals(attach.message, launch.message)
                        true
                    }
                    assertTrue(approved)
                    owner.requireIdle()
                    assertEquals(generation, owner.workspaceGeneration.value)
                }
            }
        } finally { manager.scope.cancel() }
    }

    /** 使用单独的偏好文件，确认从原挂载切走再切回也不会重新激活旧项目审批。 */
    @Test fun changingProjectOrStoppingExpiresOldDraftsButUnchangedMappingDoesNot() = fixture { base ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "runtime-generation-" + java.util.UUID.randomUUID()
        val temporary = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val wrapped = object : ContextWrapper(context) {
            override fun getFilesDir() = base
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences((prefix + name).also { temporary.add(it) }, mode)
        }
        val manager = RuntimeManager(wrapped)
        try {
            val owner = manager.backends
            val backend = owner.current
            val generation = owner.workspaceGeneration
            check(File(manager.paths.workspaces, "project").mkdir())
            runBlocking {
                manager.mutation.withLock { }
                val initial = generation.value
                backend.mount(RuntimeMount("project"))
                val mounted = generation.value
                assertTrue(mounted > initial)
                backend.mount(RuntimeMount("project"))
                assertEquals(mounted, generation.value)
                backend.mount(RuntimeMount(null))
                assertTrue(generation.value > mounted)
                val unmapped = generation.value
                backend.stop()
                assertTrue(generation.value > unmapped)
                assertTrue(owner.stopped)
            }
        } finally {
            manager.scope.cancel()
            temporary.forEach { context.deleteSharedPreferences(it) }
        }
    }

    @Test fun rollbackWithUnreadableCandidateRestoresPreviousUbuntu() = fixture { base ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wrapped = object : ContextWrapper(context) { override fun getFilesDir() = base }
        val paths = Paths(wrapped)
        File(paths.runtime, "ubuntu.previous").mkdirs()
        File(paths.runtime, "ubuntu.previous/old-image").writeText("previous Ubuntu")
        val placeholder = File(paths.root, "locked/mount").apply { mkdirs() }
        Os.chmod(placeholder.path, 0)
        paths.atomic("component-transaction", JSONObject().put("component", "ubuntu")
            .put("phase", "switching").put("hadPrevious", true).toString())
        val manager = RuntimeManager(wrapped)
        try {
            assertEquals("", manager.state.value.error)
            assertEquals("previous Ubuntu", File(paths.root, "old-image").readText())
            assertFalse(File(paths.root, "locked").exists())
            assertNull(paths.read("component-transaction"))
        } finally { manager.scope.cancel() }
    }
}
