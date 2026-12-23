package com.tanuki.chat

import org.junit.Assert.*
import org.junit.Test

class SpeechDuplexTest {
    private val call = SpeechTurn().apply {
        start()
        check(ready(token))
    }
    private val input = call.input
    private val mic = input.open().also { check(input.ready(it)) }
    private var now = 1000L
    private fun hear(text: String, final: Boolean = true, source: Long = mic) =
        input.receive(source, text, final, now)

    private fun ask(): Long {
        assertEquals("天气怎么样", hear("天气怎么样")?.sentence)
        return checkNotNull(call.responseId)
    }

    private fun play(text: String = "明天多云，最高气温二十六度。"): Long {
        val reply = ask()
        assertTrue(call.offer(reply, text, false))
        assertEquals(SpeechStep.Read(text), call.advance(320))
        input.playing(text, now)
        return reply
    }

    @Test fun partialCanInterruptWhileSpeakingAndKeepsTheSameMicUntilFinal() {
        val old = play()
        assertTrue(input.hearing)
        assertEquals("speaking", call.phase.key)
        assertEquals(SpeechHeard(old, null), hear("等一下", false))
        assertEquals("等一下", input.partial)
        assertEquals("listening", call.phase.key)
        assertNull(call.responseId)
        assertFalse(call.offer(old, "迟到的回复。", true))
        assertEquals(SpeechHeard(null, null), hear("等一下讲", false))
        assertEquals(SpeechHeard(null, "等一下，讲今天的"), hear("等一下，讲今天的"))
        assertTrue(input.hearing)
        assertEquals("", input.partial)
        assertNotEquals(old, call.responseId)
        assertEquals("waiting", call.phase.key)
    }

    @Test fun finalAloneAlsoInterruptsWhileWaitingForTheFirstToken() {
        val old = ask()
        assertTrue(input.hearing)
        assertEquals(SpeechHeard(old, "换个问题"), hear("换个问题"))
        assertNotEquals(old, call.responseId)
        assertFalse(call.offer(old, "旧的回答", true))
    }

    @Test fun exactAndNearEchoCannotInterruptOrSubmitIncludingAcrossSentences() {
        val old = play()
        assertNull(hear("明 天，多云", false))
        assertNull(hear("明天多云最搞气温二十六度"))
        assertNull(hear("最高气温二十六度"))
        assertNull(hear("最高气温26度"))
        assertEquals(SpeechStep.Waiting, call.advance(320))
        input.stopped(now)
        input.playing("晚上有雨。", now)
        assertNull(hear("二十六度 晚上有雨"))
        assertEquals("", input.partial)
        assertEquals(old, call.responseId)
    }

    @Test fun lateEchoHasABoundedTailAndNewCallsDoNotShareIt() {
        val old = play("Hello, WORLD!")
        input.stopped(now)
        assertTrue(call.offer(old, "Hello, WORLD!", true))
        assertEquals(SpeechStep.Resume, call.advance(320))
        now += 800
        assertNull(hear("hello world"))
        now += 4_000
        assertEquals("hello world", hear("hello world")?.sentence)
        input.playing("你好", now)
        call.end()
        call.start()
        assertTrue(call.ready(call.token))
        assertNull(hear("上一次回调"))
        assertEquals("你好", hear("你好", source = input.open())?.sentence)
    }

    @Test fun echoPrefixDoesNotHideAnInterruptionOrDropImportantNegation() {
        val old = play()
        assertEquals(SpeechHeard(old, "不要继续"), hear("最高气温二十六度，不要继续"))
        input.stopped(now)
        assertEquals("不要继续删除文件", hear("不要继续删除文件")?.sentence)
    }

    @Test fun muteInvalidatesPendingRecognitionWithoutInvalidatingTts() {
        val old = play()
        call.mute()
        assertFalse(input.hearing)
        assertFalse(input.allowed)
        assertNull(hear("迟到的识别"))
        assertEquals(old, call.responseId)
        call.mute()
        val next = input.open()
        assertFalse(input.ready(mic))
        assertTrue(input.ready(next))
        assertNull(hear("上一轮通知"))
        assertEquals(old, hear("停", source = next)?.interrupted)
        assertTrue(input.hearing)
        call.end()
        assertFalse(input.hearing)
        assertNull(hear("挂断后", source = next))
    }

