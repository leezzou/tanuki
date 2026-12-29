// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class TaskWatchState(
    val active: Boolean = false,
    val starting: Boolean = false,
    val available: Boolean = false,
    val problem: String = "",
)

internal fun watchAllowed(sdk: Int, granted: Boolean, app: Boolean, channel: Boolean) =
    (sdk < 33 || granted) && app && channel

/** 主线程串行管理一次明确开启。没有持久化开关，系统重新拉起进程也没有有效的启动请求。 */
internal class TaskWatchPolicy(
    private val now: () -> Long,
    private val issue: () -> String = { UUID.randomUUID().toString() },
) {
    private val mutable = MutableStateFlow(TaskWatchState())
    val state: StateFlow<TaskWatchState> = mutable.asStateFlow()
    private var ticket: String? = null
    private var requestedAt = 0L
    private var release: (() -> Unit)? = null

    fun refresh(available: Boolean) {
        if (!available) end(BLOCKED, available = false)
        else if (!mutable.value.available) mutable.value = TaskWatchState(available = true)
        else ticket?.let(::expire)
    }

    fun start(foreground: Boolean, dispatch: (String) -> Boolean): Boolean {
        if (!mutable.value.available) return false
        if (!foreground) {
            if (ticket == null) end("请在豆芽前台开启后台接收")
            return false
        }
        ticket?.let(::expire)
        if (ticket != null) return true
        val next = issue()
        ticket = next
        requestedAt = now()
        mutable.value = TaskWatchState(starting = true, available = true)
        if (ticket != next) return false
        if (!runCatching { dispatch(next) }.getOrDefault(false)) {
            fail(next, available = true)
            return false
        }
        return ticket == next
    }

    fun expire(key: String) {
        if (ticket == key && mutable.value.starting && now() - requestedAt >= START_LIMIT_MS) {
            end("后台接收启动超时，请重新开启")
        }
    }

    fun accepts(key: String?): Boolean {
        if (key == null || key != ticket || !mutable.value.starting) return false
        expire(key)
        return ticket == key && mutable.value.starting
    }

    /** 仅在前台通知已交给系统且权限仍可用后调用。 */
    fun attach(key: String, available: Boolean, stop: () -> Unit): Boolean {
        if (!accepts(key)) return false
        if (!available) {
            end(BLOCKED, available = false)
            return false
        }
        release = stop
        mutable.value = TaskWatchState(active = true, available = true)
        return owns(key)
    }

    fun owns(key: String?): Boolean = key != null && key == ticket && mutable.value.active

    fun fail(key: String, available: Boolean) {
        if (key == ticket && mutable.value.starting) {
            end(if (available) "系统未能开启后台接收，请在前台重试" else BLOCKED, available)
        }
    }

    fun stopFromNotification(key: String?) {
        if (owns(key)) stop()
    }

    fun stop() {
        if (ticket != null) end("")
    }

    fun destroyed(key: String?) {
        if (key == null || key != ticket) return
        // 系统已移除该实例，不能再次停服务，更不能重启。
        release = null
        end("后台接收已停止，需要时请重新开启")
    }

    private fun end(problem: String, available: Boolean = true) {
        val stop = release
        release = null
        ticket = null
        mutable.value = TaskWatchState(available = available, problem = problem)
        try {
            stop?.invoke()
        } catch (_: RuntimeException) {
            // 网络订阅已失效。平台停止操作若失败，只给出固定提示，不能误报下一次开启。
            if (ticket == null && available && mutable.value.available) {
                mutable.value = TaskWatchState(available = true, problem = "未能确认后台服务已停止，请检查系统通知")
            }
        }
    }

    companion object {
        const val START_LIMIT_MS = 10_000L
        private const val BLOCKED = "请允许豆芽通知并开启后台接收通知渠道"
    }
}
