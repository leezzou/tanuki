package com.tanuki.relay

import org.json.JSONArray
import org.json.JSONObject

/** Android 的 JSONTokener 允许注释、重复键和非标准字面量。验证网络输入时只接受一个严格 JSON 对象。 */
internal object PairJson {
    fun parse(text: String, maxBytes: Int = 65536, maxDepth: Int = 20): JSONObject {
        try {
            require(maxDepth in 1..96 && text.length <= maxBytes && text.toByteArray().size <= maxBytes)
            return Reader(text, maxDepth).root()
        } catch (_: Exception) {
            // 任何输入片段都可能含临时密钥。不要转发解析器原始异常。
            throw IllegalArgumentException("无效的 JSON 消息")
        }
    }

    private class Reader(private val input: String, private val limit: Int) {
        private var index = 0
        private fun peek(): Char = input.getOrNull(index) ?: '\u0000'
        private fun take(ch: Char): Boolean {
            if (peek() != ch) return false
            index++
            return true
        }

        private fun space() {
            while (peek() in " \r\n\t") index++
        }

        fun root(): JSONObject {
            space()
            val result = value(0) as JSONObject
            space()
            require(index == input.length)
            return result
        }

        private fun value(depth: Int): Any = when (peek()) {
            '{' -> {
                require(depth < limit)
                index++
                space()
                val result = JSONObject()
                if (!take('}')) {
                    do {
                        space()
                        val name = string()
                        require(!result.has(name))
                        space()
                        require(take(':'))
                        space()
                        result.put(name, value(depth + 1))
                        space()
                    } while (take(','))
                    require(take('}'))
                }
                result
            }
            '[' -> {
                require(depth < limit)
                index++
                space()
                val result = JSONArray()
                if (!take(']')) {
                    do {
                        space()
                        result.put(value(depth + 1))
                        space()
                    } while (take(','))
                    require(take(']'))
                }
                result
            }
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", JSONObject.NULL)
            else -> number()
        }

        private fun literal(name: String, result: Any): Any {
            require(input.startsWith(name, index))
            index += name.length
            return result
        }

        private fun number(): Number {
            val start = index
            take('-')
            if (!take('0')) digits()
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
            val text = input.substring(start, index)
            require(text.length <= 128)
            return text.toLongOrNull() ?: text.toDouble().also { require(it.isFinite()) }
        }

        private fun digits() {
            require(peek() in '0'..'9')
            while (peek() in '0'..'9') index++
        }

        private fun string(): String {
            require(take('"'))
            val result = StringBuilder()
            var pendingHigh = false
            while (!take('"')) {
                val ch = if (take('\\')) {
                    when (val esc = input[index++]) {
                        '\\', '"', '/' -> esc
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> {
                            val hex = input.substring(index, index + 4)
                            require(hex.all { it in "0123456789abcdefABCDEF" })
                            index += 4
                            hex.toInt(16).toChar()
                        }
                        else -> error("非法转义")
                    }
                } else input[index++].also { require(it >= ' ') }
                require(pendingHigh == ch.isLowSurrogate())
                pendingHigh = ch.isHighSurrogate()
                result.append(ch)
            }
            require(!pendingHigh)
            return result.toString()
        }
    }
}
