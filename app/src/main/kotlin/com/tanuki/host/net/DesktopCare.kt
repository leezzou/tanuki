// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject

/** 每个电脑连接独立记录安装申请和会话归档。只有显式动作能修改电脑，轮询仅查询已有回执。 */
internal class DesktopCare(
    private val scope: CoroutineScope, private val device: HostCredential,
    private val call: suspend (HostCall) -> JSONObject,
    private val tools: () -> List<DesktopAgent>,
    private val inventory: (List<DesktopAgent>) -> Unit,
    private val candidates: () -> List<DesktopSession>,
    private val move: (DesktopSession,Boolean) -> Unit,
    private val reload: () -> Unit,
    private val changed: () -> Unit,
) {
    private var archive = false
    private var maintain = false
    private var saved = emptyList<DesktopSession>()
    private var next = ""
    private var loaded = false
    private var pending: Job? = null
    private var poll: Job? = null
    private var key = ""
    private var busy = false
    private var issue = ""
    private val moving = mutableMapOf<String,DesktopSession>()
    private var target: String? = null

    val pendingAction get() = busy
    fun writing(id: String) = id == target

    fun acceptsRemoval(row: DesktopSession): Boolean {
        val source = moving[row.id] ?: return false
        return !row.active && row.agent == source.agent && source.seq == row.seq && source.task == row.task
    }

    fun reconciled(rows: Collection<DesktopSession>) {
        val visible = rows.mapTo(mutableSetOf()) { it.id }
        moving.entries.removeAll { it.key !in visible || rows.any { row -> row.id == it.key && row.seq != it.value.seq } }
    }

    fun reset() {
        key = ""
        target = null
        busy = false
        pending?.cancel()
        pending = null
        poll?.cancel()
        poll = null
        issue = ""
        archive = false
        maintain = false
        loaded = false
        saved = emptyList()
        next = ""
    }

    fun prepare(info: JSONObject) {
        reset()
        key = UUID.randomUUID().toString()
        archive = info.opt("sessionArchive") == true && "chat" in device.permissions
        maintain = info.canInstall(device)
        if (maintain) observe()
    }

    private fun display(row: DesktopSession) = mapOf(
        "id" to row.id,"agent" to row.agent,"title" to row.title,"time" to row.updated,
        "seq" to row.seq,"closed" to row.closed,
    )

    fun panel(): DesktopFrame {
        if (key.isEmpty() || !archive && !tools().any { it.maintainable }) return emptyMap()
        return mapOf(
            "archive" to archive, "busy" to busy, "problem" to issue,"nonce" to key,
            "live" to if (archive) candidates().sortedByDescending { it.updated }.map(::display) else emptyList(),
            "saved" to saved.map(::display),"next" to next,"loaded" to loaded,
        )
    }

    private fun assign(program: String, update: DesktopInstall) {
        inventory(tools().map { if (it.id == program) it.copy(install = update) else it })
    }

    private fun observe() {
        poll?.cancel()
        if (key.isEmpty() || !maintain || tools().none { it.install?.active == true }) return
        val epoch = key
        poll = scope.launch {
            var wait = 1_200L
            while (isActive && key == epoch) {
                delay(wait)
                val jobs = tools().mapNotNull { it.install?.takeIf { job -> job.active } }
                if (jobs.isEmpty()) break
                try {
                    for (old in jobs) {
                        val message = HostCall("agents.status", JSONObject().put("jobId",old.id),old.agent)
                        val response = DesktopInstall.parse(call(message),old.agent)
                        ensureActive()
                        validHost(response.id == old.id && response.action == old.action)
                        if (key != epoch) break
                        if (!response.active) {
                            val rows = device.inventory(call(HostCall("host.agents")),maintain)
                            ensureActive()
                            if (key == epoch) inventory(rows)
                            break
                        }
                        assign(old.agent,response)
                    }
                    wait = 1_200L
                    if (key == epoch) {
                        if (issue == delayMessage) issue = ""
                        changed()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (key != epoch) break
                    issue = delayMessage
                    changed()
                    wait = (wait*2).coerceAtMost(15_000L)
                    if ((e as? HostFailure)?.code in setOf("not_found","stale","forbidden","protocol")) {
                        issue = "安装状态已变，请刷新电脑上的助手列表"
                        changed()
                        break
                    }
                }
            }
        }
    }

    private suspend fun page(after: String) {
        val params = JSONObject().put("archived",true).put("limit",32)
        if (after.isNotEmpty()) params.put("after",after)
        val response = call(HostCall("sessions.page",params))
        currentCoroutineContext().ensureActive()
        val rows = response.rows("sessions",32).map {
            validHost(it.flag("archived"))
            device.session(it).also { row -> validHost(!row.active) }
        }
        val all = (if (after.isEmpty()) emptyList() else saved) + rows
        val cursor = response.atom("next",true)
        validHost(all.distinctBy { it.id }.size == all.size)
        validHost(if (response.flag("more")) cursor.isNotEmpty() && rows.lastOrNull()?.id == cursor else cursor.isEmpty())
        saved = all.takeLast(128)
        next = cursor
        loaded = true
    }

    private fun install(args: Map<*,*>,action: String): suspend () -> Unit {
        val item = tools().single { it.id == args["program"] }
        require(maintain && item.maintainable && item.id in device.agents)
        val cancel = action == "cancel"
        val job = item.install
        val request = if (cancel) {
            require(job != null && job.active && args["jobId"] == job.id)
            HostCall("agents.cancel",JSONObject().put("jobId",job.id),item.id)
        } else {
            require(job?.active != true && action == if (item.managedVersion.isEmpty()) "install" else "update")
            HostCall("agents.request",JSONObject().put("action",action),item.id)
        }
        return {
            val result = DesktopInstall.parse(call(request),item.id)
            currentCoroutineContext().ensureActive()
            validHost(if (cancel) result.id == job?.id && result.action == job.action else result.action == action)
            assign(item.id,result)
            if (!result.active) {
                val latest = device.inventory(call(HostCall("host.agents")),maintain)
                currentCoroutineContext().ensureActive()
                inventory(latest)
            }
        }
    }

    private fun relocate(args: Map<*,*>,remove: Boolean): suspend () -> Unit {
        require(archive)
        val row = (if (remove) candidates() else saved).single { it.id == args["item"] && it.agent == args["program"] }
        val expected = args["expected"]
        require((expected is Int || expected is Long) && (expected as Number).toLong() == row.seq && !row.active)
        val request = HostCall(if (remove) "session.archive" else "session.restore",
            JSONObject().put("expectedSeq",row.seq),row.agent,row.id)
        target = row.id
        if (remove) moving[row.id] = row
        return {
            val response = call(request)
            currentCoroutineContext().ensureActive()
            val item = device.session(response)
            validHost(item.id == row.id && item.seq == row.seq && item.agent == row.agent &&
                item.task == row.task && !item.active && item.closed == row.closed && response.flag("archived") == remove)
            move(item,remove)
            moving.remove(item.id)
            saved = if (remove) (listOf(item) + saved.filterNot { it.id == row.id }).take(128)
                else saved.filterNot { it.id == row.id }
            // 归档可能改变分页锚点。清除旧游标，刷新第一页，绝不补发修改请求。
            next = ""
            loaded = false
            runCatching { page("") }.onFailure {
                if (it is CancellationException) throw it
                issue = "已变更，请刷新归档列表"
            }
        }
    }

    fun act(args: Map<*,*>) {
        check(!busy && key.isNotEmpty() && args["nonce"] == key)
        val action = args["action"] as? String ?: error("缺少操作")
        val work: suspend () -> Unit = when (action) {
            "install","update","cancel" -> install(args,action)
            "archive","restore" -> relocate(args,action == "archive")
            "history" -> {
                val cursor = args["after"] as? String ?: ""
                check(archive && (cursor.isEmpty() || cursor == next))
                suspend { page(cursor) }
            }
            else -> error("未知的电脑管理操作")
        }
        poll?.cancel()
        issue = ""
        busy = true
        key = UUID.randomUUID().toString()
        val epoch = key
        changed()
        pending = scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (key == epoch) {
                    val code = (e as? HostFailure)?.code
                    if (code in setOf("conflict","busy","forbidden","stale","invalid_request","not_found","unsupported")) {
                        moving.remove(target)
                    }
                    issue = when (code) {
                        "capacity" -> "常用会话或安装申请已满，请先处理旧记录"
                        "busy" -> "电脑正在处理这项工作，请稍后再试"
                        "conflict","stale","not_found" -> "记录已发生变化，请刷新后重新选择"
                        "forbidden","unsupported" -> "请在电脑上检查助手与设备授权"
                        else -> if (action == "history") "无法读取归档，请稍后刷新"
                            else "电脑尚未确认结果，请先刷新状态"
                    }
                }
            } finally {
                if (key == epoch) {
                    busy = false
                    target = null
                    if (action in setOf("archive","restore")) reload()
                    observe()
                    changed()
                }
            }
        }
    }

    private companion object {
        const val delayMessage = "安装状态暂时不可用，正在重试"
    }
}
