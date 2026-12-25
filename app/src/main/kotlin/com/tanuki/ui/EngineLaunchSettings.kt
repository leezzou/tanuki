package com.tanuki.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.tanuki.runtime.EngineLaunchPreferences
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.operationActive

@Composable
internal fun EngineLaunchSettings() {
    val context = LocalContext.current
    var changing by remember(context) { mutableStateOf(false) }
    val last by EngineLaunchPreferences.status.collectAsState()
    val scope = rememberCoroutineScope()
    val runtime = (context.applicationContext as com.tanuki.TanukiApp).runtime
    val snapshot by runtime.state.collectAsState()
    val clients by runtime.localAgentCounts.collectAsState()
    val picker = runtime.backends.picker()
    val active = picker.decision.active?.let { runtime.backends.find(it).title }
    val recommended = picker.decision.recommended?.let { runtime.backends.find(it).title }
    val summary = when {
        active == null -> "请在运行环境中重新检测或修复"
        picker.fallback -> "手动选择暂不可用，暂用 $active"
        picker.manualActive -> "已选 $active"
        else -> "当前 $active"
    }
    val hint = when {
        recommended == null || recommended == active -> summary
        picker.decision.recommendationVerified -> "$summary · 推荐 $recommended"
        else -> "$summary · 初步推荐 $recommended"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("本机启动方式", style = MaterialTheme.typography.titleMedium)
        Text(hint,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.selectableGroup()) {
            picker.options.forEach { option ->
                val mode = runtime.backends.find(option.id)
                val caps = mode.getCapabilities()
                val selected = picker.decision.active == mode.id
                val enabled = option.available && !changing && !snapshot.operationActive &&
                    clients == 0 && snapshot.service != ServiceState.RUNNING
                val detail = when {
                    !option.available -> option.reason
                    caps.privileged && !caps.privateProc -> "无私有 proc，部分命令可能受限"
                    else -> "终端 ${caps.terminalEngine} · 维护 ${caps.maintenanceEngine}"
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(
                        selected, enabled = enabled, role = Role.RadioButton,
                        onClick = {
                            if (changing) return@selectable
                            changing = true
                            scope.launch {
                                try {
                                    runtime.backends.select(mode.id)
                                    EngineLaunchPreferences.report("")
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    EngineLaunchPreferences.report("请先结束占用环境的进程和文件操作，并检查兼容性")
                                } finally { changing = false }
                            }
                        }
                    ).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selected, enabled = enabled, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(mode.title, style = MaterialTheme.typography.bodyLarge)
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (last.isNotEmpty()) Text(last, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}
