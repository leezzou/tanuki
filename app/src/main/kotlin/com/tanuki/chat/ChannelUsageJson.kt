// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

/**
 * 只保留协议状态字段和计数的增量 JSON 读取器。字符串正文不拼接，未知子树只检查语法。
 * 最终帧可以重复整段很长的回答，不能为统计再构造一份完整 DOM。
 */
internal class ChannelUsageJson(private val emit: (Map<String, Any>) -> Unit) {
    private enum class State { FIRST_KEY, KEY, COLON, FIRST_ITEM, VALUE, NEXT }

    private class Level(val path: String?, val array: Boolean) {
        var field: String? = null
        var state = if (array) State.FIRST_ITEM else State.FIRST_KEY
    }

    private val stack = ArrayDeque<Level>()
    private val fields = mutableMapOf<String, Any>()
    private var started = false
    private var hasObject = false
    private var quoted = false
    private var key = false
    private var escaped = false
    private var hex = 0
    private var unit = 0
    private var primitive = false
    private val word = StringBuilder(64)
    private var name: String? = null

    fun reset() {
        check(stack.isEmpty() && !quoted && !primitive)
        fields.clear()
        hasObject = false
        started = false
    }

    fun finish() {
        check(stack.isEmpty() && !quoted && !primitive && hasObject)
    }

    fun read(c: Char) {
        if (quoted) {
            string(c)
            return
        }
        if (primitive) {
            if (!space(c) && c != ',' && c != '}' && c != ']') {
                check(word.length < 128)
                word.append(c)
                return
            }
            val literal = word.toString()
            when (literal) {
                "null" -> Unit
                "true", "false" -> name?.let {
                    // 不让布尔值冒充 response、message 等对象已出现的标记。
                    if (it.endsWith(".magpie_cache_unknown")) fields[it] = literal == "true"
                    if (it == "candidates.safetyRatings.blocked" && literal == "true") fields["geminiRefusal"] = true
                    if (literal == "true" && (it == "error" || it == "response.error")) fields[it] = true
                }
                else -> {
                    check(number.matches(literal))
                    name?.let { path -> literal.toLongOrNull()?.takeIf { it >= 0 }?.let { fields[path] = it } }
                }
            }
            primitive = false
        }
        if (space(c)) return
        if (stack.isEmpty()) {
            check(!started && (c == '{' || c == '['))
            started = true
            push(c, "")
            return
        }
        val parent = stack.last()
        when (parent.state) {
            State.FIRST_KEY, State.KEY -> {
                if (c == '}' && parent.state == State.FIRST_KEY) return pop()
                check(c == '"')
                key = true
                quoted = true
                word.setLength(0)
            }
            State.COLON -> {
                check(c == ':')
                parent.state = State.VALUE
            }
            State.FIRST_ITEM, State.VALUE -> {
                if (c == ']' && parent.state == State.FIRST_ITEM) return pop()
                parent.state = State.NEXT
                if (parent.array && stack.size == 1) check(c == '{')
                name = if (parent.array) parent.path else parent.field
                when (c) {
                    '[', '{' -> push(c, name)
                    '"' -> {
                        key = false
                        quoted = true
                        word.setLength(0)
                    }
                    else -> {
                        check(c in '0'..'9' || c == '-' || c == 't' || c == 'f' || c == 'n')
                        primitive = true
                        word.setLength(0)
                        word.append(c)
                    }
                }
            }
            State.NEXT -> {
                if (c == (if (parent.array) ']' else '}')) return pop()
                check(c == ',')
                parent.state = if (parent.array) State.VALUE else State.KEY
            }
        }
    }

    private fun push(first: Char, path: String?) {
        check(stack.size < 64)
        // 只允许根数组和正式候选数组展开。形如 "usage":[...] 的错误结构不能提供真实计数。
        val array = first == '['
        val branch = when {
            path.isNullOrEmpty() -> path
            path in arrays -> path.takeIf { stack.last().array != array }
            array -> null
            else -> path
        }
        if (!array && branch != null && branch in objects) fields[branch] = true
        stack.addLast(Level(branch, array))
    }

    private fun pop() {
        val level = stack.removeLast()
        if (!level.array && (stack.isEmpty() || stack.size == 1 && stack.first().array)) {
            hasObject = true
            emit(fields)
            fields.clear()
        }
    }

