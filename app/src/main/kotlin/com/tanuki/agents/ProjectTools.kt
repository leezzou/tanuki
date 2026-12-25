package com.tanuki.agents

import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.WorkspaceTicket
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.storage.WorkspaceCapacity
import org.json.JSONObject

/** 所有本机后端共享的工作区。只接受应用选中的现有子项目，绝不借用提权组件。 */
internal class ProjectTools(private val runtime: RuntimeManager) {
    suspend fun invoke(
        name: String,
        method: String,
        params: JSONObject,
        project: String,
        active: () -> Boolean,
        approve: suspend (ProjectRequest) -> Boolean,
    ): JSONObject {
        // 审批期间不占环境锁。每次调用固定后端，提交前仍由 JNI 复核全部目录描述符。
        val use = if (method == "create") WorkspaceUse.TOOL_CREATE else WorkspaceUse.TOOL_READ
        val ticket = WorkspaceTicket(runtime.workspaceStorage.workspace, use)
        val broker = ProjectBroker(
            workspaces = ticket.workspace::projectsRoot,
            mutation = runtime.mutation,
            local = ticket::valid,
            reserve = { bytes ->
                val storage = runtime.workspaceStorage
                val space = storage.state.value
                // 容量策略和物理余量都必须满足。新文件另预留五个块用于元数据和分配对齐。
                val allowance = bytes + 5L * 65536
                space.configurationError == null &&
                    runtime.paths.base.usableSpace - WorkspaceCapacity.DISK_RESERVE >= allowance &&
                    (space.limitBytes == null || (storage.refresh().availableBytes ?: 0L) >= allowance)
            },
            changed = runtime::refreshWorkspaceStorage,
        )
        return broker.invoke(name, method, params, project, active, approve)
    }
}
