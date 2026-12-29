// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/** 按原始分片增量解码，完整的 SSE 空行才提交该帧。不把 EOF 补成空行。 */
internal class ChannelUsageWire(
    private val protocol: String,
    private val sse: Boolean,
    private val counts: ChannelUsagePackets,
) {
    private val decoder = StandardCharsets.UTF_8.newDecoder()
    private val input = ByteBuffer.allocate(4096)
    private val chars = CharBuffer.allocate(4096)
    private var first = true
    private var cr = false
    private var event: String? = null
    private var pending: Map<String, Any>? = null
    private val json = ChannelUsageJson {
        if (sse) {
            check(pending == null)
            pending = it.toMap()
        } else counts.accept(protocol, false, null, it)
    }

    fun byte(b: Byte) {
        input.put(b)
        if (!input.hasRemaining()) decode(false)
    }

    fun bytes(bytes: ByteArray, off: Int, len: Int) {
        var i = off
        while (i < off + len) {
            val n = minOf(input.remaining(), off + len - i)
            input.put(bytes, i, n)
            i += n
            if (!input.hasRemaining()) decode(false)
        }
    }

    private fun decode(end: Boolean) {
        input.flip()
        val result = decoder.decode(input, chars, end)
        chars.flip()
        while (chars.hasRemaining()) {
            val c = chars.get()
            if (first) {
                first = false
                if (c == '\uFEFF') continue
            }
            if (sse) receive(c) else json.read(c)
        }
        check(result.isUnderflow)
        chars.clear()
        input.compact()
    }

    fun end() {
        decode(true)
        if (!sse) {
            json.finish()
            if (!counts.complete && counts.failure == null) counts.reject(UsageOutcome.PROTOCOL)
        } else if (dataLine || event != null || field == Field.DATA || field == Field.EVENT ||
            word.toString() == "data" || word.toString() == "event") {
            counts.reject(UsageOutcome.INTERRUPTED)
        }
    }

    private enum class Field { NAME, DATA, EVENT, IGNORE }
    private var field = Field.NAME
    private val word = StringBuilder(64)
    private var blank = true
    private var space = false
    private var dataLine = false
    private var marker = 0
    private var ended = false

    private fun receive(c: Char) {
        val skip = c == '\n' && cr
        cr = c == '\r'
        if (skip) return
        if (cr || c == '\n') {
            if (blank) dispatch()
            else {
                if (field == Field.NAME) startField()
                if (field == Field.EVENT) event = word.toString().trim()
            }
            blank = true
            space = false
            field = Field.NAME
            word.setLength(0)
            return
        }
        blank = false
        if (field == Field.NAME && c == ':') return startField()
        if (space) {
            space = false
            if (c == ' ') return
        }
        when (field) {
            Field.NAME, Field.EVENT -> if (word.length < 64) word.append(c) else field = Field.IGNORE
            Field.DATA -> data(c)
            Field.IGNORE -> Unit
        }
    }

    private fun startField() {
        field = when (word.toString()) {
            "data" -> {
                if (dataLine) data('\n')
                dataLine = true
                Field.DATA
            }
            "event" -> Field.EVENT
            else -> Field.IGNORE
        }
        word.setLength(0)
        space = true
    }

    private fun data(c: Char) {
        if (marker == 0) {
            if (c == ' ' || c == '\n' || c == '\t') return
            if (c != '[') marker = -1
        }
        if (marker < 0) json.read(c)
        else if (marker < DONE.length) check(c == DONE[marker++])
        else check(c == ' ' || c == '\n' || c == '\t')
    }

    private fun dispatch() {
        if (dataLine) {
            if (marker == DONE.length) {
                check(event.isNullOrEmpty() || event == "done")
                ended = true
            } else {
                json.finish()
                val item = checkNotNull(pending)
                // 结束标记后的附加帧不能覆盖上一次有效的供应商计数。
                if (ended) counts.reject(UsageOutcome.PROTOCOL)
                else counts.accept(protocol, true, event, item)
            }
            json.reset()
            dataLine = false
            marker = 0
            pending = null
        } else if (event == "error") counts.reject(UsageOutcome.UPSTREAM)
        event = null
    }

    private companion object {
        const val DONE = "[DONE]"
    }
}
