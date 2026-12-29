// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import org.junit.Assert.*
import org.junit.Test

class TaskWatchTest {
    private class Fixture {
        var elapsed = 1_000L
        var counter = 0
        val requests = mutableListOf<String>()
        val released = mutableListOf<String>()
        val policy = TaskWatchPolicy(now = { elapsed }, issue = { "fixture-" + ++counter })
        val state get() = policy.state.value

        fun request(visible: Boolean = true): Boolean = policy.start(visible) { requests.add(it) }

        fun approve(ticket: String, permitted: Boolean = true): Boolean =
            policy.attach(ticket, permitted) { released.add(ticket) }

        fun start(): String {
            policy.refresh(true)
            assertTrue(request())
            return requests.last().also { assertTrue(approve(it)) }
        }
    }

    @Test fun startsDisabledAndPermissionChangesNeverStartAService() {
        val f = Fixture()
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
        assertFalse(f.request())
        f.policy.refresh(false)
        assertFalse(f.state.available)
        assertTrue(f.state.problem.isNotBlank())
        f.policy.refresh(true)
        assertTrue(f.state.available)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isEmpty())
        assertTrue(f.requests.isEmpty())
        assertFalse(f.policy.accepts(null))
        assertFalse(f.policy.accepts("stale"))
    }

    @Test fun backgroundAttemptsNeverDispatchEvenWithPermission() {
        val f = Fixture()
        f.policy.refresh(true)
        assertFalse(f.request(visible = false))
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
        assertTrue(f.state.problem.isNotBlank())
        assertTrue(f.requests.isEmpty())
        assertEquals(0, f.counter)
    }

    @Test fun notificationAndSystemPermissionChecksUseTheRealAndroidVersion() {
        assertTrue(watchAllowed(26, granted = false, app = true, channel = true))
        assertTrue(watchAllowed(32, granted = false, app = true, channel = true))
        assertFalse(watchAllowed(33, granted = false, app = true, channel = true))
        assertFalse(watchAllowed(36, granted = true, app = false, channel = true))
        assertFalse(watchAllowed(36, granted = true, app = true, channel = false))
        assertTrue(watchAllowed(36, granted = true, app = true, channel = true))
    }

    @Test fun dispatchIsNotActivationAndDuplicateRequestsDoNotStartAgain() {
        val f = Fixture()
        f.policy.refresh(true)
        assertTrue(f.request())
        assertTrue(f.state.starting)
        assertFalse(f.state.active)
        assertTrue(f.request())
        val ticket = f.requests.single()
        assertTrue(f.policy.accepts(ticket))
        assertFalse(f.approve("other"))
        assertFalse(f.state.active)
        assertTrue(f.approve(ticket))
        assertTrue(f.state.active)
        assertFalse(f.state.starting)
        assertFalse(f.policy.accepts(ticket))
        assertFalse(f.approve(ticket))
        assertTrue(f.request())
        assertEquals(1, f.requests.size)
        assertTrue(f.released.isEmpty())
        assertFalse(f.state.toString().contains(ticket))
    }

    @Test fun cancellationBeforeServiceCreationRejectsLateArrival() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val first = f.requests.single()
        f.policy.stop()
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
        assertFalse(f.policy.accepts(first))
        assertFalse(f.approve(first))
        val next = f.start()
        f.policy.destroyed(first)
        assertFalse(f.approve(first))
        assertTrue(f.state.active)
        assertTrue(f.policy.owns(next))
        assertTrue(f.released.isEmpty())
    }

    @Test fun onlyTheCurrentNotificationCanStopItsService() {
        val f = Fixture()
        val old = f.start()
        f.policy.stopFromNotification(null)
        f.policy.stopFromNotification("foreign")
        assertTrue(f.state.active)
        f.policy.stopFromNotification(old)
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
        assertTrue(f.state.problem.isEmpty())
        f.policy.stopFromNotification(old)
        f.policy.stop()
        assertEquals(listOf(old), f.released)
        val next = f.start()
        f.policy.stopFromNotification(old)
        f.policy.destroyed(old)
        f.policy.fail(old, false)
        assertTrue(f.policy.owns(next))
        assertTrue(f.state.available)
        f.policy.stop()
        assertEquals(listOf(old, next), f.released)
    }

    @Test fun systemTerminationAndProcessRecreationCannotRestartTheOldService() {
        val f = Fixture()
        val ticket = f.start()
        f.policy.destroyed(ticket)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isNotBlank())
        assertTrue(f.released.isEmpty())
        f.policy.refresh(true)
        assertFalse(f.state.active)
        assertEquals(1, f.requests.size)
        val restarted = Fixture()
        restarted.policy.refresh(true)
        assertFalse(restarted.approve(ticket))
        assertFalse(restarted.state.active)
        assertTrue(restarted.requests.isEmpty())
    }

    @Test fun lossOfPermissionStopsImmediatelyAndRestoringItDoesNotRearm() {
        val f = Fixture()
        val ticket = f.start()
        f.policy.refresh(false)
        assertEquals(listOf(ticket), f.released)
        assertFalse(f.state.available)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isNotBlank())
        f.policy.refresh(false)
        f.policy.refresh(true)
        assertEquals(listOf(ticket), f.released)
        assertTrue(f.state.available)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isEmpty())
        assertFalse(f.approve(ticket))
        assertEquals(1, f.requests.size)
    }

    @Test fun lossOfPermissionDuringLaunchCannotActivateTheService() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val ticket = f.requests.single()
        assertFalse(f.approve(ticket, permitted = false))
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
        assertFalse(f.state.available)
        f.policy.refresh(true)
        assertFalse(f.approve(ticket))
        assertTrue(f.released.isEmpty())
    }

    @Test fun rejectedStartAndForegroundFailuresDoNotLieAboutBeingActive() {
        val f = Fixture()
        f.policy.refresh(true)
        assertFalse(f.policy.start(true) { false })
        assertFalse(f.state.starting)
        assertFalse(f.state.active)
        assertFalse(f.policy.start(true) { throw SecurityException("private-example") })
        assertFalse(f.state.problem.contains("private-example"))
        assertTrue(f.state.problem.isNotBlank())
        assertTrue(f.request())
        val ticket = f.requests.single()
        f.policy.fail(ticket, true)
        assertTrue(f.state.available)
        assertFalse(f.state.starting)
        assertFalse(f.state.active)
        assertFalse(f.approve(ticket))
        assertTrue(f.state.problem.isNotBlank())
        f.start()
        assertTrue(f.state.problem.isEmpty())
    }

    @Test fun timeoutIsBoundToThePendingRequestEvenIfCallbacksAreDelayed() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val first = f.requests.single()
        f.elapsed += TaskWatchPolicy.START_LIMIT_MS
        assertFalse(f.policy.accepts(first))
        assertFalse(f.approve(first))
        assertFalse(f.state.starting)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isNotBlank())
        f.request()
        val second = f.requests.last()
        f.policy.expire(first)
        assertTrue(f.state.starting)
        f.elapsed += TaskWatchPolicy.START_LIMIT_MS
        f.policy.expire(second)
        assertFalse(f.state.starting)
        val last = f.start()
        f.elapsed += TaskWatchPolicy.START_LIMIT_MS
        f.policy.expire(last)
        assertTrue(f.policy.owns(last))
        assertTrue(f.released.isEmpty())
    }

    @Test fun stoppingDuringDispatchNeverGrantsAServiceTicket() {
        val f = Fixture()
        f.policy.refresh(true)
        assertFalse(f.policy.start(true) { ticket ->
            f.requests.add(ticket)
            f.policy.stop()
            true
        })
        assertFalse(f.approve(f.requests.single()))
        assertFalse(f.state.active)
        assertFalse(f.state.starting)
    }

    @Test fun revokeAndRegrantWhilePendingSuppressesAllLateStartCallbacks() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val pending = f.requests.single()
        f.policy.refresh(false)
        f.policy.refresh(true)
        assertFalse(f.policy.accepts(pending))
        assertFalse(f.approve(pending))
        assertFalse(f.state.starting)
        assertFalse(f.state.active)
        assertTrue(f.state.available)
        assertTrue(f.released.isEmpty())
    }

    @Test fun unexpectedPlatformStopFailureDoesNotCrashOrExposeAnExceptionMessage() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val key = f.requests.single()
        var released = 0
        f.policy.attach(key, true) {
            released++
            throw IllegalStateException("fixture-private-diagnostic")
        }
        f.policy.stopFromNotification(key)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isNotBlank())
        assertFalse(f.state.problem.contains("fixture-private-diagnostic"))
        f.policy.stop()
        assertEquals(1, released)
    }

    @Test fun stopPublishesOffBeforeReleasingAndIgnoresTheDestructionOfThatRun() {
        val f = Fixture()
        f.policy.refresh(true)
        f.request()
        val key = f.requests.single()
        var activeDuringCleanup: Boolean? = null
        f.policy.attach(key, true) {
            activeDuringCleanup = f.state.active
            f.policy.destroyed(key)
        }
        f.policy.stop()
        assertEquals(false, activeDuringCleanup)
        assertFalse(f.state.active)
        assertTrue(f.state.problem.isEmpty())
    }
}
