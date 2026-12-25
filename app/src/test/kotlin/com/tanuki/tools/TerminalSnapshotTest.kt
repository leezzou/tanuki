package com.tanuki.tools

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking

class TerminalSnapshotTest {
    @Test fun everyWrapPreservesSameSuffixAsTheOriginalScreenIncludingSurrogatePairs() {
        val screen = TerminalSnapshot()
        var expected = ""
        fun write(data: String) {
            screen.append(data)
            expected = (expected + data).takeLast(65536)
            if (expected.firstOrNull()?.isLowSurrogate() == true) expected = expected.drop(1)
            assertTrue("快照尾部与逐字符参考不一致", screen.snapshot() == expected)
            assertTrue(screen.snapshot() == expected)
        }
        write("")
        write("a".repeat(65535))
        write("🌱")
        write("b".repeat(65534))
        write("c")
        assertEquals(65535, screen.snapshot().length)
        write("d")
        write("标签".repeat(65536) + "🌱")
        val rng = Random(47)
        repeat(256) {
            val text = listOf("x", "🌱", "\r\n", "带空格 ", "\u001b[0K")[rng.nextInt(5)]
            write(text.repeat(rng.nextInt(1, 4200)))
        }
        screen.clear()
        assertEquals("", screen.snapshot())
        expected = ""
        write("另一会话")
    }

    @Test fun attachedScreenIsImmutableAndSmallWritesCannotDisplaceMoreThanTheirOwnSize() {
        val screen = TerminalSnapshot()
        screen.append("回".repeat(65536))
        val original = screen.snapshot()
        repeat(16384) { screen.append("$") }
        assertEquals("回".repeat(65536), original)
        assertTrue(screen.snapshot() == "回".repeat(49152) + "$".repeat(16384))
        screen.clear()
        assertEquals("回".repeat(65536), original)
    }

    @Test fun directEchoDoesNotQueueATimerForEverySingleCharacter() = runBlocking {
        val pieces = mutableListOf<String>()
        val output = TerminalOutput(this) { pieces += it.getValue("data") as String }
        // 这里不让出单线程调度器。无须创建的计时任务连待取消状态也不应占用队列。
        repeat(1024) { output.append("x", immediate = true) }
        assertEquals(1024, pieces.size)
        assertTrue(pieces.all { it == "x" })
        assertEquals(0, coroutineContext.job.children.count())
    }

    @Test fun directEchoPreservesBufferedOutputAndDoesNotSplitUnicodeAtPacketBoundary() = runBlocking {
        val pieces = mutableListOf<String>()
        val output = TerminalOutput(this) { pieces += it.getValue("data") as String }
        val prefix = "a".repeat(16383)
        output.append(prefix)
        output.append("🌱回显", immediate = true)
        output.append("末尾")
        output.flush()
        assertEquals(listOf(prefix, "🌱回显", "末尾"), pieces)
    }
}
