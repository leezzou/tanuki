// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal data class AlertScope(val host: String, val agent: String = "", val session: String = "") {
    override fun toString() = "AlertScope"
}

/** 任务列表与原生 DSH 事件必须使用同一个设备键。通知点击链接的主机摘要是另一套标识。 */
internal fun dshAlertScope(host: String, session: String) = AlertScope(host, "DSH", session)

private fun digest(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
)

private fun String.valid(max: Int) = length in 1..max && isNotBlank() && none { it.isISOControl() }

private fun AlertScope.branch(): String? {
    if (!host.valid(512)) return null
    val device = digest(host)
    if (agent.isEmpty()) return device.takeIf { session.isEmpty() }
    if (!agent.valid(128)) return null
    val assistant = "$device." + digest(agent)
    if (session.isEmpty()) return assistant
    if (!session.valid(512)) return null
    return "$assistant." + digest(session)
}

private fun taskKey(branch: String, task: String) = digest("$branch\u0000$task")

/** 只用于从当前仍获授权的任务中匹配，不提供可回放的会话或执行参数。 */
internal class TaskAlertTarget(private val key: String) {
    fun matches(scope: AlertScope, task: String): Boolean =
        task.valid(512) && scope.branch()?.let { taskKey(it, task) == key } == true
}

internal class TaskAlertNotice(
    val slot: Int, val state: String, val ticket: String,
    val branch: String, val task: String, val receipt: String,
)

private const val MAX_MODES = 4096
private const val MAX_RECEIPTS = 4096
private const val MAX_VISIBLE = 24
internal const val ALERT_BYTES_LIMIT = 1024 * 1024
private val modes = setOf("quiet", "attention", "results")
private val events = setOf("waiting", "completed", "failed", "interrupted")
private val atom = Regex("[A-Za-z0-9_-]{43}")
private val path = Regex("[A-Za-z0-9_-]{43}(?:\\.[A-Za-z0-9_-]{43}){0,2}")
private val ticketPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** 线程间传递只读副本，批量编码和落盘由后台写入者负责。 */
internal class TaskAlertSnapshot(
    private val overrides: Map<String, String>,
    private val receipts: List<String>,
    val cards: List<TaskAlertNotice>,
) {
    fun encode(): ByteArray {
        val target = ByteArrayOutputStream()
        DataOutputStream(target).use { out ->
            out.writeInt(1)
            out.writeInt(overrides.size)
            for ((key, value) in overrides) {
                out.writeUTF(key)
                out.writeUTF(value)
            }
            out.writeInt(receipts.size)
            receipts.forEach(out::writeUTF)
            out.writeInt(cards.size)
            for (card in cards) {
                out.writeInt(card.slot)
                out.writeUTF(card.state)
                out.writeUTF(card.ticket)
                out.writeUTF(card.branch)
                out.writeUTF(card.task)
                out.writeUTF(card.receipt)
            }
        }
        return target.toByteArray()
    }
}

/** 单进程策略。记录前台、静默和未授权的回执，避免下次回到后台时补发旧事件。 */
internal class TaskAlertPolicy {
    private val overrides = mutableMapOf<String, String>()
    private val receipts = linkedSetOf<String>()
    private val visible = linkedMapOf<Int, TaskAlertNotice>()

    fun notices(): List<TaskAlertNotice> = visible.values.toList()
    fun snapshot() = TaskAlertSnapshot(overrides.toMap(), receipts.toList(), notices())
    fun current(card: TaskAlertNotice) = visible[card.slot] === card
    fun dismissPending(shown: Map<Int, TaskAlertNotice>): Boolean =
        visible.values.removeAll { shown[it.slot] !== it }

    fun mode(scope: AlertScope) = scope.branch()?.let(overrides::get) ?: "inherit"
    fun effective(scope: AlertScope) = scope.branch()?.let(::resolve) ?: "quiet"

    private fun resolve(branch: String): String {
        var key = branch
        while (key.isNotEmpty()) {
            overrides[key]?.let { return it }
            key = key.substringBeforeLast('.', "")
        }
        return "attention"
    }

    private fun permits(branch: String, state: String): Boolean = when (resolve(branch)) {
        "results" -> true
        "attention" -> state == "waiting"
        else -> false
    }

    fun setMode(scope: AlertScope, value: String): Boolean {
        require(value == "inherit" || value in modes)
        val key = requireNotNull(scope.branch())
        if ((overrides[key] ?: "inherit") == value) return false
        if (value == "inherit") overrides.remove(key) else {
            check(key in overrides || overrides.size < MAX_MODES) { "已达到通知设置数量上限" }
            overrides[key] = value
        }
        visible.values.removeAll { !permits(it.branch, it.state) }
        return true
    }

