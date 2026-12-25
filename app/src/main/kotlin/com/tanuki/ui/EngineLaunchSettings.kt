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
import com.tanuki.runtime.EngineLaunchMode
import com.tanuki.runtime.EngineLaunchPreferences

@Composable
internal fun EngineLaunchSettings() {
    val context = LocalContext.current
    var preferred by remember(context) { mutableStateOf(EngineLaunchPreferences.read(context)) }
    val last by EngineLaunchPreferences.status.collectAsState()
    val scope = rememberCoroutineScope()
    val runtime = (context.applicationContext as com.tanuki.TanukiApp).runtime
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("本机启动方式", style = MaterialTheme.typography.titleMedium)
        Text("下次启动助手时生效。加速方式未通过检查会自动改用 PRoot。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.selectableGroup()) {
            EngineLaunchMode.entries.forEach { mode ->
                val blocked = EngineLaunchPreferences.restriction(context, mode)
                val selected = preferred == mode
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(
                        selected, enabled = blocked == null, role = Role.RadioButton,
                        onClick = {
                            scope.launch {
                                try {
                                    runtime.backends.select(mode.name)
                                    preferred = mode
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    EngineLaunchPreferences.report("请先结束占用环境的进程和文件操作，并检查兼容性")
                                }
                            }
                        }
                    ).padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selected, enabled = blocked == null, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(mode.title, style = MaterialTheme.typography.bodyLarge)
                        Text(blocked ?: when (mode) {
                            EngineLaunchMode.PROOT -> "用于组件安装、安全模式和兼容回退。"
                            EngineLaunchMode.TAWCROOT -> "Android 10 起默认使用，启动失败时自动回退到 PRoot。"
                            EngineLaunchMode.DIRECT -> "直接启动 Node.js，终端和外部命令由 PRoot 运行。"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (last.isNotEmpty()) Text(last, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}
