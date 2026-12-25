package com.tanuki.runtime

import org.junit.Assert.*
import org.junit.Test

class DshUpdateGuardTest {
    @Test fun checkingAndStagingCannotReleaseOrTemporarilyHideEitherGuard() {
        for (guard in listOf(UpdateState.RECOVERY_REQUIRED, UpdateState.RESTORED_PENDING_CHECK)) {
            val before = Snapshot(environment = EnvironmentState.READY, update = guard)
            for (first in listOf(UpdateState.CHECKING, UpdateState.STAGING, UpdateState.TESTING)) {
                val busy = before.versionStep(first)
                assertEquals(guard, busy.update)
                assertTrue(busy.operationActive)
                assertFalse(busy.permitsLocalClient(ComponentInventory(), false))
                for (last in listOf(UpdateState.AVAILABLE, UpdateState.CURRENT, UpdateState.UNCHECKED,
                    UpdateState.CHECK_FAILED, UpdateState.FAILED)) {
                    val idle = busy.versionStep(last)
                    assertEquals(before, idle)
                    assertFalse(idle.operationActive)
                    assertFalse(idle.permitsLocalClient(ComponentInventory(), false))
                }
            }
        }
    }

    @Test fun unguardedQueriesReportCompletionAndRespectIndependentOperationOwnership() {
        val a = Snapshot(operation = "initialize").versionStep(UpdateState.CHECKING)
        assertEquals(UpdateState.CHECKING, a.update)
        val b = a.versionStep(UpdateState.CURRENT)
        assertEquals(Snapshot(update = UpdateState.CURRENT, operation = "initialize"), b)
        assertTrue(b.operationActive)
        val changed = a.copy(update = UpdateState.RESTORED_PENDING_CHECK).versionStep(UpdateState.CHECK_FAILED)
        assertEquals(UpdateState.RESTORED_PENDING_CHECK, changed.update)
        assertEquals("initialize", changed.operation)
    }
}
