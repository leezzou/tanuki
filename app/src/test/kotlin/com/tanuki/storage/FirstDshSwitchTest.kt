package com.tanuki.storage

import com.tanuki.runtime.FilesystemLeases
import com.tanuki.runtime.RuntimeChanges
import com.tanuki.runtime.RuntimeLock
import com.tanuki.runtime.RuntimeWriter
import com.tanuki.storage.FirstDshSwitch.Result as Outcome
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FirstDshSwitchTest {
    @get:Rule val folder = TemporaryFolder()

    private class Fixture(val base: File) {
        val state = File(base, "state").apply { check(mkdir()) }
        val data = File(base, "userdata")
        val dsh = File(data, "dsh").apply { check(mkdirs()) }
        val home = File(data, "home/fixture").apply { check(parentFile!!.mkdir()); writeText("其他助手配置") }
        val version = "1.2.3-rc.4"
        val engines = File(base, "engines")
        val engine = File(engines, version)
        val entry = File(engine, "node_modules/@deepseek-ai/dsh/lib/bin.js").apply {
            check(parentFile!!.mkdirs())
            writeText("合成程序")
        }
        val stamp = File(engine, ".installed").apply { writeText("合成标记") }
        val update = File(state, "update-transaction").apply { writeText(intent().toString()) }
        val draft = File(state, "update-transaction.new")
        val backup = File(state, "update-transaction.bak")
        val pending = File(state, "installed.json.new")
        val installed = File(state, "installed.json")
        val restore = File(state, "restore-transaction")
        val marker = File(data, ".tanuki-restore-token")
        val leases = FilesystemLeases(RuntimeLock::acquire)
        val root = File(base, "runtime/ubuntu").absolutePath
        val changes = RuntimeChanges(leases, root) {}

        fun intent() = JSONObject().put("candidate", version).put("phase", "switching").put("firstInstall", true)
        fun staging() = JSONObject().put("candidate", version).put("phase", "staging").toString()
        fun legacy() = intent().apply { remove("firstInstall") }
        fun settle() = FirstDshSwitch.settleInterrupted(state, changes)
        fun recover(gate: RuntimeChanges = changes) = FirstDshSwitch.recoverAtStartup(state, engines, dsh, gate)
        fun isolatedWrites() = state.listFiles()!!.filter { it.name.startsWith("update-transaction.uncommitted-") }
            .map { it.readText() }.toSet()
        fun blocked() {
            val original = update.readText()
            assertThrows(IllegalStateException::class.java) { recover() }
            assertEquals(original, update.readText())
        }
    }

    private fun isolated(block: Fixture.() -> Unit) = Fixture(folder.newFolder()).block()

    @Test fun onlyConsumesExplicitUncommittedFirstSwitchAndIsIdempotent() = isolated {
        val project = File(base, "workspaces/fixture").apply { check(parentFile!!.mkdir()); writeText("项目") }
        val pointer = File(state, "last-snapshot").apply { writeText("snapshot-1") }
        assertEquals(Outcome.FIRST_INSTALL, recover())
        assertFalse(update.exists())
        assertFalse(installed.exists())
        assertEquals(Outcome.NONE, recover())
        assertEquals("其他助手配置", home.readText())
        assertEquals("项目", project.readText())
        assertEquals("snapshot-1", pointer.readText())
        assertEquals("合成程序", entry.readText())
        assertTrue(dsh.list()!!.isEmpty())
    }

    @Test fun quarantinesCompleteAndPartialWritesWithoutSelectingEither() {
        for (content in listOf("{", JSONObject().put("dsh", "9.9.9").put("ready", true).toString())) isolated {
            pending.writeText(content)
            assertEquals(Outcome.FIRST_INSTALL, recover())
            assertFalse(installed.exists())
            assertFalse(pending.exists())
            val orphan = state.listFiles()!!.single { it.name.startsWith("installed.json.uncommitted-") }
            assertEquals(content, orphan.readText())
            assertEquals(Outcome.NONE, recover())
        }
    }

    @Test fun noOwnerOrdinaryUpgradeAndLegacyJournalAreNeverReclassified() = isolated {
        val noLock = RuntimeChanges(leases, root) { fail("无首装标记时不应申请独占锁") }
        pending.writeText("不能使用")
        check(update.delete())
        assertEquals(Outcome.NONE, recover(noLock))
        for (raw in listOf(legacy().toString(), legacy().put("snapshot", "snapshot-1").toString())) {
            update.writeText(raw)
            assertEquals(Outcome.SWITCHING, recover(noLock))
            assertEquals(raw, update.readText())
            assertEquals("不能使用", pending.readText())
        }
    }

    @Test fun committedMetadataAndLegacyBackupAlwaysKeepOriginalRecovery() {
        for (name in listOf("installed.json", "installed.json.bak")) isolated {
            val raw = JSONObject().put("dsh", version).put("ready", true).toString()
            val file = File(state, name).apply { writeText(raw) }
            pending.writeText("草稿")
            assertEquals(Outcome.SWITCHING, recover())
            assertEquals(raw, file.readText())
            assertEquals("草稿", pending.readText())
            assertTrue(update.exists())
        }
    }

    @Test fun incompleteForgedOrConflictingMarkersCannotConsumeJournal() = isolated {
        pending.writeText("保留")
        val records = listOf(intent().put("firstInstall", "true"), intent().put("firstInstall", false),
            intent().put("phase", "staging"), intent().put("snapshot", JSONObject.NULL),
            intent().put("snapshot", "snapshot-3"), intent().put("unknown", 1),
            intent().put("candidate", 123), intent().put("candidate", "../$version"),
            intent().put("candidate", "1.2.4"), intent().put("candidate", "1.0.0-" + "x".repeat(124)))
        val duplicate = intent().toString().dropLast(1) + ""","firstInstall":true}"""
        for (raw in records.map { it.toString() } + listOf("{", duplicate, intent().toString() + "invalid")) {
            update.writeText(raw)
            blocked()
            assertEquals("保留", pending.readText())
        }
    }

    @Test fun incompleteCandidateOrRedirectedEntryIsRejected() = isolated {
        stamp.writeText("")
        blocked()
        stamp.writeText("合成标记")
        check(entry.delete())
        blocked()
        Files.createSymbolicLink(entry.toPath(), home.toPath())
        blocked()
    }

    @Test fun existingOrUnverifiedDataIsPreserved() = isolated {
        val session = File(dsh, "session").apply { writeText("不删除") }
        blocked()
        assertEquals("不删除", session.readText())
        check(session.delete() && dsh.delete())
        blocked()
        Files.createSymbolicLink(dsh.toPath(), File(base, "other").apply { check(mkdir()) }.toPath())
        blocked()
    }

    @Test fun onlyVerifiedIndependentRestoreWithMatchingTokenIsCompatible() = isolated {
        marker.writeText("verified-token")
        blocked()
        val prior = JSONObject().put("snapshot", "snapshot-1").put("token", "verified-token").put("baseOnly", true)
        for (phase in listOf("prepared", "switched")) {
            restore.writeText(prior.put("phase", phase).toString())
            blocked()
        }
        restore.writeText(prior.put("phase", "verified").put("baseOnly", false).toString())
        blocked()
        restore.writeText(prior.put("baseOnly", true).toString())
        marker.writeText("other")
        blocked()
        marker.writeText("verified-token")
        assertEquals(Outcome.FIRST_INSTALL, recover())
        assertEquals(prior.toString(), restore.readText())
        assertEquals("verified-token", marker.readText())
    }

    @Test fun unsettledJournalsAndRedirectedTemporaryMetadataRemainUntouched() = isolated {
        for (name in listOf("restore-transaction.new", "restore-transaction.bak",
            "update-transaction.bak")) {
            val file = File(state, name).apply { writeText("保留") }
            blocked()
            assertEquals("保留", file.readText())
            check(file.delete())
        }
        Files.createSymbolicLink(pending.toPath(), home.toPath())
        blocked()
        assertTrue(Files.isSymbolicLink(pending.toPath()))
        assertEquals("其他助手配置", home.readText())
    }

    @Test fun activeLeaseAndPendingComponentRecoveryBlockEveryWrite() = isolated {
        pending.writeText("尚未提交")
        leases.acquire(root, RuntimeWriter("PROOT")).use { blocked() }
        assertThrows(IllegalStateException::class.java) { changes.recover({ true }) {} }
        blocked()
        assertEquals("尚未提交", pending.readText())
        changes.recover({ false }) {}
        assertEquals(Outcome.FIRST_INSTALL, recover())
    }

    @Test fun differentIntentPublishedBeforeExclusiveLeaseIsNeverConsumed() = isolated {
        pending.writeText("保留")
        val other = intent().put("candidate", "2.2.2").toString()
        val gate = RuntimeChanges(leases, root) { update.writeText(other) }
        assertThrows(IllegalStateException::class.java) { recover(gate) }
        assertEquals(other, update.readText())
        assertEquals("保留", pending.readText())
    }

    @Test fun rechecksInstallationInsideLease() = isolated {
        val gate = RuntimeChanges(leases, root) { installed.writeText("已提交") }
        assertEquals(Outcome.SWITCHING, recover(gate))
        assertTrue(update.exists())
        assertEquals("已提交", installed.readText())
    }

    @Test fun committedStagingBackupWinsOverTruncatedOrCompleteUncommittedSwitch() {
        for (old in listOf(false, true)) for (partial in listOf(false, true)) isolated {
            if (old) installed.writeText("旧清单")
            val unpublished = if (partial) "{" else intent().toString()
            update.writeText(unpublished)
            backup.writeText(staging())
            draft.writeText("未完成的新写入")
            settle()
            assertEquals(staging(), SnapshotFormat.stateText(state, SnapshotFormat.UPDATE))
            assertEquals(setOf(unpublished, "未完成的新写入"), isolatedWrites())
            assertEquals(Outcome.STAGING, recover())
            assertNull(SnapshotFormat.stateText(state, SnapshotFormat.UPDATE))
            assertEquals(Outcome.NONE, recover())
            if (old) assertEquals("旧清单", installed.readText()) else assertFalse(installed.exists())
        }
    }

    @Test fun uncommittedWriteAloneNeverSelectsAnIntentOrAnInstallation() {
        for (old in listOf(false, true)) for (kind in listOf("partial", "staging", "switching")) isolated {
            if (old) installed.writeText("旧清单")
            val text = when (kind) { "partial" -> "{"; "staging" -> staging(); else -> intent().toString() }
            check(update.delete())
            draft.writeText(text)
            pending.writeText("无主清单")
            assertEquals(Outcome.NONE, recover())
            assertNull(SnapshotFormat.stateText(state, SnapshotFormat.UPDATE))
            assertEquals(setOf(text), isolatedWrites())
            assertEquals("无主清单", pending.readText())
            if (old) assertEquals("旧清单", installed.readText()) else assertFalse(installed.exists())
        }
    }

    @Test fun switchingBackupRemainsAvailableForStartupVerificationOrSnapshotRestore() {
        for (kind in listOf("legacy", "snapshot", "first")) isolated {
            val committed = when (kind) {
                "legacy" -> legacy()
                "snapshot" -> legacy().put("snapshot", "snapshot-12")
                else -> intent()
            }.toString()
            installed.writeText(JSONObject().put("dsh", version).put("ready", true).toString())
            val before = installed.readText()
            pending.writeText("已有草稿")
            backup.writeText(committed)
            update.writeText(staging())
            assertEquals(Outcome.SWITCHING, recover())
            assertEquals(committed, SnapshotFormat.stateText(state, SnapshotFormat.UPDATE))
            assertEquals(Outcome.SWITCHING, recover())
            assertEquals(before, installed.readText())
            assertEquals("已有草稿", pending.readText())
            if (kind == "snapshot") SnapshotFormat.checkUpdate(state, "snapshot-12", baseOnly = false)
        }
    }

    @Test fun settleBeforeDataRestoreMakesOnlyTheCommittedMatchingSnapshotAvailable() = isolated {
        val selected = "snapshot-17"
        val committed = legacy().put("snapshot", selected).toString()
        backup.writeText(committed)
        update.writeText(legacy().put("snapshot", "snapshot-18").toString())
        restore.writeText(JSONObject().put("phase", "prepared").put("token", "test")
            .put("snapshot", selected).put("baseOnly", false).toString())
        settle()
        SnapshotFormat.checkUpdate(state, selected, baseOnly = false)
        assertThrows(IllegalStateException::class.java) {
            SnapshotFormat.checkUpdate(state, "snapshot-18", baseOnly = false)
        }
        assertEquals(Outcome.SWITCHING, recover())
        assertEquals(committed, update.readText())
        // 若实际恢复完成后已消费匹配日志，更新恢复阶段不应再以旧副本覆盖结论。
        check(update.delete())
        assertEquals(Outcome.NONE, recover())
    }

    @Test fun switchingPrimaryIsPreservedEvenWhenNewContainsACompleteStagingRecord() = isolated {
        val committed = legacy().toString()
        update.writeText(committed)
        draft.writeText(staging())
        assertEquals(Outcome.SWITCHING, recover())
        assertEquals(committed, update.readText())
        assertEquals(setOf(staging()), isolatedWrites())
    }

    @Test fun firstSwitchInBackupStillRequiresAnEmptyDataDirectory() = isolated {
        val committed = intent().toString()
        backup.writeText(committed)
        check(update.delete())
        val session = File(dsh, "session").apply { writeText("保留") }
        settle()
        blocked()
        assertEquals(committed, update.readText())
        assertEquals("保留", session.readText())
        check(session.delete())
        assertEquals(Outcome.FIRST_INSTALL, recover())
    }

    @Test fun malformedCommittedRecordNeverFallsBackToOtherFiles() {
        for (old in listOf(false, true)) isolated {
            installed.writeText("旧清单")
            draft.writeText(intent().toString())
            val committed = if (old) backup else update
            for (bad in listOf("{", legacy().put("snapshot", "../snapshot-1").toString(),
                legacy().put("phase", "staging").put("snapshot", "snapshot-1").toString(),
                legacy().put("phase", JSONObject.NULL).toString(), legacy().put("phase", "unknown").toString(),
                legacy().put("candidate", "").toString(), staging() + "bad")) {
                committed.writeText(bad)
                blocked()
                assertEquals(bad, committed.readText())
                assertEquals(intent().toString(), draft.readText())
                assertEquals("旧清单", installed.readText())
                assertTrue(isolatedWrites().isEmpty())
            }
        }
    }

    @Test fun redirectedUpdateFilesAreRejectedBeforeReadingOrReplacingAnything() {
        for (suffix in listOf("", ".new", ".bak")) isolated {
            installed.writeText("已提交")
            if (suffix.isEmpty()) check(update.delete())
            val target = File(base, "outside").apply { writeText(staging()) }
            val link = File(update.path + suffix)
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertThrows(IllegalStateException::class.java) { recover() }
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertEquals(staging(), target.readText())
            assertEquals("已提交", installed.readText())
        }
    }

    @Test fun stagingCannotMaskAnUnfinishedDataRestore() = isolated {
        backup.writeText(staging())
        restore.writeText(JSONObject().put("phase", "prepared").put("token", "test")
            .put("snapshot", "snapshot-1").toString())
        settle()
        blocked()
        assertEquals(staging(), update.readText())
        assertEquals("prepared", SnapshotFormat.journal(state)?.opt("phase"))
    }

    @Test fun evenStagingAndSidecarCleanupRequireAnExclusiveLease() = isolated {
        installed.writeText("已提交")
        update.writeText(staging())
        leases.acquire(root, RuntimeWriter("PROOT")).use {
            blocked()
            backup.writeText(staging())
            draft.writeText(intent().toString())
            blocked()
            assertEquals(staging(), backup.readText())
            assertEquals(intent().toString(), draft.readText())
        }
        assertEquals(Outcome.STAGING, recover())
        assertEquals("已提交", installed.readText())
        assertNull(SnapshotFormat.stateText(state, SnapshotFormat.UPDATE))
    }
}
