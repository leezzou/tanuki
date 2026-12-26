package com.tanuki.runtime

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class OperationBatchesTest {
    @Test fun staleActionCannotCancelNewTaskEvenWhenStageAndTimingAreIdentical() {
        val owner = OperationBatches()
        val prior = Job()
        val first = owner.register(prior)
        val old = Snapshot(operation = "initialize", operationBatch = first)
        prior.complete()
        val next = Job()
        val second = owner.register(next)
        val fresh = old.copy(operationBatch = second)
        assertFalse(owner.cancel(first, fresh))
        assertFalse(owner.cancel(first, old))
        assertTrue(next.isActive)
        assertTrue(owner.cancel(second, fresh.copy(bytes = 18)))
        assertTrue(next.isCancelled)
        assertFalse(owner.cancel(second, fresh))
    }

    @Test fun simultaneousVersionQueryAndComponentTaskHaveSeparateOwners() {
        val owner = OperationBatches()
        val install = Job()
        val check = Job()
        val setup = owner.register(install)
        val query = owner.register(check)
        val state = Snapshot(operation = "component-node-install", operationBatch = setup,
            versionActivity = UpdateState.CHECKING, updateBatch = query)
        assertFalse(owner.cancel(query, state))
        assertTrue(owner.cancel(setup, state))
        assertTrue(install.isCancelled)
        assertTrue(check.isActive)
        assertTrue(owner.cancel(query, state.copy(operation = null)))
        assertTrue(check.isCancelled)
    }

    @Test fun cancellationAndCommitCannotBothWinAfterBackupOrFirstInstall() {
        for (step in listOf(UpdateState.BACKUP, UpdateState.TESTING)) {
            for (cancelFirst in listOf(true, false)) {
                val owner = OperationBatches()
                val job = Job()
                val id = owner.register(job)
                val screen = Snapshot(update = step, updateBatch = id)
                val ready = CountDownLatch(1)
                val proceed = CountDownLatch(1)
                val committed = FutureTask {
                    ready.countDown()
                    check(proceed.await(5, TimeUnit.SECONDS))
                    try {
                        owner.beginCommit(id, job)
                        true
                    } catch (_: CancellationException) {
                        false
                    }
                }
                Thread(committed).start()
                try {
                    assertTrue(ready.await(5, TimeUnit.SECONDS))
                    if (cancelFirst) assertTrue(owner.cancel(id, screen))
                } finally {
                    proceed.countDown()
                }
                assertEquals(!cancelFirst, committed.get(5, TimeUnit.SECONDS))
                // 模拟旧画面的松手，状态仍显示 TESTING 或 BACKUP。
                assertFalse(owner.cancel(id, screen))
                assertEquals(cancelFirst, job.isCancelled)
                job.complete()
            }
        }
    }

    @Test fun unrelatedOrAlreadyCancelledJobCannotCommit() {
        val owner = OperationBatches()
        val job = Job()
        val other = Job()
        val id = owner.register(job)
        assertThrows(CancellationException::class.java) { owner.beginCommit(id, other) }
        assertTrue(job.isActive)
        other.cancel()
        job.cancel()
        assertThrows(CancellationException::class.java) { owner.beginCommit(id, job) }
    }

    @Test fun staleOrUnsafeButtonsNeverReachCriticalUpdates() {
        val owner = OperationBatches()
        val job = Job()
        val batch = owner.register(job)
        val state = Snapshot(update = UpdateState.STAGING, updateBatch = batch)
        assertFalse(owner.cancel(0, state))
        assertFalse(owner.cancel(batch, state.copy(service = ServiceState.STARTING)))
        assertFalse(owner.cancel(batch, state.copy(service = ServiceState.STOPPING)))
        assertFalse(owner.cancel(batch, state.copy(update = UpdateState.SWITCHING)))
        assertFalse(owner.cancel(batch, state.copy(update = UpdateState.RESTORING)))
        assertFalse(owner.cancel(batch, state.copy(update = UpdateState.SUCCESS)))
        assertTrue(job.isActive)
        assertTrue(owner.cancel(batch, state))
        assertTrue(job.isCancelled)
    }
}
