package com.tanuki

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只使用临时文件和独立的应用偏好。五种后端只核对实际交给装载器的项目参数，不请求 Root。 */
class ProjectMappingDeviceTest {
    private fun fixture(block: suspend (RuntimeManager) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val base = Files.createTempDirectory(context.cacheDir.toPath(), "pin-project-").toFile()
        val prefix = "project-pin-" + UUID.randomUUID()
        val temporary = ConcurrentHashMap.newKeySet<String>()
        val fresh = object : ContextWrapper(context) {
            override fun getFilesDir() = base
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences((prefix + name).also { temporary.add(it) }, mode)
        }
        try {
            val runtime = RuntimeManager(fresh)
            try {
                check(runtime.awaitInitialized())
                runtime.mutation.withLock { }
                block(runtime)
            } finally { runtime.scope.coroutineContext[Job]?.cancelAndJoin() }
        } finally {
            RuntimeManager.deleteTree(base)
            temporary.forEach { context.deleteSharedPreferences(it) }
        }
    }

    private fun ticket(menu: Map<String, Any?>): String =
        (menu["projects"] as List<*>).map { it as Map<*, *> }.single { it["name"] == "demo" }["ticket"] as String

    @Test fun allBackendsRejectMissingAndReplacedAliasUntilExplicitSelection() = fixture { runtime ->
        val owner = runtime.backends
        val p = runtime.paths
        val folder = File(p.workspaces, "demo").apply { check(mkdir()) }
        val marker = File(folder, "marker").apply { writeText("before") }
        suspend fun call(action: String, value: String? = null) = runtime.control.handle(action, value, null)
        val ids = EngineLaunchMode.entries.map { it.name } + listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER)
        val request = GuestCommand(p.root, listOf("unused"), p.home, p.dshData, p.workspaces, p.engines)
        val accepted = listOf("-b", folder.absolutePath + ":/mnt/project")
        fun verify(stale: Boolean, unset: Boolean = false) {
            for (id in ids) {
                val view = owner.find(id).workspace
                for (kind in CommandKind.entries) {
                    val call = request.copy(kind = kind)
                    when {
                        unset || kind == CommandKind.CLIENT || kind == CommandKind.MAINTENANCE ||
                            kind == CommandKind.INVENTORY || kind == CommandKind.ONLINE_INVENTORY ||
                            kind == CommandKind.PROBE || kind == CommandKind.DIAGNOSTIC ->
                            assertTrue("$id / $kind", owner.bindings(call, view).isEmpty())
                        stale -> {
                            val failure = assertThrows(LaunchSelectionRequired::class.java) { owner.bindings(call, view) }
                            assertTrue(failure.project)
                            assertEquals(PROJECT_SELECTION_REQUIRED, failure.notice)
                        }
                        else -> assertEquals("$id / $kind", accepted, owner.bindings(call, view))
                    }
                }
                assertTrue(owner.bindings(request.copy(kind = CommandKind.SESSION, home = p.safeHome), view).isEmpty())
            }
        }
        assertTrue(call("mount", "demo")["error"] is String)
        assertNull(owner.project)
        val first = ticket(call("projects"))
        assertEquals(true, call("mount", first)["mappedExists"])
        verify(stale = false)
        val generation = owner.workspaceGeneration.value
        check(File(folder, "inner").mkdir())
        verify(stale = false)
        val old = ticket(call("projects"))
        val previous = File(p.workspaces, "moved")
        check(folder.renameTo(previous))
        verify(stale = true)
        check(folder.mkdir())
        marker.writeText("replacement")
        verify(stale = true)
        assertEquals(generation + 1, owner.workspaceGeneration.value)
        assertEquals(false, call("sample")["mappedExists"])
        assertTrue(call("mount", old)["error"] is String)
        val fresh = call("projects")
        assertEquals("demo", fresh["mapped"])
        assertEquals(false, fresh["mappedExists"])
        assertEquals(true, call("mount", ticket(fresh))["mappedExists"])
        verify(stale = false)
        assertEquals("before", File(previous, "marker").readText())
        assertEquals("replacement", marker.readText())
        val remove = call("projects")["remove"] as String
        assertNull(call("mount", remove)["mapped"])
        assertNull(owner.project)
        verify(stale = false, unset = true)
        assertFalse(owner.rootAccess.allowed)
    }

    @Test fun systemHandlesRejectReuseOnRapidRemovalAndPreserveOrdinaryEdits() = fixture { runtime ->
        val view = runtime.backends.current.workspace
        val project = File(view.projectsRoot(), "demo").apply { check(mkdir()) }
        var record = ProjectPreference()
        var generation = 0L
        fun mapping() = ProjectMapping({ record }, { record = it; true }, { generation++ })
        mapping().use { pin ->
            repeat(8) {
                val token = ticket(pin.offer(view) { generation })
                if (pin.select(view, generation, RuntimeMount(null, token))) generation++
                assertEquals(project, pin.resolve(view, generation))
                assertTrue(project.delete())
                assertTrue(project.mkdir())
                assertTrue(assertThrows(LaunchSelectionRequired::class.java) {
                    pin.resolve(view, generation)
                }.project)
            }
            assertTrue(pin.select(view, generation, RuntimeMount("demo")))
            generation++
            File(project, "source").writeText("kept")
            assertEquals(project, pin.resolve(view, generation))
        }
        val now = MappingIdentity(MappingDirectory.read(view.projectsRoot()), MappingDirectory.read(project))
        val recoverable = checkNotNull(MappingIdentity.decode(record)).canRestore(now)
        mapping().use { pin ->
            // 没有可靠的持久身份时只能重选，不能单凭同名恢复。
            if (recoverable) assertEquals(project, pin.resolve(view, generation))
            else assertTrue(assertThrows(LaunchSelectionRequired::class.java) {
                pin.resolve(view, generation)
            }.project)
        }
        assertTrue(project.renameTo(File(view.projectsRoot(), "prior")))
        assertTrue(project.mkdir())
        mapping().use { pin ->
            assertTrue(assertThrows(LaunchSelectionRequired::class.java) {
                pin.resolve(view, generation)
            }.project)
        }
    }
}
