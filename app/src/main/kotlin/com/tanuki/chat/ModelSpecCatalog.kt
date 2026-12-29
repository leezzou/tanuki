// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject

/** 逐页采集已通过原目录身份和敏感数据检查的条目。禁止缓存原始目录或任意供应商文本。 */
internal class ModelSpecCatalog(val provider: String) {
    private val entries = mutableMapOf<String, ModelSpecFacts>()
    internal operator fun get(modelId: String): ModelSpecFacts? = entries[modelId]

    fun add(modelId: String, source: JSONObject) {
        if (!ChannelAccess.valid(modelId) || entries.size >= 1000 && modelId !in entries) return
        val id = (source.opt("id") as? String).orEmpty().ifEmpty {
            (source.opt("name") as? String).orEmpty().removePrefix("models/")
        }
        if (id != modelId) return
        val parsed = facts(source)
        // 翻页时不能把同名但规格相互矛盾的两行拼成未经声明的能力。
        val existing = entries[modelId]
        entries[modelId] = if (existing == null || parsed == existing) parsed else ModelSpecFacts()
    }

    private fun facts(row: JSONObject): ModelSpecFacts {
        fun tokens(key: String) = modelSpecPositive(row.opt(key))
        fun flag(key: String) = row.opt(key) as? Boolean
        val gemini = provider == "google"
        val inputs = row.optJSONObject("modalities")
        val architecture = if (provider == "openrouter") row.optJSONObject("architecture") else null
        val methods = words(row.optJSONArray("supported_parameters"))
        val reasoning = agreed(flag("reasoning"), flag("supports_reasoning"))
        val efforts = if (reasoning == false) emptyList() else {
            val levels = row.optJSONArray("supported_reasoning_levels") ?: row.optJSONArray("reasoning_levels")
            if (levels == null || levels.length() > 32) emptyList() else (0 until levels.length()).mapNotNull {
                val raw = levels.opt(it)
                val name = (if (raw is JSONObject) raw.opt("effort") else raw) as? String
                name?.takeIf(modelSpecLevels::contains)
            }.distinct()
        }
        return ModelSpecFacts(
            // 输入上限和可付费扩大的窗口均不代表当前的总窗口。
            context = agreed(tokens("context_length"), tokens("context_window")),
            inputLimit = agreed(tokens("max_input_tokens"), if (gemini) tokens("inputTokenLimit") else null),
            outputLimit = agreed(tokens("max_output_tokens"), if (gemini) tokens("outputTokenLimit") else null),
            imageInput = agreed(
                image(row.optJSONArray("input_modalities")), image(inputs?.optJSONArray("input")),
                image(inputs?.optJSONArray("input_modalities")), image(row.optJSONArray("modalities")),
                image(architecture?.optJSONArray("input_modalities")), flag("supports_images")
            ),
            // tools 出现在参数表中只说明该渠道声称支持。缺席、动态加载或 tool_choice 均不作结论。
            tools = agreed(flag("tool_call"), flag("supports_tools"), flag("supports_tool_use"),
                true.takeIf { methods?.contains("tools") == true }),
            reasoning = reasoning, efforts = efforts
        )
    }

    private fun words(items: JSONArray?): List<String>? {
        if (items == null || items.length() !in 1..64) return null
        return (0 until items.length()).map {
            val word = items.opt(it) as? String ?: return null
            if (word.length !in 1..60) return null
            word
        }
    }

    private fun image(items: JSONArray?): Boolean? {
        val values = words(items) ?: return null
        if ("image" in values) return true
        return false.takeIf { values.all { it in nonImageInputs } }
    }

    private fun <T : Any> agreed(vararg values: T?): T? = values.filterNotNull().distinct().singleOrNull()

    private companion object {
        val nonImageInputs = setOf("text", "audio", "video", "pdf")
    }
}

// 档位只作目录说明，不能作为 CLI 或桥的授权。已有序号用于存储，只在末尾追加。
internal val modelSpecLevels = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")

internal fun modelSpecPositive(raw: Any?): Int? = when (raw) {
    is Int -> raw.takeIf { it > 0 }
    is Long -> raw.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
    else -> null
}

internal data class ModelSpecFacts(
    val context: Int? = null, val inputLimit: Int? = null, val outputLimit: Int? = null,
    val imageInput: Boolean? = null, val tools: Boolean? = null, val reasoning: Boolean? = null,
    val efforts: List<String> = emptyList()
) {
    fun mergePrevious(old: ModelSpecFacts): ModelSpecFacts {
        val thinks = reasoning ?: old.reasoning
        return ModelSpecFacts(context ?: old.context, inputLimit ?: old.inputLimit, outputLimit ?: old.outputLimit,
            imageInput ?: old.imageInput, tools ?: old.tools, thinks,
            if (thinks == false) emptyList() else efforts.ifEmpty { old.efforts })
    }

    fun view(provider: String): Frame {
        val source = if (provider == "magpie" || provider == "openrouter") "gateway" else "catalog"
        val result = mutableMapOf<String, Any>()
        fun declare(name: String, value: Any?) {
            if (value != null) result[name] = mapOf("value" to value, "source" to source)
        }
        declare("context", context)
        declare("inputLimit", inputLimit)
        declare("outputLimit", outputLimit)
        declare("imageInput", imageInput)
        declare("tools", tools)
        declare("reasoning", reasoning)
        if (efforts.isNotEmpty()) declare("efforts", efforts)
        return result
    }
}
