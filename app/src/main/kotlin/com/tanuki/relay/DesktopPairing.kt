// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.relay

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tanuki.host.net.DesktopAddress
import com.tanuki.host.net.matchesEndpoint
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.endpoint
import com.tanuki.host.net.DesktopFiles
import com.tanuki.host.net.DesktopFileSelection
import com.tanuki.host.net.HostFailure
import com.tanuki.host.net.HostInvitation
import com.tanuki.host.net.PairedDesktop
import com.tanuki.ui.TanukiDetails
import kotlinx.coroutines.launch

private fun platform(text: String) = when (text) {
    "win32" -> "Windows"
    "darwin" -> "Mac"
    "linux" -> "Linux"
    else -> "电脑"
}

private fun status(text: String) = when (text) {
    "online" -> "在线"
    "paused" -> "已断开"
    "connecting" -> "正在连接"
    "blocked" -> "需检查授权"
    else -> "离线"
}

private fun PairedDesktop.connectionLabel() = buildString {
    append(platform(platform)).append(" · ").append(status(phase))
    if (attention > 0) append(" · $attention 待确认")
    else if (running > 0) append(" · $running 运行中")
    if (phase == "online" && connectMs != null && connectMs >= 0L) {
        append(" · 上次核验 ").append(if (connectMs == 0L) "<1" else connectMs.toString()).append(" ms")
    }
}

private fun DesktopNetwork.openDesktop(anchor: String, create: Boolean) {
    val host = byAnchor(anchor)
    if (!host.connected()) resume(anchor)
    show(anchor, create = create)
}

@Composable
internal fun DesktopInvitation(
    network: DesktopNetwork, invitation: HostInvitation, close: () -> Unit, open: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val state by network.links.collectAsState()
    val known = network.all.singleOrNull { it.device.hostId == invitation.hostId }
    var removing by remember(invitation, known?.anchor) { mutableStateOf(false) }
    var attempted by remember(invitation) { mutableStateOf(false) }
    var waiting by remember(invitation) { mutableStateOf(false) }
    val previous = state.paired.singleOrNull { it.anchor == known?.anchor }
    val destination = remember(invitation, known) {
        known?.device?.takeIf { it.fingerprint == invitation.fingerprint }?.let {
            DesktopAddress.verified(it, invitation)
        }
    }
    SecureComputerSheet("连接豆芽电脑端", close = { if (!waiting) close() }, closeLabel = "返回") {
        val page = rememberDesktopRoutePage(invitation)
        Text(invitation.endpoint, style = MaterialTheme.typography.titleLarge)
        Text("请与电脑屏幕上的身份指纹核对。", style = MaterialTheme.typography.bodyMedium)
        Text(invitation.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        if (state.loading || waiting) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(when {
                !waiting -> "正在检查本机记录"
                known != null -> "正在验证电脑身份与工作区"
                else -> "正在配对并保存"
            })
        } else if (known != null) {
            if (destination == null || previous == null) {
                Text("与已保存的电脑身份不符，已保留原连接。", color = MaterialTheme.colorScheme.error)
            } else if (!destination.matchesEndpoint(previous.endpoint)) {
                Text("已配对「${known.name}」 · 原地址 ${previous.endpoint}")
                Text("使用原来的授权核验新地址，保留工作区和会话。")
                key(invitation, previous.anchor, previous.endpoint, previous.savedRoutes) {
                    var checking by remember { mutableStateOf(false) }
                    var keep by remember { mutableStateOf(false) }
                    DesktopConnectionCheck(network, previous, destination, checking) { checking = it }
                    DesktopRetainAddress(previous, network.canEdit && !checking, keep) { keep = it }
                    Button(modifier = Modifier.fillMaxWidth(), enabled = network.canEdit && !checking, onClick = {
                        if (waiting || checking || !network.canEdit) return@Button
                        waiting = true
                        attempted = true
                        val move = network.relocate(previous, destination, rememberPrevious = keep, foreground = page.capture())
                        scope.launch {
                            try { move.join() } finally { waiting = false }
                        }
                    }) { Text("核验并更新地址") }
                }
                if (attempted && state.problem.isNotBlank()) Text(state.problem, color = MaterialTheme.colorScheme.error)
            } else if (known.phase == "blocked") {
                Text(known.problem.ifBlank { "请重新检查这台电脑的授权" }, color = MaterialTheme.colorScheme.error)
                if (removing) {
                    Text("移除「${known.name}」的本机记录后，新配对无法查看旧会话。要保留历史，请取消并用原项目、助手和权限重启电脑端。要换授权，请先在电脑按 d 撤销旧设备。")
                    TextButton(onClick = { removing = false }, enabled = !state.editing) { Text("取消") }
                    FilledTonalButton(enabled = network.canEdit, onClick = {
                        if (!network.canEdit || known.phase != "blocked" || network.all.none { it === known }) {
                            removing = false
                            return@FilledTonalButton
                        }
                        attempted = false
                        network.remove(known.anchor, revoke = false)
                    }, modifier = Modifier.fillMaxWidth()) { Text("确认移除本机记录") }
                    if (state.problem.isNotEmpty()) Text(state.problem, color = MaterialTheme.colorScheme.error)
                } else {
                    Button(modifier = Modifier.fillMaxWidth(), enabled = network.canEdit, onClick = {
                        if (network.canEdit && network.all.any { it === known }) network.resume(known.anchor)
                    }) { Text("重试原连接") }
                    TextButton(onClick = { removing = true }, enabled = network.canEdit) { Text("移除旧连接后重新配对") }
                }
            } else {
                Text("已配对「${known.name}」")
                Button(modifier = Modifier.fillMaxWidth(), enabled = !state.editing,
                    onClick = { network.openDesktop(known.anchor, false); open() }) { Text("打开对话") }
            }
        } else if (attempted || state.problem.isNotEmpty() && !network.canEdit) {
            Text(state.problem.ifBlank { "配对没有完成，请在电脑端按 p 重新生成二维码" },
                color = MaterialTheme.colorScheme.error)
        } else {
            Text("任务使用电脑上的账号与额度。电脑决定可用的项目、助手和文件权限。")
            Button(onClick = {
                if (waiting || !network.canEdit) return@Button
                waiting = true
                attempted = true
                scope.launch {
                    try {
                        network.pair(invitation, "豆芽 · Android").join()
                        val host = network.all.singleOrNull { it.device.hostId == invitation.hostId } ?: return@launch
                        network.openDesktop(host.anchor, true)
                        open()
                    } finally { waiting = false }
                }
            }, enabled = network.canEdit, modifier = Modifier.fillMaxWidth()) { Text("确认配对") }
        }
    }
}

