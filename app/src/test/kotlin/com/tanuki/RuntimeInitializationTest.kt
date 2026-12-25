package com.tanuki

import com.tanuki.runtime.RuntimeInitialization
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class RuntimeInitializationTest {
    @Test fun backgroundRecoveryDoesNotBlockCallerAndKeepsWritesBehindBarrier() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        val entered = CompletableDeferred<Thread>()
        val release = CompletableDeferred<Unit>()
        val caller = Thread.currentThread()
        val barrier = RuntimeInitialization(scope, mutex, true, {
            entered.complete(Thread.currentThread())
            release.await()
        }, { throw AssertionError(it) })
        try {
            assertNotSame(caller, withTimeout(2000) { entered.await() })
            assertTrue(mutex.isLocked)
            assertFalse(barrier.isComplete)
            val waiter = async { barrier.await(); assertFalse(mutex.isLocked); "ready" }
            assertFalse(waiter.isCompleted)
            release.complete(Unit)
            assertEquals("ready", withTimeout(2000) { waiter.await() })
            assertTrue(barrier.isComplete)
            assertFalse(mutex.isLocked)
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun workspaceRecoveryKeepsOneLockUntilEveryWaiterCanProceed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        val restoring = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cleaned = false
        val barrier = RuntimeInitialization(scope, mutex, true, {
            // 模拟元数据已读完，项目导入恢复还在等待工作区测量锁。
            restoring.complete(Unit)
            release.await()
            cleaned = true
        }, { throw AssertionError(it) })
        try {
            withTimeout(2000) { restoring.await() }
            val waiters = List(2) { async(start = CoroutineStart.UNDISPATCHED) {
                barrier.await()
                assertTrue(cleaned)
                assertFalse(mutex.isLocked)
            } }
            assertTrue(waiters.none { it.isCompleted })
            assertFalse(mutex.tryLock())
            release.complete(Unit)
            withTimeout(2000) { waiters.awaitAll() }
            // 后续真实操作仍可独占，重新等待初始化不会越权解锁。
            assertTrue(mutex.tryLock())
            try {
                barrier.await()
                assertTrue(mutex.isLocked)
            } finally { mutex.unlock() }
        } finally { release.complete(Unit); scope.cancel() }
    }

    @Test fun recoveryFailureIsSharedAndUnlocksWithoutPretendingReady() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        val failure = IOException("synthetic journal failure")
        val reported = CompletableDeferred<Throwable>()
        val barrier = RuntimeInitialization(scope, mutex, true, { throw failure }, { reported.complete(it) })
        try {
            repeat(2) {
                try { withTimeout(2000) { barrier.await() }; fail("recovery failure ignored") }
                catch (error: IOException) {
                    assertEquals(failure.message, error.message)
                    assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
                }
            }
            assertSame(failure, reported.await())
            assertFalse(mutex.isLocked)
        } finally { scope.cancel() }
    }

    @Test fun cancelledScopeBeforeDispatchCannotLeaveEnvironmentLocked() = runBlocking {
        val parent = SupervisorJob().also { it.cancel() }
        val scope = CoroutineScope(parent + Dispatchers.IO)
        val mutex = Mutex()
        val barrier = RuntimeInitialization(scope, mutex, true, { fail("cancelled scope ran recovery") }, { })
        try { withTimeout(2000) { barrier.await() }; fail("cancelled recovery accepted") }
        catch (_: CancellationException) { }
        assertFalse(mutex.isLocked)
    }

    @Test fun cancellationDuringImportDoesNotReportReadyOrDamage() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        val entered = CompletableDeferred<Unit>()
        val reported = CompletableDeferred<Throwable>()
        val barrier = RuntimeInitialization(scope, mutex, true, {
            entered.complete(Unit)
            awaitCancellation()
        }, { reported.complete(it) })
        try { withTimeout(2000) { entered.await() } }
        finally { scope.cancel() }
        withTimeout(2000) {
            try { barrier.await(); fail("cancelled recovery accepted") }
            catch (_: CancellationException) { ensureActive() }
        }
        assertFalse(barrier.succeeded)
        assertFalse(reported.isCompleted)
        assertFalse(mutex.isLocked)
    }

    @Test fun synchronousFailureIsPropagatedAfterUnlock() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        try {
            RuntimeInitialization(scope, mutex, false, { throw IOException("fixture") }, { fail() })
            fail("synchronous recovery failure ignored")
        } catch (error: IOException) {
            assertEquals("fixture", error.message)
            assertFalse(mutex.isLocked)
        } finally { scope.cancel() }
    }

    @Test fun synchronousFixtureModePreservesImmediateRecoverySemantics() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mutex = Mutex()
        var recovered = false
        val caller = Thread.currentThread()
        val barrier = RuntimeInitialization(scope, mutex, false, {
            assertNotSame(caller, Thread.currentThread())
            assertTrue(mutex.isLocked)
            recovered = true
        }, { fail("fixture unexpectedly failed") })
        try {
            assertTrue(recovered)
            assertTrue(barrier.isComplete)
            barrier.await()
            assertFalse(mutex.isLocked)
        } finally { scope.cancel() }
    }
}
