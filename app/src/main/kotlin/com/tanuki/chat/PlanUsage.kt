package com.tanuki.chat

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.json.JSONObject

private val limitCodes =
    setOf("subscription_sharing_usage_limit_exceeded", "subscription_sharing_usage_unavailable")

internal fun planUsageError(text: String): Boolean {
    if (limitCodes.none(text::contains)) return false
    return runCatching {
            ModelChannel.checkDepth(text)
            val obj = JSONObject(text)
            val body = obj.optJSONObject("response") ?: obj
            (body.optJSONObject("error") ?: body).optString("code") in limitCodes
        }
        .getOrDefault(false)
}

/** HTTP 200 后也可能报告额度限制。只观察结构化终止事件，转发不等整行，不缓存对话。 */
internal class PlanUsageStream(
    private val sink: OutputStream,
    private val limited: (Boolean) -> Unit,
) : OutputStream() {
    private val line = ByteArrayOutputStream(256)
    private var tooLarge = false

    override fun write(value: Int) {
        write(byteArrayOf(value.toByte()), 0, 1)
    }

    override fun write(data: ByteArray, off: Int, len: Int) {
        sink.write(data, off, len)
        var start = off
        val end = off + len
        for (index in off until end) {
            if (data[index] != 10.toByte()) continue
            append(data, start, index - start)
            if (!tooLarge) process(line.toString("UTF-8"))
            line.reset()
            tooLarge = false
            start = index + 1
        }
        if (start < end) append(data, start, end - start)
    }

    private fun append(data: ByteArray, off: Int, len: Int) {
        if (line.size() + len > 64 * 1024) tooLarge = true
        if (!tooLarge) line.write(data, off, len)
    }

    private fun process(row: String) {
        if (!row.startsWith("data:")) return
        if ("response.completed" !in row && limitCodes.none(row::contains)) return
        val text = row.substring(5).trim()
        val type =
            runCatching {
                    ModelChannel.checkDepth(text)
                    JSONObject(text).optString("type")
                }
                .getOrNull()
        when (type) {
            "response.completed" -> limited(false)
            "response.failed",
            "error" -> if (planUsageError(text)) limited(true)
        }
    }

    override fun flush() = sink.flush()
}
