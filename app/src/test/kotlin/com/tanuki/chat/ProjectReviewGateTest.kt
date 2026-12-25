package com.tanuki.chat

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ProjectReviewGateTest {
    @Test fun applyNeedsTheLatestPreviewForThisHostThreadAndDraft() {
        val gate = ProjectReviewGate()
        assertFalse(gate.matches("thread", "draft", null))
        val first = gate.issue("thread", "draft")
        assertTrue(gate.matches("thread", "draft", first))
        assertFalse(gate.matches("other", "draft", first))
        assertFalse(gate.matches("thread", "next", first))
        val next = gate.issue("thread", "draft")
        assertNotEquals(first, next)
        assertFalse(gate.matches("thread", "draft", first))
        assertTrue(gate.matches("thread", "draft", next))
        gate.invalidate()
        assertFalse(gate.matches("thread", "draft", next))
    }

    @Test fun switchWhileClosingCannotWriteInAFutureVisit(): Unit = runBlocking {
        val gate = ProjectReviewGate()
        var resumed = false
        val result = gate.apply({ gate.invalidate(); true }, { fail("失效草稿不可提交"); "applied" }, { resumed = true })
        assertEquals("draft_expired", result)
        assertTrue(resumed)
        assertFalse(gate.busy)
    }

    @Test fun duplicateClickDoesNotStartASecondPause(): Unit = runBlocking {
        val gate = ProjectReviewGate()
        val launch = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.apply({ launch.await(); true }, { active ->
                assertTrue(active())
                gate.invalidate()
                assertFalse(active())
                "draft_expired"
            }, {})
        }
        assertTrue(gate.busy)
        assertEquals("project_busy",gate.apply({ fail("不应二次暂停"); true },{ "applied" },{}))
        launch.complete(Unit)
        assertEquals("draft_expired",first.await())
        assertFalse(gate.busy)
    }

    @Test fun cancellationTimeoutAndExceptionRestoreWithoutRetrying(): Unit = runBlocking {
        val gate = ProjectReviewGate()
        var restored = 0
        var writes = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.apply({ awaitCancellation() }, { writes++; "applied" }, { restored++ })
        }
        job.cancelAndJoin()
        assertEquals("project_busy",gate.apply({false},{ writes++; "applied" },{ restored++ }))
        assertEquals(0,writes)
        assertTrue(runCatching { gate.apply({true},{ writes++; error("fixture") },{ restored++ }) }.isFailure)
        assertEquals(3,restored)
        assertEquals(1,writes)
        assertFalse(gate.busy)
        assertEquals("applied",gate.apply({true},{ writes++; "applied" },{ restored++ }))
        assertEquals(2,writes)
        assertEquals(4,restored)
    }
}