    @Test fun lateCallbacksAndConcurrentFailureAreIsolatedFromTheResponse() {
        val old = ask()
        input.close()
        assertNull(hear("迟到的识别结果"))
        repeat(2) { assertTrue(input.retry(input.open())) }
        assertFalse(input.retry(input.open()))
        assertFalse(input.allowed)
        assertFalse(input.duplex)
        assertEquals(old, call.responseId)
        assertTrue(call.offer(old, "正常回答。", true))
        assertEquals(SpeechStep.Read("正常回答。"), call.advance(320))
        assertFalse(input.allowed)
        assertEquals(SpeechStep.Resume, call.advance(320))
        assertTrue(input.allowed)
        call.end()
        call.start()
        assertTrue(call.ready(call.token))
        assertTrue(input.duplex)
    }

    @Test fun noSpeechNoiseOrSinglePartialDoesNotInterrupt() {
        val old = play()
        assertNull(hear("。 …", false))
        assertNull(hear("啊", false))
        assertEquals(old, call.responseId)
        assertEquals("", input.partial)
        assertEquals(old, hear("停", false)?.interrupted)
    }

    @Test fun directRecognizerCanRestartDuringPlaybackAndIgnoreOldCallbacks() {
        val old = play()
        input.paused(mic)
        assertFalse(input.hearing)
        input.close()
        val current = input.open()
        assertTrue(input.ready(current))
        assertEquals("speaking", call.phase.key)
        assertNull(hear("过期识别"))
        assertNull(hear("明天多云", source = current))
        assertEquals(SpeechHeard(old, "讲一下后天"), hear("讲一下后天", source = current))
    }

    @Test fun aNegativePrefixCannotBeStrippedOffAnInstruction() {
        val old = play("请不要删除。")
        assertEquals(SpeechHeard(old, "请不要删除文件夹"), hear("请不要删除文件夹"))
    }

    @Test fun anEchoPartialBlocksADelayedNetworkFinal() {
        val old = play()
        assertNull(hear("最高气温二十六", false))
        input.stopped(now)
        now += 5_000
        assertNull(hear("最高气温二十六度"))
        assertEquals(old, call.responseId)
        assertEquals("最高气温二十六度", hear("最高气温二十六度")?.sentence)
    }

    @Test fun inputMeterThrottlesAndRejectsStaleFramesAcrossMuteAndEnd() {
        assertTrue(input.level(mic, 45, now))
        assertFalse(input.level(mic, 60, now + 99))
        assertEquals(45, input.micLevel)
        assertTrue(input.level(mic, 200, now + 100))
        assertEquals(100, input.micLevel)
        call.mute()
        assertEquals(0, input.micLevel)
        call.mute()
        val next = input.open()
        assertTrue(input.ready(next))
        assertFalse(input.level(mic, 99, now + 200))
        assertTrue(input.level(next, 58, now + 200))
        input.paused(next)
        assertEquals(0, input.micLevel)
        assertFalse(input.level(next, 45, now + 300))
        call.end()
        assertEquals(0, input.micLevel)
    }

    @Test fun relativeLevelsAreBoundedForPcmAndProviderRms() {
        assertEquals(0, SpeechLevel.system(Float.NaN))
        assertEquals(0, SpeechLevel.system(-2f))
        assertEquals(50, SpeechLevel.system(6f))
        assertEquals(100, SpeechLevel.system(24f))
        assertEquals(0, SpeechLevel.pcm(ByteArray(640), 640))
        assertEquals(100, SpeechLevel.pcm(byteArrayOf(0, -128), 2))
        assertEquals(100, SpeechLevel.pcm(byteArrayOf(-1, 127), 2))
        assertEquals(SpeechLevel.pcm(byteArrayOf(0, -16), 2), SpeechLevel.pcm(byteArrayOf(0, 16), 2))
        assertTrue(SpeechLevel.pcm(byteArrayOf(0, 16), 2) in 70..85)
    }
}