    private fun string(c: Char) {
        if (hex > 0) {
            unit = unit * 16 + (c.digitToIntOrNull(16) ?: error("转义无效"))
            if (--hex == 0) append(unit.toChar())
        } else if (escaped) {
            escaped = false
            if (c == 'u') {
                hex = 4
                unit = 0
            } else {
                check(c in "\"\\/bfnrt")
                append(if (c in "bfnrt") '\u0000' else c)
            }
        } else when (c) {
            '\\' -> escaped = true
            '"' -> {
                quoted = false
                if (key) {
                    val parent = stack.last()
                    val path = parent.path
                    parent.field = if (path == null || word.length > 64 || '.' in word) null else {
                        val field = if (path.isEmpty()) word.toString() else "$path.$word"
                        field.takeIf { it in retained }
                    }
                    parent.state = State.COLON
                } else {
                    name?.let {
                        if (it == "error" || it == "response.error") fields[it] = true
                        else if (word.length <= 64 && it in text) {
                            val value = word.toString()
                            if (it in responseParts && value == "refusal") fields["responsesRefusal"] = true
                            else if (it !in responseParts) fields[it] = value
                        }
                    }
                }
            }
            else -> {
                check(c >= ' ')
                append(c)
            }
        }
    }

    private fun append(c: Char) {
        // 拒答只记录非空标记，正文不复制到字段表，后续普通片段也不能冲掉拒答。
        if (!key && (name == "choices.message.refusal" || name == "choices.delta.refusal")) {
            fields["chatRefusal"] = true
            name = null
            return
        }
        if (word.length <= 64 && (key && stack.last().path != null || !key && name != null && name in text)) {
            word.append(c)
        }
    }

    private companion object {
        fun space(c: Char) = c == ' ' || c == '\r' || c == '\n' || c == '\t'
        val number = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")
        val objects = setOf("usage", "message", "message.usage", "response", "response.usage",
            "usageMetadata", "error", "response.error")
        val arrays = setOf("choices", "candidates", "candidates.safetyRatings",
            "output", "output.content", "response.output", "response.output.content", "item.content")
        val responseParts = setOf("part.type", "item.content.type", "output.content.type", "response.output.content.type")
        val text = responseParts + setOf(
            "type", "status", "stop_reason", "delta.stop_reason", "response.status", "message.stop_reason",
            "choices.finish_reason", "candidates.finishReason", "promptFeedback.blockReason",
            "code", "error.type", "error.code", "error.status",
            "response.error.type", "response.error.code", "response.error.status",
        )
        // 路径是固定集合。工具参数、消息正文里的同名字段不会参与结算。
        val retained = buildSet {
            addAll(text)
            addAll(arrays)
            addAll(listOf("part", "item", "choices.message", "choices.delta",
                "choices.message.refusal", "choices.delta.refusal", "candidates.safetyRatings.blocked"))
            addAll(objects)
            addAll(listOf("response", "choices", "message", "delta", "promptFeedback", "candidates", "usageMetadata"))
            for (key in listOf("promptTokenCount", "toolUsePromptTokenCount", "cachedContentTokenCount",
                    "candidatesTokenCount", "thoughtsTokenCount", "totalTokenCount")) add("usageMetadata.$key")
            for (prefix in listOf("usage", "message.usage", "response.usage")) {
                add(prefix)
                for (field in listOf(
                    "prompt_tokens", "completion_tokens", "total_tokens", "input_tokens", "output_tokens",
                    "cache_read_input_tokens", "cache_creation_input_tokens", "cache_creation",
                    "cache_creation.ephemeral_5m_input_tokens", "cache_creation.ephemeral_1h_input_tokens",
                    "cached_tokens", "prompt_cache_hit_tokens", "cache_write_tokens", "reasoning_tokens",
                    "magpie_cache_unknown", "magpie_estimated", "magpie_estimated.prompt_tokens",
                    "magpie_estimated.completion_tokens",
                )) add("$prefix.$field")
                for (side in listOf("prompt_tokens_details", "input_tokens_details", "completion_tokens_details",
                        "output_tokens_details")) {
                    add("$prefix.$side")
                    for (detail in listOf("cached_tokens", "cache_write_tokens", "reasoning_tokens")) {
                        add("$prefix.$side.$detail")
                    }
                }
            }
        }
    }
}
