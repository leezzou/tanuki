// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.relay

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tanuki.host.net.DesktopAddress
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.DesktopRouteCheck
import com.tanuki.host.net.PairedDesktop
import com.tanuki.host.net.MAX_SAVED_ROUTES
import com.tanuki.host.net.canCheck
import com.tanuki.host.net.canRemember
import com.tanuki.host.net.matchesEndpoint
import com.tanuki.ui.TanukiDetails
import kotlinx.coroutines.launch

/** 页面内临时结果，不进保存状态、主连接提示或通知。输入、页面或配对变化即取消。 */
@Composable
internal fun DesktopConnectionCheck(
    network: DesktopNetwork, owner: PairedDesktop, address: DesktopAddress,
    checking: Boolean, onChecking: (Boolean) -> Unit,
) {
    if (!address.canCheck) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    fun foreground() = lifecycle.currentState == Lifecycle.State.RESUMED && view.hasWindowFocus() && network.canEdit
    var result by remember { mutableStateOf<DesktopRouteCheck?>(null) }
    DisposableEffect(lifecycle, view) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                onChecking(false)
                result = null
            }
        }
        lifecycle.addObserver(listener)
        onDispose {
            lifecycle.removeObserver(listener)
            onChecking(false)
        }
    }
    if (checking) {
        LaunchedEffect(Unit) {
            val visit = network.nearbyVisit
            val answer = if (foreground()) network.checkRoute(owner, address) else null
            if (foreground() && visit === network.nearbyVisit) result = answer
            onChecking(false)
        }
    }
    OutlinedButton(enabled = checking || network.canEdit, onClick = {
        if (checking || foreground()) {
            result = null
            onChecking(!checking)
        }
    }) {
        Text(if (checking) "停止检查" else if (address.matchesEndpoint(owner.endpoint)) "检查当前连接" else "检查连接")
    }
    if (checking) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("正在核对电脑身份和工作区", style = MaterialTheme.typography.bodySmall)
    }
    result?.let { checked ->
        val ms = checked.verifiedMs
        if (ms == null) Text(checked.problem, color = MaterialTheme.colorScheme.error)
        else Text("身份、项目和权限已核对 · " + (if (ms == 0L) "<1" else ms.toString()) + " ms",
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun DesktopRetainAddress(
    owner: PairedDesktop, enabled: Boolean, keep: Boolean, onKeep: (Boolean) -> Unit,
) {
    val source = remember(owner.endpoint) { DesktopAddress.parse(owner.endpoint) }
    if (!source.canRemember || owner.savedRoutes.any(source::matchesEndpoint)) return
    if (owner.savedRoutes.size >= MAX_SAVED_ROUTES) {
        Text("已保留两个常用地址。想更换时请先移除一个。", style = MaterialTheme.typography.bodySmall)
        return
    }
    Row(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = keep, enabled = enabled, role = Role.Checkbox, onValueChange = onKeep),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(checked = keep, enabled = enabled, onCheckedChange = null)
        Text("保留原地址，方便下次切换")
    }
}

@Composable
internal fun DesktopRouteChoices(
    network: DesktopNetwork, owner: PairedDesktop, checking: Boolean,
    onChecking: (Boolean) -> Unit, select: (DesktopAddress) -> Unit,
) {
    val source = remember(owner.endpoint) { DesktopAddress.parse(owner.endpoint) }
    val scope = rememberCoroutineScope()
    val routes = owner.savedRoutes
    var removing by remember(routes) { mutableStateOf("") }
    var problem by remember(routes) { mutableStateOf("") }
    TanukiDetails("跨网连接与常用地址") {
        Text("两端先接入自己的加密组网。电脑启动时按 a 选择组网地址，运行后按 n 查看地址和端口。",
            style = MaterialTheme.typography.bodyMedium)
        Text("检查只核对所选地址，不会改动当前连接。", style = MaterialTheme.typography.bodySmall)
        key(owner.anchor, owner.endpoint, routes) {
            DesktopConnectionCheck(network, owner, source, checking, onChecking)
        }
        if (routes.isEmpty() && source.canRemember) {
            Text("换地址时可勾选保留原地址。", style = MaterialTheme.typography.bodySmall)
        }
        for (text in routes) key(text) {
            val route = remember { DesktopAddress.parse(text) }
            val current = route.matchesEndpoint(owner.endpoint)
            val allowed = network.canEdit && !checking
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (current) Text("当前 · " + text, modifier = Modifier.weight(1f))
                else OutlinedButton(modifier = Modifier.weight(1f), enabled = allowed, onClick = {
                    if (network.canEdit) select(route)
                }) { Text(text) }
                TextButton(enabled = allowed, onClick = {
                    removing = if (removing == text) "" else text
                }) { Text(if (removing == text) "取消" else "忘记") }
            }
            if (removing == text) {
                TextButton(enabled = allowed, onClick = {
                    if (network.canEdit) {
                        val job = network.forgetRoute(owner, route)
                        scope.launch {
                            job.join()
                            val saved = network.links.value
                            if (saved.paired.any { it.anchor == owner.anchor && text in it.savedRoutes }) {
                                problem = saved.problem.ifBlank { "地址未移除，请重试" }
                            }
                        }
                    }
                }) { Text("确认忘记地址，保留配对和会话") }
            }
        }
        if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
    }
}
