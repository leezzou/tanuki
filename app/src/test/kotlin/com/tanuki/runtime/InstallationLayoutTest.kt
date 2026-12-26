package com.tanuki.runtime

import java.io.File
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallationLayoutTest {
    @get:Rule val temporary = TemporaryFolder()
    private val image = RuntimeCatalog.ubuntu.first()
    private val marker = "${image.version} ${image.sha256}"
    private val runtime get() = File(temporary.root, "runtime")
    private val root get() = File(runtime, "ubuntu")
    private val node get() = File(runtime, "node")
    private val verified get() = File(root, ".base-verified")
    private fun scan() = installedBaseInventory(root, node) { RuntimeManager.NODE }

    private fun prepare() {
        root.mkdirs()
        verified.writeText(marker)
        File(node, "bin").mkdirs()
        File(node, "bin/node").writeText("fixture")
        File(node, ".component-version").writeText(RuntimeManager.NODE)
        val cli = File(node, "lib/node_modules/npm/bin/npm-cli.js")
        cli.parentFile.mkdirs()
        cli.writeText("fixture")
        assertTrue(cli.setExecutable(true))
        Files.createSymbolicLink(File(node, "bin/npm").toPath(), File("../lib/node_modules/npm/bin/npm-cli.js").toPath())
    }

    @Test fun emptyAndCompleteInstallationsNeverRequireDsh() {
        val empty = scan()
        assertFalse(empty.developmentReady)
        assertEquals(EnvironmentState.ABSENT, empty.baseEnvironment(false))
        prepare()
        val current = scan()
        assertTrue(current.developmentReady)
        assertTrue(current.clientInstalled)
        assertFalse(current.dshInstalled)
        assertEquals(EnvironmentState.READY, current.baseEnvironment(false))
        assertEquals(EnvironmentState.REPAIR, current.baseEnvironment(true))
        assertTrue(File(node, ".component-version").delete())
        assertTrue(scan().developmentReady)
        assertEquals("fixture", File(node, "bin/node").readText())
    }

    @Test fun invalidAndRedirectedImageMarkersNeverAdmitNodeOrAnOldReceipt() {
        prepare()
        val ready = Snapshot(environment = EnvironmentState.READY)
        val tools = RequiredToolsStatus(true, emptyList(), marker, 1L)
        assertTrue(scan().verifiedFor(ready, tools, BaseStatus.VERIFIED))
        fun denied() {
            val invalid = scan()
            assertEquals(EnvironmentState.REPAIR, invalid.baseEnvironment(false))
            assertTrue(invalid.incompleteUbuntu)
            assertFalse(invalid.ubuntuInstalled)
            assertFalse(invalid.clientInstalled)
            assertFalse(invalid.developmentReady)
            assertFalse(invalid.verifiedFor(ready, tools, BaseStatus.VERIFIED))
            assertFalse(ready.copy(environment = EnvironmentState.REPAIR).permitsLocalClient(invalid,false))
            assertFalse(ComponentControls(ubuntu = setOf(ComponentOperation.INSTALL))
                .canSelect(RuntimeComponent.UBUNTU, invalid))
            assertTrue(ComponentControls(ubuntu = setOf(ComponentOperation.REINSTALL))
                .canSelect(RuntimeComponent.UBUNTU, invalid))
        }
        verified.writeText("${image.version} " + "0".repeat(64))
        denied()
        verified.writeText(" ".repeat(300) + marker)
        denied()
        assertTrue(verified.delete())
        val other = temporary.newFile("another-marker").apply { writeText(marker) }
        Files.createSymbolicLink(verified.toPath(), other.toPath())
        denied()
        assertEquals(marker, other.readText())
        assertTrue(verified.delete())
        assertTrue(root.delete())
        val another = temporary.newFolder("another-root")
        File(another,".base-verified").writeText(marker)
        Files.createSymbolicLink(root.toPath(),another.toPath())
        denied()
        assertEquals(marker,File(another,".base-verified").readText())
    }

    @Test fun unmarkedDirectoryIsPreservedAndAValidPendingCommitCanResume() = runBlocking {
        val sentinel = File(root, "keep.txt")
        root.mkdirs()
        sentinel.writeText("not-an-installation-marker")
        assertTrue(scan().incompleteUbuntu)
        val pending = File(root,".base-uncommitted")
        pending.writeText("invalid")
        assertTrue(scan().incompleteUbuntu)
        pending.writeText(marker)
        val staged = scan()
        assertFalse(staged.ubuntuInstalled)
        assertFalse(staged.incompleteUbuntu)
        assertFalse(staged.clientInstalled)
        assertTrue(resumeUbuntuBase(root, Long.MAX_VALUE) {})
        assertTrue(scan().ubuntuInstalled)
        assertEquals("not-an-installation-marker",sentinel.readText())
        assertEquals(marker, verified.readText())
    }

    @Test fun verifiedFlagExcludesOtherHostsRecoveryAndUnconfirmedTools() {
        prepare()
        val inventory = scan()
        val snapshot = Snapshot(environment = EnvironmentState.READY)
        val tools = RequiredToolsStatus(true, emptyList(), marker, 1L)
        assertFalse(inventory.verifiedFor(snapshot, tools, BaseStatus.PENDING))
        assertFalse(inventory.verifiedFor(snapshot.copy(update = UpdateState.RECOVERY_REQUIRED), tools, BaseStatus.VERIFIED))
        assertFalse(inventory.verifiedFor(snapshot.copy(remote = RemoteHostStatus(agentConnectionId = 2)), tools, BaseStatus.VERIFIED))
        assertFalse(inventory.verifiedFor(snapshot, tools.copy(ubuntuMarker = "${image.version} wrong"), BaseStatus.VERIFIED))
        assertFalse(inventory.verifiedFor(snapshot, tools.copy(missing = listOf("git")), BaseStatus.VERIFIED))
        assertTrue(inventory.verifiedFor(snapshot, tools, BaseStatus.VERIFIED))
    }

    @Test fun missingNpmStillAllowsNodeButAChangedNodeMarkerDoesNot() {
        prepare()
        assertTrue(File(node, "bin/npm").delete())
        val onlyNpm = scan()
        assertTrue(onlyNpm.clientInstalled && onlyNpm.npmMissing)
        assertFalse(onlyNpm.developmentReady)
        val repairing = Snapshot(environment = EnvironmentState.REPAIR)
        assertTrue(repairing.permitsLocalClient(onlyNpm,false))
        File(node,".component-version").writeText("unknown")
        val broken = scan()
        assertFalse(broken.clientInstalled)
        assertTrue(broken.incompleteNode)
        assertFalse(repairing.permitsLocalClient(broken,false))
        assertEquals(EnvironmentState.REPAIR,broken.baseEnvironment(false))
    }

    @Test fun redirectedRuntimeDoesNotUseSiblingReceiptsAndNeverTouchesExistingData() {
        prepare()
        val moved = File(temporary.root,"preserved")
        assertTrue(runtime.renameTo(moved))
        Files.createSymbolicLink(runtime.toPath(), moved.toPath())
        val invalid = scan()
        assertFalse(invalid.clientInstalled)
        assertFalse(invalid.developmentReady)
        assertFalse(invalid.ubuntuInstalled)
        assertFalse(invalid.nodeInstalled)
        assertEquals(marker, File(moved, "ubuntu/.base-verified").readText())
        assertEquals("fixture", File(moved, "node/bin/node").readText())
    }
}
