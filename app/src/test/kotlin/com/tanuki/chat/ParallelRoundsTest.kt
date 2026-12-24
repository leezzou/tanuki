package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class ParallelRoundsTest {
    private var here = true
    private val peers = listOf("a", "b", "c").associateWith {
        ParallelPeer(it, "pipe-$it", 3, "Agent $it", "会话 $it", "model-$it", true)
    }.toMutableMap()
    private val sent = mutableListOf<Pair<String, String>>()
    private val stopped = mutableListOf<String>()
    private val room = ParallelRounds(
        { here }, { peers[it] },
        { id, text ->
            val peer = peers.getValue(id)
            check(peer.ready)
            sent.add(id to text)
            peers[id] = peer.copy(attempt = peer.attempt + 1, ready = false)
        },
        { stopped.add(it) }
    )
    private fun start(leader: String? = null, confirm: Boolean = leader != null, split: Boolean = false,
                      token: String = room.token, text: String = "目标") {
        room.start(token, listOf("a", "b"), text, if (split) "split" else "independent",
            if (split) mapOf("a" to "甲任务", "b" to "乙任务") else emptyMap(),
            peers.mapValues { it.value.marker }, leader, confirm)
    }
    private fun finish(id: String, answer: String, type: String = "done") {
        val peer = peers.getValue(id)
        peers[id] = peer.copy(ready = true)
        room.finish(id, peer.connection, peer.attempt, type, answer)
    }
    @Test fun separateRolesAndOnlyExplicitlyApprovedResults() {
        assertThrows(IllegalArgumentException::class.java) { start("c", confirm = false) }
        assertTrue(sent.isEmpty())
        start(split = true)
        assertEquals(listOf("a", "b"), sent.map { it.first })
        assertTrue(sent[0].second.contains("甲任务"))
        assertFalse(sent[0].second.contains("乙任务"))
        assertTrue(sent[1].second.contains("乙任务"))
        finish("b", "答案乙")
        finish("a", "答案甲")
        assertEquals(2, sent.size)
        assertFalse(room.active)
        assertTrue(room.frames.toString().contains("答案乙"))
    }

    @Test fun waitsForEveryoneAndSummarizesOnlyThisTurnExactlyOnce() {
        val token = room.token
        start("c")
        assertThrows(IllegalStateException::class.java) { start("c") }
        room.finish("a", "other", 4, "done", "其他连接")
        room.finish("a", "pipe-a", 3, "done", "上轮")
        finish("b", "第一条")
        assertEquals(2, sent.size)
        finish("a", "第二条")
        assertEquals("c", sent.last().first)
        val prompt = sent.last().second
        assertTrue("第一条" in prompt && "第二条" in prompt && "上轮" !in prompt && "其他连接" !in prompt)
        finish("a", "重复结束")
        assertEquals(3, sent.size)
        finish("c", "汇总完成")
        assertTrue(room.frames.toString().contains("汇总完成"))
        assertFalse(room.active)
        assertThrows(IllegalStateException::class.java) { start(token = token) }
        start("c")
        finish("a", "新答案")
        finish("b", "敏感错误", "error")
        assertTrue("新答案" in sent.last().second && "第一条" !in sent.last().second && "敏感错误" !in sent.last().second)
    }

    @Test fun participantMaySummarizeButInterveningTurnRevokesAutoSend() {
        start("a")
        finish("a", "答复")
        finish("b", "建议")
        assertEquals("a", sent.last().first)
        finish("a", "总结")
        assertFalse(room.active)
        start("a")
        finish("a", "第二轮")
        peers["a"] = peers.getValue("a").copy(attempt = 90)
        finish("b", "不分享")
        assertEquals(5, sent.size)
        assertFalse(room.active)
    }

    @Test fun disconnectChangeHostOrDeleteCannotAutoSend() {
        start("c")
        finish("a", "不分享")
        here = false
        finish("b", "回答")
        assertEquals(2, sent.size)
        assertFalse(room.active)
        here = true
        start("c")
        finish("a", "待删内容")
        room.forget("a")
        finish("b", "回答")
        assertFalse(room.frames.toString().contains("待删内容"))
        assertEquals(4, sent.size)
        start("c")
        peers["c"] = peers.getValue("c").copy(connection = "new")
        finish("a", "回答")
        finish("b", "回答")
        assertEquals(6, sent.size)
    }

    @Test fun cancelStopsOnlyPendingAttemptsAndNeverForwards() {
        start("a")
        finish("a", "回答")
        assertThrows(IllegalStateException::class.java) { room.stop("过期轮次") }
        room.stop(room.frames.first()["id"] as String)
        assertEquals(listOf("b"), stopped)
        finish("b", "取消后迟到")
        assertFalse(room.active)
        assertEquals(2, sent.size)
        assertFalse(room.frames.toString().contains("取消后迟到"))
        start("c")
        finish("a", "", "error")
        finish("b", "  ")
        assertEquals(4, sent.size)
        assertFalse(room.active)
    }

    @Test fun singleCancellationIsNotForwardedAndLongAnswersAreBounded() {
        start("c")
        room.cancelling("a", "pipe-a", 4)
        finish("a", "不转发")
        finish("b", "长".repeat(64000))
        assertEquals(3, sent.size)
        assertFalse(sent.last().second.contains("不转发"))
        assertTrue(sent.last().second.length < 7000)
        assertTrue(sent.last().second.contains("截断"))
    }

    @Test fun staleTargetIsRejectedBeforeAnyWorkStarts() {
        val old = peers.mapValues { it.value.marker }
        peers["b"] = peers.getValue("b").copy(connection = "new")
        assertThrows(IllegalStateException::class.java) {
            room.start(room.token, listOf("a", "b"), "任务", "independent", emptyMap(), old, null, false)
        }
        assertTrue(sent.isEmpty())
        assertTrue(room.frames.isEmpty())
    }

    @Test fun failedCancellationIsVisibleAndSummaryRespectsCancellation() {
        start("c")
        finish("a", "答一")
        finish("b", "答二")
        assertTrue(room.active)
        room.stop(room.frames.first()["id"] as String)
        assertEquals(listOf("c"), stopped)
        finish("c", "", "cancelFailed")
        assertFalse(room.active)
        assertTrue(room.frames.toString().contains("cancelFailed"))
    }

    @Test fun reportsAtMostFourRoundsAndPurgesDeletedThreads() {
        repeat(6) {
            start(text = "仅本轮 $it")
            finish("a", "a$it")
            finish("b", "b$it")
        }
        assertEquals(4, room.frames.size)
        assertEquals("仅本轮 5", room.frames.first()["task"])
        assertEquals("仅本轮 2", room.frames.last()["task"])
        room.forget("b")
        assertTrue(room.frames.isEmpty())
    }

    @Test fun oversizedOrMalformedAssignmentsFailBeforeDispatch() {
        listOf(emptyMap(),mapOf("a" to "任务", "b" to " "),mapOf("a" to "分工", "b" to "长".repeat(1001))).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                room.start(room.token, listOf("a", "b"),"任务","split",bad,
                    peers.mapValues { it.value.marker }, null, false)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { start("c", text = "过".repeat(12001)) }
        assertTrue(sent.isEmpty())
    }

    @Test fun toolAndSpeechUpdatesMustNotRepublishResultOrStartANewTurn() {
        start("c")
        room.tool("a","pipe-a",4,true)
        assertTrue(room.frames.toString().contains("tool=true"))
        val active = room.frames
        room.tool("a","pipe-a",4,true)
        assertSame(active,room.frames)
        finish("a","答复")
        finish("b","工具执行中","cancelled")
        assertFalse(sent.last().second.contains("工具执行中"))
        finish("c","总结")
        val complete = room.frames
        room.tool("a","pipe-a",4,true)
        assertSame(complete,room.frames)
        assertEquals(3, sent.size)
    }
}
