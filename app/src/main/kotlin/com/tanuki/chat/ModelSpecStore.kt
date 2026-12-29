// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.runtime.SecretVault
import java.util.UUID
import org.json.JSONObject

/**
 * 本机账号队列在核对连接、模型与授权后传入最新渠道。每个渠道独立提交，不改连接或授权修订。
 * 每个模型的编辑票据还绑定调用页面，其他模型的目录刷新不会使未变化的表单失效。
 */
internal class ModelSpecStore(private val vault: SecretVault) {
    class Unavailable : IllegalStateException("本机模型设置无法读取")
    companion object {
        private val lock = Any()

        fun supports(row: JSONObject): Boolean {
            if (row.optJSONArray("models") == null) return false
            if (row.optBoolean("account")) return row.isDeepSeek()
            return row.optString("provider") in AccountProfiles.compatible &&
                (row.opt("noAuth") == true || row.has("apiKey") && !row.isNull("apiKey"))
        }
    }

    fun read(row: JSONObject, modelId: String, scope: String): Frame = synchronized(lock) {
        val target = Target(row, modelId, scope)
        target.view(load(target.owner)[target.key] ?: SpecEntry())
    }

    fun set(
        row: JSONObject, modelId: String, scope: String,
        editRevision: String, specRevision: String, patch: Map<*, *>
    ): Frame = synchronized(lock) {
        val target = Target(row, modelId, scope)
        check(editRevision == target.editRevision)
        require(patch.size == 1 && patch.containsKey("outputCap"))
        val next = patch["outputCap"]?.let { requireNotNull(modelSpecPositive(it)) }
        val sheet = load(target.owner)
        val before = sheet[target.key] ?: SpecEntry()
        check(specRevision == target.ticket(before))
        require(next == null || next <= before.limit(target.owner.deepSeek))
        if (next == before.cap) return@synchronized target.view(before)
        val entry = before.copy(cap = next, stamp = UUID.randomUUID())
        sheet[target.key] = entry
        save(target.owner, sheet)
        target.view(entry)
    }

    /** 只返回用户明确启用的限制。目录本身不能主动改变已有请求。 */
    fun outputCap(row: JSONObject, modelId: String): Int? = synchronized(lock) {
        if (!supports(row)) return@synchronized null
        require(ChannelAccess.valid(modelId) && modelId in ChannelAccess.catalog(row))
        val owner = SpecOwner(row)
        // 明确设置的限制不可因存储异常而失效。只有确实没有配置时才走原始协议。
        try {
            load(owner)[specHash(modelId)]?.effective(owner.deepSeek)
        } catch (_: IllegalStateException) { throw Unavailable() }
    }

    /** 调用方在目录请求完成后重新核对账号身份。完整和部分目录都不能覆盖手动设置。 */
    fun refresh(row: JSONObject, catalog: ModelSpecCatalog, complete: Boolean): Unit = synchronized(lock) {
        val owner = SpecOwner(row)
        require(owner.provider == catalog.provider)
        val sheet = load(owner)
        val models = ChannelAccess.catalog(row)
        require(models.size <= 1000)
        val current = mutableSetOf<String>()
        var changed = false
        for (model in models) {
            require(ChannelAccess.valid(model))
            val key = specHash(model)
            current.add(key)
            val incoming = catalog[model]
            if (!complete && incoming == null) continue
            val previous = sheet[key] ?: SpecEntry()
            val facts = if (complete) incoming ?: ModelSpecFacts()
                else checkNotNull(incoming).mergePrevious(previous.facts)
            if (facts != previous.facts) {
                sheet[key] = previous.copy(facts = facts, stamp = UUID.randomUUID())
                changed = true
            }
        }
        if (complete) {
            // 目录暂时下架时保留手动限制，不能在它重新出现时无意放开。
            for (key in sheet.keys - current) {
                val old = sheet.getValue(key)
                if (old.cap == null) {
                    sheet.remove(key)
                    changed = true
                } else if (old.facts != ModelSpecFacts()) {
                    sheet[key] = old.copy(facts = ModelSpecFacts(), stamp = UUID.randomUUID())
                    changed = true
                }
            }
        }
        if (changed) save(owner, sheet)
    }

    /** 仅供彻底删除渠道后调用。暂停、撤权或普通刷新均不能清空设置。 */
    fun clear(profileId: String): Unit = synchronized(lock) {
        val name = specStorageKey(profileId)
        storage { vault.remove(name) }
    }

    private fun load(owner: SpecOwner): MutableMap<String, SpecEntry> = storage {
        vault.getStrict(owner.name)?.let { ModelSpecCodec.decode(owner, it) } ?: mutableMapOf()
    }

    private fun save(owner: SpecOwner, sheet: Map<String, SpecEntry>) = storage {
        vault.put(owner.name, ModelSpecCodec.encode(owner, sheet))
    }

    private inline fun <T> storage(block: () -> T) = try { block() }
        catch (_: Exception) { throw IllegalStateException("本机模型设置不可用") }

    private class Target(row: JSONObject, val model: String, val scope: String) {
        val owner = SpecOwner(row)
        val editRevision = ChannelAccess.editRevision(row)
        val key = specHash(model)
        init {
            require(scope.isNotBlank() && scope.length <= 256)
            require(ChannelAccess.valid(model) && model in ChannelAccess.catalog(row))
        }

        fun ticket(entry: SpecEntry) = specHash(listOf(owner.identity, key, editRevision, scope, entry.stamp).joinToString("|"))

        fun view(entry: SpecEntry): Frame {
            val settings = mutableMapOf<String, Any>()
            val effective = mutableMapOf<String, Any>("appliesTo" to "managedLocalCli",
                "outputCapLimit" to entry.limit(owner.deepSeek))
            entry.cap?.let { settings["outputCap"] = it }
            entry.effective(owner.deepSeek)?.let { effective["outputCap"] = it }
            return mapOf("v" to 1, "scope" to scope, "profileId" to owner.id, "modelId" to model,
                "revision" to owner.revision, "editRevision" to editRevision, "specRevision" to ticket(entry),
                "facts" to entry.facts.view(owner.provider), "settings" to settings, "effective" to effective)
        }
    }
}

internal class SpecOwner(row: JSONObject) {
    init { require(ModelSpecStore.supports(row)) }
    val id = row.getString("id")
    val revision = row.getString("revision").also { require(it.isNotBlank() && it.length <= 180 && '|' !in it) }
    val provider = row.getString("provider")
    val deepSeek = row.isDeepSeek()
    val name = specStorageKey(id)
    val identity = specHash("$name|${row.settingsRevision()}|$provider")
}

internal data class SpecEntry(
    val cap: Int? = null, val facts: ModelSpecFacts = ModelSpecFacts(), val stamp: UUID = UUID(0, 0)
) {
    // 131072 来自托管账号请求构造器的保护值，不表示目录给出了输出上限。
    fun limit(deepSeek: Boolean): Int = minOf(if (deepSeek) 131072 else Int.MAX_VALUE,
        facts.context ?: Int.MAX_VALUE, facts.outputLimit ?: Int.MAX_VALUE)
    fun effective(deepSeek: Boolean): Int? = cap?.coerceAtMost(limit(deepSeek))
}
