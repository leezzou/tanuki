// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import com.tanuki.host.net.DesktopHost
import com.tanuki.host.net.DesktopSession
import com.tanuki.tasks.TaskLane

private fun caption(value: String) = value.asSequence().filterNot {
    it.isISOControl() || it.category == CharCategory.FORMAT
}.take(180).joinToString("").trim()

internal fun AgentPool.teamPort(
    thread: AgentThread, host: String, name: String, anchor: String, online: Boolean, approval: Boolean,
): TeamPort {
    val bound = thread.channel
    val session = thread.session
    val busy = thread.running || thread.loading || approval
    val peer = TeamPeer(
        id = "$anchor/${thread.id}",
        host = host, hostName = caption(name), lease = "$anchor/${thread.connection}",
        agent = thread.program.name, session = thread.id, title = caption(thread.title),
        turn = thread.pulse?.id ?: "idle-${thread.attempt}",
        model = thread.activeModel.ifBlank { if (remote) "跟随远程助手" else "跟随助手设置" },
        route = listOf(thread.route,bound?.id,bound?.revision,thread.customIdentity,thread.customRevision).joinToString("\u0000"),
        workspace = TeamWorkspace(host,if (remote) "ssh" else "phone",thread.workspace),
        ready = online && thread.live && thread.connection.isNotBlank() &&
            session != null && thread.job?.isActive == true && !rounds.active &&
            !thread.models.blocked && thread.trustMarker.isEmpty() && thread.channelIssue.isEmpty(),
        busy = busy,
    )
    return TeamPort(peer,
        dispatch = { turn, text ->
            check(thread.session === session)
            sendTeam(thread,turn,text)
        },
        status = { turn ->
            val pulse = thread.pulse
            when {
                pulse == null || pulse.id != turn -> "unconfirmed"
                !pulse.active -> pulse.state
                !online -> "unconfirmed"
                approval -> "waiting"
                else -> pulse.state
            }
        },
        answer = { turn -> thread.teamAnswer(turn) },
        cancel = { turn ->
            check(online && thread.pulse?.id == turn && thread.running &&
                session != null && thread.session === session)
            cancel(thread)
        })
}

internal fun DesktopHost.teamPeer(row: DesktopSession): TeamPeer {
    val agent = agents.singleOrNull { it.id == row.agent }
    return TeamPeer(
        id = "$anchor/${row.id}", host = key.id, hostName = caption(name), lease = anchor,
        agent = row.agent, session = row.id, title = caption(row.title), turn = currentTurn(row),
        model = row.model.ifBlank { "跟随电脑设置" }, route = device.revision + "/" + agent?.version.orEmpty(),
        workspace = TeamWorkspace(device.hostId,device.platform,device.cwd,device.workspaceId),
        ready = freeForTeam(row), busy = reserved(row), followsDesktopModel = row.model.isBlank(),
        authorization = device.revision,
    )
}

internal fun DesktopHost.teamPort(row: DesktopSession) = TeamPort(teamPeer(row),
    dispatch = { turn,text -> teamSend(row,turn,text) },
    status = { turn -> teamStatus(row.id,turn) },
    answer = { turn -> teamAnswer(row.id,turn) },
    cancel = { turn -> teamCancel(row.id,turn) },
    // currentTurn 在发送中可能只是手机预计的任务号，必须另核对电脑目录回执。
    desktopTask = row.task, reviewedTurn = reviewedTeamTurn(row), readConnection = teamReadConnection)

// DSH 原生会话没有可靠的远端回合身份。在途工作参与冲突检测，不能用页面焦点冒充派发能力。
internal fun TaskLane.teamBlocker() = TeamPort(
    TeamPeer("dsh/$lease/${scope.session}",scope.host,lease,scope.agent,scope.session,pulse?.id.orEmpty(),
        "","",TeamWorkspace(scope.host,"ssh",""),false,true,caption(device),caption(title)),
    dispatch = { _,_ -> error("无法向这个会话派发") }, status = { "unconfirmed" },
    answer = { "" }, cancel = { error("无法在此取消") })
