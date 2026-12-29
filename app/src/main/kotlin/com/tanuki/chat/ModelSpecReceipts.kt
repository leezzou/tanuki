// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.util.UUID
import org.json.JSONObject

/**
 * 编辑器只持有一次查询的编号。规格来自宿主已检查的目录，不能由界面自报。
 * 新渠道保存前还没有持久编号，因此同时核对编辑来源和实际保存的连接。
 */
internal class ModelSpecReceipts(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Receipt(val identity: String, val date: Long, val result: ModelCatalog.Result)
    private val pending = linkedMapOf<String, Receipt>()
    private val salt = UUID.randomUUID().toString()

    private fun identity(scope: String, id: String, edit: String, profile: JSONObject): String {
        val fields = listOf(salt, scope, id, edit, profile.optString("provider"), profile.optString("baseUrl"),
            profile.optBoolean("noAuth").toString(), profile.optString("apiKey"))
        return specHash(fields.joinToString("") { "${it.length}:$it" })
    }

    @Synchronized fun remember(
        lookup: String, scope: String, id: String, edit: String, profile: JSONObject, result: ModelCatalog.Result
    ) {
        pending.remove(lookup)
        if (scope.isBlank() || lookup.length !in 1..32 || id.isEmpty() != edit.isEmpty() ||
            result.specs.provider != profile.optString("provider")) return
        while (pending.size >= 4) pending.remove(pending.keys.first())
        pending[lookup] = Receipt(identity(scope, id, edit, profile), now(), result)
    }

    @Synchronized fun drop(lookup: String) { pending.remove(lookup) }

    @Synchronized fun take(
        lookup: String?, scope: String, id: String, edit: String, saved: JSONObject
    ): ModelCatalog.Result? {
        val item = pending.remove(lookup ?: return null) ?: return null
        if ((now() - item.date) !in 0..600_000L || item.identity != identity(scope, id, edit, saved)) return null
        return item.result
    }
}
