// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

/**
 * 仅用于手机本地的重组请求。重组后的协议没有原来的预算字段时，仍要用原约束
 * 核对用户选择的上限。此值只能阻止出站，不能放宽额度，也不会被写入模型正文。
 */
internal class RebuiltBudget private constructor(private val tokens: Int?) {
    fun checkLimit(limit: Int?) {
        if (limit != null && (tokens == null || tokens >= limit)) throw MagpieCodec.OutputCapConflict()
    }

    companion object {
        fun read(fields: List<String>, standard: Int): RebuiltBudget? {
            if (fields.size == standard) return null
            require(fields.size == standard + 1)
            val field = fields[standard - 1]
            if (field == "think=invalid") return RebuiltBudget(null)
            require(field.startsWith("think="))
            val value = field.removePrefix("think=")
            val tokens = requireNotNull(value.toIntOrNull())
            require(tokens > 0 && tokens.toString() == value)
            return RebuiltBudget(tokens)
        }
    }
}
