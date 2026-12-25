package com.tanuki.agents

import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.RuntimeWorkspace
import com.tanuki.runtime.UntrackedRuntimeChildren
import com.tanuki.runtime.WorkspaceUse
import com.tanuki.runtime.usingPhone
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** 仅面向本机用户，不注册为助手工具。客户端只能提交一次性的随机编号。 */
internal class ProjectRecovery(
    private val base: File,
    private val workspace: () -> RuntimeWorkspace,
    private val generation: StateFlow<Long>,
    private val mutation: Mutex,
    private val local: () -> Boolean,
    private val reserve: suspend (Int) -> Boolean,
    private val exclusive: (Any, () -> String) -> String,
    private val changed: () -> Unit,
    private val journal: RecoveryJournal = RecoveryJournal.device,
) {
    constructor(runtime: RuntimeManager) : this(
        runtime.paths.base,runtime.workspaceStorage.workspace,runtime.backends.workspaceGeneration,
        runtime.mutation,{ runtime.state.value.remote.usingPhone },{ reserveProject(runtime,it) },
        { owner, block -> runtime.backends.withProjectEdit(owner,block) },runtime::refreshWorkspaceStorage
    )

    private class Entry(
        val scope: RuntimeWorkspace, val version: Long, val key: String, val fingerprint: String, val bytes: Int
    )
    private class Ticket(val token: String, val entry: Entry, val output: String)
    private var index: Map<String,Entry> = emptyMap()
    private var pending: Ticket? = null
    @Volatile private var serial = 0L

    private fun revokeTicket() {
        serial++
        pending = null
    }

    @Synchronized fun dismiss() {
        revokeTicket()
        index = emptyMap()
    }

    private fun status(value: String): Map<String,Any?> = mapOf("status" to value)

    private suspend fun access(
        issued: Long, run: suspend (Any, () -> Boolean) -> Map<String,Any?>
    ): Map<String,Any?> = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        val owner = Any()
        if (!mutation.tryLock(owner)) return@withContext status("busy")
        try {
            val active = { job.isActive && issued == serial && local() }
            if (!active()) return@withContext status("changed")
            run(owner,active)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LinkageError) {
            status("unavailable")
        } catch (_: Exception) {
            status("unavailable")
        } finally {
            mutation.unlock(owner)
        }
    }

    suspend fun list(): Map<String,Any?> {
        val issued = synchronized(this) { dismiss(); serial }
        return access(issued) { _,active ->
            val v = generation.value
            val selected = workspace()
            fun live() = active() && v == generation.value && selected === workspace()
            val files = RecoveryFiles.open(base,selected.projectsRoot()) ?: return@access status("unavailable")
            files.use {
                val candidates = files.candidates() ?: return@access status("unavailable")
                val next = mutableMapOf<String,Entry>()
                val rows = mutableListOf<Map<String,Any?>>()
                for (key in candidates.names) {
                    if (!live()) return@access status("changed")
                    val item = files.inspect(key,journal) ?: continue
                    val id = recoveryToken()
                    next[id] = Entry(selected,v,key,item.fingerprint,item.body.size)
                    val origin = item.origin
                    val row = mutableMapOf<String,Any?>("id" to id, "kind" to (origin?.kind ?: "unknown"),
                        "bytes" to item.body.size,"modifiedMs" to item.modifiedMs)
                    if (origin != null) {
                        row["project"] = origin.project
                        row["path"] = origin.path
                    }
                    rows.add(row)
                }
                if (!live()) return@access status("changed")
                synchronized(this) {
                    if (issued != serial) return@access status("changed")
                    index = next
                }
                mapOf("status" to "ok","items" to rows.sortedByDescending { it["modifiedMs"] as Long },
                    "truncated" to candidates.truncated)
            }
        }
    }

    private fun current(item: Entry) = item.version == generation.value && item.scope === workspace()

    suspend fun preview(id: String): Map<String,Any?> {
        val (issued, entry) = synchronized(this) {
            revokeTicket()
            if (id.length != 32) return status("changed")
            serial to (index[id] ?: return status("changed"))
        }
        return access(issued) { _, active ->
            if (!current(entry)) return@access status("changed")
            val files = RecoveryFiles.open(base,entry.scope.projectsRoot()) ?: return@access status("changed")
            files.use {
                val item = files.inspect(entry.key,journal)?.takeIf { it.fingerprint == entry.fingerprint }
                    ?: return@access status("changed")
                val token = Ticket(recoveryToken(),entry,"恢复副本-${recoveryToken()}.txt")
                if (!files.available(token.output) || !active() || !current(entry)) return@access status("changed")
                synchronized(this) {
                    if (serial != issued) return@access status("changed")
                    pending = token
                }
                mapOf("status" to "ok","name" to token.output,"ticket" to token.token,"text" to item.text)
            }
        }
    }

    suspend fun save(ticket: String): Map<String,Any?> {
        if (ticket.length != 32) return status("changed")
        val (issued, proposal) = synchronized(this) {
            val proposal = pending?.takeIf { it.token == ticket } ?: return status("changed")
            revokeTicket()
            serial to proposal
        }
        return access(issued) { owner,active ->
            val entry = proposal.entry
            fun live() = active() && current(entry)
            fun idle() = entry.scope.refusal(WorkspaceUse.EDIT) == null &&
                entry.scope.refusal(WorkspaceUse.TOOL_READ) == null
            if (!live()) return@access status("changed")
            if (!idle()) return@access status("busy")
            if (!reserve(entry.bytes)) return@access status("insufficient_storage")
            if (!live()) return@access status("changed")
            var entered = false
            var published = false
            val result = try {
                exclusive(owner) {
                    entered = true
                    if (!live()) return@exclusive "changed"
                    if (!idle()) return@exclusive "busy"
                    val files = RecoveryFiles.open(base,entry.scope.projectsRoot()) ?: return@exclusive "changed"
                    files.use {
                        files.copy(entry.key,entry.fingerprint,proposal.output,journal,{ live() && idle() }) {
                            published = true
                            changed()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: UntrackedRuntimeChildren) {
                "untracked_children"
            } catch (_: Exception) {
                when {
                    published -> "uncertain"
                    entered -> "unavailable"
                    else -> "busy"
                }
            }
            if (result == "saved" || result == "uncertain") status(result) + ("name" to proposal.output)
            else status(result)
        }
    }
}
