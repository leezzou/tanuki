// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.relay

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.DesktopFiles
import com.tanuki.host.net.DesktopFileSelection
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
    val address = if (':' in invitation.address) "[${invitation.address}]" else invitation.address
    SecureComputerSheet("连接豆芽电脑端", close = { if (!waiting) close() }, closeLabel = "返回") {
        Text("$address:${invitation.port}", style = MaterialTheme.typography.titleLarge)
        Text("请与电脑屏幕上的身份指纹核对。", style = MaterialTheme.typography.bodyMedium)
        Text(invitation.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        if (state.loading || waiting) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (waiting) "正在配对并保存" else "正在检查本机记录")
        } else if (known != null) {
            if (known.device.fingerprint != invitation.fingerprint || known.device.address != invitation.address ||
                known.device.port != invitation.port) {
                Text("与已保存的电脑记录不一致，未更换原连接。请先核实电脑身份和地址。", color = MaterialTheme.colorScheme.error)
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
    var project by remember(network) { mutableStateOf<DesktopFileSelection?>(null) }
    project?.let { selection -> DesktopFiles(selection) { project = null } }
    val available = enabled && !state.loading && !state.editing && pending == null && project == null
    if (state.paired.isNotEmpty()) {
        Text("豆芽电脑端", style = MaterialTheme.typography.titleMedium)
        state.paired.forEach { item -> key(item.anchor) {
            Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium)
                            Text(platform(item.platform) + " · " + status(item.phase) +
                                if (item.attention > 0) " · ${item.attention} 待确认" else if (item.running > 0) " · ${item.running} 运行中" else "",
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
                    TanukiDetails("连接与权限") {
                        Text(item.endpoint)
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
