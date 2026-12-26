package com.tanuki

import com.tanuki.runtime.DshStartKind
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.StartupOutcome
import com.tanuki.runtime.StartupStage
import com.tanuki.runtime.StartupTrace
import com.tanuki.runtime.UpdateState
import com.tanuki.runtime.verifiesDshSwitch
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.RuntimeFailurePolicy
import com.tanuki.runtime.RuntimeRecoveryState
import com.tanuki.runtime.withStartAdmission
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RuntimeStartAdmissionTest {
    @Test fun switchRequiresTheReadyReceiptForTheSameAttempt() {
        val trace = StartupTrace(9, { 17L }) { }
        trace.phase(StartupStage.HTTP)
        val running = Snapshot(service = ServiceState.RUNNING, webHealthy = true, update = UpdateState.SWITCHING)
        assertFalse(running.verifiesDshSwitch(9))
        assertFalse(running.copy(startup = trace.snapshot()).verifiesDshSwitch(9))
        trace.phase(StartupStage.READY)
        assertFalse(running.copy(startup = trace.snapshot()).verifiesDshSwitch(9))
        trace.finish(StartupOutcome.READY)
        val ready = running.copy(startup = trace.snapshot())
        assertTrue(ready.verifiesDshSwitch(9))
        assertTrue(ready.copy(update = UpdateState.TESTING).verifiesDshSwitch(9))
        assertFalse(ready.copy(update = UpdateState.RECOVERY_REQUIRED).verifiesDshSwitch(9))
        assertFalse(ready.verifiesDshSwitch(8))
        assertFalse(ready.copy(service = ServiceState.STOPPING).verifiesDshSwitch(9))
        assertFalse(ready.copy(webHealthy = false).verifiesDshSwitch(9))
    }

    @Test fun stopAfterWaitConditionBeforeAdmissionRejectsAllOldRequests() = runBlocking {
        for (origin in listOf("manual-after-recovery", "early-service-request", "automatic-retry", "update-install", "update-resume")) {
            val owner = Any()
            var generation = 0L
            var stopping = false
            var starts = 0
            val expected = synchronized(owner) { generation }
            val checked = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val request = async(Dispatchers.Default) {
                assertTrue(synchronized(owner) { generation == expected && !stopping })
                checked.complete(Unit)
                resume.await()
                withStartAdmission(owner, expected, { generation }, { stopping }) { starts++ }
            }
            withTimeout(2000) { checked.await() }
            synchronized(owner) {
                stopping = true
                generation++
                stopping = false
            }
            resume.complete(Unit)
            withTimeout(2000) { request.await() }
            assertEquals(origin, 0, starts)
        }
    }

    @Test fun admissionAndStopShareOneLockRatherThanRecheckingThenCallingOutside() {
        val owner = Any()
        var generation = 0L
        var running = false
        val entered = CountDownLatch(1)
        val stopAttempted = CountDownLatch(1)
        val allowAdmissionToFinish = CountDownLatch(1)
        val starter = Thread {
            withStartAdmission(owner, 0, { generation }, { false }) {
                entered.countDown()
                check(allowAdmissionToFinish.await(2, TimeUnit.SECONDS))
                running = true
            }
        }
        val stopper = Thread {
            stopAttempted.countDown()
            synchronized(owner) { generation++; running = false }
        }
        val threadFailure = AtomicReference<Throwable?>()
        val handler = Thread.UncaughtExceptionHandler { _, error -> threadFailure.compareAndSet(null, error) }
        starter.uncaughtExceptionHandler = handler
        stopper.uncaughtExceptionHandler = handler
        starter.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            stopper.start()
            assertTrue(stopAttempted.await(2, TimeUnit.SECONDS))
        } finally { allowAdmissionToFinish.countDown() }
        starter.join(2000)
        stopper.join(2000)
        assertFalse(starter.isAlive)
        assertFalse(stopper.isAlive)
        assertNull(threadFailure.get())
        assertEquals(1L, generation)
        assertFalse(running)
    }

    @Test fun freshUserRequestAfterStopCanStartButStoppingRequestCannot() {
        val owner = Any()
        var starts = 0
        withStartAdmission(owner, 4, { 4 }, { true }) { starts++ }
        assertEquals(0, starts)
        withStartAdmission(owner, 4, { 4 }, { false }) { starts++ }
        assertEquals(1, starts)
    }

    @Test fun stoppedStartupNeverPreparesRecoveryRegardlessOfUserChoice() {
        val policy = RuntimeFailurePolicy()
        for (mode in RecoveryMode.values()) {
            val old = RuntimeRecoveryState(mode = mode, restartAttempts = 2, startupFailureStreak = 1,
                lastReadyAtMillis = 41, probationStartedAtMillis = 17)
            for (request in DshStartKind.values()) {
                assertNull(request.prepare(policy, old, stopped = true, nowMillis = 500))
            }
            assertEquals(policy.prepareManualStart(old, 500), DshStartKind.MANUAL.prepare(policy, old, false, 500))
            assertEquals(policy.prepareAutomaticStart(old, 500), DshStartKind.AUTOMATIC.prepare(policy, old, false, 500))
            assertEquals(policy.toProbation(old, 500), DshStartKind.TRIAL.prepare(policy, old, false, 500))
            assertEquals(policy.toSafeByUser(old, 500), DshStartKind.SAFE.prepare(policy, old, false, 500))
        }
    }
}
