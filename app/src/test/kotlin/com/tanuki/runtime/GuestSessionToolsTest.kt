package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class GuestSessionToolsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val args = listOf("/opt/node/bin/node", "/opt/engines/dsh.js", "web",
        "--no-open", "--host", "127.0.0.1", "--port", "0")

    private fun session(root: File, kind: CommandKind, tools: GuestSessionTools?) =
        GuestCommand(root, args, root, root, root, root, kind = kind, sessionTools = tools)
    private fun script(): File = File(tmp.newFolder(), DshStartup.SCRIPT_NAME).apply { writeText("0") }

    @Test fun guestCommandsHaveNoImplicitProgramHooks() {
        val root = tmp.newFolder()
        val fixture = DshSessionTools(script(), DshStartupConfig())
        for (kind in CommandKind.entries) {
            assertNull(session(root, kind, null).sessionTools)
            if (kind == CommandKind.SESSION) continue
            assertThrows(IllegalArgumentException::class.java) { session(root, kind, fixture) }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun sessionPreparesOnlyItsOwnArgumentsAndConfiguration() {
        val root = tmp.newFolder()
        val source = script()
        File(source.parentFile, DshStartup.OVERLAY).writeText("test")
        val resources = DshSessionTools(source, DshStartupConfig(false, 427))
        val command = session(root, CommandKind.SESSION, resources)
        val normal = checkNotNull(command.sessionTools!!.resolve(root, args, true))
        assertEquals(listOf("-b", "${source.parentFile!!.absolutePath}:${DshStartup.GUEST_DIR}"), normal.bindings)
        assertEquals(listOf("TANUKI_DSH_PATH_CACHE=0", "TANUKI_DSH_PATH_CACHE_TIMEOUT_MS=427",
            "TANUKI_DSH_SESSION_LOG=1"), normal.environment)
        assertEquals(listOf(args.first(), "--require", "/opt/tanuki-startup/path-cache.cjs",
            args[1], "web", "--patch", "/opt/tanuki-startup/douya.patch.yml") + args.drop(3), normal.arguments)
        val safe = checkNotNull(resources.resolve(root, args, false))
        assertEquals(listOf(args.first(), "--require", "/opt/tanuki-startup/path-cache.cjs") + args.drop(1), safe.arguments)
        assertFalse("--patch" in command.args)
    }

    @Test fun absentOrRedirectedFilesCannotContributeFlagsOrEnvironment() {
        val root = tmp.newFolder()
        val source = script()
        val tools = DshSessionTools(source, DshStartupConfig())
        assertTrue(source.delete())
        assertNull(tools.resolve(root, args, true))
        Files.createSymbolicLink(source.toPath(), script().toPath())
        assertNull(tools.resolve(root, args, true))
        assertTrue(root.listFiles()!!.isEmpty())
        val mount = File(root, DshStartup.GUEST_DIR.removePrefix("/"))
        assertTrue(mount.parentFile!!.mkdirs())
        val sibling = tmp.newFolder()
        Files.createSymbolicLink(mount.toPath(), sibling.toPath())
        assertThrows(IllegalStateException::class.java) { DshSessionTools(script(), DshStartupConfig()).resolve(root, args, true) }
        assertTrue(sibling.listFiles()!!.isEmpty())
    }
}
