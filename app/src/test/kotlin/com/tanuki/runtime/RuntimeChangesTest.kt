package com.tanuki.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 独立进程只持合成目录中一个字节的读锁，模拟宿主重启后仍在回收进程的监护者。 */
internal object RuntimeLeaseHolder {
    @JvmStatic fun main(args: Array<String>) {
        RandomAccessFile(args[0], "rw").use { file ->
            val shared = args[2] == "read"
            file.channel.tryLock(args[1].toLong(), 1L, shared).use { lock ->
                println(if (lock?.isShared == shared) "held" else "busy")
                if (lock != null) System.`in`.read()
            }
        }
    }
}

class RuntimeChangesTest {
    @get:Rule val directory = TemporaryFolder()
    private val leases = FilesystemLeases(RuntimeLock::acquire)
    private val root get() = File(directory.root, "runtime/ubuntu").absolutePath
    private val journal get() = File(directory.root, "component-transaction")
    private fun gate() = RuntimeChanges(leases, root) {}

    private fun holder(slot: Int, expected: String = "held", write: Boolean = false, block: () -> Unit = {}) {
        val jvm = File(System.getProperty("java.home"), "bin/java")
        val path = listOf(RuntimeLeaseHolder::class.java, Unit::class.java)
            .map { File(requireNotNull(it.protectionDomain?.codeSource).location.toURI()) }.distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(jvm.absolutePath, "-Xmx24m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=1",
            "-cp", path, RuntimeLeaseHolder::class.java.name,
            File(directory.root, ".runtime.lock").absolutePath, slot.toString(), if (write) "write" else "read")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val input = process.inputStream.bufferedReader()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!input.ready() && process.isAlive && System.nanoTime() < until) Thread.sleep(10)
            assertTrue("租约夹具没有响应", input.ready())
            assertEquals(expected, input.readLine())
            block()
        } finally {
            process.outputStream.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            process.inputStream.close()
            assertEquals(0, process.exitValue())
        }
    }

    @Test fun oldSupervisorBlocksRecoveryBeforeAnyRenameOrDeletionAndRetryReplaysFreshJournal() {
        val changes = gate()
        val live = File(root).apply { mkdirs() }.resolve("image")
        val previous = File(directory.root, "previous")
        val project = File(directory.root, "workspaces/project").apply { requireNotNull(parentFile).mkdirs(); writeText("keep") }
        fun recover() = changes.recover(journal::isFile) {
            check(journal.readText() == "switching")
            check(live.delete() && previous.renameTo(live) && journal.delete())
        }
        for (slot in listOf(1, 2)) {
            live.writeText("new")
            previous.writeText("old")
            journal.writeText("switching")
            holder(slot) {
                assertThrows(IllegalStateException::class.java) { recover() }
                assertTrue(changes.recoveryPending)
                assertThrows(IllegalStateException::class.java) { changes.requireReady() }
                assertEquals("switching", journal.readText())
                assertEquals("new", live.readText())
                assertEquals("old", previous.readText())
                assertEquals("keep", project.readText())
            }
            recover()
            changes.requireReady()
            assertEquals("old", live.readText())
            assertFalse(previous.exists() || journal.exists())
            assertEquals("keep", project.readText())
        }
    }

    @Test fun forcedStopMarksExistingGuardWithoutReleasingAnySharedByteLock() {
        val a = leases.acquire(root, "PROOT")
        leases.acquire(root, "PROOT").use {
            holder(0, "busy", write = true)
            a.withGuard { RuntimeLock.markUntracked(it,7) }
            holder(0, "busy", write = true)
            a.close()
            holder(0, "busy", write = true)
            a.withGuard { fail("不得使用已归还的租约") }
        }
        holder(0, write = true)
        assertThrows(UntrackedRuntimeChildren::class.java) { gate().commit { fail("不能替换仍有写入风险的系统") } }
        assertThrows(UntrackedRuntimeChildren::class.java) { leases.acquire(root, "DIRECT") }
        // 关闭应用、拒绝读取启动计数、计数回退和同次启动均不能解除保护。
        for (epoch in listOf(-1, 7, 6)) {
            RuntimeLock.reconcile(root,epoch)
            assertThrows(UntrackedRuntimeChildren::class.java) { gate().commit {} }
        }
        // 模拟不完整的写入。不能只凭之前的偏好记录解除本轮的标记。
        RuntimeLock.path(root).writeBytes(ByteArray(15))
        RuntimeLock.reconcile(root,8)
        assertThrows(UntrackedRuntimeChildren::class.java) { gate().commit {} }
        RuntimeLock.reconcile(root,8)
        assertThrows(UntrackedRuntimeChildren::class.java) { gate().commit {} }
        RuntimeLock.reconcile(root,9)
        gate().commit { RuntimeLock.requireTracked(root) }
    }

    @Test fun bootRecoveryCannotClearAnotherHoldersUncertainty() {
        leases.acquire(root, "PROOT").use { it.withGuard { guard -> RuntimeLock.markUntracked(guard,13) } }
        holder(1) {
            assertThrows(IllegalStateException::class.java) { RuntimeLock.reconcile(root,14) }
            assertEquals(16L, RuntimeLock.path(root).length())
        }
        RuntimeLock.reconcile(root,14)
        assertEquals(0L, RuntimeLock.path(root).length())
    }

    @Test fun capabilityMarkerIsBoundToBootAndNeverBlocksOrdinaryTasks() {
        val file = RuntimeLock.path(root)
        file.writeBytes(java.nio.ByteBuffer.allocate(8).putInt(12).putInt(12.inv()).array())
        RuntimeLock.reconcile(root,12)
        leases.acquire(root, "PROOT").close()
        gate().commit { assertThrows(UntrackedRuntimeChildren::class.java) { RuntimeLock.requireTracked(root) } }
        RuntimeLock.reconcile(root,13)
        gate().commit { RuntimeLock.requireTracked(root) }
    }

    @Test fun unverifiedGuestBlocksOnlyAssistedEditsAndDoesNotDropTheExclusiveLock() {
        val changes = gate()
        changes.commit {
            RuntimeLock.requireTracked(root)
            holder(0, "busy")
        }
        File(directory.root, ".runtime.lock").writeBytes(byteArrayOf(1))
        changes.commit {
            assertThrows(UntrackedRuntimeChildren::class.java) { RuntimeLock.requireTracked(root) }
            holder(0, "busy")
        }
        leases.acquire(root, "PROOT").use { assertTrue(File(directory.root, ".runtime.lock").length() == 1L) }
    }

    @Test fun activeDirectoryChangeBlocksBothAnExternalWriterAndLocalGuestEvenAfterEarlierIdleCheck() {
        val changes = gate()
        changes.commit {}
        holder(1) {
            assertThrows(IllegalStateException::class.java) { changes.commit { fail("锁冲突时不应写入") } }
        }
        changes.commit {
            holder(2, "busy")
            assertThrows(IllegalStateException::class.java) { leases.acquire(root, "PROOT") }
        }
        leases.acquire(root, "PROOT").use {
            changes.recover({ false }) { fail("无日志时不应触发恢复") }
            assertThrows(IllegalStateException::class.java) { changes.commit { fail("普通进程占用时不应删除") } }
        }
        changes.commit {}
    }

    @Test fun installChecksCanAcquireGuestLeaseBetweenTwoExclusiveChanges() = runBlocking {
        val changes = gate()
        fun cannotLaunch() = assertThrows(IllegalStateException::class.java) { leases.acquire(root, "PROOT") }
        val steps = mutableListOf<String>()
        changes.replace(
            retain = { cannotLaunch(); steps.add("retain") },
            install = {
                leases.acquire(root, "PROOT").use { steps.add("guest") }
                changes.commit { cannotLaunch(); steps.add("rename") }
            },
            finish = { cannotLaunch(); steps.add("finish") },
            rollback = { fail("不应回滚") },
        )
        assertEquals(listOf("retain", "guest", "rename", "finish"), steps)
        assertEquals(0, leases.count(root))
    }

    @Test fun failedOrCancelledCandidateRestoresWithoutRelockingAnActiveWrite() = runBlocking {
        val changes = gate()
        for (cancel in listOf(true, false)) {
            val job = launch {
                try {
                    changes.replace(
                        retain = { journal.writeText("pending") },
                        install = {
                            leases.acquire(root, "PROOT").use { check(journal.isFile) }
                            if (cancel) currentCoroutineContext().job.cancel() else error("guest failed")
                        },
                        finish = { fail("失败的候选不能提交") },
                        rollback = {
                            changes.recover(journal::isFile) {
                                assertEquals("pending", journal.readText())
                                check(journal.delete())
                            }
                        },
                    )
                    fail("失败不应吞掉")
                } catch (e: CancellationException) { throw e }
                catch (e: IllegalStateException) { assertEquals("guest failed", e.message) }
            }
            job.join()
            assertEquals(cancel, job.isCancelled)
            assertFalse(journal.exists())
            changes.requireReady()
        }
    }

    @Test fun interruptedRemovalBlocksNewWorkUntilTheJournalIsConsumed() {
        val changes = gate()
        assertThrows(IllegalStateException::class.java) {
            changes.finishJournal(journal::isFile) {
                journal.writeText("committed")
                error("删除中断")
            }
        }
        assertTrue(changes.recoveryPending)
        assertThrows(IllegalStateException::class.java) { changes.requireReady() }
        assertThrows(IllegalStateException::class.java) { changes.recover(journal::isFile) { } }
        assertTrue(changes.recoveryPending)
        changes.recover(journal::isFile) { check(journal.delete()) }
        changes.requireReady()
    }

    @Test fun removedJournalCannotBeReplayedFromAStaleRead() {
        journal.writeText("pending")
        val changes = RuntimeChanges(leases, root) { check(journal.delete()) }
        changes.recover(journal::isFile) { fail("锁外的旧日志不能重放") }
        changes.requireReady()
    }

    @Test fun approvedEditRequiresItsOwnMutexAnIdleGuestAndNoTransfers() {
        val changes = gate()
        val transfers = FileTransfers { 100L }
        val mutation = Mutex()
        val owner = Any()
        var busy = false
        fun rejected() = assertThrows(IllegalStateException::class.java) {
            changes.withProjectEdit(owner, mutation, transfers, { !busy }) { fail("文件不应被修改") }
        }
        rejected()
        val other = Any()
        check(mutation.tryLock(other))
        rejected()
        mutation.unlock(other)
        check(mutation.tryLock(owner))
        try {
            busy = true
            rejected()
            busy = false
            val id = transfers.begin("fixture")
            try { rejected() } finally { transfers.finish(id) }
            leases.acquire(root, "PROOT").use { rejected() }
            holder(2) { rejected() }
            assertThrows(IllegalStateException::class.java) {
                changes.withProjectEdit(owner, mutation, transfers, { true }) {
                    assertTrue(Thread.holdsLock(transfers))
                    assertNull(WorkspaceActivity().refusal(WorkspaceUse.EDIT))
                    assertThrows(IllegalStateException::class.java) { leases.acquire(root, "PROOT") }
                    assertThrows(IllegalStateException::class.java) { leases.acquire(root, "CHROOT") }
                    error("原件变化")
                }
            }
            leases.acquire(root, "PROOT").close()
            assertEquals("saved", changes.withProjectEdit(owner, mutation, transfers, { true }) { "saved" })
            assertTrue(mutation.holdsLock(owner))
        } finally { mutation.unlock(owner) }
        assertFalse(Thread.holdsLock(transfers))
        assertEquals(0, leases.count(root))
    }

    @Test fun oldGrantExpiryInvalidatesOnlyItsMatchingWorkspaceAndNormalSessionExitDoesNot() {
        val changes = gate()
        val grants = RootSession(changes::invalidateWorkspace)
        val initial = changes.workspaceGeneration.value
        val old = RootKernel(8179)
        grants.complete(old)
        val start = changes.workspaceGeneration.value
        assertTrue(start > initial)
        leases.acquire(root, "CHROOT").close()
        changes.commit {}
        assertEquals(start, changes.workspaceGeneration.value)
        grants.disable()
        assertTrue(changes.workspaceGeneration.value > start)
        grants.complete(RootKernel(8179))
        val fresh = changes.workspaceGeneration.value
        assertFalse(grants.lost(old))
        assertEquals(fresh, changes.workspaceGeneration.value)
        assertTrue(grants.lost())
        assertTrue(changes.workspaceGeneration.value > fresh)
    }

    @Test fun failedLockNeverRollsBackAnUnrelatedOperation() = runBlocking {
        val changes = gate()
        leases.acquire(root, "PROOT").use {
            val error = runCatching {
                changes.replace({ fail() }, { fail() }, { fail() }, { fail() })
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
        }
        assertEquals(0, leases.count(root))
    }
}
