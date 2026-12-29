package com.tanuki.ui

import android.os.SystemClock
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tanuki.update.ApkInstallAccess
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import com.tanuki.ui.design.TanukiPillButton
import com.tanuki.ui.design.TanukiPillButtonTone
import com.tanuki.ui.design.TanukiStatusDot
import com.tanuki.ui.design.TanukiStatusTone
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tanuki.runtime.FailureActionKind
import com.tanuki.update.ApkUpdateCheckState
import com.tanuki.update.AppUpdateFailure
import com.tanuki.update.AppUpdatePhase
import com.tanuki.update.AppUpdateState
import com.tanuki.update.UpdateCheckStatus
import kotlinx.coroutines.delay
import java.util.Locale

/** 只在已下载的更新页观察授权。返回页面只刷新按钮，安装必须再次点击。 */
@Composable
internal fun rememberInstallAccess(): Boolean {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var allowed by remember(context) { mutableStateOf(false) }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) allowed = ApkInstallAccess.allowed(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return allowed
}

/** 与聊天侧栏共用仓库给出的兼容候选，不用上次版本号或单独的红点开关。 */
@Composable
internal fun ApplicationUpdateMark(background: ApkUpdateCheckState) {
    val candidate = background.candidate ?: return
    TanukiStatusDot(TanukiStatusTone.Danger, contentDescription = "豆芽可更新至 " + candidate.versionName)
}

/** 单列操作兼容小屏和大字体，状态、真实字节进度与安装确认始终分开。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApplicationUpdateCard(state: AppUpdateState, currentVersion: String, installAllowed: Boolean,
    onCheck: () -> Unit, onDownload: () -> Unit, onInstall: () -> Unit, onCancel: () -> Unit,
    background: ApkUpdateCheckState = ApkUpdateCheckState(),
    onCleanCache: () -> Unit = {}, onOpenStorage: () -> Unit = {}, onOpenSettings: () -> Unit = {},
    permissionGranted: Boolean = false, onPermission: () -> Unit = {},
    agentControls: @Composable () -> Unit = {}) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var details by rememberSaveable { mutableStateOf(false) }
    val versionStatus = ApplicationUpdatePresentation.status(state, background)
    LaunchedEffect(state.busy, state.startedAt) {
        while (state.busy) { now = SystemClock.elapsedRealtime(); delay(1_000) }
    }
    val lastChecked = remember(background.lastCheckedAt) {
        if (background.lastCheckedAt <= 0L) "尚未检查"
        else runCatching { java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(java.util.Date(background.lastCheckedAt)) }
            .getOrDefault("未知")
    }
    val candidate = state.candidate
    val checking = state.phase == AppUpdatePhase.CHECKING
    val ready = state.phase == AppUpdatePhase.READY
    val progress = ApplicationUpdatePresentation.progress(state, now)
    val timerStart = remember(state.phase, state.startedAt) {
        state.startedAt.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("豆芽 ${candidate?.versionName ?: currentVersion}", style = MaterialTheme.typography.titleLarge)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TanukiStatusDot(versionStatus.tone, decorative = true)
                    Text(versionStatus.label, style = MaterialTheme.typography.labelLarge)
                }
            }
            val subtitle = when {
                candidate != null -> "当前版本 $currentVersion · ${megabytes(candidate.bytes)} MiB"
                background.status == UpdateCheckStatus.FAILED -> ApplicationUpdatePresentation.checkError(background)
                background.lastCheckedAt > 0 -> "上次检查 $lastChecked"
                else -> ""
            }
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = muted)
            if (candidate != null && !state.busy) {
                if (background.status == UpdateCheckStatus.FAILED) {
                    Text(ApplicationUpdatePresentation.checkError(background),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = onCheck, enabled = !background.checking, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (background.checking) "正在检查更新…" else "重新检查")
                }
            }
            if (progress != null) {
                LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = "应用更新下载进度"
                })
                Text(progress.amount, style = MaterialTheme.typography.labelLarge)
                Text(progress.detail, style = MaterialTheme.typography.bodyMedium, color = muted)
            }
            val failure = AppUpdateFailure.from(state)
            when {
                failure != null -> InlineFailureBlock(failure = failure, onAction = { kind ->
                    when (kind) {
                        FailureActionKind.RETRY -> if (candidate != null) onDownload() else onCheck()
                        FailureActionKind.CLEAN_CACHE -> onCleanCache()
                        FailureActionKind.OPEN_STORAGE -> onOpenStorage()
                        FailureActionKind.OPEN_SETTINGS -> onOpenSettings()
                        else -> Unit
                    }
                })
                state.busy -> {
                    if (progress == null) LinearProgressIndicator(
                        Modifier.fillMaxWidth().semantics { contentDescription = "应用更新正在处理" })
                    Text("已用 ${(now - timerStart).coerceAtLeast(0) / 1_000} 秒", style = MaterialTheme.typography.bodySmall, color = muted)
                    if (!checking) TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (state.phase == AppUpdatePhase.DOWNLOADING) "暂停下载" else "取消校验")
                    }
                }
                ready -> {
                    Text(when {
                        !installAllowed -> "请先结束本机助手、终端和文件任务。安装包已保留。"
                        !permissionGranted -> "请在系统设置中允许豆芽安装应用，返回后再点安装更新。"
                        else -> "同签名覆盖更新，保留环境、项目和对话。请在系统安装器中确认。"
                    }, style = MaterialTheme.typography.bodyMedium)
                    TanukiPillButton(
                        text = if (permissionGranted) "安装更新" else "允许安装更新",
                        onClick = if (permissionGranted) onInstall else onPermission,
                        enabled = installAllowed, modifier = Modifier.fillMaxWidth()
                    )
                    if (state.message.startsWith("无法打开")) Text(state.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                candidate != null -> {
                    val paused = state.phase == AppUpdatePhase.CANCELLED
                    val action = when {
                        !paused -> "下载更新"
                        state.received <= 0 -> "重新下载"
                        state.received == state.total -> "继续校验"
                        else -> "继续下载"
                    }
                    if (paused && state.received <= 0) Text("没有可续传的分片，将从头下载。", style = MaterialTheme.typography.bodySmall, color = muted)
                    TanukiPillButton(text = action, onClick = onDownload, modifier = Modifier.fillMaxWidth())
                }
                else -> TanukiPillButton(text = "检查更新", onClick = onCheck,
                    tone = TanukiPillButtonTone.Filled, modifier = Modifier.fillMaxWidth())
            }
            if (!installAllowed || ready) agentControls()
            TextButton(onClick = { details = !details }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (details) "收起详情" else "查看详情")
            }
            if (details) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (candidate != null) {
                    Text("上次检查 $lastChecked", style = MaterialTheme.typography.bodySmall, color = muted)
                }
                Text(ApplicationUpdatePresentation.summary, style = MaterialTheme.typography.labelLarge)
                for (line in listOf(ApplicationUpdatePresentation.details, ApplicationUpdatePresentation.dataNotice)) {
                    Text(line, style = MaterialTheme.typography.bodySmall, color = muted)
                }
                if (candidate != null) Text("应用包名 ${candidate.packageName}", style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}

private fun megabytes(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024))
