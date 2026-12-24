package com.tanuki.web

import org.json.JSONObject

/** 只保留所选会话最近的补答投影。不能把另一会话恰好重名的工具调用当成用户回答。 */
internal data class SettledQuestions(
    private val session: String? = null,
    private val batches: Map<String, String> = emptyMap(),
) {
    fun forCall(selected: String?, call: String): String? =
        if (selected != null && selected == session) batches[call] else null

    companion object {
        fun from(session: String, snapshot: JSONObject): SettledQuestions {
            if (
                !DshComposerProtocol.validSessionId(session) || snapshot.opt("kind") != "sequenced"
            ) {
                return SettledQuestions()
            }
            val view =
                snapshot.optJSONObject("values")?.optJSONObject("userQuestions")
                    ?: return SettledQuestions()
            if (view.has("failure")) return SettledQuestions()
            val rows = view.optJSONArray("settled") ?: return SettledQuestions()
            val batches = mutableMapOf<String, String>()
            val seen = hashSetOf<String>()
            var remaining = 256_000
            for (index in rows.length() - 1 downTo 0) {
                val row = rows.optJSONObject(index) ?: continue
                val call = row.opt("callId") as? String ?: continue
                if (!DshApprovalProtocol.safeId(call, 128)) continue
                if (!seen.add(call)) {
                    batches.remove(call)
                    continue
                }
                if (remaining <= 0 || batches.size >= 128) continue
                val answers = row.optJSONArray("answers") ?: continue
                if (answers.length() !in 1..16) continue
                val text = answers.toString()
                if (text.length > minOf(remaining, DshToolTimeline.MAX_OUTPUT_CHARS)) continue
                batches[call] = text
                remaining -= text.length
            }
            return SettledQuestions(session, batches)
        }
    }
}
