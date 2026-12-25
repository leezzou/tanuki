package com.tanuki.agents

import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.operationActive
import com.tanuki.runtime.usingPhone
import com.tanuki.storage.WorkspaceCapacity
import org.json.JSONObject

/** 所有本机后端共享的工作区。只接受应用选中的现有子项目，绝不借用提权组件。 */
internal class ProjectTools(runtime: RuntimeManager) {
    private val broker = ProjectBroker(
        runtime.paths.workspaces,
        runtime.mutation,
        local = {
            val state = runtime.state.value
            state.remote.usingPhone && !state.operationActive && !runtime.backends.stopped
        },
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

    suspend fun invoke(
        name: String,
        method: String,
        params: JSONObject,
        project: String,
        active: () -> Boolean,
        approve: suspend (ProjectRequest) -> Boolean,
    ): JSONObject = broker.invoke(name, method, params, project, active, approve)
}
