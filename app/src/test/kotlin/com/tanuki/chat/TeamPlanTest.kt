// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class TeamPlanTest {
    private fun win(cwd: String, scope: String = "desktop:A", id: String = "") =
        TeamWorkspace(scope, "win32", cwd, id, id.isNotEmpty())
    private fun linux(cwd: String, scope: String = "ssh:A", id: String = "") =
        TeamWorkspace(scope, "linux", cwd, id, id.isNotEmpty())

    @Test fun rootsAndKnownParentsCannotBeApprovedAsIndependent() {
        for ((a, b) in listOf(
            win("C:\\Team\\Code\\") to win("c:/TEAM//code/module"),
            win("C:/") to win("c:\\PROJECT"),
            win("\\\\Server\\Share\\PrOjEcT") to win("//server/share/project/Docs", "desktop:B"),
            linux("/project/") to linux("/project//test"),
            linux("/one", "ssh:A", "inode") to linux("/other", "desktop:X", "inode"),
            TeamWorkspace("mac", "darwin", "/Proj/é") to TeamWorkspace("mac", "darwin", "/proj/e\u0301/A"),
        )) {
            assertEquals(TeamRelation.OVERLAP, a.relation(b))
            assertEquals(a.relation(b), b.relation(a))
        }
    }

    @Test fun untrustedAliasesAndMalformedPathsAreNeverProofOfSeparation() {
        for (path in listOf("", "C:", "C:work", "\\server\\name", "\\\\server", "\\\\?\\C:\\p",
            "\\\\.\\C:\\p", "C:/a/../b", "C:/project.", "C:/CON", "C:/prn.txt", "C:/a:b", "C:/x ", "C:/\u202Ey")) {
            assertFalse(win(path).valid)
        }
        for (path in listOf("", "~", "path", "/a/./b", "/a/../b", "/a\nb", "/a/\u0000", "//alias/path")) {
            assertFalse(linux(path).valid)
        }
        assertEquals(TeamRelation.UNKNOWN, linux("/a").relation(linux("/ab")))
        assertEquals(TeamRelation.UNKNOWN, win("D:/Data").relation(win("C:/data")))
        assertEquals(TeamRelation.UNKNOWN, linux("/a").relation(linux("/b", "desktop:B")))
        assertEquals(TeamRelation.UNKNOWN, win("//server/share/path", id = "1").relation(win("x:/path", id = "2")))
        assertEquals(TeamRelation.UNKNOWN, win("C:/PROGRA~1", id = "1").relation(win("C:/Program Files", id = "2")))
        assertEquals(TeamRelation.SEPARATE, linux("/a", id = "1").relation(linux("/ab", id = "2")))
    }

    private var clock = 1_000L
    private val peers = mutableMapOf<String, TeamPeer>()
    private val plan = TeamPlan({ peers.values.toList() }, { clock })
    private fun add(id: String, work: TeamWorkspace = linux("/work/$id", id = "root-$id")): TeamPeer =
        TeamPeer(id, "opaque-$id", "lease-$id", "CODEX", "session-$id", "0",
            "model-$id", "route-$id", work, true, hostName = "主机$id", title = "会话$id")
            .also { peers[id] = it }

    private fun request(vararg ids: String) = TeamRequest("共同目标", ids.map { TeamPick(it) })

    @Test fun sameOrNestedFolderAlwaysBlocksEvenWithExplicitPair() {
        add("a", win("C:/work"))
        add("b", win("c:\\WORK\\app"))
        val preview = plan.preview(request("a", "b"))
        assertEquals(listOf(TeamPair("a", "b")), preview.conflicts)
        assertThrows(IllegalStateException::class.java) {
            plan.confirm(preview.token, setOf(TeamPair("a", "b")))
        }
        assertFalse(plan.active)
        assertTrue(plan.confirm(plan.preview(request("a")).token).isNotEmpty())
    }

    @Test fun unknownPairsNeedExactUserAcknowledgementOnThisPreviewOnly() {
        add("a", linux("/alpha"))
        add("b", linux("/beta", "desktop:remote"))
        val preview = plan.preview(request("a", "b"))
        assertEquals(listOf(TeamPair("a", "b")), preview.unknown)
        assertThrows(IllegalStateException::class.java) { plan.confirm(preview.token) }
        assertThrows(IllegalStateException::class.java) { plan.confirm(preview.token, preview.unknown.toSet()) }
        val next = plan.preview(request("a", "b"))
        val runs = plan.confirm(next.token, next.unknown.toSet())
        assertEquals(2, runs.size)
        assertTrue(plan.active)
        assertThrows(IllegalStateException::class.java) { plan.confirm(next.token, next.unknown.toSet()) }
        assertNotNull(plan.take(runs[0]))
        assertNull(plan.take(runs[0]))
        assertTrue(plan.accepted(runs[0], "new"))
        peers["a"] = peers.getValue("a").copy(ready = false, busy = true, turn = "new")
        assertNotNull(plan.take(runs[1]))
    }
    private fun stage(vararg ids: String): List<String> = plan.confirm(plan.preview(request(*ids)).token)

    private fun start(run: String): TeamDispatch {
        val item = checkNotNull(plan.take(run))
        val peer = item.peer
        val marker = "task-$run"
        assertTrue(plan.accepted(run, marker))
        assertFalse(plan.accepted(run, "twice"))
        peers[peer.id] = peer.copy(ready = false, busy = true, turn = marker)
        return item
    }

    private fun finish(item: TeamDispatch, answer: String, status: String = "done") {
        val id = item.peer.id
        peers[id] = peers.getValue(id).copy(ready = true, busy = false)
        plan.finish(item.runId, status, answer)
    }

    private fun row(run: String): Map<*, *> = (plan.frame()["phases"] as List<*>)
        .flatMap { (it as Map<*, *>)["entries"] as List<*> }.filterIsInstance<Map<*, *>>().single { it["runId"] == run }

    @Test fun currentAuthorisationAndBoundWorkspaceAreRevalidatedBeforeAnySend() {
        add("a")
        val b = add("b")
        for (changed in listOf(
            b.copy(host = "replacement"), b.copy(lease = "other"), b.copy(agent = "PI"),
            b.copy(session = "reconnected"), b.copy(turn = "new"), b.copy(model = "other"),
            b.copy(route = "different-billing"), b.copy(ready = false), b.copy(busy = true),
            b.copy(workspace = b.workspace.copy(identity = "recreated")),
        )) {
            val preview = plan.preview(request("a", "b"))
            peers["b"] = changed
            assertThrows(IllegalStateException::class.java) { plan.confirm(preview.token) }
            assertFalse(plan.active)
            peers["b"] = b
        }
        val stale = plan.preview(request("a"))
        clock += 180_000
        assertThrows(IllegalStateException::class.java) { plan.confirm(stale.token) }
        val (aRun, bRun) = stage("a", "b")
        val a = start(aRun)
        peers["b"] = b.copy(route = "new-channel")
        assertNull(plan.take(bRun))
        assertEquals("changed", row(bRun)["state"])
        finish(a, "成功")
        assertFalse(plan.active)
    }

    @Test fun busyOutsideThisTeamCannotBeApprovedAndNormalSendersSeeHeldWorkspaces() {
        val a = add("a")
        val b = add("b", linux("/work/a/sub", id = "child-id"))
        val busy = b.copy(ready = false, busy = true)
        peers["b"] = busy
        val blocked = plan.preview(request("a"))
        assertFalse(blocked.conflicts.isEmpty())
        assertThrows(IllegalStateException::class.java) { plan.confirm(blocked.token) }
        peers["b"] = b
        val run = stage("a").single()
        assertTrue(plan.occupied(a))
        assertTrue(plan.occupied(b))
        assertFalse(plan.occupied(add("c")))
        peers["b"] = busy
        assertNull(plan.take(run))
        assertFalse(plan.active)
        assertFalse(plan.occupied(a))
        peers["b"] = busy.copy(workspace = linux(""))
        val unknown = plan.preview(request("a"))
        assertTrue(unknown.unknown.isEmpty())
        assertTrue(unknown.conflicts.isNotEmpty())
        assertThrows(IllegalStateException::class.java) { plan.confirm(unknown.token) }
    }

    @Test fun sourceAndRecipientConsentIsPerRoundPerResultWithoutAutomaticContinuation() {
        add("a")
        add("b")
        add("c")
        val first = plan.preview(TeamRequest("共同目标", listOf(
            TeamPick("a", "planner", "甲的任务"), TeamPick("b", "executor", "乙的任务"),
        )))
        val firstRuns = plan.confirm(first.token)
        val a = start(firstRuns[0])
        val b = start(firstRuns[1])
        assertTrue(a.prompt.contains("规划者"))
        assertTrue(a.prompt.contains("甲的任务"))
        assertFalse(a.prompt.contains("乙的任务"))
        assertTrue(b.prompt.contains("执行者"))
        assertFalse(b.prompt.contains("甲的任务"))
        clock += 5
        finish(a, "甲的正文")
        assertThrows(IllegalStateException::class.java) { plan.preview(request("c")) }
        finish(b, "乙的正文")
        assertFalse(plan.active)
        assertEquals(1_000L, row(a.runId)["startedAt"])
        assertEquals(1_005L, row(a.runId)["endedAt"])
        val sources = mutableListOf(a.runId)
        val review = plan.preview(TeamRequest("共同目标", listOf(
            TeamPick("c", "reviewer", sources = sources),
        ), "discuss"))
        assertFalse(plan.active)
        val preview = review.frame().toString()
        for (secret in listOf("乙的正文", "甲的任务", "lease-a", "route-c", "root-c")) assertFalse(preview.contains(secret))
        assertTrue(preview.contains("甲的正文"))
        sources.clear()
        sources += b.runId
        val reviewer = start(plan.confirm(review.token).single())
        assertTrue(reviewer.prompt.contains("甲的正文"))
        assertFalse(reviewer.prompt.contains("乙的正文"))
        assertTrue(reviewer.prompt.contains("审查者"))
        assertEquals(listOf("c"), row(a.runId)["recipients"])
        assertEquals(listOf(a.runId), row(reviewer.runId)["sources"])
        assertTrue((row(b.runId)["recipients"] as List<*>).isEmpty())
        finish(reviewer, "审查成功")
        val next = plan.preview(TeamRequest("共同目标", listOf(TeamPick("b", sources = listOf(reviewer.runId))), "summary"))
        val summary = start(plan.confirm(next.token).single())
        assertTrue(summary.prompt.contains("审查成功"))
        assertFalse(summary.prompt.contains("甲的正文"))
        assertFalse(summary.prompt.contains("乙的正文"))
        finish(summary, "摘要")
        assertEquals(3, (plan.frame()["phases"] as List<*>).size)
        assertFalse(plan.frame().toString().contains("route-c"))
    }

    @Test fun sameGroupCanDiscussPreviousRepliesEvenWhenSourceAlsoRunsInThisPhase() {
        add("a")
        add("b")
        val (r1, r2) = stage("a", "b")
        val a = start(r1)
        val b = start(r2)
        finish(a, "甲")
        finish(b, "乙")
        val preview = plan.preview(TeamRequest("共同目标", listOf(
            TeamPick("a", sources = listOf(r2)), TeamPick("b", sources = listOf(r1)),
        ), "discuss"))
        val (x, y) = plan.confirm(preview.token)
        assertTrue(start(x).prompt.contains("乙"))
        assertTrue(start(y).prompt.contains("甲"))
    }

    @Test fun onlyFinalTextCanBeSharedAndLeavingInvalidatesPendingTransfers() {
        add("a")
        add("b")
        val first = start(stage("a").single())
        finish(first, "失败片段", "error")
        assertFalse(plan.frame().toString().contains("失败片段"))
        fun share(source: String) = plan.preview(TeamRequest("共同目标", listOf(TeamPick("b", sources = listOf(source)))))
        assertThrows(IllegalStateException::class.java) { share(first.runId) }
        val next = start(stage("a").single())
        finish(next, "成".repeat(3999) + "🌱" + "截断部分")
        val share = share(next.runId)
        val text = row(next.runId)["answer"] as String
        assertEquals(3999, text.length)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(text))
        assertTrue(share.frame().toString().contains("已截断"))
        assertFalse(share.frame().toString().contains("截断部分"))
        assertNull(plan.leave("a"))
        assertEquals("", row(next.runId)["answer"])
        assertThrows(IllegalStateException::class.java) { plan.confirm(share.token) }
        assertThrows(IllegalStateException::class.java) { share(next.runId) }
    }

    @Test fun lateUnrelatedAndRepeatedRepliesDoNotReplaceCurrentResults() {
        val peer = add("a")
        val run = stage("a").single()
        assertNull(plan.runFor(peer.id, peer.lease, peer.turn))
        val item = start(run)
        val marker = peers.getValue("a").turn
        assertEquals(run, plan.runFor(peer.id, peer.lease, marker))
        assertNull(plan.runFor(peer.id, peer.lease, "old"))
        assertNull(plan.runFor(peer.id, "other", marker))
        plan.waiting(run, true)
        assertEquals("waiting", row(run)["state"])
        plan.waiting(run, false)
        finish(item, "真实终态")
        assertNull(plan.runFor(peer.id, peer.lease, marker))
        plan.finish(run, "done", "迟到")
        assertEquals("真实终态", row(run)["answer"])
        plan.reset()
        val fresh = stage("a").single()
        plan.finish(run, "done", "旧轮次")
        assertEquals("queued", row(fresh)["state"])
        assertFalse(plan.frame().toString().contains("旧轮次"))
    }
    @Test fun departingMemberIsNotAStopForEveryoneAndDoesNotReleaseUntilKnownTerminal() {
        val original = add("a")
        add("b")
        val (r1, r2) = stage("a", "b")
        val a = start(r1)
        val b = start(r2)
        plan.waiting(r1, true)
        val stop = checkNotNull(plan.leave("a"))
        assertEquals(original, stop.peer)
        assertEquals(peers.getValue("a").turn, stop.turn)
        assertEquals(r1, stop.runId)
        assertNull(plan.leave("a"))
        assertEquals("stopping", row(r1)["state"])
        assertTrue(plan.occupied(original))
        assertEquals("running", row(r2)["state"])
        finish(b, "独立完成")
        assertEquals("独立完成", row(r2)["answer"])
        plan.finish(r1, "cancelFailed")
        assertTrue(plan.active)
        assertThrows(IllegalStateException::class.java) { plan.reset() }
        val retry = checkNotNull(plan.leave("a"))
        assertEquals(stop.turn, retry.turn)
        finish(a, "已退出成员的回执")
        assertFalse(plan.active)
        assertFalse(plan.occupied(original))
        assertEquals("left", row(r1)["state"])
        assertEquals("", row(r1)["answer"])
        assertThrows(IllegalStateException::class.java) { plan.preview(request("a")) }
        assertTrue(plan.confirm(plan.preview(request("b")).token).isNotEmpty())
    }

    @Test fun stoppingSkipsUnsentEntriesAndDoesNotAssumeDisconnectionStoppedAJob() {
        add("a")
        add("b")
        add("c")
        val runs = stage("a", "b", "c")
        val a = start(runs[0])
        assertNotNull(plan.take(runs[1]))
        plan.finish(a.runId, "changed")
        assertEquals("unconfirmed", row(a.runId)["state"])
        assertTrue(plan.active)
        val notices = plan.stop()
        assertEquals(listOf(a.runId), notices.map { it.runId })
        assertFalse(plan.accepted(runs[1], "too-late"))
        assertNull(plan.take(runs[2]))
        assertTrue(plan.stop().isEmpty())
        plan.finish(a.runId, "unconfirmed")
        assertTrue(plan.active)
        finish(a, "取消时的正文")
        assertEquals("cancelled", row(a.runId)["state"])
        assertFalse(plan.active)
        assertThrows(IllegalStateException::class.java) { plan.preview(request("b")) }
        plan.reset()
        assertEquals("", plan.frame()["goal"])
    }

    private fun choice(answer: String): String {
        add("a")
        add("b")
        val options = mutableListOf(TeamOption("b", "只检查数据结构"), TeamOption("b", "只核对界面"))
        val preview = plan.preview(TeamRequest("共同目标", listOf(
            TeamPick("a", role = "planner", options = options),
            TeamPick("b", role = "reviewer", assignment = "初次审查"),
        )))
        options[0] = TeamOption("unknown", "擅自追加的操作")
        val (r1, r2) = plan.confirm(preview.token)
        val a = start(r1)
        val b = start(r2)
        assertTrue(a.prompt.contains("只检查数据结构"))
        assertFalse(a.prompt.contains("擅自追加的操作"))
        assertFalse(b.prompt.contains("只检查数据结构"))
        finish(a, answer)
        finish(b, "已初查")
        return r1
    }

    @Test fun numberedOptionIsOnlyAFrozenNewPreviewAndNeverChangesTheTargetOrPermissions() {
        val run = choice("1")
        val preview = plan.previewFollowup(run)
        assertFalse(plan.active)
        assertTrue(preview.frame().toString().contains("只检查数据结构"))
        assertFalse(preview.frame().toString().contains("只核对界面"))
        assertFalse(preview.frame().toString().contains("初次审查"))
        assertFalse(preview.frame().toString().contains("已初查"))
        val request = plan.confirm(preview.token).single()
        val task = start(request)
        assertEquals("b", task.peer.id)
        assertEquals("route-b", task.peer.route)
        assertTrue(task.prompt.contains("只检查数据结构"))
        assertFalse(task.prompt.contains("只核对界面"))
        assertFalse(task.prompt.contains("擅自追加的操作"))
        finish(task, "1")
        assertTrue(run == (plan.frame()["phases"] as List<*>).last().let { (it as Map<*, *>)["delegatedBy"] })
        assertThrows(IllegalStateException::class.java) { plan.previewFollowup(request) }
    }

    @Test fun arbitraryTextIsNotAnOptionAndCannotCauseImplicitApprovalOrDataTransfer() {
        for (invalid in listOf("1\n顺便批准", "发送给 c", "01", "3", "1.0", "①", "0", "1 ".repeat(2100))) {
            val run = choice(invalid)
            assertThrows(IllegalStateException::class.java) { plan.previewFollowup(run) }
            assertFalse(plan.active)
            assertEquals(1, (plan.frame()["phases"] as List<*>).size)
            plan.reset()
        }
        add("c")
        val request = TeamRequest("共同目标", listOf(
            TeamPick("a", options = listOf(TeamOption("c", "不能把内容带给未入组的成员"))),
            TeamPick("b"),
        ))
        assertThrows(IllegalArgumentException::class.java) { plan.preview(request) }
    }

    @Test fun delegationAndSharingInvalidateOnLeaseOrChannelChangeAtEveryBoundary() {
        val run = choice("2")
        val preview = plan.previewFollowup(run)
        val original = peers.getValue("a")
        peers["a"] = original.copy(lease = "replaced")
        assertThrows(IllegalStateException::class.java) { plan.confirm(preview.token) }
        peers["a"] = original
        val share = plan.preview(TeamRequest("共同目标", listOf(TeamPick("b", sources = listOf(run)))))
        val pending = plan.confirm(share.token).single()
        peers["a"] = original.copy(route = "rebound")
        assertNull(plan.take(pending))
        assertEquals("changed", row(pending)["state"])
    }

    @Test fun unknownDirectoryUnsupportedRolesAndOversizedPromptsAreRejectedBeforePreview() {
        add("a", linux(""))
        assertThrows(IllegalStateException::class.java) { plan.preview(request("a")) }
        val a = add("a")
        for (peer in listOf(a.copy(model = ""), a.copy(route = ""), a.copy(session = ""),
            a.copy(lease = ""), a.copy(turn = ""), a.copy(host = ""))) {
            peers["a"] = peer
            assertThrows(IllegalStateException::class.java) { plan.preview(request("a")) }
        }
        peers["a"] = a
        assertThrows(IllegalArgumentException::class.java) { plan.preview(request("a", "a")) }
        for (pick in listOf(TeamPick("a", role = "admin"), TeamPick("a", assignment = "a".repeat(1001)),
            TeamPick("a", assignment = "有\u0000空字符"))) {
            assertThrows(IllegalArgumentException::class.java) { plan.preview(TeamRequest("共同目标", listOf(pick))) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan.preview(TeamRequest("共同目标", listOf(TeamPick("a")), "auto"))
        }
        val preview = plan.preview(request("a"))
        plan.discardPreview()
        assertThrows(IllegalStateException::class.java) { plan.confirm(preview.token) }
        assertFalse(plan.active)
    }

    @Test fun utf8WireBudgetAndExactReplyClippingAreCheckedBeforeConfirmingAnyMember() {
        val goal = "中".repeat(12000)
        val list = listOf("a", "b", "c", "d")
        list.forEach { add(it) }
        val first = plan.preview(TeamRequest(goal, list.map { TeamPick(it) }))
        val runs = plan.confirm(first.token)
        val members = runs.map(::start)
        for (member in members) finish(member, "成".repeat(4000))
        add("e")
        assertThrows(IllegalArgumentException::class.java) {
            plan.preview(TeamRequest(goal, listOf(TeamPick("e", sources = runs)), "summary"))
        }
        assertFalse(plan.active)
    }
    @Test fun transientUpdatesDoNotReleaseAStoppingWriterAndTurnMarkersCannotBeReused() {
        val peer = add("a")
        val member = start(stage("a").single())
        plan.leave("a")
        plan.finish(member.runId, "progress")
        assertTrue(plan.active)
        assertTrue(plan.occupied(peer))
        finish(member, "", "cancelled")
        plan.reset()
        val first = start(stage("a").single())
        val old = peers.getValue("a").turn
        finish(first, "ok")
        val second = start(stage("a").single())
        finish(second, "ok")
        val third = stage("a").single()
        assertNotNull(plan.take(third))
        assertFalse(plan.accepted(third, old))
        assertNull(plan.runFor("a", peer.lease, old))
    }

    @Test fun differentSessionCannotInheritAnAlreadyReviewedOptionAtThePreviewBoundary() {
        val records = mutableListOf<TeamPeer>()
        var reads = 0
        var replaced = false
        val team = TeamPlan({
            if (replaced && ++reads > 1) records.map { if (it.id == "b") it.copy(route = "replacement") else it }
            else records.toList()
        })
        records += listOf(add("a"), add("b"))
        val initial = team.preview(TeamRequest("目标", listOf(
            TeamPick("a", options = listOf(TeamOption("b", "只做一件事"))), TeamPick("b"),
        )))
        val runs = team.confirm(initial.token)
        for ((i, run) in runs.withIndex()) {
            val dispatch = checkNotNull(team.take(run))
            assertTrue(team.accepted(run, "task-$i"))
            records[i] = dispatch.peer.copy(turn = "task-$i")
            team.finish(run, "done", "1")
        }
        replaced = true
        val preview = team.previewFollowup(runs.first())
        assertThrows(IllegalStateException::class.java) { team.confirm(preview.token) }
    }

    @Test fun aWithdrawnSourceStopsUnsentTransferAndErasesItsText() {
        add("a")
        add("b")
        val a = start(stage("a").single())
        finish(a, "乙不能收到")
        val transfer = plan.preview(TeamRequest("共同目标", listOf(TeamPick("b", sources = listOf(a.runId)))))
        val run = plan.confirm(transfer.token).single()
        assertNull(plan.leave("a"))
        assertFalse(plan.active)
        assertNull(plan.take(run))
        assertFalse(plan.frame().toString().contains("乙不能收到"))
    }

    @Test fun onlyExactAcceptedDesktopTaskCanPinTheModelOnce() {
        val original = add("a").copy(model = "电脑默认", followsDesktopModel = true)
        peers["a"] = original
        val run = stage("a").single()
        val report = original.copy(turn = "task-1", model = "reported", followsDesktopModel = false,
            title = "运行时标题", hostName = "运行时主机名", busy = true, ready = false)
        fun resolve(peer: TeamPeer = report, task: String = report.turn) =
            plan.resolveDesktopModel(run,peer,task)
        assertNull(resolve())
        assertNotNull(plan.take(run))
        assertNull(resolve())
        assertTrue(plan.accepted(run,report.turn))
        val revision = plan.revision
        assertNull(resolve(task = "other"))
        assertNull(plan.resolveDesktopModel("other",report,report.turn))
        for (other in listOf(
            report.copy(id = "other"), report.copy(host = "other"), report.copy(lease = "other"),
            report.copy(agent = "PI"), report.copy(session = "other"), report.copy(route = "other"),
            report.copy(turn = "old"), report.copy(model = " "), report.copy(followsDesktopModel = true),
            report.copy(workspace = report.workspace.copy(identity = "other")),
            report.copy(workspace = report.workspace.copy(cwd = "/other")),
        )) assertNull(resolve(other))
        assertEquals(revision,plan.revision)
        assertEquals("电脑默认",row(run)["model"])
        val pinned = original.copy(model = "reported", followsDesktopModel = false)
        assertEquals(pinned,resolve())
        assertEquals(revision + 1,plan.revision)
        assertEquals("reported",row(run)["model"])
        assertEquals(original.title,row(run)["title"])
        assertEquals(original.hostName,row(run)["hostName"])
        assertNull(resolve(report.copy(model = "other")))
        assertNull(resolve())
        assertFalse(original.sameBinding(pinned))
        assertFalse(original.sameBinding(original.copy(followsDesktopModel = false)))
        assertEquals(pinned,plan.leave("a")?.peer)
        plan.finish(run,"cancelled")
        assertNull(resolve())
    }

    @Test fun sharingAndNumberedDelegationUsePinnedOwnerAndRecipientWithoutChangingRoute() {
        for (id in listOf("a","b")) {
            peers[id] = add(id).copy(model = "电脑默认", followsDesktopModel = true)
        }
        val request = TeamRequest("共同目标",listOf(
            TeamPick("a",options = listOf(TeamOption("b","只复核该项"))),TeamPick("b")))
        val (one,two) = plan.confirm(plan.preview(request).token)
        for (run in listOf(one,two)) {
            val job = start(run)
            val id = job.peer.id
            val observed = peers.getValue(id).copy(model = "pinned-$id", followsDesktopModel = false)
            peers[id] = observed
            assertNotNull(plan.resolveDesktopModel(run,observed,observed.turn))
            finish(job,if (id == "a") "1" else "原回执")
        }
        val source = peers.getValue("a")
        val target = peers.getValue("b")
        fun share() = plan.preview(TeamRequest("共同目标",listOf(TeamPick("b",sources = listOf(one))),"summary"))
        val summary = share()
        assertTrue(summary.frame().toString().contains("参考回复"))
        peers["a"] = source.copy(model = "other")
        assertThrows(IllegalStateException::class.java) { plan.confirm(summary.token) }
        assertThrows(IllegalStateException::class.java) { share() }
        assertThrows(IllegalStateException::class.java) { plan.previewFollowup(one) }
        peers["a"] = source
        for (changed in listOf(target.copy(model = "other"), target.copy(turn = "other"),
            target.copy(route = "other"), target.copy(agent = "PI"), target.copy(lease = "other"))) {
            peers["b"] = changed
            assertThrows(IllegalStateException::class.java) { plan.previewFollowup(one) }
        }
        peers["b"] = target
        val delegated = plan.previewFollowup(one)
        assertFalse(plan.active)
        assertTrue(delegated.frame().toString().contains("pinned-b"))
        val item = start(plan.confirm(delegated.token).single())
        assertEquals(target,item.peer)
        assertTrue(item.prompt.contains("只复核该项"))
        assertFalse(item.prompt.contains("原回执"))
        finish(item,"ok")
    }

    @Test fun expiredOrChangedDesktopPreviewMustNotUseResolutionInPlaceOfConfirmation() {
        val original = add("a").copy(model = "电脑默认", followsDesktopModel = true)
        peers["a"] = original
        val expired = plan.preview(request("a"))
        clock += 180_000
        assertThrows(IllegalStateException::class.java) { plan.confirm(expired.token) }
        val run = stage("a").single()
        val changed = original.copy(model = "known-now", followsDesktopModel = false)
        peers["a"] = changed
        assertNull(plan.take(run))
        assertNull(plan.resolveDesktopModel(run,changed,changed.turn))
        assertEquals("changed",row(run)["state"])
        assertEquals("电脑默认",row(run)["model"])
    }
}
