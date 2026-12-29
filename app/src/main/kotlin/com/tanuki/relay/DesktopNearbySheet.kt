// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.relay

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.ViewTreeObserver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tanuki.host.net.AndroidDesktopNearby
import com.tanuki.host.net.DesktopNetwork
import com.tanuki.host.net.NearbyEnd
import com.tanuki.host.net.PairedDesktop
import com.tanuki.lan.LanDiscoveryController
import com.tanuki.lan.LanDiscoveryPermission
import com.tanuki.lan.LanDiscoveryPreferences
import kotlinx.coroutines.launch

/** 同一个管理页的旧 SSH 查找和本次查找互斥。手机端只使用已配对电脑的数据。 */
internal val LocalStopLegacyDiscovery = staticCompositionLocalOf<() -> Unit> { {} }

@RequiresApi(34)
@Composable
internal fun DesktopNearbySheet(
    network: DesktopNetwork, previous: PairedDesktop, close: () -> Unit, back: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences = remember(context) { LanDiscoveryPreferences(context) }
    val scope = rememberCoroutineScope()
    val links by network.links.collectAsState()
    val visit = remember(network, previous) { network.nearbyVisit }
    var search by remember(previous) { mutableStateOf<AndroidDesktopNearby?>(null) }
    var waiting by remember(previous) { mutableStateOf(false) }
    var problem by remember(previous) { mutableStateOf("") }
    var granted by remember { mutableStateOf(LanDiscoveryController.hasPermission(context)) }
    var asked by remember { mutableStateOf(preferences.permissionAsked()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        asked = true
    }
    val live = links.paired.singleOrNull { it.anchor == previous.anchor }
    val available = network.nearbyVisit === visit && live?.phase == "offline" && network.canFindNearby(previous)
    val running = search
    val status = running?.state?.collectAsState()?.value
    val chosen = status?.selected
    val end = status?.end
    LaunchedEffect(available, waiting, running) {
        if (!available && !waiting) running?.close(NearbyEnd.CHANGED)
    }
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> search?.close()
                Lifecycle.Event.ON_RESUME -> granted = LanDiscoveryController.hasPermission(context)
                else -> Unit
            }
        }
        lifecycle.addObserver(listener)
        onDispose {
            lifecycle.removeObserver(listener)
            search?.close()
        }
    }
    SecureComputerSheet("同一 Wi-Fi 查找", close = { search?.close(); back() }, closeLabel = "返回") {
        // 取弹层自身的窗口焦点。授权框、锁屏、多窗口切换都会终止进行中的查找。
        val view = LocalView.current
        DisposableEffect(view) {
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focus -> if (!focus) search?.close() }
            val observer = view.viewTreeObserver
            observer.addOnWindowFocusChangeListener(listener)
            onDispose {
                if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                search?.close()
            }
        }
        fun visible() = view.isAttachedToWindow && view.hasWindowFocus() &&
            lifecycle.currentState == Lifecycle.State.RESUMED && network.nearbyVisit === visit
        Text(previous.label, style = MaterialTheme.typography.titleMedium)
        if (waiting) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在核对原电脑的身份、工作区和权限")
            return@SecureComputerSheet
        }
        if (!available) {
            Text("连接状态已变化，请返回查看这台电脑。")
            return@SecureComputerSheet
        }
        if (running == null || end != null || status == null) {
            if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
            else if (end != null) Text(when (end) {
                NearbyEnd.CHANGED -> "网络或电脑公告已变化，已清除本次结果。"
                NearbyEnd.TIMEOUT -> "本次查找已结束。可重新查找，或返回扫码。"
                NearbyEnd.CONFLICT -> "无法确定唯一地址，请返回扫码。"
                NearbyEnd.UNAVAILABLE -> "当前网络无法查找，请返回扫码或手动输入。"
                NearbyEnd.CLOSED -> "已停止查找，旧编号已失效。"
            })
            Text("先在手机开始查找，再到电脑端输入小写 l，按 y 确认。")
            Text("实验功能 · 仅在当前 Wi-Fi 查找 12 秒。核对电脑上的六位编号和地址后，由你确认连接。",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            when (LanDiscoveryPermission.decide(Build.VERSION.SDK_INT, granted, asked)) {
                LanDiscoveryPermission.Decision.REQUEST -> Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (!visible() || asked) return@Button
                    preferences.markPermissionAsked()
                    asked = true
                    runCatching { launcher.launch(LanDiscoveryPermission.PERMISSION) }
                }) { Text("允许查找附近设备") }
                LanDiscoveryPermission.Decision.DEGRADED -> {
                    Text("未获附近设备权限。也可以返回扫码或手动输入地址。")
                    TextButton(onClick = {
                        if (!visible()) return@TextButton
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)))
                        }
                    }) { Text("打开应用权限设置") }
                }
                LanDiscoveryPermission.Decision.ALLOWED -> Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (!visible() || !network.canFindNearby(previous) || search !== running || waiting) return@Button
                    running?.close()
                    val next = AndroidDesktopNearby.start(context, network, previous)
                    search = next
                    problem = if (next == null) "请连接可用的 Wi-Fi，或返回扫码找回。" else ""
                }) { Text(if (running == null) "开始查找" else "重新查找") }
            }
        } else if (chosen == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("请在电脑端输入小写 l，按 y 确认 · 剩余 ${status.seconds} 秒")
            for (row in status.candidates) {
                val unchanged = row.address.text == previous.endpoint
                OutlinedButton(
                    enabled = !unchanged && !status.pending, modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (visible() && search === running && network.canFindNearby(previous)) running.select(row)
                    },
                ) { Text("${row.code} · ${row.address.text}") }
                if (unchanged) Text("地址未变，请返回重连。")
            }
        } else {
            Text("编号 ${chosen.code} · 剩余 ${status.seconds} 秒", style = MaterialTheme.typography.titleLarge)
            Text("原地址 ${previous.endpoint}")
            Text("新地址 ${chosen.address.text}", style = MaterialTheme.typography.titleMedium)
            Text("请与电脑上的编号和地址核对。只有原配对核验通过才更新地址，保留原授权和会话。")
            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                if (waiting || !visible() || search !== running || !network.canFindNearby(previous)) return@Button
                val change = running.confirm(network, chosen) ?: return@Button
                waiting = true
                scope.launch {
                    try {
                        change.join()
                        val saved = network.links.value
                        if (saved.paired.any { it.anchor == previous.anchor && it.endpoint == chosen.address.text }) {
                            close()
                        } else {
                            problem = saved.problem.ifBlank { "本次核验已停止，原地址未变。" }
                        }
                    } finally {
                        running.close()
                        waiting = false
                    }
                }
            }) { Text("核验并重连") }
        }
    }
}