    fun alert(
        scope: AlertScope, task: String, state: String, mark: String,
        foreground: Boolean, silent: Boolean, enabled: () -> Boolean,
    ): Boolean {
        if (state == "running" || state == "cancelled") return clear(scope, task)
        // 回执可能是多字段组合，允许内部分隔符；只使用其摘要，不保存或展示原文。
        if (state !in events || !task.valid(512) || mark.length !in 1..2048 || mark.isBlank()) return false
        val branch = scope.branch() ?: return false
        val key = taskKey(branch, task)
        val receipt = digest("$key\u0000$state\u0000$mark")
        if (!receipts.add(receipt)) return false
        // 长时间等待确认的卡片也要去重。只轮换已不在通知栏的最早回执。
        while (receipts.size > MAX_RECEIPTS) {
            val oldest = receipts.first()
            receipts.remove(oldest)
            if (visible.values.any { it.receipt == oldest }) receipts.add(oldest)
        }
        val previous = visible.values.find { it.task == key }
        if (previous != null) visible.remove(previous.slot)
        if (foreground || silent || !permits(branch, state) || !enabled()) return true

        // 结果不能挤掉尚未处理的确认。复用槽位时每次都更换点击索引。
        val slot = previous?.slot ?: (0 until MAX_VISIBLE).firstOrNull { it !in visible }
            ?: visible.values.find { it.state != "waiting" }?.slot
            ?: if (state == "waiting") visible.keys.first() else return true
        visible.remove(slot)
        visible[slot] = TaskAlertNotice(slot, state, UUID.randomUUID().toString(), branch, key, receipt)
        return true
    }

    /** 同一在线会话只暴露一个当前回合。切换回合时仅撤销过期的待确认卡，保留历史结果。
     * 掉线、目录缺失或身份冲突都不代表审批已处理。不能把上次显示的标题当作身份。 */
    fun reconcileWaiting(lanes: List<TaskLane>): Boolean {
        if (visible.values.none { it.state == "waiting" }) return false
        var changed = false
        for ((scope, candidates) in lanes.groupBy { it.scope }) {
            val lane = candidates.singleOrNull() ?: continue
            if (!lane.online || !lane.canOpen || lane.silent) continue
            val branch = scope.branch() ?: continue
            val now = lane.pulse
            val waiting = now?.takeIf { it.state == "waiting" }?.let { taskKey(branch, it.id) }
            if (visible.values.removeAll { it.state == "waiting" && it.branch == branch && it.task != waiting })
                changed = true
        }
        return changed
    }

    fun clear(scope: AlertScope, task: String): Boolean {
        if (visible.isEmpty() || !task.valid(512)) return false
        val key = taskKey(scope.branch() ?: return false, task)
        return visible.values.removeAll { it.task == key }
    }

    fun forget(host: String): Boolean {
        if (!host.valid(512)) return false
        val device = digest(host)
        fun belongs(key: String) = key == device || key.startsWith("$device.")
        val changed = overrides.keys.removeAll(::belongs)
        return visible.values.removeAll { belongs(it.branch) } || changed
    }

    fun consume(ticket: String): TaskAlertTarget? {
        if (!ticketPattern.matches(ticket)) return null
        val notice = visible.values.find { it.ticket == ticket } ?: return null
        visible.remove(notice.slot)
        return TaskAlertTarget(notice.task)
    }

    companion object {
        fun restore(bytes: ByteArray?): TaskAlertPolicy {
            val result = TaskAlertPolicy()
            if (bytes == null) return result
            require(bytes.size in 1..ALERT_BYTES_LIMIT)
            DataInputStream(bytes.inputStream()).use { input ->
                require(input.readInt() == 1)
                fun count(limit: Int) = input.readInt().also { require(it in 0..limit) }
                repeat(count(MAX_MODES)) {
                    val key = input.readUTF()
                    val value = input.readUTF()
                    require(path.matches(key) && value in modes && result.overrides.put(key, value) == null)
                }
                repeat(count(MAX_RECEIPTS)) {
                    val receipt = input.readUTF()
                    require(atom.matches(receipt) && result.receipts.add(receipt))
                }
                repeat(count(MAX_VISIBLE)) {
                    val notice = TaskAlertNotice(
                        input.readInt(), input.readUTF(), input.readUTF(),
                        input.readUTF(), input.readUTF(), input.readUTF(),
                    )
                    require(notice.slot in 0 until MAX_VISIBLE && notice.slot !in result.visible)
                    require(notice.state in events && ticketPattern.matches(notice.ticket))
                    require(path.matches(notice.branch) && atom.matches(notice.task) && notice.receipt in result.receipts)
                    require(result.permits(notice.branch, notice.state))
                    require(result.visible.values.none { it.ticket == notice.ticket || it.task == notice.task })
                    result.visible[notice.slot] = notice
                }
                require(input.read() == -1)
            }
            return result
        }
    }
}
