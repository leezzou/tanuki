// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import org.json.JSONArray
import org.json.JSONObject

/** 有序、限量的回合回执。进程重启后不把旧进程的“执行中”当作仍在线。 */
internal class TeamReceipts {
    private val recent = linkedMapOf<String,String>()

    fun snapshot() = recent.toMap()
    operator fun get(turn: String): String? = recent[turn]

    fun record(turn: String, state: String) {
        if (!id.matches(turn) || state !in known) return
        recent[turn] = state
        if (recent.size > LIMIT) recent.remove(recent.keys.first())
    }

    fun restore(rows: JSONArray?) {
        if (rows == null || rows.length() !in 1..LIMIT || recent.isNotEmpty()) return
        val restored = linkedMapOf<String,String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: return
            val turn = row.opt("turn") as? String ?: return
            val state = row.opt("state") as? String ?: return
            if (row.length() != 2 || !id.matches(turn) || state !in known || turn in restored) return
            restored[turn] = if (state == "running") "unconfirmed" else state
        }
        recent.putAll(restored)
    }

    companion object {
        private const val LIMIT = 32
        private val known = setOf("running", "completed", "failed", "interrupted", "unconfirmed")
        private val id = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        fun encode(rows: Map<String,String>) = JSONArray().apply {
            for ((turn,state) in rows) put(JSONObject().put("turn",turn).put("state",state))
        }
    }
}
