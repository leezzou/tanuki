package com.tanuki.chat

import java.util.UUID

/** 宿主只颁发单次许可。客户端不能把本轮请求换成另一个账号、助手或未勾选的模型。 */
internal class PlanPasses(private val now: () -> Long) {
    internal class Entry(
        val choice: PlanSelection,
        val until: Long,
        private val clock: () -> Long,
        private val owner: (() -> Boolean)?,
    ) {
        // 未绑定任务的旧调用仍需停留在手机。只要持有者退出，切回手机也不能复用授权。
        fun valid(phoneSelected: Boolean) = clock() < until && (owner?.invoke() ?: phoneSelected)
    }

    private val items = mutableMapOf<String, Entry>()

    @Synchronized
    fun issue(choice: PlanSelection, owner: (() -> Boolean)? = null): String {
        val at = now()
        items.entries.removeAll { it.value.until <= at }
        require(items.size < 128 && choice.agent in ChannelAccess.clients && validHostedId(choice.id))
        require(ChannelAccess.valid(choice.model) && choice.revision.isNotEmpty())
        val id = UUID.randomUUID().toString()
        items[id] = Entry(choice, at + 15000, now, owner)
        return id
    }

    @Synchronized
    fun redeem(id: String): Entry? = items.remove(id)?.takeIf { it.valid(phoneSelected = true) }

    fun consume(id: String): PlanSelection? = redeem(id)?.choice
}
