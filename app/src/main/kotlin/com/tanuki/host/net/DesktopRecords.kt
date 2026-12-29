// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import org.json.JSONArray
import org.json.JSONObject

internal typealias DesktopFrame = Map<String, Any?>

internal fun validHost(value: Boolean) {
    if (!value) throw HostFailure("protocol")
}

internal fun JSONObject.literal(key: String, max: Int, empty: Boolean = false, lines: Boolean = false): String {
    val text = opt(key) as? String ?: throw HostFailure("protocol")
    validHost(text.length <= max && (empty || text.isNotEmpty()) && text.none {
        it.code < 32 && !(lines && it in "\t\r\n") || it.code == 127 || !lines && it.code in 128..159
    })
    // 旧电脑端接受过 C1 控制字符，仅在多行正文的展示层归一化。身份和路径仍严格校验。
    return if (lines && text.any { it.code in 128..159 }) buildString(text.length) {
        text.forEach { append(when (it.code) {
            133 -> '\n'
            in 128..159 -> '\uFFFD'
            else -> it
        }) }
    } else text
}

private val atom = Regex("[A-Za-z0-9_.-]{1,128}")
internal fun JSONObject.atom(key: String, empty: Boolean = false): String =
    literal(key, 128, empty).also { validHost(empty && it.isEmpty() || atom.matches(it)) }

internal fun JSONObject.number(key: String, max: Long = 9_007_199_254_740_991L): Long {
    val raw = opt(key)
    val n = when (raw) {
        is Int -> raw.toLong()
        is Long -> raw
        else -> throw HostFailure("protocol")
    }
    validHost(n in 0..max)
    return n
}

internal fun JSONObject.flag(key: String) = opt(key) as? Boolean ?: throw HostFailure("protocol")

internal fun JSONObject.rows(key: String, max: Int) = (opt(key) as? JSONArray
    ?: throw HostFailure("protocol")).let { list ->
    validHost(list.length() <= max)
    List(list.length()) { list.optJSONObject(it) ?: throw HostFailure("protocol") }
}

private fun JSONObject.sameSet(key: String, list: List<String>): Boolean {
    val items = optJSONArray(key) ?: return false
    if (items.length() != list.size) return false
    return List(items.length()) { items.opt(it) as? String ?: return false }.sorted() == list.sorted()
}

/** 配对后不允许服务端自行更换目录、助手、授权或协议。 */
internal fun HostCredential.checkInfo(info: JSONObject) {
    validHost(info.number("version") == 1L && info.atom("hostId") == hostId)
    if (info.opt("workspaceId") != workspaceId || info.opt("cwd") != cwd ||
        info.opt("revision") != revision || info.opt("platform") != platform ||
        !info.sameSet("agents", agents) || !info.sameSet("permissions", permissions)) throw HostFailure("stale")
}

internal data class DesktopAgent(val id: String, val name: String, val available: Boolean, val version: String,
    val maintainable: Boolean = false, val managedVersion: String = "", val install: DesktopInstall? = null,
) {
    fun frame(): DesktopFrame = mapOf("id" to id, "name" to name, "available" to available, "version" to version,
        "maintainable" to maintainable, "managedVersion" to managedVersion, "maintenance" to install?.frame())
    override fun toString() = "DesktopAgent(available=$available)"
}

internal fun HostCredential.inventory(result: JSONObject, installEnabled: Boolean = false): List<DesktopAgent> {
    val list = result.rows("agents", agents.size).map {
        val program = it.atom("id")
        val maintain = installEnabled && "install" in permissions && it.opt("maintainable") == true
        val own = if ("install" in permissions && it.has("managedVersion")) it.privateVersion("managedVersion") else ""
        val job = if (maintain && !it.isNull("maintenance")) {
            DesktopInstall.parse(it.optJSONObject("maintenance") ?: throw HostFailure("protocol"),program)
        } else null
        DesktopAgent(program, it.literal("name", 64), it.flag("available"), it.literal("version", 64, empty = true),
            maintain,own,job)
    }
    validHost(list.map { it.id }.sorted() == agents.sorted())
    return list
}

internal data class DesktopApproval(val id: String, val type: String, val title: String, val detail: String) {
    override fun toString() = "DesktopApproval(type=$type)"
    fun frame(): DesktopFrame = mapOf("id" to id, "type" to type, "title" to title, "detail" to detail)
}