@Composable
internal fun PairedDesktopList(network: DesktopNetwork, enabled: Boolean, open: () -> Unit) {
    val state by network.links.collectAsState()
    var pending by remember(network) { mutableStateOf<PairedDesktop?>(null) }
    var moving by remember(network) { mutableStateOf<PairedDesktop?>(null) }
    moving?.let { target -> DesktopRecoverySheet(network, target, { moving = null }) }
    var project by remember(network) { mutableStateOf<DesktopFileSelection?>(null) }
    project?.let { selection -> DesktopFiles(selection) { project = null } }
    val available = enabled && !state.loading && !state.editing && pending == null && project == null && moving == null
    if (state.paired.isNotEmpty()) {
        Text("豆芽电脑端", style = MaterialTheme.typography.titleMedium)
        state.paired.forEach { item -> key(item.anchor) {
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium)
                            Text(item.connectionLabel(),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(enabled = available, onClick = {
                            if (network.links.value.paired.none { it.anchor == item.anchor } || !network.canEdit) return@FilledTonalButton
                            network.openDesktop(item.anchor, false)
                            open()
                        }) { Text(if (item.phase == "online") "对话" else "重连") }
                    }
                    Text(item.workspace, style = MaterialTheme.typography.bodyMedium)
                    if (item.problem.isNotBlank()) Text(item.problem, color = MaterialTheme.colorScheme.error)
                    if (item.phase in setOf("offline", "paused", "blocked")) {
                        OutlinedButton(enabled = available, onClick = { moving = item }) { Text("电脑换了网络？") }
                    }
                    TanukiDetails("连接与权限") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(item.endpoint, modifier = Modifier.weight(1f))
                            TextButton(enabled = available, onClick = { moving = item }) { Text("更改地址") }
                        }
                        Text(item.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Text(item.agents.joinToString(" · "))
                        Text(when {
                            "files.write" in item.permissions -> "可浏览、下载和上传新文件"
                            "files.read" in item.permissions -> "可浏览和下载文件"
                            else -> "未开放手机文件传输"
                        })
                        if ("files.read" in item.permissions) {
                            OutlinedButton(
                                enabled = available && item.phase == "online",
                                onClick = {
                                    if (network.canEdit) {
                                        val host = network.all.singleOrNull { it.anchor == item.anchor }
                                        if (host?.connected() == true) project = host.openFiles()
                                    }
                                },
                            ) { Text("打开项目文件") }
                        }
                        Row {
                            if (item.phase != "paused") {
                                TextButton(onClick = { if (network.canEdit) network.pause(item.anchor) }, enabled = available) {
                                    Text("断开连接")
                                }
                            }
                            TextButton(onClick = { pending = item }, enabled = available) { Text("移除设备") }
                        }
                    }
                }
            }
        } }
    }
    if (enabled && state.problem.isNotBlank()) Text(state.problem, color = MaterialTheme.colorScheme.error)
    pending?.let { item ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("移除「${item.label}」？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("撤销授权会终止这台手机在该电脑上的任务。只移除本机记录时，仍需在电脑端撤销授权。")
                }
            },
            confirmButton = {
                TextButton(enabled = network.canEdit && enabled, onClick = {
                    if (network.canEdit) network.remove(item.anchor, revoke = true)
                    pending = null
                }) { Text("撤销并移除") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { pending = null }) { Text("取消") }
                    TextButton(enabled = network.canEdit && enabled, onClick = {
                        if (network.canEdit) network.remove(item.anchor, revoke = false)
                        pending = null
                    }) { Text("只移除本机记录") }
                }
            },
        )
    }
}

