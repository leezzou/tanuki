package com.tanuki.chat

/** 每次识别使用独立代次。字幕不能直接发送，只有当前代次的首个完整结果才会转到等待。 */
internal class SpeechTurn {
    enum class Phase(val key: String) {
        IDLE(""), CONNECTING("starting"), PREPARING("starting"), LISTENING("listening"),
        WAITING("waiting"), SPEAKING("speaking"), MUTED("muted"), ERROR("error")
    }

    var phase = Phase.IDLE
        private set
    var token = 0L
        private set
    var muted = false
        private set
    var caption = ""
        private set
    private var retries = 0
    private var response: SpeechReply? = null
    val responseId: Long? get() = response?.id
    val active get() = phase != Phase.IDLE && phase != Phase.ERROR

    private fun next(target: Phase, text: String = "") {
        ++token
        phase = target
        caption = text
    }

    fun start() {
        response = null
        muted = false
        retries = 0
        next(Phase.CONNECTING)
    }

    fun end(error: String? = null) {
        response = null
        muted = false
        next(if (error == null) Phase.IDLE else Phase.ERROR, error.orEmpty())
    }

    private fun prepare() = next(if (muted) Phase.MUTED else Phase.PREPARING)

    fun ready(id: Long): Boolean {
        if (token != id || phase != Phase.CONNECTING) return false
        prepare()
        return true
    }

    fun mute() {
        if (!active) return
        muted = !muted
        // 静音不丢弃待处理的回复，也不取消正在朗读的文字。
        when (phase) {
            Phase.PREPARING, Phase.LISTENING -> next(Phase.MUTED)
            Phase.MUTED -> { retries = 0; prepare() }
            else -> Unit
        }
    }

    fun accepts(id: Long) = token == id && !muted && (phase == Phase.PREPARING || phase == Phase.LISTENING)

    fun hearing(id: Long, text: String? = null): Boolean {
        if (!accepts(id)) return false
        phase = Phase.LISTENING
        if (text != null) caption = text
        return true
    }

    fun finish(id: Long, text: String): String? {
        if (!accepts(id) || text.isBlank()) return null
        retries = 0
        val sentence = text.trim()
        next(Phase.WAITING, sentence)
        response = SpeechReply(token)
        return sentence
    }

    fun retry(id: Long): Boolean {
        if (!accepts(id) || retries >= 2) return false
        retries++
        prepare()
        return true
    }

    fun speak(text: String): Boolean {
        if (phase != Phase.WAITING || text.isBlank()) return false
        next(Phase.SPEAKING, text)
        return true
    }

    fun offer(id: Long, text: String, final: Boolean): Boolean {
        val current = response ?: return false
        return current.id == id && current.update(text, final)
    }

    /** 只在朗读引擎空闲时调用。上一句读完、模型还没结束时，保持麦克风关闭。 */
    fun advance(limit: Int): SpeechStep {
        val current = response ?: return SpeechStep.Inactive
        val text = current.take(limit)
        if (text != null) {
            if (phase == Phase.SPEAKING) next(Phase.SPEAKING, text) else check(speak(text))
            return SpeechStep.Read(text)
        }
        if (!current.finished) {
            if (phase == Phase.SPEAKING) next(Phase.WAITING, caption)
            return SpeechStep.Waiting
        }
        if (!current.spoken) {
            response = null
            return SpeechStep.Empty
        }
        resume()
        return SpeechStep.Resume
    }

    fun resume(): Boolean {
        if (phase != Phase.WAITING && phase != Phase.SPEAKING) return false
        response = null
        prepare()
        return true
    }
}

internal sealed interface SpeechStep {
    data class Read(val text: String) : SpeechStep
    data object Waiting : SpeechStep
    data object Resume : SpeechStep
    data object Empty : SpeechStep
    data object Inactive : SpeechStep
}

/**
 * 输入是当前助手文本的累计快照，可能被回滚、改写，或在工具执行前清空。
 * 只在 TTS 空闲时从最新快照取一段，未提交给 TTS 的旧尾部不会排入系统队列。
 */
private class SpeechReply(val id: Long) {
    private var text = ""
    private var cursor = 0
    private var scanned = 0
    private var boundary = 0
    private val delivered = linkedMapOf<String, Int>()
    private val occurrences = mutableMapOf<String, Int>()
    var finished = false
        private set
    val spoken get() = delivered.isNotEmpty()

    fun update(snapshot: String, final: Boolean): Boolean {
        if (finished || (!final && snapshot == text)) return false
        if (snapshot.startsWith(text)) {
            // 上一帧末尾可能是尚未确认的小数点。
            if (scanned == text.length && text.endsWith('.') && cursor < scanned && boundary <= cursor) scanned--
        } else {
            // 已读前缀被重写时重新定位，按本轮已读内容与出现次数消重，保留原文中有意的重复句。
            if (!snapshot.regionMatches(0, text, 0, cursor)) {
                cursor = 0
                occurrences.clear()
            }
            scanned = cursor
            boundary = cursor
        }
        text = snapshot
        finished = final
        return true
    }

    fun take(limit: Int): String? {
        require(limit >= 2)
        while (cursor < text.length) {
            if (boundary <= cursor) {
                boundary = sentenceEnd() ?: return null
                scanned = boundary
            }
            val end = chunkEnd(text, cursor, boundary, limit)
            val piece = text.substring(cursor, end)
            cursor = end
            val key = piece.trim { it.isWhitespace() || it in PAUSES || it in CLOSERS }
            if (key.isBlank()) continue
            val count = (occurrences[key] ?: 0) + 1
            occurrences[key] = count
            if (count <= (delivered[key] ?: 0)) continue
            delivered[key] = count
            if (delivered.size > 2048) {
                val oldest = delivered.keys.first()
                delivered.remove(oldest)
                occurrences.remove(oldest)
            }
            return piece
        }
        return null
    }

    private fun sentenceEnd(): Int? {
        while (scanned < text.length) {
            val at = scanned++
            val c = text[at]
            if (c !in PAUSES) continue
            if (c == '.') {
                val next = text.getOrNull(scanned)
                if (next != null && !next.isWhitespace() && next !in CLOSERS) continue
                if (next == null && !finished && text.getOrNull(at - 1)?.isDigit() == true) continue
            }
            var last = scanned
            while (last < text.length && (text[last] in PAUSES || text[last] in CLOSERS)) last++
            return last
        }
        return text.length.takeIf { finished }
    }

    private companion object {
        const val PAUSES = "。！？；.!?;\n"
        const val CLOSERS = "”’」』）】\")"
    }
}

private fun chunkEnd(text: String, from: Int, until: Int, limit: Int): Int {
    var end = from + minOf(limit, until - from)
    if (end < until) {
        val pause = (end - 1 downTo from + limit / 2).firstOrNull { text[it] in "。！？；.!?;\n " }
        if (pause != null) end = pause + 1
        else if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
    }
    return end
}

/** 按朗读服务限制逐段取文本。优先在停顿处切分，避免切断 UTF-16 代理对。 */
internal fun speechChunks(text: String, limit: Int): Sequence<String> = sequence {
    require(limit >= 2)
    var from = 0
    while (from < text.length) {
        val end = chunkEnd(text, from, text.length, limit)
        yield(text.substring(from, end))
        from = end
    }
}
