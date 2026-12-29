// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.host.net.DesktopNetwork
import com.tanuki.runtime.SecretVault
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 只把当前可核实的会话和状态投影给面板。跳转前重新求值，历史条目不持有派发器。 */
internal data class TeamDestination(
    val state: String, val canOpen: Boolean = false, val label: String = "",
)

internal fun TeamEntry.resolve(reported: String?, label: String): TeamDestination {
    if (turn.isEmpty()) return TeamDestination(if (state in setOf("left","error","changed","cancelled")) state else "unconfirmed")
    val current = when (reported) {
        "waiting" -> "waiting"
        "running","cancelling" -> if (reported == "cancelling" || state == "stopping") "stopping" else "running"
        "completed" -> when (state) {
            "done","left","empty","missing","released","cancelled","error" -> state
            // 只知道执行结束，不能据此编造协作结果或重新授予共享权限。
            else -> "done"
        }
        "interrupted","cancelled" -> if (state in setOf("left","cancelled")) state else "interrupted"
        "failed" -> if (state == "left") state else "error"
        "unconfirmed" -> if (host == "phone") "interrupted" else "unconfirmed"
        else -> return TeamDestination("unconfirmed")
    }
    return TeamDestination(current, true, label)
}

// IP 变化不影响原授权。即使主机名与会话号相同，也须比对设备凭据的非敏感修订和任务。
internal fun TeamEntry.resolveDesktop(network: DesktopNetwork?): TeamDestination {
    if (network == null || generation.isEmpty()) return TeamDestination("offline")
    val remote = network.all.singleOrNull { it.key.id == host }
        ?: return TeamDestination(if (network.canEdit) "revoked" else "offline")
    if (remote.device.revision != generation || agent !in remote.device.agents)
        return TeamDestination("revoked")
    if (!remote.connected()) return TeamDestination("offline")
    val target = remote.sessions.singleOrNull { it.id == session } ?: return TeamDestination("unavailable")
    if (target.agent != agent || target.closed) return TeamDestination("unavailable")
    if (target.task != turn) return TeamDestination("unconfirmed")
    val label = remote.name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(80)
    return resolve(target.status,label)
}

internal class TeamHistory(
    private val scope: CoroutineScope,
    private val vault: () -> SecretVault,
    private val notifyChange: () -> Unit,
    private val io: CoroutineDispatcher = agentStorageIo,
) {
    private val lock = Mutex()
    private var book: TeamIndex? = null
    private var savedAt = -1L
    private var seen = -1L
    private var unavailable = false
    private var writing: Job? = null

    // 用户主动打开面板时才解密。读失败不能用空内容覆盖原存档。
    suspend fun open() {
        try {
            lock.withLock {
                if (book == null) {
                    val rows = withContext(io) { vault().getStrict(KEY)?.let(TeamIndex::decode).orEmpty() }
                    book = TeamIndex(rows).also { savedAt = it.revision }
                }
                unavailable = false
            }
            flush()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable = true
        }
    }

    fun observe(revision: Long, snapshot: () -> TeamRoom?) {
        val current = book ?: return
        if (revision == seen) return
        seen = revision
        val room = try { snapshot() } catch (_: IllegalArgumentException) {
            unavailable = true
            return
        } ?: return
        if (!current.update(room) || unavailable || writing?.isActive == true) return
        writing = scope.launch {
            yield()
            if (!flush()) notifyChange()
        }
    }

    private suspend fun flush(): Boolean = lock.withLock {
        val current = book ?: return@withLock false
        while (current.revision != savedAt) {
            val revision = current.revision
            val rows = current.rooms
            try {
                withContext(io) {
                    val store = vault()
                    if (rows.isEmpty()) store.remove(KEY) else store.put(KEY, TeamIndex.encode(rows))
                }
                savedAt = revision
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                unavailable = true
                return@withLock false
            }
        }
        true
    }

    fun frame(resolve: (TeamEntry) -> TeamDestination): Frame {
        val current = book
        if (unavailable || current == null) return mapOf("historyUnavailable" to true)
        return mapOf("historyRevision" to current.revision, "history" to current.rooms.map { room ->
            mapOf("roomId" to room.id, "time" to room.phases.last().time,
                "phases" to room.phases.map { step ->
                    mapOf("phase" to step.phase, "time" to step.time, "entries" to step.entries.map { member ->
                        val result = resolve(member)
                        mapOf("runId" to member.runId, "agent" to member.agent, "role" to member.role,
                            "state" to result.state, "hostName" to result.label, "canOpen" to result.canOpen)
                    })
                })
        })
    }

    private fun checked(args: Map<*,*>, locate: Boolean): Pair<TeamIndex,Long> {
        val current = checkNotNull(book)
        check(!unavailable)
        require(args.keys.all { it in setOf("op","id","historyRevision","roomId") || locate && it == "runId" })
        val number = args["historyRevision"]
        require(number is Int || number is Long)
        return current to (number as Number).toLong()
    }

    fun destination(args: Map<*,*>, resolve: (TeamEntry) -> TeamDestination): TeamEntry {
        val (current, at) = checked(args, true)
        val row = current.find(at, args["roomId"] as String, args["runId"] as String)
        check(resolve(row).canOpen)
        return row
    }

    suspend fun forget(args: Map<*,*>) {
        val (current, at) = checked(args, false)
        current.forget(at,args["roomId"] as String)
        check(flush()) { "协作历史暂时无法保存，请重新打开协作。" }
    }

    private companion object { const val KEY = "team_history_v1" }
}
