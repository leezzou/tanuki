package com.tanuki

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/** 只在显式的模拟器输入测量中使用。仅收测试按键、固定控制符和计数，不记录终端内容。 */
internal class TerminalInputTimes {
    companion object {
        private const val ROUNDS = 10
        private const val BURST = 262144

        // 每轮先通知手机，再等 Tab。繁忙轮持续写，能读取时立即回传标记，不等待本轮文字全部生成。
        val script = """
            for trial in range(${ROUNDS * 2}):
                os.write(1,b'\x1d')
                replied=False
                for part in range(${BURST / 4096} if trial >= $ROUNDS else 0):
                    if not replied and select.select([0],[],[],0)[0]:
                        assert os.read(0,1)==b'\t'
                        os.write(1,b'\x1f')
                        replied=True
                    assert os.write(1,b'z'*4096)==4096
                if not replied:
                    assert select.select([0],[],[],8)[0]
                    assert os.read(0,1)==b'\t'
                    os.write(1,b'\x1f')
            os.write(1,b'\x1b[6n')
        """.trimIndent()
    }

    private class Sample {
        val begin = CompletableDeferred<Unit>()
        val actionNs = AtomicLong()
        var typedNs = 0L
        var beforeOutput = 0
        var untilEcho = 0
        val arrival = CompletableDeferred<Long>()
    }

    private val samples = List(ROUNDS * 2) { Sample() }
    private var next = 0
    private var echoed = 0
    private var written = 0

    /** 仅主线程的消息接收回调调用。 */
    fun output(text: String) {
        for (c in text) when (c) {
            'z' -> written++
            '\u001d' -> {
                check(echoed == next && written == (next - ROUNDS).coerceAtLeast(0) * BURST)
                samples[next++].begin.complete(Unit)
            }
            '\u001f' -> {
                val sample = samples[echoed++]
                check(sample.typedNs > 0)
                sample.untilEcho = written
                check(sample.arrival.complete(System.nanoTime()))
            }
        }
    }

    fun typed(data: String?) {
        val sample = samples[echoed]
        check(data == "\t" && sample.typedNs == 0L && sample.actionNs.get() > 0)
        sample.typedNs = System.nanoTime()
        sample.beforeOutput = written
    }

    suspend fun exercise(press: (() -> Unit) -> Unit) {
        for (sample in samples) withTimeout(12_000) {
            sample.begin.await()
            press { sample.actionNs.set(System.nanoTime()) }
            sample.arrival.await()
        }
    }

    suspend fun report(engine: String) {
        check(next == samples.size && echoed == next && written == BURST * ROUNDS)
        for ((run, group) in samples.chunked(ROUNDS).withIndex()) {
            val dispatch = group.map { (it.typedNs - it.actionNs.get()) / 1000 }.sorted()
            val echo = group.map { (it.arrival.await() - it.actionNs.get()) / 1000 }.sorted()
            val inBurst = if (run == 0) 0 else group.withIndex().count {
                it.value.beforeOutput < BURST * (it.index + 1)
            }
            val queued = group.sumOf { it.untilEcho - it.beforeOutput }
            check(dispatch.first() >= 0 && echo.first() >= 0)
            Log.i("DOUYA_BENCH", "engine=$engine inputBurst=${run * BURST} samples=$ROUNDS during=$inBurst " +
                "bytesUntilEcho=$queued dispatchUs=${dispatch.joinToString(",")} echoUs=${echo.joinToString(",")}")
        }
    }
}
