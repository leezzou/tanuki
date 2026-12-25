package com.tanuki.agents

import com.tanuki.runtime.WorkspaceTicket

/** 只在当前宿主进程内使用。保持普通类，避免默认 toString 输出项目源码。 */
internal class ProjectRevision(
    val project: String, val path: String, val text: String,
    val stamp: List<Long>, val identity: List<List<Long>>,
)

internal class ProjectScope(
    val thread: String, val program: String, val grant: SelectedProject, val ticket: WorkspaceTicket,
    val generation: Long,
)

/** 读取凭据只在一次 beginTurn 到 finishTurn 之间有效。 */
internal class ProjectTurn(internal val scope: ProjectScope) {
    internal val reads = linkedMapOf<String, ProjectRevision>()
}

/** 显示原件和用户待审的新全文。提交入口仅接受会话和草稿 ID，客户端不能替换其中任何字段。 */
internal class ProjectDraft internal constructor(
    val id: String,
    internal val scope: ProjectScope,
    internal val source: ProjectRevision,
    val text: String,
) {
    val thread get() = scope.thread
    val program get() = scope.program
    val project get() = source.project
    val path get() = source.path
    val original get() = source.text
}
