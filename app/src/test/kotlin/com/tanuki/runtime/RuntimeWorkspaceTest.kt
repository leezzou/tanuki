package com.tanuki.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RuntimeWorkspaceTest {
    private fun host(base: File, status: () -> WorkspaceActivity) = AndroidWorkspace(
        base, File(base, "workspaces"), File(base, "userdata/home"), File(base, "runtime/ubuntu"),
        File(base, "userdata/dsh"), File(base, "runtime/node"), File(base, "runtime/pnpm"),
        File(base, "engines"), File(base, "guest-tmp"), status,
    )

    private fun fixture(run: (File, AndroidWorkspace) -> Unit) {
        val base = Files.createTempDirectory("douya-workspace").toFile().canonicalFile
        try {
            File(base, "workspaces").mkdir()
            run(base, host(base) { WorkspaceActivity() })
        } finally {
            Files.walk(base.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test fun previewExportAndImportRemainIndependentOfDshAndAgentInstalls() {
        for (state in listOf(
            WorkspaceActivity(), WorkspaceActivity(stopped = true),
            WorkspaceActivity(service = true), WorkspaceActivity(clients = true),
            WorkspaceActivity(phone = false),
        )) {
            assertNull(state.refusal(WorkspaceUse.PREVIEW))
            assertNull(state.refusal(WorkspaceUse.EXPORT))
            assertNull(state.refusal(WorkspaceUse.IMPORT))
        }
        val installing = WorkspaceActivity(busy = true)
        assertNull(installing.refusal(WorkspaceUse.PREVIEW))
        assertNull(installing.refusal(WorkspaceUse.EXPORT))
        for (op in listOf(WorkspaceUse.IMPORT, WorkspaceUse.EDIT, WorkspaceUse.TOOL_READ, WorkspaceUse.TOOL_CREATE))
            assertNotNull(installing.refusal(op))
        assertNull(WorkspaceActivity(stopped = true).refusal(WorkspaceUse.EDIT))
    }

    @Test fun editingRequiresIdleButAuthorizedToolsNeedALocalActiveSession() {
        val clients = WorkspaceActivity(clients = true)
        val message = clients.refusal(WorkspaceUse.EDIT)!!
        assertTrue(message.contains("终端"))
        assertFalse(message.contains("DSH"))
        assertTrue(WorkspaceActivity(service = true).refusal(WorkspaceUse.EDIT)!!.contains("DSH"))
        assertNotNull(WorkspaceActivity(child = true).refusal(WorkspaceUse.EDIT))
        for (op in listOf(WorkspaceUse.TOOL_READ, WorkspaceUse.TOOL_CREATE)) {
            assertNull(clients.refusal(op))
            assertNotNull(clients.copy(stopped = true).refusal(op))
            assertNotNull(clients.copy(phone = false).refusal(op))
            assertNotNull(clients.copy(busy = true).refusal(op))
        }
    }

    @Test fun requestsBindToTheSelectedBackendAndRecheckLiveState() = fixture { base, alternate ->
        var state = WorkspaceActivity()
        val backend = host(base) { state }
        var current: RuntimeWorkspace = backend
        val request = WorkspaceTicket({ current }, WorkspaceUse.EDIT)
        request.checkAccess()
        state = state.copy(clients = true)
        assertFalse(request.valid())
        assertThrows(IllegalStateException::class.java) { request.checkAccess() }
        val tool = WorkspaceTicket({ current }, WorkspaceUse.TOOL_CREATE)
        assertTrue(tool.valid())
        current = alternate
        assertFalse(tool.valid())
        assertThrows(IllegalStateException::class.java) { tool.checkAccess() }
    }

    @Test fun projectRootsAreAvailableBeforeUbuntuAndAreNeverSymlinks() = fixture { base, workspace ->
        val root = File(base, "workspaces")
        val project = File(root, "项目").apply { mkdir() }
        for (name in listOf("accounts", ".import-123", "api-key", "vault.pem")) File(root, name).mkdir()
        Files.createSymbolicLink(File(root, "redirect").toPath(), base.toPath())
        assertEquals(root, workspace.projectsRoot())
        assertEquals(project, workspace.project("项目"))
        assertEquals(listOf("项目"), workspace.projects())
        for (name in listOf("accounts", ".import-123", "api-key", "vault.pem", "redirect", "../home"))
            assertTrue(runCatching { workspace.project(name) }.isFailure)
        assertEquals(project.toPath(), workspace.resolve(WorkspaceView.PROJECTS, "项目"))
        assertThrows(IllegalStateException::class.java) { workspace.resolve(WorkspaceView.SYSTEM, "") }
        Files.move(root.toPath(), File(base, "before").toPath())
        Files.createSymbolicLink(root.toPath(), base.toPath())
        assertThrows(IllegalStateException::class.java) { workspace.projectsRoot() }
        assertThrows(IllegalStateException::class.java) { workspace.projects() }
    }

    @Test fun systemFilesUseOnlyTheDeclaredGuestMounts() = fixture { base, workspace ->
        val image = File(base, "runtime/ubuntu").apply { mkdirs() }
        File(image, "workspaces").mkdir()
        val home = File(base, "userdata/home").apply { mkdirs() }
        val node = File(base, "runtime/node").apply { mkdirs() }
        File(base, "browser-tools").mkdir()
        File(base, "state").mkdir()
        val view = WorkspaceView.SYSTEM
        assertEquals(File(base, "workspaces").toPath(), workspace.resolve(view, "workspaces"))
        assertEquals(home.toPath(), workspace.resolve(view, "home/tanuki"))
        assertEquals(node.toPath(), workspace.resolve(view, "opt/node"))
        assertEquals(setOf("home/tanuki", "workspaces", "opt/node"), workspace.visibleMounts(view))
        assertFalse(workspace.allowsPayload(view, File(base, "state/x").toPath()))
        assertFalse(workspace.allowsPayload(view, File(base, "browser-tools/x").toPath()))
        assertFalse(workspace.allowsPayload(WorkspaceView.PROJECTS, File(home, "secret").toPath()))
        assertTrue(workspace.allowsPayload(view, File(home, "test").toPath()))
        for (part in listOf("/proc", "..", "../state", "x//y", "a/../b", ".workspace-tmp-42", ".proot.l2s.a"))
            assertThrows(IllegalArgumentException::class.java) { workspace.resolve(view, part) }
    }

    @Test fun redirectedMountAncestorsAreNeitherDisplayedNorResolved() = fixture { base, workspace ->
        File(base, "runtime/ubuntu").mkdirs()
        val other = File(base, "state").apply { mkdir() }
        File(other, "home").mkdir()
        Files.createSymbolicLink(File(base, "userdata").toPath(), other.toPath())
        val view = WorkspaceView.SYSTEM
        assertFalse("home/tanuki" in workspace.visibleMounts(view))
        assertThrows(IllegalStateException::class.java) { workspace.resolve(view, "home/tanuki/other") }
        assertFalse(workspace.allowsPayload(view, File(other, "home/x").toPath()))
        Files.createSymbolicLink(File(base, "workspaces/link").toPath(), other.toPath())
        assertThrows(IllegalStateException::class.java) { workspace.resolve(WorkspaceView.PROJECTS, "link/other") }
    }

    @Test fun importChecksTheActualWorkspaceIdentityBeforePublishing() = fixture { base, workspace ->
        val pinned = workspace.pinRoot()
        assertEquals(workspace.projectsRoot(), pinned.checkCurrent())
        val projects = File(base, "workspaces")
        Files.move(projects.toPath(), File(base, "old").toPath())
        projects.mkdir()
        assertThrows(IllegalStateException::class.java) { pinned.checkCurrent() }
    }
}
