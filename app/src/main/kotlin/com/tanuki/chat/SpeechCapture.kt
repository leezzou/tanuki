package com.tanuki.chat

import kotlin.math.log10
import kotlin.math.roundToInt

/** 只有 sentence 会提交。已通过字幕打断的轮次不会收到第二次打断。 */
internal data class SpeechHeard(val interrupted: Long?, val sentence: String?)

/** 与输出并行的输入通道。系统识别服务可能逐句返回，也可能在同一请求内提供多个分段。 */
internal class SpeechCapture(private val turn: SpeechTurn) {
    private var serial = 0L
    private var source: Long? = null
    private var echo = SpeechEcho()
    private var failures = 0
    private var lastLevel = -100L
    var micLevel = 0
        private set
    var hearing = false
        private set
    var partial = ""
        private set
    var duplex = true
        private set
    val allowed get() = turn.active && !turn.muted && turn.phase != SpeechTurn.Phase.CONNECTING &&
        (duplex || turn.responseId == null)

    fun reset() {
        close()
        echo = SpeechEcho()
        lastLevel = -100L
        failures = 0
        duplex = true
    }

    /** 每次重试都需要独立的识别请求。耗尽重试且已有回答时，先让回答播完。 */
    fun retry(id: Long): Boolean {
        if (!accepts(id)) return false
        close()
        if (++failures <= 2) return true
        if (turn.responseId != null) {
            duplex = false
            failures = 0
        }
        return false
    }

    fun open(): Long {
        check(allowed)
        close()
        return (++serial).also { source = it }
    }

    fun close() {
        if (turn.muted) failures = 0
        echo.clearPartial()
        source = null
        micLevel = 0
        hearing = false
        partial = ""
    }

    fun accepts(id: Long) = source == id && allowed

    fun ready(id: Long): Boolean {
        if (!accepts(id)) return false
        hearing = true
        if (turn.responseId == null) turn.hearing(turn.token)
        return true
    }

    fun paused(id: Long) {
        if (!accepts(id)) return
        hearing = false
        micLevel = 0
    }

    fun level(id: Long, value: Int, now: Long): Boolean {
        if (!accepts(id) || !hearing || now - lastLevel < 100) return false
        val next = value.coerceIn(0, 100)
        if (micLevel == next) return false
        micLevel = next
        lastLevel = now
        return true
    }

    fun playing(text: String, now: Long) = echo.playing(text, now)
    fun stopped(now: Long) = echo.stopped(now)

    fun receive(id: Long, text: String, final: Boolean, now: Long): SpeechHeard? {
        if (!ready(id)) return null
        if (final) partial = ""
        val clean = echo.filter(text, now, final) ?: return null
        failures = 0
        val old = turn.responseId
        if (old != null) {
            // 一个孤立的音节不足以丢弃回答。常用的「停」允许提前触发。
            if (!final && clean != "停" && clean.count(Char::isLetterOrDigit) < 2) return null
            if (!turn.resume()) return null
        }
        if (!final) {
            partial = clean
            return SpeechHeard(old, null)
        }
        return SpeechHeard(old, turn.finish(turn.token, clean) ?: return null)
    }
}

/**
 * 声学消回声可能不可用，识别服务也可能自行打开麦克风。
 * 只比对本通电话近期实际交给 TTS 的文字，不记录录音或整段历史。
 */
private class SpeechEcho {
    private val numbers = Regex("[0-9零〇一二三四五六七八九十百千万亿两]+")
    private var spoken = ""
    private var folded = ""
    private var expires = 0L
    private var matchedPartial = false

    fun playing(text: String, now: Long) {
        if (now > expires) spoken = ""
        spoken = (spoken + compact(text)).takeLast(960)
        folded = numbers.replace(spoken, "#")
        expires = Long.MAX_VALUE
    }

    fun stopped(now: Long) {
        expires = now + 2_500
    }

    fun clearPartial() {
        matchedPartial = false
    }

    fun filter(raw: String, now: Long, final: Boolean): String? {
        val lateFinal = matchedPartial && final
        if (final) matchedPartial = false
        val text = raw.trim()
        if (text.isEmpty() || text.length > 8_000) return null
        val key = compact(text)
        if (key.isEmpty()) return null
        if (spoken.isEmpty() || (!lateFinal && now > expires)) return text
        // 同一数字在中文 TTS 和识别结果中可能分别写成「二十六」和「26」。
        if (key in spoken || ('#' in folded && numbers.replace(key, "#") in folded)) {
            if (!final) matchedPartial = true
            return null
        }

        // 同一识别片段可能先收到扬声器的句尾，再收到用户的打断词。
        // 不随意裁剪普通指令的开头，以免改变原意，尤其不能把否定句裁成肯定句。
        val prefix = commonPrefix(key)
        if (prefix >= 4 && prefix < key.length && spoken.endsWith(key.substring(0, prefix))) {
            val tail = key.substring(prefix)
            if (isInterruption(tail) && tail !in spoken && !spoken.endsWith("不要") && !spoken.endsWith("别")) {
                var letters = 0
                for (i in text.indices) {
                    if (text[i].isLetterOrDigit() && ++letters == prefix + 1) {
                        return text.substring(i)
                    }
                }
            }
        }
        if (isInterruption(key) || !nearEcho(key)) return text
        if (!final) matchedPartial = true
        return null
    }

    private fun isInterruption(key: String) = key.startsWith("停") || key.startsWith("等一下") ||
        key.startsWith("等等") || key.startsWith("别") || key.startsWith("不要") || key.startsWith("先别") ||
        key.startsWith("不可以") || key.startsWith("stop") || key.startsWith("wait")

    private fun compact(s: String) = buildString(s.length) {
        for (letter in s) if (letter.isLetterOrDigit()) append(letter.lowercaseChar())
    }

    private fun commonPrefix(key: String): Int {
        var low = 0
        var high = minOf(spoken.length, key.length)
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (key.substring(0, mid) in spoken) low = mid else high = mid - 1
        }
        return low
    }

    // 允许同音错字、增漏字和数字读法差别。只保留一行距离表，限制主线程最坏开销。
    private fun nearEcho(key: String): Boolean {
        if (key.length !in 4..320) return false
        val tolerance = maxOf(1, key.length / 5)
        val cost = IntArray(key.length + 1) { it }
        for (letter in spoken) {
            var diagonal = 0
            for (j in 1..key.length) {
                val previous = cost[j]
                cost[j] = minOf(previous + 1, cost[j - 1] + 1, diagonal + if (letter == key[j - 1]) 0 else 1)
                diagonal = previous
            }
            if (cost.last() <= tolerance) return true
        }
        return false
    }
}

/** 显示相对输入强度，不当作声压计。系统识别服务的 RMS 范围由服务决定。 */
internal object SpeechLevel {
    fun system(db: Float): Int =
        if (db.isFinite()) (db.coerceIn(0f, 12f) * (100f / 12f)).roundToInt() else 0

    fun pcm(buffer: ByteArray, size: Int): Int {
        val samples = size / 2
        if (samples == 0) return 0
        var energy = 0L
        for (i in 0 until samples) {
            val sample = (buffer[2 * i].toInt() and 255) or (buffer[2 * i + 1].toInt() shl 8)
            energy += sample * sample
        }
        if (energy == 0L) return 0
        // 16 位有符号小端 PCM，取均方根相对满幅的分贝值，显示区间 -60 至 -6 dBFS。
        val db = 10.0 * log10(energy.toDouble() / samples / (32768.0 * 32768.0))
        return ((db + 60) * 100 / 54).roundToInt().coerceIn(0, 100)
    }
}
