package com.tanuki.chat

import java.util.UUID

/** 宿主只颁发单次许可。客户端不能把本轮请求换成另一个账号、助手或未勾选的模型。 */
internal class PlanPasses(private val now: () -> Long) {
    private class Entry(val choice: PlanSelection, val until: Long)

    private val items = mutableMapOf<String, Entry>()

    @Synchronized
    fun issue(choice: PlanSelection): String {
        val at = now()
        items.entries.removeAll { it.value.until <= at }
        require(items.size < 128 && choice.agent in ChannelAccess.clients && validHostedId(choice.id))
        require(ChannelAccess.valid(choice.model) && choice.revision.isNotEmpty())
        val id = UUID.randomUUID().toString()
        items[id] = Entry(choice, at + 15000)
        return id
    }

    @Synchronized
    fun consume(id: String): PlanSelection? {
        val entry = items.remove(id) ?: return null
        return entry.choice.takeIf { entry.until > now() }
    }
}
