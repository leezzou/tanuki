// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.host.net.DesktopHost
import com.tanuki.tasks.AlertScope
import com.tanuki.tasks.dshAlertScope
import com.tanuki.tasks.TaskLane
import com.tanuki.tasks.TaskPulse
import com.tanuki.ui.DshApprovalController
import com.tanuki.ui.DshNativeController
import com.tanuki.web.DshMessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal fun AgentThread.task(host: String, lease: String, name: String, online: Boolean, request: String?): TaskLane {
    val base = pulse
    val approval = when {
        request != null -> request
        trustMarker.isNotEmpty() -> "trust:$trustMarker"
        models.blocked -> "model:$marker"
        else -> null
    }
    val current = if (approval != null) TaskPulse(
        base?.id ?: "pending:$marker", "waiting", base?.time ?: lastUsed.coerceAtLeast(0), approval,
    ) else base
    return TaskLane(AlertScope(host, program.name, id), lease, name, program.title, title, online, true,
        false, current, when {
            request != null -> "工具需要确认"
            trustMarker.isNotEmpty() -> "需要确认工作区"
            models.blocked -> "需要确认模型"
            else -> activeModel
        })
}

internal fun DesktopHost.tasks(): List<TaskLane> {
    val names = agents.associate { it.id to it.name }
    val lease = "$anchor:$connectionEpoch"
    return sessions.map { row ->
        val task = when {
            row.task.isEmpty() || row.status == "idle" -> null
            else -> TaskPulse(row.task, when (row.status) {
                "cancelled" -> "interrupted"
                "cancelling" -> "running"
                else -> row.status
            }, row.updated, row.approval?.id.orEmpty())
        }
        TaskLane(AlertScope(key.id,row.agent,row.id), lease,name,names[row.agent] ?: row.agent,row.title,
            connected(),true,hasUnread(row),task,when {
                row.approval != null -> "等待确认"
                row.status == "cancelling" -> "正在停止"
                else -> row.model
            })
    }
}

/** DSH 的目录没有稳定的回合号。仅在收到真实用户消息时绑定消息序号，
 * 其余运行状态和等待项只在当前订阅有效，不推断断开的任务已经完成。 */
internal class DshTasks(
    val view: HostView,
    val controller: DshNativeController,
    private val approval: DshApprovalController,
) {
    fun observe(scope: CoroutineScope, changed: () -> Unit) = scope.launch {
        combine(controller.state,approval.state,approval.questions.state) { _,_,_ -> Unit }.collect { changed() }
    }

    fun rows(name: String, lease: String): List<TaskLane> {
        if (!view.current()) return emptyList()
        val s = controller.state.value
        val approvals = approval.state.value.pending.associate { it.request.sessionId to it.request.eventId }
        val questions = approval.questions.state.value.pending.associate { it.request.session to it.key }
        return s.sessions.mapNotNull { row ->
            val selected = row.id == s.selectedId
            val current = selected && !s.loading
            val prompt = if (current) s.messages.lastOrNull { it.role == DshMessageRole.USER && !it.pending } else null
            val waiting = approvals[row.id] ?: questions[row.id]
            val running = if (selected) s.running else row.running
            val state = when {
                waiting != null -> "waiting"
                running -> "running"
                prompt != null && s.error == null && s.messages.lastOrNull()?.let {
                    it.role == DshMessageRole.ASSISTANT && !it.partial && !it.pending && it.seq > prompt.seq
                } == true -> "completed"
                else -> null
            }
            val pulse = state?.let {
                val id = prompt?.let { p -> "message:${p.seq}" } ?: "observed:$lease"
                TaskPulse(id,state,row.updatedAt.coerceAtLeast(0),waiting.orEmpty())
            }
            // DSH 仅由原生事件通道按同一任务范围投递，目录快照和会话切换不再另发一份。
            TaskLane(dshAlertScope(view.page.key.id,row.id),lease,name,"DSH",row.displayTitle,true,true,
                false,pulse,when (row.id) {
                    in approvals -> "请求审批"
                    in questions -> "等待回复"
                    else -> row.displayWorkspace
                },silent = true)
        }
    }
}
