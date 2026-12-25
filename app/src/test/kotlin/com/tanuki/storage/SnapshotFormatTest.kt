package com.tanuki.storage

import com.tanuki.runtime.RuntimeManager
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnapshotFormatTest {
    @get:Rule val folder = TemporaryFolder()

    private fun system(): Pair<File, File> {
        val ubuntu = folder.newFolder("ubuntu")
        val node = folder.newFolder("node")
        File(ubuntu, ".base-verified").writeText(RuntimeManager.UBUNTU + " " + RuntimeManager.UBUNTU_SHA)
        File(node, ".component-version").writeText(RuntimeManager.NODE)
        File(node, "bin/node").apply { check(parentFile!!.mkdir()); writeText("合成程序") }
        return ubuntu to node
    }

    @Test fun requireBothOriginalComponentsAndNeverInterpretEmptyMetadataAsAnIndependentBackup() {
        val (ubuntu, node) = system()
        val base = SnapshotFormat.base(ubuntu, node)
        val other = JSONObject(base.toString()).put("node", "0.0.1")
        val installed = JSONObject().put("dsh", "1.2.3").put("ready", true)
            .put("ubuntu", RuntimeManager.UBUNTU).put("node", RuntimeManager.NODE)
        SnapshotFormat.match(base, JSONObject(base.toString()))
        SnapshotFormat.match(installed, JSONObject(installed.toString()).put("dsh", "1.2.4"))
        for ((backup, current) in listOf(base to other, base to installed, installed to base,
            JSONObject() to JSONObject(), JSONObject() to base, JSONObject().put("dsh", "1.2.3") to installed)) {
            assertThrows(IllegalStateException::class.java) { SnapshotFormat.match(backup, current) }
        }
        File(node, ".component-version").writeText("unknown")
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.base(ubuntu, node) }
        File(node, ".component-version").writeText(RuntimeManager.NODE)
        File(ubuntu, ".base-verified").writeText(RuntimeManager.UBUNTU + " wrong")
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.base(ubuntu, node) }
    }

    @Test fun generationIsOpaqueAndNeverFallsBackToPriorIdentityOnReadError() {
        val state = folder.newFolder("state")
        val journal = File(state, "restore-transaction")
        val login = "synthetic-login"
        val token = "synthetic-restore"
        fun write(phase: String, id: String = token) = journal.writeText(JSONObject()
            .put("phase", phase).put("snapshot", "snapshot-1").put("token", id).toString())
        fun route(value: String = login) = SnapshotFormat.login(state, value)
        assertEquals(login, route())
        assertEquals("", route(""))
        write("verified")
        val first = route()
        assertFalse(first.contains(login) || first.contains(token))
        assertNotEquals(first, route("next"))
        assertNotEquals("", route(""))
        assertEquals(first, route())
        write("verified", "another-restore")
        assertNotEquals(first, route())
        for (phase in listOf("prepared", "unknown")) {
            write(phase)
            assertThrows(IllegalStateException::class.java) { route() }
        }
        journal.writeText("{")
        assertThrows(IllegalStateException::class.java) { route() }
        check(journal.delete())
        val previous = File(state, "restore-transaction.bak").apply { writeText("test") }
        assertThrows(IllegalStateException::class.java) { route() }
        check(previous.delete())
        Files.createSymbolicLink(journal.toPath(), folder.newFile("other").toPath())
        assertThrows(IllegalStateException::class.java) { route() }
    }

    @Test fun preserveFailedWritesWithoutTreatingAnUncommittedLoginAsCurrent() {
        val state = folder.newFolder("state")
        val journal = File(state,"restore-transaction")
        val stable = JSONObject().put("phase","verified").put("snapshot","snapshot-1").put("token","v1").toString()
        journal.writeText(stable)
        val previous = SnapshotFormat.login(state,"test")
        val replacement = JSONObject(stable).put("token","v2").toString()
        val pending = File(state,"restore-transaction.new").apply { writeText(replacement) }
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.login(state,"test") }
        assertEquals(replacement,pending.readText())
        SnapshotFormat.settleJournal(state) { fail() }
        assertEquals(previous,SnapshotFormat.login(state,"test"))
        assertFalse(pending.exists())
        assertEquals(replacement,state.listFiles()!!.single { ".uncommitted-" in it.name }.readText())

        val bad = File(state,"restore-transaction.bak").apply { writeText("{}") }
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.settleJournal(state) { fail() } }
        assertEquals("{}",bad.readText())
        assertEquals(stable,journal.readText())
        bad.writeText(stable)
        journal.writeText("{")
        SnapshotFormat.settleJournal(state) { fail() }
        assertEquals(previous,SnapshotFormat.login(state,"test"))
        assertFalse(bad.exists())
    }

    @Test fun interruptedSwitchCannotConsumeAnUnrelatedBackup() {
        val state = folder.newFolder("state")
        val update = File(state, "update-transaction")
        val journal = JSONObject().put("phase", "switching").put("snapshot", "snapshot-10")
        update.writeText(journal.toString())
        SnapshotFormat.checkUpdate(state, "snapshot-10", baseOnly = false)
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.checkUpdate(state, "snapshot-1", false) }
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.checkUpdate(state, "snapshot-10", true) }
        update.writeText(journal.apply { remove("snapshot") }.toString())
        assertThrows(IllegalStateException::class.java) { SnapshotFormat.checkUpdate(state, "snapshot-10", false) }
    }
}
