package com.tanuki.runtime

import com.tanuki.storage.WorkspaceIoGate
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceWriteLeaseTest {
    @get:Rule val directory = TemporaryFolder()
    private val root get() = File(directory.root, "runtime/ubuntu").absolutePath
    private val leases = FilesystemLeases(RuntimeLock::acquire)
    private val mutation = Mutex()
    private val gate get() = WorkspaceIoGate(mutation, { leases.reserveTransition(root) }) {}

    /** 用第二个进程检验真实文件锁，避免同进程重复打开和关闭文件意外释放原锁。 */
    private fun holder(slot: Int, expected: String, action: () -> Unit = {}) {
        val path = listOf(RuntimeLeaseHolder::class.java, Unit::class.java).map {
            File(requireNotNull(it.protectionDomain?.codeSource).location.toURI())
        }.distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Xmx24m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=1",
            "-cp", path, RuntimeLeaseHolder::class.java.name,
            RuntimeLock.path(root).absolutePath, slot.toString(), "read",
        ).start()
        try {
            val output = process.inputStream.bufferedReader()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!output.ready() && process.isAlive && System.nanoTime() < until) Thread.sleep(10)
            assertTrue("未收到持锁进程的回应", output.ready())
            assertEquals(expected, output.readLine())
            action()
        } finally {
            process.outputStream.close()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            process.inputStream.close()
            process.errorStream.close()
            assertEquals(0, process.exitValue())
        }
    }

    @Test fun survivingSupervisorBlocksOnlyModificationAcrossAllSlots() {
        for (slot in 0..2) {
            holder(slot, "held") {
                runBlocking {
                    assertEquals(1, gate.withAccess(false) { 1 })
                    val failure = runCatching { gate.withAccess(true) { fail("仍有上个客体") } }
                    assertTrue(failure.exceptionOrNull() is IllegalStateException)
                    assertFalse(mutation.isLocked)
                }
            }
            runBlocking { gate.withAccess(true) { assertTrue(mutation.isLocked) } }
        }
    }

    @Test fun leaseCoversSuspensionAndRollbackUntilCancellationCleanupFinishes(): Unit = runBlocking {
        var cleaned = false
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.withAccess(true) {
                try { awaitCancellation() }
                finally {
                    assertTrue(mutation.isLocked)
                    assertThrows(IllegalStateException::class.java) { leases.acquire(root, RuntimeWriter("DIRECT")) }
                    cleaned = true
                }
            }
        }
        try {
            for (slot in 0..2) holder(slot, "busy")
            assertThrows(IllegalStateException::class.java) { leases.transition(root) { fail() } }
            assertThrows(IllegalStateException::class.java) { leases.exclusive(root) { fail() } }
        } finally { task.cancelAndJoin() }
        assertTrue(cleaned)
        assertFalse(mutation.isLocked)
        holder(0, "held")
        leases.acquire(root, RuntimeWriter(RootLaunch.COMPAT, RuntimeSupervisor.privileged(1))).close()
    }

    @Test fun noSecondDescriptorUnderLiveLeaseAndLateCloseCannotAffectNewWriter(): Unit = runBlocking {
        var opens = 0
        var closes = 0
        val tracker = FilesystemLeases { _, _ ->
            opens++
            Closeable { closes++ }
        }
        val write = WorkspaceIoGate(mutation, { tracker.reserveTransition(root) }) {}
        tracker.acquire(root, RuntimeWriter("TAWCROOT")).use {
            assertTrue(runCatching { write.withAccess(true) { fail() } }.exceptionOrNull() is IllegalStateException)
            assertEquals(1, opens)
            assertEquals(0, closes)
        }
        val previous = tracker.reserveTransition(root)
        previous.close()
        tracker.reserveTransition(root).use {
            previous.close()
            assertThrows(IllegalStateException::class.java) { tracker.acquire(root, RuntimeWriter("DIRECT")) }
        }
        assertEquals(3, opens)
        assertEquals(3, closes)
    }

    @Test fun acquisitionBodyAndCloseErrorsReleaseBothLocksWithoutRetry(): Unit = runBlocking {
        var openError = true
        var closeError = false
        var writes = 0
        val tracker = FilesystemLeases { _, _ ->
            if (openError) throw IOException("获取失败")
            Closeable { if (closeError) throw IOException("释放失败") }
        }
        val write = WorkspaceIoGate(mutation, { tracker.reserveTransition(root) }) {}
        suspend fun expectFailure(message: String) {
            val failure = runCatching {
                write.withAccess(true) {
                    writes++
                    if (!closeError) throw IOException("写入失败")
                }
            }.exceptionOrNull()
            assertEquals(message, failure?.message)
            assertFalse(mutation.isLocked)
        }
        expectFailure("获取失败")
        openError = false
        expectFailure("写入失败")
        closeError = true
        expectFailure("释放失败")
        closeError = false
        write.withAccess(true) { writes++ }
        assertEquals(3, writes)
    }

    @Test fun cancellationDuringAcquisitionNeverEntersWriteAndReleasesImmediately(): Unit = runBlocking {
        var closed = false
        var written = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            val tracker = FilesystemLeases { _, _ ->
                cancel()
                Closeable { closed = true }
            }
            WorkspaceIoGate(mutation, { tracker.reserveTransition(root) }) {}
                .withAccess(true) { written = true }
        }.join()
        assertTrue(closed)
        assertFalse(written)
        assertFalse(mutation.isLocked)
    }
}