private enum class RecoveryMode { CHOOSE, SCAN, NEARBY, REVIEW, MANUAL }

@Composable
internal fun DesktopRecoverySheet(
    network: DesktopNetwork,
    previous: PairedDesktop,
    close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val state by network.links.collectAsState()
    val stopLegacy = LocalStopLegacyDiscovery.current
    LaunchedEffect(previous) { stopLegacy() }
    var mode by remember(previous) { mutableStateOf(RecoveryMode.CHOOSE) }
    var address by remember(previous) { mutableStateOf("") }
    var waiting by remember(previous) { mutableStateOf(false) }
    var issue by remember(previous) { mutableStateOf("") }
    fun matches(item: PairedDesktop) = item.anchor == previous.anchor &&
        item.endpoint == previous.endpoint && item.fingerprint == previous.fingerprint &&
        item.workspace == previous.workspace && item.permissions == previous.permissions && item.agents == previous.agents
    val live = state.paired.singleOrNull(::matches)
    // 任务计数、延迟刷新不重置扫码或附近查找。只跟进用户主动删改的地址簿。
    val target = remember(previous, live?.savedRoutes) {
        if (live != null) previous.copy(savedRoutes = live.savedRoutes) else previous
    }
    var checking by remember(previous, mode, address, target.savedRoutes) { mutableStateOf(false) }
    var keep by remember(previous, mode, address, target.savedRoutes) { mutableStateOf(false) }
    fun canChange() = !waiting && !checking && network.canEdit &&
        network.links.value.paired.any { matches(it) && it.savedRoutes == target.savedRoutes }
    fun review(candidate: DesktopAddress) {
        address = candidate.text
        issue = ""
        mode = RecoveryMode.REVIEW
    }
    if (live != null && mode == RecoveryMode.SCAN) {
        ComputerScanner(
            start = ComputerEntry.SCAN, recovering = true,
            onCancel = { mode = RecoveryMode.CHOOSE },
            onAddress = { mode = RecoveryMode.MANUAL },
        ) { code ->
            pairRequire(mode == RecoveryMode.SCAN && canChange(), "连接已变化，请返回重试")
            val invite = (code as? ComputerCode.Host)?.invitation
                ?: throw PairProblem("请扫原电脑上豆芽电脑端的新二维码")
            try {
                review(network.recoveryAddress(target, invite))
            } catch (e: HostFailure) {
                throw PairProblem(if (e.code == "identity") "不是这台电脑的二维码，已保留原连接" else "无法核验地址，请返回重试")
            }
        }
        return
    }
    // 附近候选必须留在原查找窗口内确认，不能降级成失去有效期的普通地址。
    if (mode == RecoveryMode.NEARBY && Build.VERSION.SDK_INT >= 34) {
        DesktopNearbySheet(network, target, close) { mode = RecoveryMode.CHOOSE }
        return
    }
    val destination = remember(address) {
        try { DesktopAddress.parse(address.trim()) } catch (_: HostFailure) { null }
    }
    SecureComputerSheet("找回这台电脑", close = { if (!waiting) close() }) {
        val page = rememberDesktopRoutePage(previous)
        Text(previous.label, style = MaterialTheme.typography.titleLarge)
        Text("原地址 ${previous.endpoint}", style = MaterialTheme.typography.bodyMedium)
        if (waiting) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在验证电脑身份与工作区")
            return@SecureComputerSheet
        }
        if (live == null) {
            Text("连接已变化，请返回重新选择电脑。", color = MaterialTheme.colorScheme.error)
            return@SecureComputerSheet
        }
        if (mode == RecoveryMode.CHOOSE) {
            Text("在原电脑打开豆芽电脑端，按 p 生成新码。更新地址会保留原授权和会话。")
            Button(enabled = network.canEdit && !checking, modifier = Modifier.fillMaxWidth(),
                onClick = { if (canChange()) mode = RecoveryMode.SCAN }) { Text("用电脑上的新二维码找回") }
            if (Build.VERSION.SDK_INT >= 34 && network.canFindNearby(target)) {
                OutlinedButton(enabled = network.canEdit && !checking, modifier = Modifier.fillMaxWidth(),
                    onClick = { if (canChange() && network.canFindNearby(target)) mode = RecoveryMode.NEARBY }) { Text("同一 Wi-Fi 查找") }
            } else if (Build.VERSION.SDK_INT < 34 && state.paired.any { matches(it) && it.phase == "offline" }) {
                Text("当前系统无法持续核对附近地址，请扫码或手动输入。", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(enabled = network.canEdit && !checking,
                onClick = { if (canChange()) mode = RecoveryMode.MANUAL }) { Text("手动输入新地址") }
            DesktopRouteChoices(network, target, checking, { checking = it }) {
                if (canChange()) review(it)
            }
            return@SecureComputerSheet
        }
        if (mode == RecoveryMode.MANUAL) {
            Text("在电脑端按 n 查看地址。")
            OutlinedTextField(
                value = address, onValueChange = {
                    if (it.length <= 80) { address = it; issue = "" }
                },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                label = { Text("新地址与端口") }, placeholder = { Text("192.168.1.23:48428") },
                supportingText = { Text(when {
                    destination == null && address.isNotBlank() -> "请填写 IP 和端口，例如 192.168.1.23:48428"
                    else -> "IPv6 地址需加方括号"
                }) },
            )
        } else {
            Text("新地址 $address", style = MaterialTheme.typography.titleMedium)
        }
        if (destination != null) key(mode, address, target.savedRoutes) {
            DesktopConnectionCheck(network, target, destination, checking) { checking = it }
        }
        if (destination?.matchesEndpoint(previous.endpoint) == true) {
            Text("地址未变，请返回重连。")
        } else {
            Text("确认后会核对原电脑的身份、工作区和权限。核验失败将保留原地址。")
            if (destination != null) DesktopRetainAddress(target, network.canEdit && !checking, keep) { keep = it }
            Button(enabled = network.canEdit && !checking && destination != null, modifier = Modifier.fillMaxWidth(), onClick = {
                if (!canChange() || destination == null || destination.text == previous.endpoint) return@Button
                focus.clearFocus()
                waiting = true
                issue = ""
                val change = network.relocate(target, destination, rememberPrevious = keep, foreground = page.capture())
                scope.launch {
                    try {
                        change.join()
                        val saved = network.links.value
                        if (saved.paired.any { it.anchor == previous.anchor && it.endpoint == destination.text }) close()
                        else issue = saved.problem.ifBlank { "地址未更新，请重试" }
                    } finally { waiting = false }
                }
            }) { Text("核验并更新地址") }
        }
        if (issue.isNotBlank()) Text(issue, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = {
            if (!waiting) {
                address = ""
                issue = ""
                mode = RecoveryMode.CHOOSE
            }
        }) { Text("换种方式") }
    }
}
