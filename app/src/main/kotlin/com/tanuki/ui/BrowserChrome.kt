package com.tanuki.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tanuki.browser.BrowserState

/** 页面内的操作权开关。仅改变操作授权，普通页面的查看权限独立处理。 */
@Composable
internal fun BrowserPermissionToggle(state: BrowserState, onToggle: () -> Unit) {
    val enabled = !state.closed && !state.rendererFailed && !state.privatePage
    val controlled = enabled && state.authorizedClient != null
    val colors = MaterialTheme.colorScheme
    val description = when {
        state.closed || state.rendererFailed -> "浏览器不可用"
        state.privatePage -> "登录授权页，AI 不可查看或操作"
        state.takeoverRequested -> "AI 操作已暂停，等待接管选择"
        controlled -> "AI 可操作浏览器"
        state.idleReturnSeconds != null -> "你在临时操作，空闲30秒后交回 AI"
        else -> "你在操作，AI 仅可查看"
    }
    // 使用固定的触控区，计时或权限变化时不挤动地址栏。
    Box(
        Modifier.size(width = 68.dp, height = 48.dp)
            .clip(MaterialTheme.shapes.small)
            .toggleable(controlled, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .semantics {
                contentDescription = "浏览器控制"
                stateDescription = description
                onClick(label = if (controlled) "撤销 AI 操作权限" else "交回 AI", action = null)
            },
        contentAlignment = Alignment.Center,
    ) {
        val tint = if (controlled) colors.onPrimary else colors.onSurfaceVariant
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .background(if (controlled) colors.primary else colors.surface, MaterialTheme.shapes.small),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = when {
                !enabled -> Icons.Default.Lock
                controlled -> Icons.Default.SmartToy
                else -> Icons.Default.Person
            }
            Icon(icon, null, Modifier.size(18.dp), tint = tint)
            Text("AI", style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1)
        }
    }
}

internal data class BrowserMenuItem(val title: String, val icon: ImageVector, val enabled: Boolean = true)

/** 拇指可达的两级菜单；系统窗口独占位移和遮罩动画。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserMenuSheet(page: String?, loaded: Boolean,
    onChoose: (String) -> Unit, onBack: () -> Unit, onDismiss: () -> Unit) {
    TanukiModalSheet(value = page?.let { it to loaded }, onDismissRequest = onDismiss) { shown, canAct ->
        val tools = shown.first == "tools"
        val loaded = shown.second
        val entries = if (tools) listOf(
            BrowserMenuItem("页内查找", Icons.Default.Search, loaded),
            BrowserMenuItem("网页缩放", Icons.Default.ZoomIn, loaded),
            BrowserMenuItem("截取网页画面", Icons.Default.Screenshot, loaded),
            BrowserMenuItem("页面显示模式", Icons.Default.Devices))
        else listOf(
            BrowserMenuItem("收藏夹", Icons.Default.Bookmarks),
            BrowserMenuItem("历史记录", Icons.Default.History),
            BrowserMenuItem("下载与截图", Icons.Default.Download),
            BrowserMenuItem("收藏当前页", Icons.Default.BookmarkAdd, loaded),
            BrowserMenuItem("工具箱", Icons.Default.Construction),
            BrowserMenuItem("浏览器设置", Icons.Default.Settings))
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tools) IconButton(onClick = { if (canAct()) onBack() }) { Icon(Icons.Default.ArrowBack, "返回浏览器菜单") }
            Text(if (tools) "工具箱" else "浏览器", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = { if (canAct()) onDismiss() }) { Icon(Icons.Default.Close, "关闭浏览器菜单") }
        }
        val columns = if (LocalDensity.current.fontScale > 1.4f) 2 else 3
        LazyVerticalGrid(columns = GridCells.Fixed(columns), modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = { it.title }) { item ->
                Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.background).clickable(enabled = item.enabled) {
                        if (canAct() && item.enabled) onChoose(item.title)
                    }
                    .heightIn(min = 88.dp).padding(horizontal = 8.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val color = if (item.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    Icon(item.icon, null, Modifier.size(22.dp), tint = if (item.enabled) MaterialTheme.colorScheme.primary else color)
                    Text(item.title, color = color, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                }
            }
        }
        HorizontalDivider()
        TextButton(onClick = { if (canAct()) onChoose("权限与后台") }, Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Text("权限与后台")
        }
    }
}

@Composable
internal fun BrowserNativePage(title: String, onBack: () -> Unit, modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "返回浏览器") }
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                actions()
            }
            HorizontalDivider()
            content()
        }
    }
}

@Composable
internal fun BrowserPreference(title: String, detail: String, icon: ImageVector, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Default.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
