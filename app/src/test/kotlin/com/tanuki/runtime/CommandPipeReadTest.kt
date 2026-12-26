package com.tanuki.runtime

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class CommandPipeReadTest {
    @Test fun lastWriteBetweenEmptyPollAndProcessExitIsDrained() {
        for (tail in listOf("TANUKI_ENGINE_OK", "TANUKI_IDENTITY pid=222 ppid=111 uid=17 euid=17 gid=17 pgid=222\n")) {
            var alive = true
            val input = object : ByteArrayInputStream(tail.toByteArray()) {
                override fun available(): Int {
                    if (!alive) return super.available()
                    // 第一次查询时管道为空。读线程拿到结果之前，子进程写入最后一段并退出。
                    alive = false
                    return 0
                }
            }
            val buffer = ByteArray(8)
            val result = StringBuilder()
            while (true) {
                val count = readCommandPipe(input, buffer) { alive }
                if (count < 0) break
                check(count > 0)
                result.append(buffer.decodeToString(0, count))
            }
            assertEquals(tail, result.toString())
        }
    }

    @Test fun emptyPipeDoesNotBlockOnAnotherOpenWriter() {
        val input = object : InputStream() {
            override fun read(): Int = throw AssertionError("没有可用字节时不能等待读取或 EOF")
        }
        val buffer = ByteArray(8)
        assertEquals(0, readCommandPipe(input, buffer) { true })
        assertEquals(-1, readCommandPipe(input, buffer) { false })
    }

    @Test fun doesNotReadBeyondTheReportedByteCount() {
        val input = object : ByteArrayInputStream("abc".toByteArray()) {
            override fun available(): Int = minOf(1, super.available())
        }
        val buffer = ByteArray(8)
        for (letter in "abc") {
            assertEquals(1, readCommandPipe(input, buffer) { false })
            assertEquals(letter.code, buffer[0].toInt())
        }
        assertEquals(-1, readCommandPipe(input, buffer) { false })
    }
}
