package com.tanuki.agents

import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.RuntimeWorkspace
import com.tanuki.runtime.UntrackedRuntimeChildren
import com.tanuki.runtime.WorkspaceTicket
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.storage.WorkspaceCapacity
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal suspend fun reserveProject(runtime: RuntimeManager, bytes: Int): Boolean {
    val storage = runtime.workspaceStorage
    val space = storage.state.value
    // 旧文件仍在时也要能写完整份新文件，另预留加密记录、目录元数据和分配对齐。
    val allowance = bytes + 6L * 65536
    return space.configurationError == null &&
        runtime.paths.base.usableSpace - WorkspaceCapacity.DISK_RESERVE >= allowance &&
        (space.limitBytes == null || (storage.refresh().availableBytes ?: 0L) >= allowance)
}

/** 本机助手只能提出修改。已有文件的实际写入是独立的本机操作，必须等全部写入者退出。 */
internal class ProjectTools(
    private val workspace: () -> RuntimeWorkspace,
    private val selected: (String) -> SelectedProject,
    private val mutation: Mutex,
    private val generations: StateFlow<Long>,
    lifetime: CoroutineScope,
    private val reserve: suspend (Int) -> Boolean,
    private val exclusive: (Any, () -> String) -> String,
    private val changed: () -> Unit,
    private val journal: RecoveryJournal = RecoveryJournal.device,
) {
    constructor(runtime: RuntimeManager, selected: (String) -> SelectedProject) : this(
        runtime.workspaceStorage.workspace, selected, runtime.mutation,
        runtime.backends.workspaceGeneration, runtime.scope, { reserveProject(runtime,it) },
        { owner, apply -> runtime.backends.withProjectEdit(owner,apply) }, runtime::refreshWorkspaceStorage,
    )

    private val turns = mutableMapOf<String, ProjectTurn>()
    private val drafts = MutableStateFlow<Map<String, ProjectDraft>>(emptyMap())
    val state = drafts.asStateFlow()

    init {
        lifetime.launch { generations.collect { purgeExpired() } }
    }

    // 以锁内最新值为准，避免切走又切回后重新接受先前的授权，或因收集延迟清掉新草稿。
    @Synchronized private fun purgeExpired() {
        val current = generations.value
        turns.values.filter { it.scope.generation != current }.forEach { finish(it) }
        drafts.value = drafts.value.filterValues { it.scope.generation == current }
    }

    private fun token() = UUID.randomUUID().toString().replace("-", "")

    private fun assigned(scope: ProjectScope) =
        scope.generation == generations.value && scope.grant == selected(scope.program) &&
            scope.ticket.workspace === workspace()

    private fun current(scope: ProjectScope) = assigned(scope) && scope.ticket.valid()

    @Synchronized private fun live(turn: ProjectTurn) = turns[turn.scope.thread] === turn && current(turn.scope)

    @Synchronized fun begin(thread: String, program: String, grant: SelectedProject?): ProjectTurn? {
        turns.remove(thread)?.reads?.clear()
        drafts.value[thread]?.let {
            if (it.program != program || it.scope.grant != grant || !assigned(it.scope)) dismiss(thread,it.id)
        }
        if (thread.isBlank() || program.isBlank() || grant?.name?.let(ProjectRules::visible) != true) return null
        val scope = ProjectScope(thread,program,grant,WorkspaceTicket(workspace,WorkspaceUse.TOOL_READ),generations.value)
        if (!current(scope)) return null
        return ProjectTurn(scope).also { turns[thread] = it }
    }

    @Synchronized fun finish(turn: ProjectTurn?) {
        if (turn != null && turns[turn.scope.thread] === turn) turns.remove(turn.scope.thread)?.reads?.clear()
    }

    @Synchronized fun dismiss(thread: String, id: String): Boolean {
        if (drafts.value[thread]?.id != id) return false
        drafts.value = drafts.value - thread
        return true
    }

    @Synchronized fun revoke(thread: String) {
        turns.remove(thread)?.reads?.clear()
        drafts.value = drafts.value - thread
    }

    @Synchronized fun revokeProgram(program: String) {
        turns.values.filter { it.scope.program == program }.forEach { finish(it) }
        drafts.value = drafts.value.filterValues { it.program != program }
    }

    @Synchronized fun clear() {
        turns.values.forEach { it.reads.clear() }
        turns.clear()
        drafts.value = emptyMap()
    }

    @Synchronized private fun record(turn: ProjectTurn, source: ProjectRevision): String? {
        if (!live(turn) || source.project != turn.scope.grant.name) return null
        val reads = turn.reads
        // 同一路径仅保留最后一次用户批准的读取，不允许用旧令牌覆盖新预览。
        reads.entries.removeAll { it.value.path == source.path }
        if (reads.size >= 8) reads.remove(reads.keys.first())
        return token().also { reads[it] = source }
    }

    suspend fun invoke(
        name: String,
        method: String,
        params: JSONObject,
        project: String,
        active: () -> Boolean,
        turn: ProjectTurn?,
        approve: suspend (ProjectRequest) -> Boolean,
    ): JSONObject {
        if (turn == null || !live(turn) || turn.scope.grant.name != project || !active())
            return refused("tool_disabled")
        if (method == "propose_edit") {
            val request = ProjectRules.parse(name, method, params, project) ?: return refused("invalid_project_request")
            return propose(turn,request,active)
        }
        val use = if (method == "create") WorkspaceUse.TOOL_CREATE else WorkspaceUse.TOOL_READ
        val original = turn.scope.ticket.workspace
        val broker = ProjectBroker(
            workspaces = original::projectsRoot,
            mutation = mutation,
            local = { live(turn) && original.refusal(use) == null },
            reserve = reserve,
            changed = changed,
            record = { record(turn,it) },
        )
        return broker.invoke(name,method,params,project,active,approve)
    }

    private fun refused(code: String) = JSONObject().put("ok",false)
        .put("error",JSONObject().put("code",code))

    private suspend fun propose(turn: ProjectTurn, request: ProjectRequest, active: () -> Boolean): JSONObject =
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            val scope = turn.scope
            val source = synchronized(this@ProjectTools) {
                turn.reads[request.expectedVersion]?.takeIf { it.path == request.path && it.project == request.project }
            } ?: return@withContext refused("project_changed")
            if (source.text == request.text) return@withContext refused("no_change")
            try {
                mutation.withLock {
                    if (!job.isActive || !active() || !live(turn)) return@withLock refused("tool_disabled")
                    ProjectLease(request).use { lease ->
                        if (lease.open(scope.ticket.workspace.projectsRoot()) == null || !lease.matches(source))
                            return@withLock refused("project_changed")
                    }
                    synchronized(this@ProjectTools) {
                        if (!job.isActive || !active() || !live(turn)) return@withLock refused("tool_disabled")
                        if (turn.reads[request.expectedVersion] !== source) return@withLock refused("project_changed")
                        if (scope.thread in drafts.value) return@withLock refused("review_pending")
                        turn.reads.remove(request.expectedVersion)
                        val draft = ProjectDraft(token(),scope,source,checkNotNull(request.text))
                        drafts.value = drafts.value + (scope.thread to draft)
                    }
                    // 不返回草稿标识、版本或任一正文。工具不能批准、替换或提交草稿。
                    JSONObject().put("ok",true).put("result",JSONObject()
                        .put("status","pending_review").put("applied",false)
                        .put("project",request.project).put("path",request.path).put("bytes",request.bytes))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                refused("project_unavailable")
            } catch (_: Exception) {
                refused("project_unavailable")
            }
        }

    /** 仅基于内存给出提示，不能用来代替提交时的锁和真实校验。 */
    fun blocked(thread: String, id: String): String? {
        val draft = drafts.value[thread]
        // 不在这里解析当前后端决策或触碰磁盘；宿主只展示与内存中权限和环境代数一致的卡片。
        if (draft == null || draft.id != id || draft.scope.generation != generations.value ||
            draft.scope.grant != selected(draft.program)) return "草稿已失效，请重新读取文件"
        if (mutation.isLocked) return "工作区正在使用，请稍后再确认"
        return draft.scope.ticket.workspace.refusal(WorkspaceUse.EDIT)
            ?: draft.scope.ticket.workspace.refusal(WorkspaceUse.TOOL_READ)
    }

    /** 单次用户确认。检查到忙碌时不排队；其他失败移除本次草稿，不重试或覆盖恢复。 */
    suspend fun commit(thread: String, id: String, active: () -> Boolean): String = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        val draft = drafts.value[thread]?.takeIf { it.id == id } ?: return@withContext "draft_expired"
        val owner = Any()
        if (!mutation.tryLock(owner)) return@withContext "project_busy"
        var keep = false
        var committing = false
        var entering = false
        try {
            val ticket = draft.scope.ticket
            fun valid() = job.isActive && active() && assigned(draft.scope) && drafts.value[thread] === draft
            if (!valid()) return@withContext "draft_expired"
            if (ticket.workspace.refusal(WorkspaceUse.EDIT) != null) {
                keep = true
                return@withContext "project_busy"
            }
            if (!ticket.valid()) return@withContext "draft_expired"
            val bytes = draft.text.toByteArray().size
            if (!reserve(bytes)) return@withContext "insufficient_storage"
            if (!valid() || !ticket.valid()) return@withContext "draft_expired"
            val request = ProjectRequest(draft.project,"propose_edit",draft.path,draft.text,bytes)
            // 容量扫描在独占文件系统租约外进行。拿到租约后只复核本次授权、原件及落盘，不在内部挂起。
            entering = true
            val result = exclusive(owner) {
                entering = false
                fun authorized() = valid() && ticket.valid() && ticket.workspace.refusal(WorkspaceUse.EDIT) == null
                if (!authorized()) return@exclusive "draft_expired"
                ProjectLease(request).use { lease ->
                    if (lease.open(ticket.workspace.projectsRoot()) == null || !lease.matches(draft.source))
                        return@exclusive "project_changed"
                    lease.applyEdit(draft.source,journal) {
                        (authorized() && dismiss(thread,id)).also { committing = it }
                    }
                }
            }
            if (result == "applied" || result == "edit_uncertain") changed()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: UntrackedRuntimeChildren) {
            "untracked_children"
        } catch (_: LinkageError) {
            if (committing) "edit_uncertain" else "edit_unavailable"
        } catch (_: Exception) {
            when {
                entering -> { keep = true; "project_busy" }
                committing -> "edit_uncertain"
                else -> "edit_unavailable"
            }
        } finally {
            if (!keep) dismiss(thread,id)
            mutation.unlock(owner)
        }
    }
}
