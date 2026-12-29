// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface TaskAlertDevice {
    fun load(): ByteArray?
    fun save(bytes: ByteArray)
    fun enabled(): Boolean
    fun post(notice: TaskAlertNotice)
    fun cancel(slot: Int)
    fun ticket(intent: Intent): String? = null
}

/** 应用级单实例。内存决策按调用顺序生效，磁盘访问与系统投递统一在后台串行执行。 */
internal class TaskAlerts(private val device: TaskAlertDevice, private val lifetime: CoroutineScope) {
    constructor(context: Context, scope: CoroutineScope) : this(AndroidTaskAlertDevice(context.applicationContext), scope)

    companion object {
        const val OPEN_TASK_CENTER = "com.tanuki.action.OPEN_TASK_CENTER"
    }

    private val gate = Mutex()
    private val lock = Any()
    private var policy: TaskAlertPolicy? = null
    private val pending = mutableListOf<TaskAlertPolicy.() -> Boolean>()
    private val shown = ConcurrentHashMap<Int, TaskAlertNotice>()
    private var dirty = false
    private var writing = false
    @Volatile private var loadFailed = false

    suspend fun prepare() = gate.withLock {
        if (synchronized(lock) { policy != null }) return@withLock
        val restored = withContext(Dispatchers.IO) {
            try {
                TaskAlertPolicy.restore(device.load())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        synchronized(lock) {
            loadFailed = restored == null
            if (restored != null) {
                policy = restored
                // 恢复点击索引，不重新投递上次已显示或被用户划走的通知。
                for (card in restored.notices()) shown[card.slot] = card
                for (edit in pending) if (restored.edit()) scheduleLocked()
            }
            pending.clear()
        }
    }

    fun mode(scope: AlertScope): String = synchronized(lock) { policy?.mode(scope) ?: "inherit" }
    fun effective(scope: AlertScope): String = synchronized(lock) {
        policy?.effective(scope) ?: if (loadFailed) "quiet" else "attention"
    }

    fun setMode(scope: AlertScope, value: String) = edit { setMode(scope, value) }

    fun alert(
        scope: AlertScope, task: String, state: String, mark: String,
        foreground: Boolean, silent: Boolean = false,
    ) = edit {
        // 前台切换可能发生在写盘期间。只撤销还没投递的卡片，保留已点击通知的定位索引。
        val withdrawn = foreground && dismissPending(shown)
        alert(scope, task, state, mark, foreground, silent, this@TaskAlerts::enabled) || withdrawn
    }

    fun reconcileWaiting(lanes: List<TaskLane>) = edit { reconcileWaiting(lanes) }

    fun clear(scope: AlertScope, task: String) = edit { clear(scope, task) }
    fun forget(host: String) = edit { forget(host) }

    fun enabled(): Boolean = !loadFailed && runCatching { device.enabled() }.getOrDefault(false)

    fun consume(intent: Intent?): TaskAlertTarget? {
        if (intent == null || !lifetime.isActive) return null
        val ticket = runCatching { device.ticket(intent) }.getOrNull() ?: return null
        return synchronized(lock) {
            val target = policy?.consume(ticket) ?: return@synchronized null
            scheduleLocked()
            target
        }
    }

    private fun edit(change: TaskAlertPolicy.() -> Boolean) {
        synchronized(lock) {
            if (!lifetime.isActive || loadFailed) return
            val rules = policy
            if (rules == null) {
                // 启动期间收到的撤权和设置也要在恢复后生效。
                pending.add(change)
                if (pending.size == 1) lifetime.launch(Dispatchers.IO) { prepare() }
            } else if (rules.change()) scheduleLocked()
        }
    }

    private fun scheduleLocked() {
        dirty = true
        if (writing) return
        writing = true
        lifetime.launch(Dispatchers.IO) {
            while (isActive) {
                val next = synchronized(lock) {
                    if (!dirty) {
                        writing = false
                        return@launch
                    }
                    dirty = false
                    checkNotNull(policy).snapshot()
                }
                flush(next)
            }
        }
    }

    private fun current(card: TaskAlertNotice) = synchronized(lock) { policy?.current(card) == true }

    private fun flush(snapshot: TaskAlertSnapshot) {
        val saved = runCatching { device.save(snapshot.encode()) }.isSuccess
        // 写入期间可能已撤销授权或改为静默。即使写失败，已无效的提醒也要收回。
        for (card in shown.values.toList()) if (!current(card)) {
            runCatching { device.cancel(card.slot) }
            shown.remove(card.slot)
        }
        for (card in snapshot.cards) {
            if (shown[card.slot] === card || !current(card) || !lifetime.isActive) continue
            if (saved && enabled() && current(card) && runCatching { device.post(card) }.isSuccess) {
                shown[card.slot] = card
            } else synchronized(lock) {
                // 拒权、系统拒绝或无法持久化时消耗回执，不在恢复权限后补发。
                if (policy?.consume(card.ticket) != null && saved) dirty = true
            }
        }
    }
}
