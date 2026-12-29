// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TeamControlTest {
    private class Fake(val id: String) {
        var peer = TeamPeer(id, "host-$id", "lease-$id", "CODEX", "same", "idle", "model",
            "binding", TeamWorkspace(id, "linux", "/work/$id"), true)
        var initial = peer
        var state = "idle"
        var sends = 0
        var cancels = 0
        var onCancel: () -> Unit = {}
        var text = ""
        var reject = false
        var reply: String? = "done-$id"
        var connection = ""
        var reads = 0
        var reportedTask = ""
        fun followDesktop() { peer = peer.copy(model = "跟随电脑设置", followsDesktopModel = true) }
        fun report(model: String, task: String = peer.turn) {
            peer = peer.copy(model = model, followsDesktopModel = false)
            reportedTask = task
        }
        var reading: CompletableDeferred<Unit>? = null
        fun port() = TeamPort(peer, dispatch = { turn,prompt ->
            check(!reject)
            peer = peer.copy(turn = turn, busy = true)
            state = "running"
            sends++
            text = prompt
        }, status = { turn -> if (turn == peer.turn) state else "unconfirmed" },
            answer = { turn -> check(turn == peer.turn); reads++; reading?.await(); reply },
            cancel = { turn -> check(turn == peer.turn); cancels++; onCancel() },
            desktopTask = reportedTask, readConnection = connection)
        fun stop(value: String = "completed") {
            peer = peer.copy(busy = false)
            state = value
        }
    }
    private class Lab(scope: CoroutineScope) {
        val a = Fake("a")
        val b = Fake("b")
        val list = mutableListOf(a,b)
        var changes = 0
        var located = ""
        val hub = TeamControl(scope, { list.map { it.port() } }, { changes++ })
        fun Map<*,*>.list(key: String) = (get(key) as List<*>).map { it as Map<*,*> }
        fun revision() = hub.frame()["revision"]!!
        fun entries() = hub.frame().list("phases").last().list("entries")
        suspend fun call(op: String, vararg args: Pair<String, Any>) =
            hub.action(mapOf("op" to op, "revision" to revision(), *args)) { located = it.id }
        suspend fun prepare(vararg ids: String): Map<*,*> {
            call("preview", "goal" to "goal", "phase" to "work", "picks" to ids.map { mapOf("id" to it) })
            return hub.frame().getValue("preview") as Map<*,*>
        }
        suspend fun confirm(preview: Map<*,*>) = call("confirm",
            "token" to preview.getValueUnsafe("token"), "independent" to preview.getValueUnsafe("unknown"))
        fun Map<*,*>.getValueUnsafe(key: String) = get(key)!!
        suspend fun tick() {
            hub.refresh()
            repeat(4) { yield() }
        }
    }
    @Test fun explicitRetryTargetsOnlyTheFailedCancellationEvenIfASecondAttemptAlsoFails() = runBlocking {
        for (whole in listOf(false, true)) with(Lab(this)) {
            confirm(prepare("a","b"))
            tick()
            val turn = a.peer.turn
            a.onCancel = { a.state = if (a.cancels < 3) "cancelFailed" else "cancelling" }
            repeat(2) {
                call("leave","id" to "a")
                tick()
                assertEquals(it+1,a.cancels)
                assertEquals("cancelFailed",entries()[0]["state"])
                assertEquals(0,b.cancels)
            }
            if (whole) call("stop") else call("leave","id" to "a")
            tick()
            assertEquals(3,a.cancels)
            assertEquals(turn,a.peer.turn)
            assertEquals(if (whole) 1 else 0,b.cancels)
            assertEquals(1,a.sends)
            assertEquals(1,b.sends)
            a.stop("cancelled")
            b.stop(if (whole) "cancelled" else "completed")
            tick()
            assertEquals("left",entries()[0]["state"])
            assertEquals(if (whole) "cancelled" else "done",entries()[1]["state"])
            assertFalse(hub.active)
        }
    }

    @Test fun interruptedResultReadIsRetainedAndReconnectOnlyReadsTheOriginalTask() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            val turn = a.peer.turn
            a.reading = CompletableDeferred()
            a.stop()
            tick()
            assertEquals(1,a.reads)
            a.state = "unconfirmed"
            a.reading!!.completeExceptionally(java.io.IOException())
            b.stop()
            tick()
            assertEquals("unconfirmed",entries()[0]["state"])
            assertEquals("done-b",entries()[1]["answer"])
            assertTrue(hub.occupied(a.peer))
            a.reading = null
            a.state = "completed"
            tick()
            assertEquals("done-a",entries()[0]["answer"])
            assertEquals(turn,a.peer.turn)
            assertEquals(2,a.reads)
            assertEquals(1,a.sends)
            assertEquals(1,b.reads)
            assertFalse(hub.active)
        }
    }

    @Test fun retryReadingACompletedTaskRequiresAUserOrAReconnection() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a"))
            val run = entries().single().getValueUnsafe("runId")
            a.reading = CompletableDeferred<Unit>().also { it.completeExceptionally(java.io.IOException()) }
            a.stop()
            repeat(6) { tick() }
            assertEquals(1,a.reads)
            assertEquals("unconfirmed",entries().single()["state"])
            assertEquals(listOf(run),hub.frame()["retryableReads"])
            assertTrue(runCatching { call("read","id" to "b","runId" to run) }.isFailure)
            a.reading = null
            call("read","id" to "a","runId" to run)
            tick()
            assertEquals(2,a.reads)
            assertEquals(1,a.sends)
            assertEquals("done-a",entries().single()["answer"])
            assertTrue(runCatching { call("read","id" to "a","runId" to run) }.isFailure)
        }
    }

    @Test fun missedOfflineFrameDoesNotPreventCatchUpOrMistakeClippedHistoryForAnEmptyReply() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            a.reading = CompletableDeferred()
            a.stop()
            b.reply = null
            b.stop()
            tick()
            val old = a.reading!!
            a.connection = "new"
            a.reading = null
            a.reply = ""
            old.completeExceptionally(java.io.IOException())
            tick()
            assertEquals(2,a.reads)
            assertEquals(1,a.sends)
            assertEquals("empty",entries()[0]["state"])
            assertEquals("missing",entries()[1]["state"])
            assertFalse(hub.active)
        }
    }

    @Test fun leavingAfterFailedReadReleasesOnlyThatMemberAndDoesNotCancelACompletedTask() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            a.reading = CompletableDeferred<Unit>().also { it.completeExceptionally(java.io.IOException()) }
            a.stop()
            tick()
            call("leave","id" to "a")
            tick()
            assertEquals("left",entries()[0]["state"])
            assertEquals(0,a.cancels)
            assertEquals(1,a.reads)
            assertEquals("running",entries()[1]["state"])
            assertTrue(hub.active)
            b.stop()
            tick()
            assertFalse(hub.active)
        }
    }

    @Test fun launchUsesExactTurnAndNeverReplaysTheConfirmation() = runBlocking {
        with(Lab(this)) {
            val preview = prepare("a","b")
            assertTrue(preview.list("unknown").isNotEmpty())
            confirm(preview)
            assertTrue(runCatching { confirm(preview) }.isFailure)
            assertEquals(1,a.sends); assertEquals(1,b.sends)
            assertNotEquals(a.peer.turn,b.peer.turn)
            assertTrue(hub.occupied(a.peer))
            b.state = "waiting"
            tick()
            assertEquals("waiting",entries()[1]["state"])
            call("locate","id" to "b")
            assertEquals("b",located)
            a.stop()
            tick()
            assertEquals("done-a",entries()[0]["answer"])
            b.stop("failed")
            tick()
            assertEquals("error",entries()[1]["state"])
            assertFalse(hub.occupied(a.peer))
            assertEquals("",entries()[1]["answer"])
        }
    }
    @Test fun losingAHostDoesNotCancelTheOtherAndCanCatchUp() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            list.remove(a)
            tick()
            assertEquals("unconfirmed",entries()[0]["state"])
            b.stop()
            tick()
            assertEquals("done-b",entries()[1]["answer"])
            assertEquals(0,b.cancels)
            list.add(a)
            tick()
            assertEquals("running",entries()[0]["state"])
            a.state = "waiting"
            tick()
            assertEquals("waiting",entries()[0]["state"])
            a.stop()
            tick()
            assertEquals("done-a",entries()[0]["answer"])
            assertEquals(1,a.sends)
        }
    }
    @Test fun preventOldConfirmationAndOldCancellation() = runBlocking {
        with(Lab(this)) {
            val old = prepare("a")
            a.peer = a.peer.copy(route = "new")
            assertTrue(runCatching { confirm(old) }.isFailure)
            assertEquals(0,a.sends)
            val rev = revision()
            confirm(prepare("a"))
            assertTrue(runCatching { call("stop","revision" to rev) }.isFailure)
            a.peer = a.peer.copy(turn = "other")
            call("leave","id" to "a")
            tick()
            assertEquals(0,a.cancels)
            assertEquals("",entries().single()["answer"])
            assertTrue(hub.occupied(a.peer))
        }
    }
    @Test fun stopAndLeaveNeverPretendThatACommandHasFinished() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            call("leave","id" to "a")
            tick()
            assertEquals(1,a.cancels)
            assertEquals(0,b.cancels)
            assertEquals("stopping",entries()[0]["state"])
            a.stop()
            tick()
            assertEquals("left",entries()[0]["state"])
            assertEquals("",entries()[0]["answer"])
            call("stop")
            tick()
            assertEquals(1,b.cancels)
            b.stop()
            tick()
            assertFalse(hub.occupied(b.peer))
        }
    }
    @Test fun resultReadsDoNotCrossReboundSessionAndLaunchErrorsStayLocal() = runBlocking {
        with(Lab(this)) {
            b.reject = true
            confirm(prepare("a","b"))
            assertEquals("error",entries()[1]["state"])
            a.reading = CompletableDeferred()
            a.stop()
            tick()
            a.peer = a.peer.copy(lease = "different")
            a.reading!!.complete(Unit)
            tick()
            assertEquals("",entries()[0]["answer"])
            assertEquals(0,b.sends)
        }
    }

    @Test fun onlyTheUserCanReleaseALostBindingAfterVerifyingTheTask() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            val run = entries()[0].getValueUnsafe("runId")
            suspend fun release() = call("release","runId" to run,"id" to "a","verified" to true)
            assertTrue(runCatching { release() }.isFailure)
            list.remove(a)
            tick()
            assertTrue(hub.occupied(a.peer))
            assertEquals(listOf(run),hub.frame()["releasable"])
            assertTrue(runCatching { call("release","runId" to run,"id" to "a") }.isFailure)
            assertTrue(runCatching { call("release","runId" to run,"id" to "b","verified" to true) }.isFailure)
            list.add(a)
            assertTrue(runCatching { release() }.isFailure)
            list.remove(a)
            release()
            assertFalse(entries()[0]["active"] as Boolean)
            assertEquals("released",entries()[0]["state"])
            assertEquals(false,entries()[0]["shareable"])
            assertEquals("",entries()[0]["answer"])
            assertTrue(hub.occupied(b.peer))
            b.stop()
            tick()
            list.add(a)
            a.stop()
            tick()
            assertFalse(hub.occupied(a.peer))
            assertEquals("released",entries()[0]["state"])
            assertEquals("done-b",entries()[1]["answer"])
            assertTrue(runCatching { release() }.isFailure)
            assertEquals(1,a.sends)
            assertEquals(0,a.cancels)
            call("reset")
        }
    }

    @Test fun firstActualDesktopModelAfterRestartKeepsSummaryAndCanBeShared() = runBlocking {
        with(Lab(this)) {
            confirm(prepare("a","b"))
            a.stop()
            b.stop()
            tick()
            b.followDesktop()
            val second = prepare("a","b")
            assertEquals("跟随电脑设置",second.list("entries")[1]["model"])
            confirm(second)
            b.report("model-new")
            b.reply = "重连后的回执"
            b.stop()
            a.stop()
            tick()
            val entry = entries()[1]
            assertEquals("done",entry["state"])
            assertEquals("重连后的回执",entry["answer"])
            assertEquals("model-new",entry["model"])
            assertEquals(true,entry["shareable"])
            assertEquals("model",hub.frame().list("phases")[0].list("entries")[1]["model"])
            call("preview","goal" to "goal","phase" to "summary",
                "picks" to listOf(mapOf("id" to "a","sources" to listOf(entry["runId"]))))
            val summary = hub.frame().getValue("preview") as Map<*,*>
            assertEquals(2,a.sends)
            confirm(summary)
            assertTrue(a.text.contains("重连后的回执"))
            assertEquals(2,b.sends)
            a.stop()
            tick()
        }
    }

    @Test fun resolutionWhileStillRunningIsFinalEvenIfAnotherModelCompletes() = runBlocking {
        with(Lab(this)) {
            b.followDesktop()
            confirm(prepare("b"))
            val initial = revision()
            b.report("first")
            tick()
            assertEquals("first",entries().single()["model"])
            assertNotEquals(initial,revision())
            b.report("second")
            b.stop()
            tick()
            assertEquals("first",entries().single()["model"])
            assertEquals("empty",entries().single()["state"])
            assertEquals(false,entries().single()["shareable"])
            assertEquals(0,b.reads)
        }
    }

    @Test fun firstReportDuringAnswerReadIsAcceptedOnlyForTheSameTask() = runBlocking {
        with(Lab(this)) {
            b.followDesktop()
            confirm(prepare("b"))
            b.reading = CompletableDeferred()
            b.stop()
            tick()
            assertEquals(1,b.reads)
            b.report("reported-during-read")
            b.reading!!.complete(Unit)
            tick()
            assertEquals("done-b",entries().single()["answer"])
            assertEquals("reported-during-read",entries().single()["model"])
        }
    }

    @Test fun desktopResultNeverFollowsTheCaptionAloneOrAChangedKnownModel() = runBlocking {
        for (model in listOf("跟随电脑设置","跟随远程助手","跟随助手设置","model-fixed")) {
            with(Lab(this)) {
                a.peer = a.peer.copy(model = model)
                confirm(prepare("a"))
                a.report("other")
                a.stop()
                tick()
                assertEquals(0,a.reads)
                assertEquals("empty",entries().single()["state"])
                assertEquals(model,entries().single()["model"])
            }
        }
    }

    @Test fun unacknowledgedTaskAndChangedRouteCannotSupplyTheModel() = runBlocking {
        with(Lab(this)) {
            b.followDesktop()
            val early = prepare("b")
            b.report("reported-before-confirmation")
            assertTrue(runCatching { confirm(early) }.isFailure)
            assertEquals(0,b.sends)
            b.followDesktop()
            confirm(prepare("b"))
            b.report("previous",task = "previous-task")
            tick()
            assertEquals("跟随电脑设置",entries().single()["model"])
            b.report("confirmed")
            b.peer = b.peer.copy(route = "replacement")
            b.stop()
            tick()
            assertEquals(0,b.reads)
            assertEquals("empty",entries().single()["state"])
            assertEquals("跟随电脑设置",entries().single()["model"])
        }
    }

    @Test fun pinnedBindingSurvivesWaitingAndLossButCannotFollowAnotherTaskDuringRead() = runBlocking {
        for (change in listOf("turn","host","lease","workspace","session","model","agent","route")) {
            with(Lab(this)) {
                b.followDesktop()
                confirm(prepare("b"))
                list.remove(b)
                tick()
                list.add(b)
                b.state = "waiting"
                b.report("acknowledged")
                tick()
                assertEquals("acknowledged",entries().single()["model"])
                assertEquals("waiting",entries().single()["state"])
                b.reading = CompletableDeferred()
                b.stop()
                tick()
                assertEquals(1,b.reads)
                b.peer = with(b.peer) {
                    when (change) {
                        "turn" -> copy(turn = "other")
                        "host" -> copy(host = "other")
                        "lease" -> copy(lease = "other")
                        "workspace" -> copy(workspace = workspace.copy(identity = "other"))
                        "session" -> copy(session = "other")
                        "model" -> copy(model = "other")
                        "agent" -> copy(agent = "PI")
                        else -> copy(route = "other")
                    }
                }
                b.reading!!.complete(Unit)
                tick()
                assertEquals(change,"empty",entries().single()["state"])
                assertEquals(change,"",entries().single()["answer"])
                assertEquals(change,"acknowledged",entries().single()["model"])
            }
        }
    }

    @Test fun resolvedTaskCanStillBeCancelledOrReleasedAfterVerifiedDisconnection() = runBlocking {
        with(Lab(this)) {
            a.followDesktop()
            b.followDesktop()
            confirm(prepare("a","b"))
            a.report("first")
            b.report("second")
            tick()
            call("leave","id" to "a")
            tick()
            assertEquals(1,a.cancels)
            a.stop("cancelled")
            list.remove(b)
            tick()
            val run = entries()[1].getValueUnsafe("runId")
            call("release","runId" to run,"id" to "b","verified" to true)
            assertFalse(hub.active)
            assertEquals("left",entries()[0]["state"])
            assertEquals("released",entries()[1]["state"])
            assertEquals("second",entries()[1]["model"])
        }
    }

    @Test fun coalescedHostChangesCannotReplaceTheFirstReportWithTheCompletingModel() = runBlocking {
        with(Lab(this)) {
            b.followDesktop()
            confirm(prepare("b"))
            b.report("first")
            hub.refresh()
            b.report("second")
            b.stop()
            tick()
            assertEquals("first",entries().single()["model"])
            assertEquals("empty",entries().single()["state"])
            assertEquals(0,b.reads)
        }
    }

    @Test fun noReportKeepsTheOriginalResultButLateChangesCannotAuthorizeAnotherTransfer() = runBlocking {
        with(Lab(this)) {
            a.followDesktop()
            confirm(prepare("a"))
            a.stop()
            tick()
            val row = entries().single()
            assertEquals("done-a",row["answer"])
            assertEquals("跟随电脑设置",row["model"])
            a.report("after-completion")
            tick()
            assertEquals(row,entries().single())
            val picks = listOf(mapOf("id" to "b","sources" to listOf(row["runId"])))
            assertTrue(runCatching {
                call("preview","goal" to "goal","phase" to "summary","picks" to picks)
            }.isFailure)
            assertEquals(0,b.sends)
        }
    }
}
