package com.tanuki.runtime

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectMappingTest {
    @get:Rule val directory = TemporaryFolder()
    private val base get() = directory.root.canonicalFile
    private val projects by lazy { File(base, "workspaces").apply { check(mkdir()) } }
    private val demo by lazy { File(projects, "demo").apply { check(mkdir()) } }
    private fun view() = AndroidWorkspace(
        base, projects, File(base, "userdata/home"), File(base, "runtime/ubuntu"),
        File(base, "userdata/dsh"), File(base, "runtime/node"), File(base, "runtime/pnpm"),
        File(base, "engines"), File(base, "guest-tmp"),
    ) { WorkspaceActivity() }
    private val workspace by lazy { view() }
    private var pref = ProjectPreference()
    private var epoch = 0L
    private var holds = 0
    private var failedSave = false
    private var cannotOpen = false

    private fun manager() = ProjectMapping({ pref }, {
        pref = it
        !failedSave
    }, { epoch++ }) { file ->
        if (cannotOpen && file != projects) throw IOException("第二个句柄不可用")
        val channel = FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS)
        holds++
        Closeable { channel.close(); holds-- }
    }

    private fun ProjectMapping.choose(mapping: RuntimeMount, from: RuntimeWorkspace = workspace) {
        if (select(from, epoch, mapping)) epoch++
        expireBefore(epoch)
    }

    private fun ProjectMapping.open() = resolve(workspace, epoch)
    private fun ProjectMapping.choice(name: String?): RuntimeMount {
        val menu = offer(workspace) { epoch }
        val token = if (name == null) menu["remove"] else (menu["projects"] as List<*>)
            .map { it as Map<*, *> }.single { it["name"] == name }["ticket"]
        assertNotEquals(name, token)
        return RuntimeMount(null, token as String)
    }

    private fun ProjectMapping.unavailable() {
        val failure = assertThrows(LaunchSelectionRequired::class.java) { open() }
        assertTrue(failure.project)
        assertEquals(PROJECT_SELECTION_REQUIRED, failure.message)
        assertFalse(failure.notice.contains(base.absolutePath))
    }

    @Test fun sameNameMustBeChosenAgainAfterRenamingOrReplacing() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            val before = epoch
            assertEquals(demo, map.open())
            map.choose(RuntimeMount(demo.name))
            assertEquals(before, epoch)
            assertEquals(2, holds)
            assertTrue(demo.renameTo(File(projects, "previous")))
            map.unavailable()
            assertEquals(before + 1, epoch)
            assertEquals(0, holds)
            assertTrue(demo.mkdir())
            map.unavailable()
            assertEquals(before + 1, epoch)
            map.choose(map.choice("demo"))
            assertEquals(before + 2, epoch)
            assertEquals(demo, map.open())
            val saved = pref
            assertTrue(demo.renameTo(File(projects, "previous2")))
            assertTrue(demo.mkdir())
            map.unavailable()
            assertEquals(saved, pref)
            map.choose(map.choice(null))
            assertNull(map.open())
            assertEquals(ProjectPreference(), pref)
            assertEquals(0, holds)
        }
    }

    @Test fun replacementWithoutObservedGapAlsoFailsAfterRecreation() {
        manager().use { it.choose(RuntimeMount(demo.name)) }
        assertEquals(0, holds)
        assertTrue(demo.renameTo(File(projects, "archive")))
        assertTrue(demo.mkdir())
        manager().use { it.unavailable() }
        assertEquals(0, holds)
    }

    @Test fun stillRecognizesOriginalAfterAnOrdinaryEditOrAddingAnotherProject() {
        manager().use { it.choose(RuntimeMount(demo.name)) }
        val script = File(demo, "script.kt")
        script.writeText("first")
        manager().use {
            assertEquals(demo, it.open())
            script.writeText("second")
            it.choose(RuntimeMount(demo.name))
        }
        val sibling = File(projects, "another")
        check(sibling.mkdir())
        manager().use {
            assertEquals(demo, it.open())
            check(File(demo, "other").mkdir())
            check(File(projects, "third").mkdir())
            assertEquals(demo, it.open())
            assertEquals("second", script.readText())
        }
        assertEquals(0, holds)
        assertEquals(setOf("script.kt", "other"), demo.list().orEmpty().toSet())
    }

    @Test fun pickerBindsDirectoryWorkspaceAndGenerationAndDoesNotOpenEveryItem() {
        manager().use { map ->
            repeat(24) { check(File(projects,"test-$it").mkdir()) }
            val first = map.choice(demo.name)
            assertEquals(0, holds)
            assertTrue(demo.renameTo(File(projects, "moved")))
            assertTrue(demo.mkdir())
            assertThrows(IllegalStateException::class.java) { map.choose(first) }
            assertNull(map.open())
            val old = map.choice("demo")
            val new = map.choice("demo")
            assertThrows(IllegalStateException::class.java) { map.choose(old) }
            assertThrows(IllegalStateException::class.java) { map.choose(new, view()) }
            epoch++
            assertThrows(IllegalStateException::class.java) { map.choose(new) }
            val valid = map.choice("demo")
            map.choose(valid)
            assertThrows(IllegalStateException::class.java) { map.choose(valid) }
            assertEquals(demo, map.open())
            val remove = map.choice(null)
            val next = map.choice("test-1")
            map.choose(next)
            assertThrows(IllegalStateException::class.java) { map.choose(remove) }
            assertEquals("test-1", map.open()?.name)
            assertEquals(2, holds)
        }
        assertEquals(0, holds)
    }

    @Test fun unconfirmedNamesAndCorruptRecordsNeverBecomeAuthorizations() {
        val name = demo.name
        for (record in listOf(null, "{}", "broken", "x".repeat(4097))) {
            pref = ProjectPreference(name, record)
            manager().use { map ->
                map.unavailable()
                assertEquals(name, pref.name)
                assertThrows(IllegalStateException::class.java) { map.choose(RuntimeMount(null, name)) }
                map.choose(map.choice(name))
                assertEquals(demo, map.open())
            }
        }
        check(File(projects,"another").mkdir())
        pref = pref.copy(name = "another")
        manager().use { it.unavailable() }
    }

    @Test fun symlinksAndWholeWorkspaceReplacementRemainBlockedEvenWhenDirectoryIsMovedBack() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            val previous = File(base, "old-workspace")
            check(projects.renameTo(previous))
            check(projects.mkdir())
            check(File(previous,"demo").renameTo(demo))
            map.unavailable()
            map.choose(map.choice("demo"))
            check(demo.renameTo(File(projects, "another")))
            Files.createSymbolicLink(demo.toPath(), File(projects,"another").toPath())
            map.unavailable()
            assertThrows(IllegalStateException::class.java) { map.choose(RuntimeMount(demo.name)) }
            map.choose(map.choice(null))
            assertNull(map.open())
        }
    }

    @Test fun failedPersistOrPinPreservesOldChoiceAndClosesPartialHandles() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            val old = pref
            val other = File(projects, "another").apply { check(mkdir()) }
            failedSave = true
            assertThrows(IllegalStateException::class.java) { map.choose(map.choice(other.name)) }
            failedSave = false
            assertEquals(old, pref)
            assertEquals(2, holds)
            cannotOpen = true
            assertThrows(IOException::class.java) { map.choose(map.choice(other.name)) }
            cannotOpen = false
            assertEquals(2, holds)
            assertEquals(demo, map.open())
        }
        assertEquals(0, holds)
    }

    @Test fun epochChangeReleasesBothHandlesAndOlderNotificationsCannotCloseNewOnes() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            repeat(3) {
                val old = epoch
                val menu = map.choice("demo")
                map.expireBefore(++epoch)
                assertEquals(0, holds)
                assertThrows(IllegalStateException::class.java) { map.choose(menu) }
                assertEquals(demo, map.open())
                map.expireBefore(old)
                assertEquals(2, holds)
            }
        }
        assertEquals(0, holds)
    }

    @Test fun changingBackendAfterEditsAndImportsKeepsOnlyProvenOriginal() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            check(File(demo, "fresh").mkdir())
            check(File(projects, "import").mkdir())
            map.expireBefore(++epoch)
            assertEquals(0, holds)
            assertEquals(demo, map.open())
            val previous = File(projects, "old")
            check(demo.renameTo(previous))
            check(demo.mkdir())
            map.expireBefore(++epoch)
            assertEquals(0, holds)
            map.unavailable()
        }
        manager().use { it.unavailable() }
    }

    @Test fun reopeningAfterShutdownRemembersMixedEditsButShutdownCannotReauthorizeAReplacement() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            check(File(demo, "added").mkdir())
            check(File(projects, "other").mkdir())
        }
        manager().use { map ->
            assertEquals(demo, map.open())
            assertEquals(2, holds)
            check(demo.renameTo(File(projects, "before")))
            check(demo.mkdir())
        }
        assertEquals(0, holds)
        manager().use { it.unavailable() }
    }

    @Test fun listingRevalidatesBeforeIssuingFreshTicketAndDoesNotKeepIdleHandles() {
        manager().use { map ->
            map.choose(RuntimeMount(demo.name))
            map.expireBefore(++epoch)
            assertEquals(true, map.status(workspace)["mappedExists"])
            assertEquals(0, holds)
            val before = epoch
            check(demo.renameTo(File(projects, "previous")))
            check(demo.mkdir())
            val listing = map.offer(workspace) { epoch }
            assertEquals("demo", listing["mapped"])
            assertEquals(false, listing["mappedExists"])
            assertEquals(before + 1, epoch)
            assertEquals(0, holds)
            val item = (listing["projects"] as List<*>).map { it as Map<*, *> }.single { it["name"] == "demo" }
            map.choose(RuntimeMount(null, item["ticket"] as String))
            assertEquals(demo, map.open())
            assertEquals(2, holds)
        }
        assertEquals(0, holds)
    }

    @Test fun timestampsDoNotPermitInodeReuseOrUnrecognizedMetadata() {
        val root = MappingDirectory("root", 1, 10)
        val child = MappingDirectory("child", 2, 11)
        val saved = MappingIdentity(root, child)
        assertFalse(saved.canRestore(saved.copy(project = child.copy(key = "changed"))))
        assertFalse(saved.canRestore(saved.copy(project = child.copy(birth = 3))))
        assertFalse(saved.canRestore(saved.copy(root = root.copy(birth = 3))))
        assertTrue(saved.canRestore(MappingIdentity(root.copy(change = 80), child.copy(change = 81))))
        val old = MappingIdentity(root.copy(birth = 0), child.copy(birth = 0))
        assertFalse(old.canRestore(MappingIdentity(old.root.copy(change = 90), old.project.copy(change = 91))))
        val noProof = MappingIdentity(old.root.copy(change = 0), old.project.copy(change = 0))
        assertFalse(noProof.canRestore(noProof))
    }

    @Test fun mappingFailureNeverTriggersCompatibleLauncherRetry(): Unit = runBlocking {
        val rejected = LaunchSelectionRequired(project = true)
        val result = runCatching {
            SelectedLaunch("TAWCROOT", false, false, 10)
                .checked("TAWCROOT", "PROOT", null, { 10L }) { throw rejected }
        }
        assertSame(rejected, result.exceptionOrNull())
        assertEquals(LAUNCH_SELECTION_REQUIRED, LaunchSelectionRequired().notice)
    }
}
