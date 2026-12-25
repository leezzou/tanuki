package com.tanuki.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tanuki.chat.AgentPool

/** 确认页冻结身份与轮次。仅投影标题和忙闲状态，不持有会话、草稿及进程对象。 */
internal data class OpenAgent(
    val id: String, val connection: String, val name: String, val title: String, val running: Boolean
)

@Composable
internal fun UpdateAgentControls(agents: AgentPool, leases: Int, serviceRunning: Boolean, onStopService: () -> Unit) {
    if (agents.remote) return
    val revision by agents.changes.collectAsState()
    val opened = remember(agents, revision) {
        agents.threads.filter { it.loading || it.live }.map {
            OpenAgent(it.id, it.marker, it.program.title, it.title, it.running)
        }
    }
    key(agents) {
        OpenAgentList(opened, leases, serviceRunning, onStopService) { expected, group ->
            agents.closeSessions(expected, group)
        }
    }
}

@Composable
internal fun OpenAgentList(
    opened: List<OpenAgent>,
    leases: Int,
    serviceRunning: Boolean,
    onStopService: () -> Unit,
    onClose: (Map<String, String>, Boolean) -> Unit
) {
    if (opened.isEmpty() && leases == 0 && !serviceRunning) return
    var pending by remember { mutableStateOf<List<OpenAgent>?>(null) }
    var stale by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (opened.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已打开 · ${opened.size}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (opened.size > 1) TextButton(onClick = { pending = opened }) { Text("关闭全部") }
            }
            opened.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name + if (item.running) " · 回复中" else "", style = MaterialTheme.typography.titleSmall)
                        if (item.title != item.name) Text(item.title, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { pending = listOf(item) }) { Text("关闭") }
                }
            }
        } else if (leases > 0) {
            Text("正在等待本机进程退出或维护结束", style = MaterialTheme.typography.bodySmall)
        }
        if (serviceRunning) OutlinedButton(onClick = onStopService, modifier = Modifier.fillMaxWidth()) {
            Text("停止本机 DSH")
        }
        if (stale) Text("会话已变化，请重新确认", color = MaterialTheme.colorScheme.error)
    }
    pending?.let { batch ->
        val group = batch.size > 1
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(if (group) "关闭 ${batch.size} 个 Agent？" else "关闭 ${batch.first().name}？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    batch.filter { group || it.name != it.title }.forEach { item ->
                        Text(if (item.name == item.title) item.name else "${item.name} · ${item.title}",
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Text(if (batch.any { it.running }) "当前回复会中断，已显示的内容和草稿会保留。" else "关闭后保留对话和草稿，可从对话列表继续。")
                }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    stale = try {
                        onClose(batch.associate { it.id to it.connection }, group)
                        false
                    } catch (_: IllegalArgumentException) { true }
                      catch (_: IllegalStateException) { true }
                }) { Text("确认关闭") }
            }
        )
    }
}
