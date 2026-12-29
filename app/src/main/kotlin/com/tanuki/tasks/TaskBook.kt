// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

private const val HISTORY = 400
private const val LIMIT = 1600
private const val FORMAT = 1
private val states = setOf("running","waiting","completed","failed","interrupted")
private val digestPattern = Regex("[a-zA-Z0-9_-]{43}")

/** 任务身份来自执行端，等待标识随每次提问改变。连接代次只用于使旧页面的跳转失效。 */
internal data class TaskPulse(val id: String, val state: String, val time: Long, val mark: String = "") {
    init {
        require(state in states && time >= 0 && id.isNotEmpty() && id.length <= 512)
    }
    val active get() = state == "running" || state == "waiting"
    override fun toString() = "TaskPulse(state=$state)"
}

internal data class TaskLane(
    val scope: AlertScope, val lease: String, val device: String, val agent: String, val title: String,
    val online: Boolean, val canOpen: Boolean, val unread: Boolean, val pulse: TaskPulse?,
    val detail: String = "", val silent: Boolean = false,
) {
    override fun toString() = "TaskLane(online=$online)"
}

internal class TaskChange(val lane: TaskLane, val now: TaskPulse, val initial: Boolean)
internal class TaskRow(
    val key: String, val lane: TaskLane, val state: String, val time: Long,
    val historical: Boolean,
)
internal class TaskPage(val rows: List<TaskRow>, val changes: List<TaskChange>, val dirty: Boolean) {
    fun pick(key: String) = rows.singleOrNull { it.key == key }
}

private fun index(vararg pieces: String): String {
    val md = MessageDigest.getInstance("SHA-256")
    for (s in pieces) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        md.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        md.update(0)
        md.update(bytes)
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest())
}

/** 只保存归属摘要、状态和时间。显示名称和可用动作在每次刷新时从当前已授权目录取得。 */
internal class TaskBook {
    private data class Owner(val host: String, val session: String)
    private data class Record(val owner: Owner, val job: String, val state: String, val mark: String, val time: Long) {
        val active get() = state == "waiting" || state == "running"
    }
    private data class Target(val lease: String, val job: String, val state: String, val mark: String, val eligible: Boolean)
    private val receipts = linkedMapOf<String, Record>()
    private val tokens = mutableMapOf<Target, String>()
    private val owners = mutableMapOf<AlertScope, Owner>()
    private val observed = mutableSetOf<Owner>()
    private val live = mutableMapOf<Owner, Pair<TaskPulse, Record>>()

    private fun owner(scope: AlertScope): Owner = owners.getOrPut(scope) {
        Owner(index(scope.host),index(scope.host,scope.agent,scope.session))
    }

    fun forget(host: String) {
        val digest = index(host)
        receipts.values.removeAll { it.owner.host == digest }
        owners.keys.removeAll { it.host == host }
        live.keys.removeAll { it.host == digest }
        observed.removeAll { it.host == digest }
        tokens.keys.removeAll { it.job !in receipts }
    }

    fun refresh(lanes: List<TaskLane>): TaskPage {
        var dirty = false
        val rows = ArrayList<TaskRow>()
        val changes = ArrayList<TaskChange>()
        val active = mutableSetOf<String>()
        val visible = mutableMapOf<Owner, TaskLane>()
        val keep = mutableSetOf<Target>()
        fun row(lane: TaskLane, item: Record, historical: Boolean) {
            val identity = Target(lane.lease,item.job,item.state,item.mark,lane.canOpen)
            keep += identity
            val key = tokens.getOrPut(identity) { UUID.randomUUID().toString() }
            rows.add(TaskRow(key,lane,item.state,item.time,historical))
        }
        // 设备目录存在歧义时先不提供定位，不能按显示名或输入顺序挑一台电脑。
        for ((scope,candidates) in lanes.groupBy { it.scope }) {
            val lane = candidates.singleOrNull() ?: continue
            val owner = owner(scope)
            visible[owner] = lane
            val initial = lane.online && observed.add(owner)
            val now = lane.pulse ?: continue
            val saved = live[owner]
            val record = if (saved != null && saved.first == now) saved.second else {
                val job = index(owner.session, now.id)
                val old = receipts[job]
                val mark = index(now.mark)
                // 同一回合新增文字不改变任务排序或重复发送通知。
                if (old != null && old.state == now.state && old.mark == mark) old
                else Record(owner,job,now.state,mark,now.time)
            }
            live[owner] = now to record
            val old = receipts[record.job]
            if (lane.online && old != record) {
                receipts[record.job] = record
                changes.add(TaskChange(lane,now,initial && old == null))
                dirty = true
            }
            active += record.job
            row(lane,record,false)
        }
        owners.values.retainAll(visible.keys)
        live.keys.retainAll(visible.keys)
        observed.retainAll(visible.keys)
        // 未收到明确终态的旧回合不能仅凭掉线标成失败、已完成或已取消。
        val history = receipts.values.filter { it.job !in active }.sortedByDescending { it.time }
        for ((offset,item) in history.withIndex()) {
            if (offset >= HISTORY) {
                receipts.remove(item.job)
                dirty = true
            } else if (!item.active) {
                val lane = visible[item.owner] ?: continue
                row(lane,item,true)
            }
        }
        tokens.keys.retainAll(keep)
        rows.sortWith(compareBy<TaskRow> {
            when (it.state) { "waiting" -> 0; "running" -> 1; else -> 2 }
        }.thenByDescending { it.time })
        return TaskPage(rows,changes,dirty)
    }

    fun bytes(): ByteArray {
        val stream = ByteArrayOutputStream()
        DataOutputStream(stream).use { out ->
            out.writeInt(FORMAT)
            val items = receipts.values.sortedByDescending { it.time }.take(LIMIT)
            out.writeInt(items.size)
            for (item in items) {
                out.writeUTF(item.owner.host)
                out.writeUTF(item.owner.session)
                out.writeUTF(item.job)
                out.writeUTF(item.state)
                out.writeUTF(item.mark)
                out.writeLong(item.time)
            }
        }
        return stream.toByteArray()
    }

    companion object {
        const val MAX_BYTES = 384 * 1024
        fun restore(bytes: ByteArray?): TaskBook {
            val book = TaskBook()
            if (bytes == null) return book
            require(bytes.size <= MAX_BYTES)
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                fun key() = input.readUTF().also { require(digestPattern.matches(it)) }
                require(input.readInt() == FORMAT)
                repeat(input.readInt().also { require(it in 0..LIMIT) }) {
                    val owner = Owner(key(),key())
                    val job = key()
                    val state = input.readUTF().also { require(it in states) }
                    val record = Record(owner, job, state, key(), input.readLong().also { require(it >= 0) })
                    require(book.receipts.put(job,record) == null)
                }
                require(input.read() < 0)
            }
            return book
        }
    }
}