internal data class DesktopSession(
    val agent: String, val id: String, val model: String, val title: String, val status: String, val task: String,
    val seq: Long, val floor: Long, val updated: Long, val closed: Boolean, val ended: Boolean,
    val approval: DesktopApproval?,
) {
    val active get() = status == "running" || status == "waiting" || status == "cancelling"
    override fun toString() = "DesktopSession(status=$status,seq=$seq)"
    fun row(cwd: String, unread: Boolean): DesktopFrame = mapOf(
        "id" to id, "title" to title, "running" to active, "closed" to closed, "archived" to false, "model" to model,
        "attention" to (approval != null), "cwd" to cwd, "status" to status, "unread" to unread,
        "updated" to updated, "agentId" to agent,
    )
}

private val statusNames = setOf("idle", "waiting", "running", "cancelling", "cancelled", "failed", "completed", "interrupted")

internal fun HostCredential.session(record: JSONObject): DesktopSession = with(record) {
    val agent = atom("agentId")
    val id = atom("sessionId")
    val state = atom("state")
    val task = atom("taskId", empty = true)
    val seq = number("seq")
    val floor = number("floor", max = seq)
    validHost(agent in agents && opt("workspaceId") == workspaceId && state in statusNames)
    validHost((state == "idle") == task.isEmpty() && (state == "idle") == (seq == 0L))
    val approval = if (!has("approval")) null else {
        val item = optJSONObject("approval") ?: throw HostFailure("protocol")
        val type = item.atom("type")
        validHost(type == "approval" || type == "question")
        DesktopApproval(item.atom("approvalId"), type, item.literal("title", 256),
            if (item.has("detail")) item.literal("detail", 2048, true, true) else "")
    }
    validHost((state == "waiting") == (approval != null))
    val result = DesktopSession(agent, id, literal("model", 128, true), literal("title", 180), state, task,
        seq, floor, number("updatedAt"), flag("closed"), flag("requiresNewSession"), approval)
    validHost(!result.closed || !result.active && result.ended)
    result
}

internal class SessionIndex(val cursor: String, val sessions: List<DesktopSession>) {
    override fun toString() = "SessionIndex(count=${sessions.size})"
}

internal fun HostCredential.index(result: JSONObject): SessionIndex {
    val cursor = result.literal("cursor", 64)
    validHost(cursor.length == 64 && cursor.all { it in 'a'..'f' || it in '0'..'9' })
    val items = result.rows("sessions", 128).map { session(it) }
    validHost(items.distinctBy { it.id }.size == items.size)
    return SessionIndex(cursor, items)
}

internal fun desktopProblem(code: String): String = when (code) {
    "stale" -> "连接或会话已变化。刷新后仍无法连接时，请用原项目、助手和权限重启电脑端"
    "offline" -> "联系不到电脑，请确认电脑端正在运行，且网络可达"
    "forbidden" -> "邀请已失效或这台手机未获授权，请在电脑端重新配对"
    "identity" -> "电脑身份与配对记录不符，已停止连接"
    "storage" -> "无法保存配对记录，请检查手机存储后重试"
    "busy" -> "这项任务还在运行"
    "capacity" -> "电脑端暂时无法接收更多请求"
    "cancelled" -> "操作已取消"
    "invalid_request" -> "请求内容不符合电脑端要求"
    "not_found" -> "电脑端找不到这条记录"
    "conflict" -> "任务状态已变化，请查看最新进度"
    "unsupported" -> "这台电脑尚不支持此操作"
    "unavailable" -> "电脑端程序不可用，请检查安装和登录状态"
    "protocol" -> "电脑端响应不符合协议，请检查两端版本"
    "duplicate" -> "这台电脑已经配对，请直接打开"
    "unconfirmed" -> "发送结果未确认，正在同步电脑上的记录。请先核对，避免重复发送"
    else -> "操作未完成，请查看电脑端状态"
}

internal data class DesktopFileLimits(val maxFile: Long, val maxChunk: Int, val maxPage: Int, val sameVolume: Boolean) {
    init {
        validHost(maxFile > 0 && maxChunk in 1..262144 && maxPage in 1..4096)
    }
}
