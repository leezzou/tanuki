package com.tanuki.relay

import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * 一条配对记录只保存最后一条豆芽新建的原生会话归属。没有聊天正文、凭据或审批票据。
 * 加密盘更新由 DesktopHosts 负责。每次写入换代，旧连接的异步结束不能清除新记录。
 */
internal class DesktopResumeSlot(
    private val host: String, private val revision: String, record: JSONObject?,
    private val replace: suspend (expected: String?, replacement: JSONObject?) -> Unit
) {
    private val lock = Mutex()
    private var serial: String? = record?.text("serial")
    @Volatile private var current: DesktopAgentBookmark? = record?.let {
        try {
            it.fields("serial","value")
            require(UUID.fromString(it.text("serial")).toString()==it.text("serial"))
            checked(DesktopAgentBookmark.fromJson(it.objectAt("value")))
        } catch (_: Exception) { throw PairProblem("上次会话记录已损坏，请重新配对") }
    }

    private fun checked(value: DesktopAgentBookmark): DesktopAgentBookmark {
        pairRequire(value.pairingId == host && value.pairingRevision == revision,"电脑配对已更改，请重新连接")
        return value
    }

    fun previous() = current

    /** 所有身份均来自验证后的电脑连接，页面不能传入或指定实例。 */
    suspend fun save(value: DesktopAgentBookmark) = lock.withLock {
        val next = checked(DesktopAgentBookmark.fromJson(value.toJson()))
        val old = current
        if (old != null) {
            pairRequire(old.sameOwner(next) && next.submissions.take(old.submissions.size) == old.submissions,"上次会话已更改，请重新连接")
        }
        val version = UUID.randomUUID().toString()
        val record = JSONObject().put("serial",version).put("value",next.toJson())
        replace(serial,record)
        serial = version
        current = next
    }

    suspend fun clear() = lock.withLock {
        if (current == null) return@withLock
        replace(serial,null)
        serial = null
        current = null
    }
}
