package com.tanuki.ui

import android.content.ClipboardManager
import com.tanuki.chat.showSelectedSsh
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import com.tanuki.ui.design.TanukiButton as Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.MaterialTheme
import com.tanuki.ui.design.TanukiOutlinedButton as OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tanuki.lan.LanDiscoveredHost
import com.tanuki.lan.LanDiscoveryController
import com.tanuki.lan.LanDiscoveryCopy
import com.tanuki.lan.LanDiscoveryPermission
import com.tanuki.lan.LanDiscoveryPermission.Decision as DiscoveryAccess
import com.tanuki.lan.LanDiscoveryPreferences
import com.tanuki.lan.LanDiscoveryState
import com.tanuki.relay.ComputerEntry
import com.tanuki.runtime.PairingClipboardStatus
import com.tanuki.runtime.RemoteAuthType
import com.tanuki.runtime.RemoteConnectionMethod
import com.tanuki.runtime.RemoteConnectionStage
import com.tanuki.runtime.RemoteFailureInfo
import com.tanuki.runtime.RemoteHostConfig
import com.tanuki.runtime.ComputerCorrection
import com.tanuki.runtime.RemoteRecoverySource
import com.tanuki.runtime.recovery
import com.tanuki.runtime.RemoteHostProfile
import com.tanuki.runtime.RemoteHostStatus
import com.tanuki.runtime.RemoteHostWizard
import com.tanuki.runtime.RemoteWizardAttemptGuard
import com.tanuki.runtime.RemotePhase
import com.tanuki.runtime.RemoteStageStatus
import com.tanuki.runtime.RemoteWizardField
import com.tanuki.runtime.RemoteWizardState
import com.tanuki.runtime.RemoteWizardStep
import com.tanuki.runtime.RemoteWizardValidation
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 远程页：独立滚动容器，支持下拉刷新。
 *
 * 旧 SSH 和中继查找由用户单独开启，不能因豆芽电脑端获得附近设备权限而自动启动。
 * Android 13+ 仅当用户点击查找时才申请附近设备权限，手动或扫码连接无需此权限。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteHostSettingsPage(model: TanukiUiModel, c: TanukiUiCallbacks, bottomInset: Dp = 0.dp, onConnected: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(context) { LanDiscoveryController(context) }
    val discovery by controller.state.collectAsState()
    val preferences = remember(context) { LanDiscoveryPreferences(context) }
    var permissionGranted by remember { mutableStateOf(LanDiscoveryController.hasPermission(context)) }
    var askedBefore by remember { mutableStateOf(preferences.permissionAsked()) }
    val access = LanDiscoveryPermission.decide(Build.VERSION.SDK_INT, permissionGranted, askedBefore)
    var manualRefresh by remember { mutableStateOf(false) }

    var browsing by remember(controller) { mutableStateOf(false) }
    val stopLegacy = remember(controller) { {
        browsing = false
        controller.stop()
    } }
    fun browseLegacy() {
        if (lifecycleOwner.lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (browsing) controller.refresh() else controller.start()
        browsing = true
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionGranted = granted
        askedBefore = true
        preferences.markPermissionAsked()
        if (granted) {
            browsing = true
            if (lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED) controller.start()
        }
    }

    fun requestDiscovery() {
        when (access) {
            DiscoveryAccess.ALLOWED -> browseLegacy()
            DiscoveryAccess.REQUEST -> permissionLauncher.launch(LanDiscoveryPermission.PERMISSION)
            DiscoveryAccess.DEGRADED -> {
                val intent = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", context.packageName, null))
                runCatching { context.startActivity(intent) }
            }
        }
    }

    // 只恢复权限状态。首次返回权限框时也必须确认本页刚发起过独立请求。
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    val granted = LanDiscoveryController.hasPermission(context)
                    permissionGranted = granted
                    askedBefore = preferences.permissionAsked()
                    if (granted && browsing) controller.start() else stopLegacy()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> stopLegacy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.stop()
        }
    }

    // 自动重扫每 5 秒一次，不能每次都转下拉指示器；只有用户主动下拉才显示。
    LaunchedEffect(manualRefresh, discovery.scanning) {
        if (manualRefresh && !discovery.scanning) {
            delay(500)
            manualRefresh = false
        }
    }

    PullToRefreshBox(
        isRefreshing = manualRefresh,
        onRefresh = {
            if (permissionGranted && browsing) {
                manualRefresh = true
                browseLegacy()
            }
        },
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp + bottomInset),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            CompositionLocalProvider(com.tanuki.relay.LocalStopLegacyDiscovery provides stopLegacy) {
                RemoteHostSettingsContent(
                    model = model,
                    c = c,
                    discovery = discovery,
                    access = access,
                    onRefresh = ::requestDiscovery,
                    onConnected = onConnected
                )
            }
        }
    }
}

private class QuickComputer(val address: String, val correction: ComputerCorrection? = null)

/** 远程页主体；有连接时先展示状态，常用连接方式始终可见。 */
@Composable
private fun RemoteHostSettingsContent(
    model: TanukiUiModel,
    c: TanukiUiCallbacks,
    discovery: LanDiscoveryState,
    access: DiscoveryAccess,
    onRefresh: () -> Unit,
    onConnected: () -> Unit
) {
    var wizard by remember { mutableStateOf<WizardSession?>(null) }
    var confirmForget by remember(model.remoteHost, model.remote.agentConnectionId, model.remoteAttemptReceipt) {
        mutableStateOf<(() -> Unit)?>(null)
    }
    var pendingConnect by remember(model.remote.agentConnectionId, model.remoteAttemptReceipt) {
        mutableStateOf<RemoteHostProfile?>(null)
    }
    var pendingDelete by remember { mutableStateOf<RemoteHostProfile?>(null) }
    var quick by remember { mutableStateOf<QuickComputer?>(null) }
    val scanner = remember(model.remote.agentConnectionId, model.remote.agentScope, model.remoteAttemptReceipt) {
        com.tanuki.relay.ComputerScanSession()
    }
    val currentScanner by rememberUpdatedState(scanner)
    var scanNotice by remember { mutableStateOf("") }
    val currentModel by rememberUpdatedState(model)
    val currentHosts by rememberUpdatedState(discovery.hosts)
    val onReady by rememberUpdatedState(onConnected)
    val runtime = (LocalContext.current.applicationContext as com.tanuki.TanukiApp).runtime
    val controller = runtime.remoteHost
    fun enterSsh(page: com.tanuki.runtime.RemoteHostStatus) {
        if (!controller.showSelectedSsh(page, { runtime.hosts.desktops?.leave() }, onReady)) {
            scanNotice = "连接已变化，请重新选择电脑"
        }
    }
    // 连接测试不创建活动连接。仅在本页期间产生新的活动编号时，自动进入这台电脑。
    var observedConnection by remember { mutableStateOf(model.remote.agentConnectionId) }
    LaunchedEffect(model.remote.agentConnectionId, model.remoteAttemptSucceeded) {
        val newId = model.remote.agentConnectionId
        if (newId != null && newId != observedConnection && model.remoteAttemptSucceeded && model.remote.sshConnected) {
            observedConnection = newId
            if (quick == null) {
                wizard = null
                enterSsh(model.remote)
            }
        }
    }
    val connectionsEnabled = RemoteWizardAttemptGuard.canOpen(model.remoteBusy, model.remotePendingFingerprint)
    val saved = model.remoteHost
    // 屏幕快照只能用于显示，重试和编辑还要向控制器出示生成当前按钮的同一份状态。
    val active by controller.ui.collectAsState()
    LaunchedEffect(controller) {
        controller.consumeReview()?.let { profile ->
            if (currentModel.remoteProfiles.contains(profile)) pendingConnect = profile
        }
    }
    val expected = active.takeIf {
        it.status == model.remote && it.attemptReceipt == model.remoteAttemptReceipt &&
            it.failure === model.remoteFailure && it.saved == saved && it.profiles == model.remoteProfiles &&
            it.sourceProfileId == model.remoteSourceProfileId && connectionsEnabled
    }
    val live by controller.activeHosts.collectAsState()
    val actions = rememberCoroutineScope()
    val lastOnline = remember(expected, live) { expected?.let { controller.attached(it, null) } }
    val profileLinks = remember(expected, live) {
        expected?.profiles.orEmpty().mapNotNull { profile ->
            expected?.let { controller.attached(it, profile) }?.let { profile.id to it }
        }.toMap()
    }
    fun returnTo(profile: RemoteHostProfile?, id: Int) {
        actions.launch {
            if (expected != null && controller.returnTo(expected, profile, id)) {
                val page = controller.ui.value.status
                if (page.agentConnectionId == id) enterSsh(page) else scanNotice = "连接已变化，请重新选择电脑"
            } else scanNotice = "连接已变化，请重新选择电脑"
        }
    }
    val last = remember(expected) { expected?.recovery(RemoteRecoverySource.SAVED) }
    val editable = remember(expected) { expected?.recovery(RemoteRecoverySource.SAVED, forEdit = true) }
    val failed = remember(expected) { expected?.recovery(RemoteRecoverySource.FAILED) }
    var confirmRetry by remember(active) { mutableStateOf<RemoteRecoverySource?>(null) }

    fun canOpenWizard(): Boolean {
        if (RemoteWizardAttemptGuard.canOpen(currentModel.remoteBusy, currentModel.remotePendingFingerprint)) return true
        scanNotice = "连接正在进行，请完成当前连接或指纹确认后再添加。"
        return false
    }

    fun openExisting(config: RemoteHostConfig, name: String, id: String?) {
        if (canOpenWizard()) wizard = WizardSession(RemoteHostWizard(config, name, id))
    }

    fun recover(source: RemoteRecoverySource, edit: Boolean = false, confirmed: Boolean = false) {
        val target = expected?.let { controller.recoveryTarget(it, source, forEdit = edit) }
        if (target == null) {
            scanNotice = "连接已变化，请重新选择电脑"
            return
        }
        scanNotice = ""
        val failedRelay = expected.failure?.takeIf {
            edit && source == RemoteRecoverySource.FAILED && target.config.relay != null && it.canReplaceRelayLink
        }
        when {
            edit && !target.testOnly && target.config.sshOnly && target.config.relay == null -> {
                val fix = controller.computerCorrection(expected, source)
                if (fix == null) scanNotice = "连接已变化，请重新选择电脑"
                else if (canOpenWizard()) quick = QuickComputer(fix.address, fix)
            }
            failedRelay != null -> {
                if (!canOpenWizard()) return
                val machine = RemoteHostWizard.editFailedRelay(target.config, target.name, target.profileId, failedRelay)
                if (machine != null) wizard = WizardSession(machine)
                else scanNotice = "连接已变化，请重新选择电脑"
            }
            edit -> openExisting(target.config, target.name, target.profileId)
            target.needsConfirmation && !confirmed -> confirmRetry = source
            !controller.reconnect(expected, source, confirmed) -> scanNotice = "连接已变化，请重新选择电脑"
        }
    }

    fun openManualWizard() {
        if (canOpenWizard()) wizard = WizardSession()
    }

    fun openPairingWizard(link: String? = null) {
        if (!canOpenWizard()) return
        wizard = WizardSession.sshRelay(link)
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ComputerStatusCard(
            model = model,
            onOpen = { enterSsh(model.remote) },
            onCancel = { model.remoteCancellableId?.let { c.cancelRemoteAttempt(it) } },
            onDisconnect = c.disconnectRemoteHost,
            onStopManaged = c.stopManagedRemote,
            onEdit = editable?.let { { recover(RemoteRecoverySource.SAVED, edit = true) } },
            onForget = { confirmForget = c.forgetRemoteHost },
            savedOnline = lastOnline != null,
            onConnectSaved = if (lastOnline != null) { { returnTo(null, lastOnline) } } else last?.takeUnless {
                failed != null && !failed.testOnly && it.config == failed.config && it.profileId == failed.profileId
            }?.let { { recover(RemoteRecoverySource.SAVED) } }
        )

        // 失败指向候选电脑，与正在使用的电脑分开显示。无有效配置时不提供空操作。
        model.remoteFailure?.let { failure ->
            FailurePanel(
                info = failure,
                target = when {
                    failed != null -> {
                        val action = when {
                            failed.testOnly -> "测试"
                            failed.switching -> "切换至"
                            else -> "连接"
                        }
                        "$action ${failed.endpoint} · ${failed.config.serviceLabel()}" +
                            if (model.remote.sshConnected) "\n仍在使用 ${model.remote.host}" else ""
                    }
                    model.remoteAttemptConfig != null && connectionsEnabled -> "这条连接已变化，请重新选择电脑"
                    else -> null
                },
                onRetry = if (failed != null && failure.retryable) {
                    { recover(RemoteRecoverySource.FAILED) }
                } else null,
                onEdit = failed?.let { { recover(RemoteRecoverySource.FAILED, edit = true) } },
                editLabel = if (failed?.config?.relay != null && failure.canReplaceRelayLink) "更换配对链接" else "返回修改",
                retryLabel = when {
                    failed?.testOnly == true -> "重新测试"
                    failed?.switching == true -> "重试切换"
                    failed?.config?.installLatest == true -> "连接并准备最新版"
                    else -> "重试"
                }
            )
        }

        if (failed != null && wizard == null && quick == null) {
            model.remoteFailure?.changedKey?.let { HostKeyRecoveryAction(it, c, connectionsEnabled) }
        }
        if (model.remotePendingFingerprint != null && wizard == null && quick == null) {
            HostKeyConfirmationCard(model.remotePendingFingerprint, model.remotePendingHost, model.remoteCancellableId, c)
        }

        if (model.remoteProfiles.isNotEmpty()) {
            SavedProfilesCard(
                model = model,
                profileLinks = profileLinks,
                onConnect = { profile ->
                    val id = profileLinks[profile.id]
                    if (id != null) returnTo(profile, id) else pendingConnect = profile
                },
                onCorrect = { profile ->
                    val change = expected?.let { controller.profileCorrection(it, profile) }
                    if (change == null) scanNotice = "连接已变化，请重新选择电脑"
                    else if (canOpenWizard()) {
                        scanNotice = ""
                        quick = QuickComputer(change.address, change)
                    }
                },
                onEdit = { profile -> openExisting(profile.config, profile.name, profile.id) },
                onDelete = { pendingDelete = it }
            )
        }

        com.tanuki.relay.ComputerPairing(
            scanner = scanner,
            enabled = connectionsEnabled && wizard == null && quick == null,
            onSshRelay = { openPairingWizard(it) },
            hasSshHistory = saved != null || model.remoteProfiles.isNotEmpty() || model.remote.sshConnected,
            onAddress = { address -> if (canOpenWizard()) quick = QuickComputer(address) },
            onOpenDesktop = onConnected,
            onVerified = c.computerVerified
        )
        LanDiscoveryCard(
            state = discovery,
            access = access,
            onRefresh = onRefresh,
            onSelect = { row ->
                if (canOpenWizard()) {
                    val online = currentHosts.any { it.connectable && it.identity == row.identity && it.endpoint == row.endpoint }
                    if (online) {
                        scanNotice = ""
                        quick = QuickComputer(row.endpoint)
                    } else scanNotice = "电脑地址已变化，请刷新后重选"
                }
            },
            connectionEnabled = connectionsEnabled
        )
        if (scanNotice.isNotBlank()) Text(scanNotice, style = MaterialTheme.typography.bodySmall)
        TanukiDetails("高级连接") {
            ActionRow("连接或托管 DSH", "已有服务、自动安装或自定义 SSH", enabled = connectionsEnabled,
                glyph = TanukiGlyph.Terminal, onClick = ::openManualWizard)
            ActionRow("SSH 中继链接", "粘贴电脑生成的配对链接", enabled = connectionsEnabled,
                glyph = TanukiGlyph.Paste, onClick = { openPairingWizard() })
            SafetyNote()
        }
    }

    quick?.let { entry ->
        fun openEntry(next: ComputerEntry) {
            if (currentScanner === scanner && scanner.request == null && quick === entry &&
                wizard == null && canOpenWizard()) {
                quick = null
                scanner.open(next)
            }
        }
        ComputerDialog(entry.address, model, c, onClose = {
            if (quick === entry) quick = null
        }, onConnected = {
            if (quick === entry) {
                quick = null
                enterSsh(model.remote)
            }
        }, onScan = { openEntry(ComputerEntry.SCAN) }, onPaste = { openEntry(ComputerEntry.PASTE) },
            correction = entry.correction)
    }

    wizard?.let { session ->
        RemoteWizardDialog(
            model = model,
            c = c,
            session = session,
            onDismiss = { wizard = null }
        )
    }

    confirmRetry?.let { source ->
        val target = expected?.recovery(source) ?: return@let
        AlertDialog(
            onDismissRequest = { confirmRetry = null },
            title = { Text(if (target.switching) "切换电脑？" else "确认托管 DSH？") },
            text = {
                Text(buildString {
                    appendLine(target.endpoint)
                    appendLine(target.config.serviceLabel())
                    if (target.switching) appendLine(if (controller.replacesCurrent(target.config))
                        "重新登录后将关闭原连接，原任务和终端可能中断。" else "其他电脑上的任务会继续运行。")
                    when {
                        target.config.installLatest -> append("需要时将在电脑的用户目录准备最新版 DSH 并启动。")
                        target.config.managed -> append("将启动或复用托管 DSH，断开后服务会继续运行。")
                    }
                }.trimEnd())
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRetry = null
                    recover(source, confirmed = true)
                }) { Text(if (target.testOnly) "重新测试" else "连接") }
            },
            dismissButton = { TextButton(onClick = { confirmRetry = null }) { Text("取消") } }
        )
    }

    pendingConnect?.let { profile ->
        AlertDialog(
            onDismissRequest = { pendingConnect = null },
            title = { Text("切换到远程连接？") },
            text = {
                Text(
                    (if (controller.replacesCurrent(profile.config)) "这会替换当前登录，原任务和终端可能中断。\n"
                    else if (model.remote.sshConnected) "其他电脑上的任务会继续运行。\n" else "") +
                    when {
                        profile.config.sshOnly -> "连接「${profile.name}」后，可以打开电脑终端或选择助手。"
                        profile.config.installLatest -> "连接“${profile.name}”并复用托管 DSH。若未运行，将在电脑的用户目录准备最新版并启动。"
                        profile.config.managed -> "将在“${profile.name}”启动或复用托管 DSH。断开后服务继续运行，可在远程主机页手动停止。"
                        else -> "将连接“${profile.name}”上的 DSH。连接失败时保留当前工作台。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingConnect = null
                    if (currentModel.remote.agentConnectionId != model.remote.agentConnectionId ||
                        currentModel.remoteProfiles.none { it == profile }) scanNotice = "连接已变化，请重新选择电脑"
                    else if (canOpenWizard()) c.connectRemoteProfile(profile)
                }, enabled = connectionsEnabled) { Text("连接") }
            },
            dismissButton = { TextButton(onClick = { pendingConnect = null }) { Text("取消") } }
        )
    }

    pendingDelete?.let { profile ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除连接“${profile.name}”？") },
            text = { Text("会删除本机加密保存的密码/私钥/配对密钥和该连接的配置；不会修改远程主机。当前已建立的远程会话不受影响。") },
            confirmButton = {
                TextButton(enabled = connectionsEnabled, onClick = {
                    pendingDelete = null
                    c.deleteRemoteProfile(profile.id)
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }

    confirmForget?.let { clear ->
        val target = saved ?: return@let
        val label = if (target.relay != null) target.displayName() else "${target.displayName()} · SSH ${target.sshPort}"
        AlertDialog(
            onDismissRequest = { confirmForget = null },
            title = { Text("清除当前活动配置？") },
            text = { Text("将断开「$label」，删除其活动登录信息和共用的主机指纹。保留“我的连接”和其他主机的指纹。") },
            confirmButton = {
                TextButton(enabled = connectionsEnabled, onClick = {
                    confirmForget = null
                    clear()
                }) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = null }) { Text("取消") } }
        )
    }
}

/** 局域网发现区块：列表、权限降级、空态命令与扫码入口。 */
@Composable
private fun LanDiscoveryCard(
    state: LanDiscoveryState,
    access: DiscoveryAccess,
    connectionEnabled: Boolean,
    onRefresh: () -> Unit,
    onSelect: (LanDiscoveredHost) -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(LanDiscoveryCopy.SECTION_TITLE, style = MaterialTheme.typography.titleSmall)
                    Text(
                        when {
                            access == DiscoveryAccess.REQUEST -> "查找 SSH 和自建中继"
                            access == DiscoveryAccess.DEGRADED -> "需要附近设备权限"
                            state.scanning -> "正在查找同一 Wi-Fi 下的电脑…"
                            state.hosts.isEmpty() -> "查找 SSH 和自建中继"
                            else -> "已发现 ${state.hosts.size} 台"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onRefresh) {
                    Text(when (access) {
                        DiscoveryAccess.REQUEST -> "查找电脑"
                        DiscoveryAccess.DEGRADED -> "去设置"
                        DiscoveryAccess.ALLOWED -> if (state.hosts.isEmpty() && !state.scanning) "查找电脑" else "刷新"
                    })
                }
            }

            when {
                access == DiscoveryAccess.DEGRADED -> Text(LanDiscoveryCopy.PERMISSION_DENIED, style = MaterialTheme.typography.bodySmall)
                state.hosts.isEmpty() -> TanukiDetails("如何让电脑出现在这里？") {
                    Text("请连到同一 Wi-Fi 并开启 SSH。电脑未广播服务时，可直接输入地址。")
                }
                else -> state.hosts.forEach { host ->
                    LanHostRow(host = host, enabled = connectionEnabled, onClick = { onSelect(host) })
                }
            }

            if (state.error.isNotBlank()) {
                Text(state.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun LanHostRow(host: LanDiscoveredHost, enabled: Boolean, onClick: () -> Unit) {
    val clickable = enabled && host.online && host.connectable
    Surface(
        onClick = onClick,
        enabled = clickable,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(LanDiscoveryCopy.itemTitle(host), style = MaterialTheme.typography.titleSmall)
                Text(
                    if (host.connectable) host.endpoint else LanDiscoveryCopy.ADDRESS_PENDING,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TanukiIcon(TanukiGlyph.Chevron, modifier = Modifier.size(18.dp))
        }
    }
}

/** 一句话安全说明，技术细节默认收起。 */
@Composable
private fun SafetyNote() {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(LanDiscoveryCopy.SAFETY, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起详情" else "了解详情")
        }
        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "首次连接会显示 SSH 主机密钥的 SHA256 指纹，需要你手动核对；以后主机密钥变化时会直接拒绝连接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "局域网发现只用 mDNS 广播电脑名、端口、电脑标识和协议版本，不包含配对 token；同一网络里的其他人也能看到这些信息。发现只用于找到电脑，不能替代配对和指纹确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "密码、私钥和口令使用 Android Keystore 加密保存，不写日志、不导出。中继只转发 SSH 密文，中继证书按配对链接中的指纹或系统信任证书校验，没有关闭校验的开关。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun ComputerStatusCard(
    model: TanukiUiModel,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
    onDisconnect: () -> Unit,
    onStopManaged: (Int) -> Unit,
    onEdit: (() -> Unit)?,
    onForget: () -> Unit,
    onConnectSaved: (() -> Unit)?,
    savedOnline: Boolean = false,
) {
    val status = model.remote
    val available = !model.remoteBusy && model.remotePendingFingerprint == null
    val saved = model.remoteHost
    var confirmStop by remember(status.managedConnectionId) { mutableStateOf(false) }
    val managedId = status.managedConnectionId
    if (model.remoteFailure != null && saved == null && !status.sshConnected && !model.remoteBusy) return
    if (status.phase == RemotePhase.LOCAL && saved == null && !model.remoteBusy &&
        model.remoteFailure == null && model.remoteError.isBlank() && model.remoteMessage.isBlank()) return
    if (confirmStop && managedId != null) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("停止电脑上的托管 DSH？") },
            text = { Text("将中断此实例正在运行的任务，其他使用该实例的设备也会断开。仅切回手机请选“断开连接”。") },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; onStopManaged(managedId) }, enabled = !model.remoteBusy) {
                    Text("停止并断开", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("取消") } }
        )
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (status.sshConnected) status.host else "上次连接", style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f))
                Text(
                    phaseLabel(status.phase),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (status.sshConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (status.sshConnected) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpen, enabled = available, modifier = Modifier.weight(1f)) { Text("进入电脑") }
                    OutlinedButton(onClick = onDisconnect, enabled = available, modifier = Modifier.weight(1f)) { Text("断开连接") }
                }
                if (managedId != null) {
                    TextButton(onClick = { confirmStop = true }, enabled = available) { Text("停止托管 DSH") }
                }
            }
            if (saved != null && !status.sshConnected) {
                if (saved.relay != null) {
                    RemoteFact("当前配置", "TLS 中继 · ${saved.relay.endpointLabel()}")
                } else {
                    RemoteFact("当前配置", "${saved.user}@${saved.host}:${saved.sshPort}")
                }
                RemoteFact("服务", saved.serviceLabel())
            }

            if (model.remoteBusy && model.remoteStage != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    if (model.remoteAttemptConfig?.installLatest == true) {
                        ManagedProgress(model.remoteStage.label)
                    } else {
                        Text("正在${model.remoteStage.label}…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (model.remoteBusy && model.remoteCancellableId != null) {
                TextButton(onClick = onCancel) { Text("取消连接") }
            }
            if (model.remoteMessage.isNotBlank() && (!status.sshConnected || !model.remoteAttemptSucceeded) && !model.remoteBusy &&
                model.remoteFailure == null && model.remotePendingFingerprint == null && model.remoteError.isBlank()) {
                Text(model.remoteMessage, style = MaterialTheme.typography.bodySmall)
            }
            if (model.remoteFailure == null && model.remoteError.isNotBlank()) {
                SelectionContainer {
                    Text(
                        model.remoteError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (saved != null && available && !status.sshConnected && onEdit == null) {
                Text(if (model.remoteSourceProfileId != null) "上次的配置已变化，请从“我的连接”重新选择。"
                    else "上次的配置已变化，请重新输入电脑地址。", style = MaterialTheme.typography.bodySmall)
            }
            if (saved != null && available && !status.sshConnected && onConnectSaved != null) {
                Button(onClick = onConnectSaved,modifier = Modifier.fillMaxWidth()) {
                    Text(when {
                        savedOnline -> "切回这台电脑"
                        saved.installLatest -> "连接并准备最新版"
                        else -> "连接上次的电脑"
                    })
                }
            }
            // 用地址直连的电脑没有命名记录，主要操作不应藏在详情内。复用原来的身份与换机审批。
            val quickLogin = saved?.sshOnly == true && saved.relay == null && model.remoteSourceProfileId == null
            if (quickLogin && onEdit != null) {
                OutlinedButton(onClick = onEdit, enabled = available, modifier = Modifier.fillMaxWidth()) {
                    Text("修改登录")
                }
            }
            if (saved != null || status.sshConnected) {
                TanukiDetails("连接详情") {
                    if (status.sshConnected) {
                        status.localPort?.let { RemoteFact("SSH 隧道", "127.0.0.1:$it") }
                        RemoteFact("主机密钥", status.fingerprint)
                    }
                    if (saved != null) {
                        if (!quickLogin && onEdit != null) TextButton(onClick = onEdit, enabled = available) { Text("编辑配置") }
                        TextButton(onClick = onForget, enabled = available) { Text("清除配置与主机密钥") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SavedProfilesCard(
    model: TanukiUiModel,
    onConnect: (RemoteHostProfile) -> Unit,
    onCorrect: (RemoteHostProfile) -> Unit,
    onEdit: (RemoteHostProfile) -> Unit,
    onDelete: (RemoteHostProfile) -> Unit,
    profileLinks: Map<String, Int> = emptyMap(),
) {
    val enabled = RemoteWizardAttemptGuard.canOpen(model.remoteBusy, model.remotePendingFingerprint)
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("我的连接", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TanukiAnimatedCount("${model.remoteProfiles.size} 个", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            model.remoteProfiles.forEach { profile ->
                val endpoint = profile.config.relay?.let {
                    "TLS 中继 · ${it.endpointLabel()} · ${profile.config.user}"
                } ?: "${profile.config.user}@${profile.config.host}:${profile.config.sshPort}"
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(profile.name, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            if (profile.id == model.remoteActiveProfileId) {
                                AssistChip(onClick = {}, label = { Text("上次使用") })
                            }
                        }
                        Text(endpoint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            profile.config.serviceLabel(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TanukiResponsiveActionRow(horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(0.dp)) {
                            TextButton(onClick = { onConnect(profile) }, enabled = enabled) {
                                Text(when (profileLinks[profile.id]) {
                                    null -> "连接"
                                    model.remote.agentConnectionId -> "进入对话"
                                    else -> "切回这台电脑"
                                })
                            }
                            if (profile.config.canCorrectSshLogin()) {
                                TextButton(onClick = { onCorrect(profile) }, enabled = enabled) { Text("修改登录") }
                                var more by remember(profile, enabled) { mutableStateOf(false) }
                                androidx.compose.foundation.layout.Box {
                                    TextButton(onClick = { more = true }, enabled = enabled) { Text("更多") }
                                    DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                                        DropdownMenuItem(text = { Text("高级编辑") }, onClick = {
                                            more = false
                                            onEdit(profile)
                                        })
                                        DropdownMenuItem(text = { Text("删除") }, onClick = {
                                            more = false
                                            onDelete(profile)
                                        })
                                    }
                                }
                            } else {
                                TextButton(onClick = { onEdit(profile) }, enabled = enabled) { Text("编辑") }
                                TextButton(onClick = { onDelete(profile) }, enabled = enabled) { Text("删除") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HostKeyConfirmationCard(
    fingerprint: String, host: String, attemptId: Long?, c: TanukiUiCallbacks, addressCard: Boolean = false,
    onCancelled: (Long) -> Unit = {}
) {
    var acknowledged by remember(attemptId, host, fingerprint) { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("首次连接，请核对指纹", style = MaterialTheme.typography.titleSmall)
            if (host.isNotBlank()) Text("电脑地址  $host", style = MaterialTheme.typography.bodySmall)
            SelectionContainer {
                Text(fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            }
            HostKeyHelp(addressCard)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it })
                Text("已核对电脑上的指纹，完全一致", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { attemptId?.let(c.confirmRemoteAttempt) },
                    enabled = acknowledged && attemptId != null) { Text("信任并连接") }
                TextButton(onClick = {
                    if (attemptId != null && c.cancelRemoteAttempt(attemptId)) onCancelled(attemptId)
                }, enabled = attemptId != null) { Text("取消") }
            }
        }
    }
}

/** 一次向导会话；remember 持有状态机，关闭后丢弃。 */
internal class WizardSession(
    val machine: RemoteHostWizard = RemoteHostWizard(),
    private val newRelay: Boolean = false,
) {
    val attempt = RemoteWizardAttemptGuard()
    var receipt: Long? = null

    companion object {
        fun sshRelay(link: String? = null) = WizardSession(RemoteHostWizard.newSshRelay(link), newRelay = true)
    }

    // 仅精简专用的新建入口。编辑、失败恢复和主动选择 DSH 都沿用完整向导。
    fun relayTitle(state: RemoteWizardState): String? {
        if (!newRelay || state.isEditing || !state.draft.sshOnly ||
            state.method != RemoteConnectionMethod.PAIRING_LINK) return null
        return when (state.step) {
            RemoteWizardStep.METHOD -> null
            RemoteWizardStep.HOST_ACCOUNT -> "通过中继连接电脑"
            RemoteWizardStep.PAIRING_CONFIRM -> "核对电脑身份"
            RemoteWizardStep.AUTHENTICATION -> "登录电脑"
            RemoteWizardStep.FINGERPRINT -> "核对 SSH 指纹"
            RemoteWizardStep.TEST -> "验证电脑登录"
            RemoteWizardStep.DONE -> "保存电脑"
        }
    }

    // 连点上一页的主按钮不能代替下一页的人工确认，换链后旧页面的确认也不能沿用。
    fun advance(rendered: RemoteWizardState): Boolean {
        if (machine.state.value !== rendered) return false
        if (rendered.step == RemoteWizardStep.HOST_ACCOUNT && relayTitle(rendered) != null &&
            rendered.pendingClipboardLink.isNotBlank()) return false
        return when (rendered.step) {
            RemoteWizardStep.PAIRING_CONFIRM -> rendered.canConfirmPairing && machine.confirmPairing()
            RemoteWizardStep.METHOD, RemoteWizardStep.HOST_ACCOUNT, RemoteWizardStep.AUTHENTICATION -> machine.next()
            else -> false
        }
    }

    fun chooseLink(rendered: RemoteWizardState, replace: Boolean): Boolean {
        if (machine.state.value !== rendered || rendered.step != RemoteWizardStep.HOST_ACCOUNT ||
            relayTitle(rendered) == null || rendered.pendingClipboardLink.isBlank()) return false
        if (replace) {
            if (!machine.usePendingClipboardLink()) return false
            clearAttempt()
        } else {
            machine.updateRelayLink(rendered.draft.relayUri)
        }
        return true
    }

    fun replaceLink(rendered: RemoteWizardState): Boolean {
        if (machine.state.value !== rendered || rendered.step != RemoteWizardStep.HOST_ACCOUNT ||
            relayTitle(rendered) == null || rendered.pairingPreview == null) return false
        // 先清除旧目标及其关联的认证资料。只有用户再次填写或点粘贴才读取新链接。
        machine.updateRelayLink("")
        clearAttempt()
        return true
    }

    fun clearAttempt() {
        receipt = null
        attempt.clear()
    }
}

@Composable
internal fun RemoteWizardDialog(
    model: TanukiUiModel,
    c: TanukiUiCallbacks,
    session: WizardSession,
    onDismiss: () -> Unit
) {
    val state = session.machine.state.collectAsState().value
    val relayTitle = session.relayTitle(state)
    val simpleRelay = relayTitle != null
    val currentModel by rememberUpdatedState(model)
    val canStartAttempt = RemoteWizardAttemptGuard.canOpen(model.remoteBusy, model.remotePendingFingerprint)
    val ownsAttempt = session.receipt != null && session.receipt == model.remoteAttemptReceipt &&
        session.attempt.accepts(model.remoteAttemptConfig)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyLoading by remember { mutableStateOf(false) }
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val request = session.machine.beginPrivateKeyRead()
        keyLoading = true
        scope.launch {
            // 云盘/慢速 DocumentsProvider 的 query/open/read 都不能在主线程做；
            // 64 KiB 只限制读取量，不限制 provider 的等待时间。
            val result = withContext(Dispatchers.IO) { runCatching { readPrivateKey(context, uri) } }
            keyLoading = false
            result.onSuccess { picked ->
                // 版本/步骤/认证方式任一变化都丢弃迟到结果，避免覆盖已开始测试的草稿。
                if (session.machine.applyPrivateKeyRead(request, picked.name, picked.text)) {
                    session.machine.setNotice("已选择私钥文件：${picked.name}（内容不会显示）")
                } else {
                    session.machine.setNotice("私钥读取完成，但草稿或步骤已变化，未应用；请重新选择")
                }
            }.onFailure { error ->
                session.machine.setNotice(error.message ?: "无法读取私钥文件，请重新选择")
            }
        }
    }

    // 只有本向导实际提交过的配置才可接收控制器事件；其他已保存连接的迟到结果全部忽略。
    LaunchedEffect(session, model.remoteAttemptReceipt, model.remotePendingFingerprint) {
        if (ownsAttempt) model.remotePendingFingerprint?.let(session.machine::onHostKeyRequired)
    }
    LaunchedEffect(session, model.remoteAttemptReceipt, model.remoteStage) {
        if (ownsAttempt) model.remoteStage?.let(session.machine::onStage)
    }
    LaunchedEffect(session, model.remoteAttemptReceipt, model.remoteAttemptSucceeded) {
        if (ownsAttempt && model.remoteAttemptSucceeded) session.machine.onTestSucceeded(model.remoteLocalPort)
    }
    LaunchedEffect(session, model.remoteAttemptReceipt, model.remoteFailure, model.remoteBusy, model.remotePendingFingerprint) {
        if (session.receipt != null && session.receipt != model.remoteAttemptReceipt) {
            // 原连接在测试或指纹确认时断开，向导保留草稿，不接收其它电脑的失败或授权请求。
            val note = "连接状态已变化，请重新测试。"
            val current = session.machine.state.value
            when {
                current.step == RemoteWizardStep.FINGERPRINT && session.machine.back() -> session.machine.setNotice(note)
                current.busy -> session.machine.onFailure(com.tanuki.runtime.RemoteConnectionErrors.validation(note))
            }
        } else if (session.receipt != null) {
            val failure = model.remoteFailure
            if (failure != null) session.machine.onFailure(failure)
            else if (ownsAttempt && !model.remoteBusy && !model.remoteAttemptSucceeded &&
                session.machine.state.value.failure?.changedKey != null && session.machine.back()) {
                session.machine.setNotice(model.remoteMessage)
            } else if (!model.remoteBusy && !model.remoteAttemptSucceeded && model.remotePendingFingerprint == null &&
                session.machine.state.value.busy) {
                session.machine.onFailure(com.tanuki.runtime.RemoteConnectionErrors.validation("本次连接已结束，请重新测试"))
            }
        }
    }

    fun dismiss() {
        if (state.busy) {
            val id = currentModel.remoteCancellableId ?: return
            if (!session.attempt.accepts(currentModel.remoteAttemptConfig) || !c.cancelRemoteAttempt(id)) return
        } else if (session.attempt.accepts(currentModel.remoteAttemptConfig) && currentModel.remotePendingFingerprint != null) {
            if (!c.cancelRemoteAttempt(model.remoteCancellableId ?: return)) return
        }
        onDismiss()
    }

    fun canBeginTest(): Boolean {
        if (RemoteWizardAttemptGuard.canOpen(currentModel.remoteBusy, currentModel.remotePendingFingerprint)) return true
        session.machine.setNotice("请先完成当前连接或指纹确认，再测试这条连接。")
        return false
    }

    fun testNow() {
        if (keyLoading) {
            session.machine.setNotice("正在读取私钥文件，请稍候再开始测试")
            return
        }
        val config = session.machine.buildConfig()
        if (config == null) {
            session.machine.onFailure(
                com.tanuki.runtime.RemoteConnectionErrors.validation("连接配置不完整，请返回上一步检查主机、账号和认证信息")
            )
        } else if (!session.attempt.submit(config, currentModel.remoteBusy, currentModel.remotePendingFingerprint) {
                session.receipt = c.testRemoteHost(it, state.editingProfileId)
                session.receipt != null
            }) {
            // 防御迟到点击：控制器拒绝并发尝试时，不能让向导停在等待别人的结果的状态。
            session.machine.onFailure(com.tanuki.runtime.RemoteConnectionErrors.validation("当前另有连接正在进行，请完成后重新测试"))
        }
    }

    fun retest() {
        if (session.machine.state.value !== state || state.busy || !canBeginTest()) return
        session.machine.beginTest()
        testNow()
    }

    fun startNext() {
        if (keyLoading) {
            session.machine.setNotice("正在读取私钥文件，请稍候再继续")
            return
        }
        val before = state.step
        if (before == RemoteWizardStep.AUTHENTICATION && !canBeginTest()) return
        if (!session.advance(state)) return
        val after = session.machine.state.value
        if (before != RemoteWizardStep.TEST && after.step == RemoteWizardStep.TEST && after.busy) {
            testNow()
        }
    }

    fun goBack() {
        if (session.machine.state.value !== state) return
        session.machine.cancelPrivateKeyRead()
        keyLoading = false
        if (session.machine.state.value.step == RemoteWizardStep.FINGERPRINT && session.attempt.accepts(currentModel.remoteAttemptConfig)) {
            if (!c.cancelRemoteAttempt(model.remoteCancellableId ?: return)) return
        }
        session.machine.back()
    }

    fun save(connect: Boolean) {
        if (!canBeginTest()) return
        if (session.receipt == null || session.receipt != currentModel.remoteAttemptReceipt ||
            !session.attempt.accepts(currentModel.remoteAttemptConfig) || !session.machine.state.value.tested) {
            session.machine.setNotice("请先重新测试当前连接，再保存。")
            return
        }
        if (!session.machine.requireValidName()) return
        val config = session.machine.buildConfig() ?: return
        c.saveRemoteProfile(state.name.trim(), config, state.editingProfileId, connect)
        onDismiss()
    }

    Dialog(
        onDismissRequest = { dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false,
            securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn)
    ) {
        // 正文单独滚动，底部操作留在包含输入法边距的可用区域。
        Surface(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            relayTitle ?: if (state.isEditing) "编辑远程连接" else "远程连接向导",
                            style = MaterialTheme.typography.titleLarge
                        )
                        if (!simpleRelay) Text(
                            "第 ${state.stepNumber}/${state.stepTotal} 步 · ${state.step.titleFor(state.method)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { dismiss() }, enabled = !state.busy || (ownsAttempt && model.remoteCancellableId != null)) {
                        Text(if (state.busy && model.remoteCancellableId != null) "取消连接" else "关闭")
                    }
                }
                if (!simpleRelay) Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    state.steps.forEachIndexed { index, step ->
                        Box(
                            Modifier
                                .weight(1f)
                                .height(4.dp)
                                .background(
                                    if (index < state.steps.indexOf(state.step)) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    RoundedCornerShape(2.dp)
                                )
                        )
                    }
                }

                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(androidx.compose.runtime.key(state.step) { rememberScrollState() })
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    when (state.step) {
                        RemoteWizardStep.METHOD -> StepMethod(session, state.method)
                        RemoteWizardStep.HOST_ACCOUNT -> StepHostAccount(session, state, simpleRelay)
                        RemoteWizardStep.PAIRING_CONFIRM -> StepPairingConfirm(state, simpleRelay)
                        RemoteWizardStep.AUTHENTICATION -> StepAuthentication(
                            session = session,
                            state = state,
                            keyLoading = keyLoading,
                            onPickKey = { keyPicker.launch(arrayOf("*/*")) },
                            onSelectAuth = { auth ->
                                session.machine.cancelPrivateKeyRead()
                                keyLoading = false
                                session.machine.setAuth(auth)
                            }
                        )
                        RemoteWizardStep.FINGERPRINT -> StepFingerprint(session, state)
                        RemoteWizardStep.TEST -> {
                            StepTest(session, state)
                            if (ownsAttempt && session.receipt == model.remoteAttemptReceipt) {
                                model.remoteFailure?.changedKey?.let { HostKeyRecoveryAction(it, c, canStartAttempt) }
                            }
                        }
                        RemoteWizardStep.DONE -> StepDone(session, state, ownsAttempt)
                    }
                    Spacer(Modifier.height(12.dp))
                }

                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (state.step) {
                        RemoteWizardStep.METHOD -> Button(onClick = ::startNext, modifier = Modifier.fillMaxWidth()) {
                            Text("下一步：填写主机与账号")
                        }
                        RemoteWizardStep.HOST_ACCOUNT -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::goBack) { Text(if (simpleRelay) "其他方式" else "上一步") }
                            Button(
                                onClick = ::startNext,
                                enabled = !simpleRelay || state.pendingClipboardLink.isBlank(),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(when {
                                    simpleRelay -> "核对电脑"
                                    state.method == RemoteConnectionMethod.PAIRING_LINK -> "下一步：确认这台电脑"
                                    else -> "下一步：选择认证"
                                })
                            }
                        }
                        RemoteWizardStep.PAIRING_CONFIRM -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::goBack) { Text("返回修改") }
                            Button(
                                onClick = { session.advance(state) },
                                enabled = state.canConfirmPairing,
                                modifier = Modifier.weight(1f)
                            ) { Text(if (simpleRelay) "一致，继续登录" else "这是你的电脑") }
                        }
                        RemoteWizardStep.AUTHENTICATION -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::goBack) { Text("上一步") }
                            Button(
                                onClick = ::startNext,
                                enabled = !keyLoading && canStartAttempt,
                                modifier = Modifier.weight(1f)
                            ) { Text(when {
                                keyLoading -> "正在读取私钥…"
                                simpleRelay -> "验证登录"
                                state.draft.installLatest -> "检查 SSH 和安装环境"
                                state.draft.managed -> "启动托管服务并测试"
                                else -> "开始测试连接"
                            }) }
                        }
                        RemoteWizardStep.FINGERPRINT -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::goBack) { Text("返回修改") }
                            Button(
                                onClick = {
                                    val id = model.remoteCancellableId
                                    if (ownsAttempt && id != null && state.canConfirmFingerprint && c.confirmRemoteAttempt(id)) {
                                        session.machine.confirmFingerprint()
                                    }
                                },
                                enabled = ownsAttempt && model.remoteCancellableId != null && state.canConfirmFingerprint,
                                modifier = Modifier.weight(1f)
                            ) { Text("核对无误，继续测试") }
                        }
                        RemoteWizardStep.TEST -> {
                            val failure = state.failure
                            if (failure != null) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = ::goBack) { Text("返回修改") }
                                    if (failure.canReplaceRelayLink && state.method == RemoteConnectionMethod.PAIRING_LINK) {
                                        Button(
                                            onClick = {
                                                if (canBeginTest() && session.receipt != null &&
                                                    session.receipt == currentModel.remoteAttemptReceipt &&
                                                    session.attempt.accepts(currentModel.remoteAttemptConfig) &&
                                                    currentModel.remoteFailure === failure &&
                                                    session.machine.replaceRelayLink(failure)) {
                                                    session.clearAttempt()
                                                }
                                            },
                                            enabled = canStartAttempt && ownsAttempt && model.remoteFailure === failure,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("更换配对链接") }
                                    } else if (failure.retryable) {
                                        Button(
                                            onClick = { if (canBeginTest() && session.machine.retry()) testNow() },
                                            enabled = canStartAttempt,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("重试") }
                                    }
                                }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = ::goBack, enabled = !state.busy) { Text("返回修改") }
                                    Button(
                                        onClick = ::retest,
                                        enabled = !state.busy && canStartAttempt,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(if (state.busy) "正在测试…" else "重新测试") }
                                }
                            }
                        }
                        RemoteWizardStep.DONE -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = ::retest, enabled = !state.busy && canStartAttempt) { Text("重新测试") }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { save(connect = false) }, enabled = canStartAttempt && ownsAttempt, modifier = Modifier.weight(1f)) {
                                    Text(if (state.isEditing) "仅保存修改" else "仅保存")
                                }
                                Button(onClick = { save(connect = true) }, enabled = canStartAttempt && ownsAttempt, modifier = Modifier.weight(1f)) {
                                    Text("保存并连接")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepMethod(session: WizardSession, selected: RemoteConnectionMethod?) {
    Text(
        "先选择你现在的网络情况。三种方式最终都走同一套 SSH 主机密钥校验和加密存储。",
        style = MaterialTheme.typography.bodyMedium
    )
    RemoteConnectionMethod.entries.forEach { method ->
        Surface(
            modifier = Modifier.fillMaxWidth().clickable { session.machine.selectMethod(method) },
            shape = MaterialTheme.shapes.large,
            color = if (selected == method) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                RadioButton(selected = selected == method, onClick = { session.machine.selectMethod(method) })
                Column(Modifier.padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(method.title, style = MaterialTheme.typography.titleSmall)
                    Text(method.summary, style = MaterialTheme.typography.bodySmall)
                    Text(
                        method.example,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            "下一步填写电脑的登录账号，再选择仅用 SSH 打开终端和助手，或连接电脑上的 DSH。",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(14.dp)
        )
    }
}

/** 链接只保存在原草稿中。扫码或显式粘贴后直接填账号，不把链接参数再展示给用户。 */
@Composable
private fun RelayAccount(session: WizardSession, state: RemoteWizardState) {
    val machine = session.machine
    val context = LocalContext.current
    val preview = state.pairingPreview
    var typing by remember(session, state.clipboardVisit) { mutableStateOf(false) }
    fun sameVisit() = machine.state.value.let {
        it.step == RemoteWizardStep.HOST_ACCOUNT && it.clipboardVisit == state.clipboardVisit &&
            it.method == RemoteConnectionMethod.PAIRING_LINK && it.draft.sshOnly
    }
    if (state.pendingClipboardLink.isNotBlank()) {
        Text("剪贴板里有另一条中继链接。请选择要核对的链接。")
        TanukiResponsiveActionRow {
            TextButton(onClick = { if (session.chooseLink(state, false)) typing = false }) { Text("保留当前链接") }
            TextButton(onClick = { if (session.chooseLink(state, true)) typing = false }) { Text("改用新链接") }
        }
        return
    }
    if (preview != null && !typing) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("已识别 SSH 中继链接", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { session.replaceLink(state) }) { Text("更换链接") }
        }
    } else {
        val linkError = state.fieldErrors[RemoteWizardField.RELAY_LINK]?.let {
            if (state.draft.relayUri.isBlank()) "请粘贴电脑生成的 SSH 中继链接" else it
        }
        OutlinedTextField(
            value = state.draft.relayUri,
            onValueChange = { value ->
                if (sameVisit()) {
                    // 手动编辑时即使前半段已能解析，也不要提前移除输入框，后面可能还有证书指纹。
                    typing = true
                    machine.updateRelayLink(value)
                }
            },
            label = { Text("配对链接") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
            trailingIcon = {
                TextButton(onClick = {
                    if (machine.state.value === state &&
                        machine.applyClipboardPairing(readPairingClipboard(context), state.clipboardVisit)) typing = false
                }) { Text("粘贴") }
            },
            isError = linkError != null,
            supportingText = {
                Text(linkError ?: state.clipboardMessage.ifBlank {
                    if (preview == null) "请粘贴电脑生成的 SSH 中继链接，请勿转发。" else "已识别链接，下一步核对配对码。"
                })
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
    var invalidUser by remember(session, state.clipboardVisit) { mutableStateOf(false) }
    val userError = if (invalidUser) "请只填电脑用户名，不要包含电脑名、地址或空格。"
        else state.fieldErrors[RemoteWizardField.USER]?.let {
            if (state.draft.user.isBlank()) "请输入电脑的登录用户名" else it
        }
    OutlinedTextField(
        value = state.draft.user,
        onValueChange = { value ->
            if (sameVisit()) {
                val user = value.trim()
                invalidUser = user.isNotEmpty() && RemoteWizardValidation.user(user) != null
                machine.updateDraft { it.copy(user = if (invalidUser) "" else user) }
            }
        },
        label = { Text("电脑用户名") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
        isError = userError != null,
        supportingText = { Text(userError ?: "在电脑终端运行 whoami 查看。若显示 PC\\tanuki，只填 tanuki。") },
        modifier = Modifier.fillMaxWidth()
    )
    // 从完整向导切回仅 SSH 时，用户可能已手动改过校对码。不得静默覆盖错误值。
    state.fieldErrors[RemoteWizardField.PAIRING_CODE]?.let { message ->
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { if (machine.state.value === state) machine.fillAutoPairingCode() }) { Text("填入自动码") }
    }
}

@Composable
private fun StepHostAccount(session: WizardSession, state: RemoteWizardState, simpleRelay: Boolean) {
    val pairing = state.method == RemoteConnectionMethod.PAIRING_LINK
    if (simpleRelay) {
        RelayAccount(session, state)
        if (state.pendingClipboardLink.isNotBlank()) return
        var expanded by remember(session, state.clipboardVisit) { mutableStateOf(false) }
        val invalid = RemoteWizardField.HOST in state.fieldErrors || RemoteWizardField.SSH_PORT in state.fieldErrors
        LaunchedEffect(invalid) { if (invalid) expanded = true }
        TextButton(onClick = { expanded = !expanded }, enabled = !invalid) {
            Text(when {
                invalid -> "请检查下方的端口或展示名"
                expanded -> "收起高级设置"
                else -> "高级设置"
            })
        }
        if (!expanded) return
    } else Text(
        if (pairing) {
            "在电脑上复制一次性配对链接，并核对两端显示的 6 位码。请勿转发链接。"
        } else {
            "填写远程主机的地址和登录账号。端口不确定时先保留默认值。"
        },
        style = MaterialTheme.typography.bodyMedium
    )
    if (pairing && !simpleRelay) {
        val preview = state.pairingPreview
        OutlinedTextField(
            value = state.draft.relayUri,
            onValueChange = session.machine::updateRelayLink,
            label = { Text("配对链接") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            placeholder = { Text("tanuki-relay://v1?relay=…&room=…&token=…&host=…") },
            minLines = 2,
            maxLines = 3,
            isError = state.fieldErrors[RemoteWizardField.RELAY_LINK] != null,
            supportingText = state.fieldErrors[RemoteWizardField.RELAY_LINK]?.let { message -> { Text(message) } },
            modifier = Modifier.fillMaxWidth()
        )
        val context = LocalContext.current
        TextButton(onClick = {
            session.machine.applyClipboardPairing(readPairingClipboard(context), state.clipboardVisit)
        }) { Text("从剪贴板粘贴") }
        if (state.clipboardMessage.isNotBlank()) {
            Text(
                state.clipboardMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.clipboardStatus == PairingClipboardStatus.INVALID_LINK) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
        }
        if (state.pendingClipboardLink.isNotBlank()) {
            TextButton(onClick = { session.machine.usePendingClipboardLink() }) {
                Text("改用剪贴板里的配对链接")
            }
        }

        if (preview != null) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("电脑上应显示", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer {
                        Text(
                            preview.code,
                            style = MaterialTheme.typography.headlineMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        "手机已按配对链接自动算出这个 6 位码，不需要手输。请和电脑屏幕上显示的值对照。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "如果电脑显示的不是这个数，说明链接不是同一次配对：不要继续，返回电脑重新复制完整链接。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            OutlinedTextField(
                value = state.draft.pairingCode,
                onValueChange = { value ->
                    session.machine.updateDraft { it.copy(pairingCode = value.filter(Char::isDigit).take(6)) }
                },
                label = { Text("6 位配对码（可选校对）") },
                placeholder = { Text(preview.code) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                isError = state.fieldErrors[RemoteWizardField.PAIRING_CODE] != null,
                supportingText = {
                    Text(
                        state.fieldErrors[RemoteWizardField.PAIRING_CODE]
                            ?: "已自动填入上面的码；只有想和电脑核对时才需要改这里。"
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
            if (state.draft.pairingCode.isBlank() || state.draft.pairingCode != preview.code) {
                TextButton(onClick = { session.machine.fillAutoPairingCode() }) {
                    Text("填入自动计算的 ${preview.code}")
                }
            }
        } else {
            // 链接无效或还没拿到时保留手动回退；不会要求用户先手抄电脑上的码才能继续。
            OutlinedTextField(
                value = state.draft.pairingCode,
                onValueChange = { value ->
                    session.machine.updateDraft { it.copy(pairingCode = value.filter(Char::isDigit).take(6)) }
                },
                label = { Text("6 位配对码（手动回退）") },
                placeholder = { Text("链接解析成功后会自动填入") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                isError = state.fieldErrors[RemoteWizardField.PAIRING_CODE] != null,
                supportingText = state.fieldErrors[RemoteWizardField.PAIRING_CODE]?.let { message -> { Text(message) } },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Text(
            "配对码只是链接的人工核对值，不能单独恢复中继地址/房间/token，因此仍需完整的配对链接。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            "配对链接由远程电脑生成；手机只经 TLS 中继转发 SSH 密文，仍会独立校验 SSH 主机密钥。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    OutlinedTextField(
        value = state.draft.host,
        onValueChange = { value -> session.machine.updateDraft { it.copy(host = value) } },
        label = { Text(if (pairing) "展示名（可选）" else "主机地址") },
        placeholder = { Text(RemoteWizardValidation.hostExample(state.method)) },
        singleLine = true,
        isError = state.fieldErrors[RemoteWizardField.HOST] != null,
        supportingText = state.fieldErrors[RemoteWizardField.HOST]?.let { message -> { Text(message) } },
        modifier = Modifier.fillMaxWidth()
    )
    if (!pairing) {
        Text(
            "示例：192.168.1.20（局域网）、dev.example.com（域名）、[2001:db8::10]（IPv6）；不要带 http:// 或端口。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.draft.sshPort,
            onValueChange = { value -> session.machine.updateDraft { it.copy(sshPort = value) } },
            label = { Text("SSH 端口") },
            placeholder = { Text("22") },
            singleLine = true,
            isError = state.fieldErrors[RemoteWizardField.SSH_PORT] != null,
            supportingText = state.fieldErrors[RemoteWizardField.SSH_PORT]?.let { message -> { Text(message) } },
            modifier = Modifier.weight(1f)
        )
        if (!simpleRelay) OutlinedTextField(
            value = state.draft.user,
            onValueChange = { value -> session.machine.updateDraft { it.copy(user = value) } },
            label = { Text("电脑用户名") },
            placeholder = { Text("tanuki") },
            singleLine = true,
            isError = state.fieldErrors[RemoteWizardField.USER] != null,
            supportingText = state.fieldErrors[RemoteWizardField.USER]?.let { message -> { Text(message) } },
            modifier = Modifier.weight(1.4f)
        )
    }
    if (!simpleRelay) Text(
        "填写电脑的登录用户名，可在电脑终端运行 whoami 查看。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Text("电脑上的服务", style = MaterialTheme.typography.titleSmall)
    TanukiResponsiveActionRow(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        FilterChip(
            selected = state.draft.sshOnly,
            onClick = { session.machine.updateDraft { it.copy(managed = false, sshOnly = true) } },
            label = { Text("仅 SSH") }
        )
        FilterChip(
            selected = !state.draft.managed && !state.draft.sshOnly,
            onClick = { session.machine.updateDraft { it.copy(managed = false, sshOnly = false) } },
            label = { Text("已有 DSH") }
        )
        FilterChip(
            selected = state.draft.managed,
            onClick = { session.machine.updateDraft { it.copy(managed = true, sshOnly = false) } },
            label = { Text("托管 DSH") }
        )
    }
    if (state.draft.sshOnly) {
        Text(
            "电脑需开启 SSH。测试只验证登录。终端需支持 PTY，使用助手还需安装 Node.js 和对应的 CLI。",
            style = MaterialTheme.typography.bodySmall
        )
        return
    }
    if (state.draft.managed) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !state.draft.installLatest,
                onClick = { session.machine.updateDraft { it.copy(installLatest = false) } },
                label = { Text("使用已安装版本") }
            )
            FilterChip(
                selected = state.draft.installLatest,
                onClick = { session.machine.updateDraft { it.copy(installLatest = true) } },
                label = { Text("自动安装最新版") }
            )
        }
        Text(
            if (state.draft.installLatest) {
                "测试只检查 SSH、Node.js 和 npm。连接时复用运行中的服务，首次启动或重启时从 npm 获取最新版。"
            } else {
                "测试和连接都会启动或复用电脑上的 DSH。SSH 环境需能运行 node 和 dsh。"
            },
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            if (state.draft.installLatest) "仅限 macOS 或 Linux。安装到 ~/.tanuki-remote，不影响全局版本。"
            else "仅限 macOS 或 Linux。断开后服务继续运行，可在主机状态中手动停止。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.draft.remoteDshPort,
            onValueChange = { value -> session.machine.updateDraft { it.copy(remoteDshPort = value) } },
            label = { Text("远程 DSH 端口") },
            placeholder = { Text("3080") },
            singleLine = true,
            isError = state.fieldErrors[RemoteWizardField.REMOTE_DSH_PORT] != null,
            supportingText = state.fieldErrors[RemoteWizardField.REMOTE_DSH_PORT]?.let { message -> { Text(message) } },
            modifier = Modifier.weight(1f)
        )
        OutlinedTextField(
            value = state.draft.token,
            onValueChange = { value -> session.machine.updateDraft { it.copy(token = value) } },
            label = { Text("DSH token（原生对话必填）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = state.fieldErrors[RemoteWizardField.TOKEN] != null,
            supportingText = state.fieldErrors[RemoteWizardField.TOKEN]?.let { message -> { Text(message) } },
            modifier = Modifier.weight(1.4f)
        )
    }
    Text(
        "远程 DSH 端口是 DSH 在远程电脑 127.0.0.1 上监听的端口，默认 3080；SSH 隧道只转发到这个回环端口。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun StepPairingConfirm(state: RemoteWizardState, simpleRelay: Boolean) {
    val preview = state.pairingPreview
    if (preview == null) {
        Text(
            "配对链接已失效或无法解析，请返回上一步重新复制。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        return
    }
    var showFullPin by remember(preview.pin) { mutableStateOf(false) }
    if (simpleRelay) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("请对照电脑上的 6 位配对码", style = MaterialTheme.typography.bodyMedium)
                Text(preview.code, style = MaterialTheme.typography.headlineLarge, fontFamily = FontFamily.Monospace)
            }
        }
        Text("请同时核对电脑、中继地址和证书。任一项不一致，请返回更换链接。",
            style = MaterialTheme.typography.bodyMedium)
    } else Text(
        "链接解析成功。请确认下面这台电脑确实是你自己的，再继续登录。",
        style = MaterialTheme.typography.bodyMedium
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (simpleRelay) {
                Text("电脑标识", style = MaterialTheme.typography.labelMedium)
                Text("${preview.hostIdShort}…", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                if (state.draft.host.isNotBlank()) {
                    Text("本机填写的展示名 · ${preview.computerName}", style = MaterialTheme.typography.bodySmall)
                }
                Text("电脑用户名", style = MaterialTheme.typography.labelMedium)
                Text("${preview.sshUser} · SSH 端口 ${preview.sshPort}", style = MaterialTheme.typography.bodyMedium)
            } else {
                Text("电脑名", style = MaterialTheme.typography.labelMedium)
                Text(preview.computerName, style = MaterialTheme.typography.bodyMedium)
                Text(
                    preview.computerNameSource,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("中继地址", style = MaterialTheme.typography.labelMedium)
            SelectionContainer {
                Text(preview.relayLabel, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }

            Text("中继证书指纹", style = MaterialTheme.typography.labelMedium)
            if (preview.pinned) {
                SelectionContainer {
                    Text(
                        if (showFullPin) preview.pin else preview.pinSummary,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
                TextButton(onClick = { showFullPin = !showFullPin }) {
                    Text(if (showFullPin) "收起完整指纹" else "展开完整指纹")
                }
            } else {
                Text("系统 CA（链接未固定证书）", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "手机会用系统 CA 和主机名校验中继；如果电脑使用的是自签名证书，请让电脑重新生成带证书指纹的链接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (simpleRelay) {
                Text("首次登录还需要核对电脑的 SSH 主机指纹。", style = MaterialTheme.typography.bodySmall)
                TanukiDetails("SSH 转发详情") {
                    Text(preview.sshHint, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                    Text("中继只转发 SSH 密文。此连接仅用于终端和助手。", style = MaterialTheme.typography.bodySmall)
                }
            } else {
                Text("SSH 目标", style = MaterialTheme.typography.labelMedium)
                Text(preview.sshHint, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                Text(
                    "中继只转发 SSH 密文；手机仍会单独核对远程主机的 SSH 密钥指纹。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("远程服务", style = MaterialTheme.typography.labelMedium)
                Text(preview.dshHint, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)

                Text("6 位配对码", style = MaterialTheme.typography.labelMedium)
                SelectionContainer {
                    Text(
                        preview.code,
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Text(
                    "电脑上应显示同一个 ${preview.code}；手机按链接自动算出，不需要手输。",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
    if (!simpleRelay) Text(
        "如果电脑名、中继地址或证书指纹与电脑上显示的不一致，请返回修改，不要点“这是你的电脑”。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

@Composable
private fun StepAuthentication(
    session: WizardSession,
    state: com.tanuki.runtime.RemoteWizardState,
    keyLoading: Boolean,
    onPickKey: () -> Unit,
    onSelectAuth: (RemoteAuthType) -> Unit
) {
    Text(
        "选择电脑的 SSH 登录方式。保存连接时，密码或私钥会加密保存在本机。",
        style = MaterialTheme.typography.bodyMedium
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = state.draft.auth == RemoteAuthType.PRIVATE_KEY,
            onClick = { onSelectAuth(RemoteAuthType.PRIVATE_KEY) },
            enabled = !keyLoading,
            label = { Text("私钥") }
        )
        FilterChip(
            selected = state.draft.auth == RemoteAuthType.PASSWORD,
            onClick = { onSelectAuth(RemoteAuthType.PASSWORD) },
            enabled = !keyLoading,
            label = { Text("密码") }
        )
    }

    if (state.draft.auth == RemoteAuthType.PASSWORD) {
        OutlinedTextField(
            value = state.draft.password,
            onValueChange = { value -> session.machine.updateDraft { it.copy(password = value) } },
            label = { Text("SSH 密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = state.fieldErrors[RemoteWizardField.PASSWORD] != null,
            supportingText = state.fieldErrors[RemoteWizardField.PASSWORD]?.let { message -> { Text(message) } },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "密码认证需要远程 sshd 允许 PasswordAuthentication；更推荐使用私钥。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        Text("私钥文件", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPickKey, enabled = !keyLoading) { Text("选择私钥文件") }
            Text(
                state.draft.privateKeyFileName.ifBlank { "未选择文件" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
        }
        if (keyLoading) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("正在读取私钥文件…", style = MaterialTheme.typography.bodySmall)
            }
        }
        OutlinedTextField(
            value = state.draft.privateKey,
            onValueChange = { value -> session.machine.updateDraft { it.copy(privateKey = value) } },
            enabled = !keyLoading,
            label = { Text("或粘贴 OpenSSH/PEM 私钥全文") },
            minLines = 3,
            maxLines = 6,
            visualTransformation = PasswordVisualTransformation(),
            isError = state.fieldErrors[RemoteWizardField.PRIVATE_KEY] != null,
            supportingText = state.fieldErrors[RemoteWizardField.PRIVATE_KEY]?.let { message -> { Text(message) } },
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = state.draft.passphrase,
            onValueChange = { value -> session.machine.updateDraft { it.copy(passphrase = value) } },
            enabled = !keyLoading,
            label = { Text("私钥口令（可选）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = state.fieldErrors[RemoteWizardField.PASSPHRASE] != null,
            supportingText = state.fieldErrors[RemoteWizardField.PASSPHRASE]?.let { message -> { Text(message) } },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "私钥只在手机上用于登录。加密私钥需填写口令。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (state.notice.isNotBlank()) {
        Text(state.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun StepFingerprint(session: WizardSession, state: com.tanuki.runtime.RemoteWizardState) {
    Text(
        "这是首次连接该主机（或本机还没有信任记录）。请先核对指纹，再决定是否信任。",
        style = MaterialTheme.typography.bodyMedium
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("远程主机", style = MaterialTheme.typography.labelMedium)
            Text(state.draft.host.ifBlank { "由配对链接指定" }, style = MaterialTheme.typography.bodyMedium)
            Text("主机密钥 SHA256", style = MaterialTheme.typography.labelMedium)
            SelectionContainer {
                Text(
                    state.hostKeyFingerprint.orEmpty(),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
    HostKeyHelp()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = state.hostKeyAcknowledged,
            onCheckedChange = { session.machine.acknowledgeHostKey(it) }
        )
        Text(
            "已核对电脑上的指纹，完全一致，确认信任此主机",
            style = MaterialTheme.typography.bodySmall
        )
    }
    Text(
        "不要仅因为页面提示就点信任。指纹不一致可能意味着主机被重装，也可能意味着中间人攻击；无法核对时应停止连接。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

@Composable
private fun ManagedProgress(label: String) {
    val started = remember { android.os.SystemClock.elapsedRealtime() }
    var seconds by remember { mutableStateOf(0L) }
    LaunchedEffect(started) {
        while (true) {
            delay(1_000)
            seconds = (android.os.SystemClock.elapsedRealtime() - started) / 1_000
        }
    }
    Text("$label… · $seconds 秒", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun StepTest(session: WizardSession, state: com.tanuki.runtime.RemoteWizardState) {
    Text(
        if (state.draft.installLatest) "仅检查安装条件，不下载或启动 DSH。" else "连接检查",
        style = MaterialTheme.typography.bodyMedium
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            RemoteConnectionStage.forMode(state.draft.sshOnly, state.draft.installLatest).forEach { stage ->
                StageRow(stage, session.machine.stageStatus(stage))
            }
        }
    }
    if (state.busy) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            if (state.draft.installLatest) ManagedProgress("正在检查")
            else Text("正在测试，请稍候…", style = MaterialTheme.typography.bodySmall)
        }
    }
    state.failure?.let { failure ->
        FailurePanel(info = failure, onRetry = null, onEdit = null)
    }
}

@Composable
private fun StageRow(stage: RemoteConnectionStage, status: RemoteStageStatus) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (status) {
            RemoteStageStatus.ACTIVE -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            RemoteStageStatus.DONE -> Text(
                "✓",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.width(20.dp)
            )
            RemoteStageStatus.FAILED -> Text(
                "✕",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.width(20.dp)
            )
            RemoteStageStatus.PENDING -> Text(
                "○",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(20.dp)
            )
        }
        Text(stage.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        when (status) {
            RemoteStageStatus.DONE -> Text("已完成", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            RemoteStageStatus.ACTIVE -> Text("进行中", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            RemoteStageStatus.FAILED -> Text("失败", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            RemoteStageStatus.PENDING -> Unit
        }
    }
}

@Composable
private fun StepDone(
    session: WizardSession,
    state: com.tanuki.runtime.RemoteWizardState,
    current: Boolean
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (current) "测试通过" else "测试已过期，请重新测试", style = MaterialTheme.typography.titleMedium)
            Text(
                if (!current) "草稿已保留。核对电脑与账号后重新测试。"
                else if (state.draft.sshOnly) "电脑登录成功。保存并连接后即可打开终端或选择助手。"
                else if (state.draft.installLatest) "SSH、Node.js 和 npm 检查通过。尚未下载安装。"
                else if (state.draft.managed) "托管 DSH 已就绪。关闭向导后仍会运行，连接后可手动停止。"
                else "SSH 认证与远程 DSH 探测均成功。",
                style = MaterialTheme.typography.bodySmall
            )
            if (current) {
                state.localPort?.let { RemoteFact("本机隧道", "127.0.0.1:$it") }
                state.hostKeyFingerprint?.let { RemoteFact("主机密钥", it) }
            }
        }
    }

    OutlinedTextField(
        value = state.name,
        onValueChange = session.machine::setName,
        label = { Text("连接名称") },
        placeholder = { Text("例如：家里电脑、公司开发机") },
        singleLine = true,
        isError = state.fieldErrors[RemoteWizardField.NAME] != null,
        supportingText = state.fieldErrors[RemoteWizardField.NAME]?.let { message -> { Text(message) } },
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        if (state.draft.sshOnly) "测试只验证 SSH 登录。电脑终端和助手需在连接后手动打开。"
        else if (state.draft.installLatest) "仅保存不会安装。连接时复用运行中的 DSH，下次启动时检查最新版。断开后服务继续运行。"
        else "保存并连接后切换到远程 DSH，本地运行时继续在后台运行。可在“我的连接”里编辑或删除。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (state.notice.isNotBlank()) {
        Text(state.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun FailurePanel(
    info: RemoteFailureInfo,
    onRetry: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    retryLabel: String = "重试",
    editLabel: String = "返回修改",
    target: String? = null
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (target != null) Text(target, style = MaterialTheme.typography.bodySmall)
            Text("${info.stageLabel}失败", style = MaterialTheme.typography.titleSmall)
            Text(info.reason, style = MaterialTheme.typography.bodyMedium)
            Text("下一步：${info.suggestion}", style = MaterialTheme.typography.bodySmall)
            if ((info.retryable && onRetry != null) || onEdit != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (info.retryable && onRetry != null) {
                        Button(onClick = onRetry) { Text(retryLabel) }
                    }
                    if (onEdit != null) {
                        TextButton(onClick = onEdit) { Text(editLabel) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteFact(name: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            name,
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SelectionContainer {
            Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

/** chip 的纯展示状态，便于 JVM 回归；不依赖 Compose。 */
enum class RemoteHostChipTone { LOCAL, REMOTE, BUSY, ERROR, OFFLINE }

data class RemoteHostChipState(val label: String, val tone: RemoteHostChipTone)

object RemoteHostSwitchPresentation {
    fun of(status: RemoteHostStatus, localRunning: Boolean): RemoteHostChipState = when (status.phase) {
        RemotePhase.CONNECTING -> RemoteHostChipState("切换中…", RemoteHostChipTone.BUSY)
        RemotePhase.SSH_ONLY -> RemoteHostChipState("电脑·仅 SSH", RemoteHostChipTone.REMOTE)
        RemotePhase.REMOTE -> RemoteHostChipState("电脑·已连接", RemoteHostChipTone.REMOTE)
        RemotePhase.FALLBACK -> RemoteHostChipState("本机·已回退", RemoteHostChipTone.ERROR)
        RemotePhase.LOCAL -> if (localRunning) {
            RemoteHostChipState("本机·运行中", RemoteHostChipTone.LOCAL)
        } else {
            RemoteHostChipState("本机·未运行", RemoteHostChipTone.OFFLINE)
        }
    }

    /** 切换中禁止再次点击，避免并发切换；失败后可回到原主机或列表。 */
    fun canSwitch(status: RemoteHostStatus): Boolean = status.phase != RemotePhase.CONNECTING
}

/**
 * 主机切换 sheet；由页面根部持有是否显示。
 *
 * 切换失败时保留 [RemoteHostStatus.error] 与“返回原主机”动作，不静默回到另一台主机。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteHostSwitchSheet(
    status: RemoteHostStatus,
    localRunning: Boolean,
    profiles: List<RemoteHostProfile>,
    onDismiss: () -> Unit,
    onSelectLocal: () -> Unit,
    onSelectProfile: (RemoteHostProfile) -> Unit,
    onRestorePrevious: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("切换主机", style = MaterialTheme.typography.titleLarge)
            Text(
                RemoteHostSwitchPresentation.of(status, localRunning).label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (status.phase == RemotePhase.CONNECTING) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("正在切换，请稍候…", style = MaterialTheme.typography.bodySmall)
                }
            }
            SwitchRow(
                title = "本机",
                subtitle = if (localRunning) "本地 DSH · 运行中" else "本地 DSH · 未运行",
                selected = !status.sshConnected,
                enabled = RemoteHostSwitchPresentation.canSwitch(status),
                onClick = onSelectLocal
            )
            profiles.forEach { profile ->
                SwitchRow(
                    title = profile.name,
                    subtitle = profile.config.serviceLabel() + " · " + (profile.config.relay?.let { "TLS 中继 · ${it.endpointLabel()}" }
                        ?: "${profile.config.user}@${profile.config.host}:${profile.config.sshPort}"),
                    selected = status.sshConnected && status.host == profile.config.displayName() &&
                        profile.config.sshOnly == (status.phase == RemotePhase.SSH_ONLY) &&
                        profile.config.managed == (status.managedConnectionId != null),
                    enabled = RemoteHostSwitchPresentation.canSwitch(status),
                    onClick = { onSelectProfile(profile) }
                )
            }
            if (status.phase == RemotePhase.FALLBACK && status.error.isNotBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("切换失败，已回退本机", style = MaterialTheme.typography.titleSmall)
                        Text(status.error, style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onRestorePrevious) { Text("返回原主机") }
                            TextButton(onClick = onDismiss) { Text("留在本机") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.large,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selected) Text("当前", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun RemoteHostConfig.serviceLabel() = when {
    sshOnly -> "SSH · 终端与助手"
    installLatest -> "托管 DSH · 自动安装最新版"
    managed -> "自动托管 DSH"
    else -> "远程 DSH 127.0.0.1:$remoteDshPort"
}

private fun phaseLabel(phase: RemotePhase): String = when (phase) {
    RemotePhase.LOCAL -> "本地运行时"
    RemotePhase.CONNECTING -> "正在连接"
    RemotePhase.SSH_ONLY -> "已连接 · 仅 SSH"
    RemotePhase.REMOTE -> "远程已连接"
    RemotePhase.FALLBACK -> "已回退本地"
}

/**
 * 读取系统剪贴板的第一条文本。
 *
 * Android 10+ 只在应用可见/聚焦时允许读取；无内容、剪贴板服务不可用或被系统拒绝时
 * 一律返回 null，由向导保留手动粘贴框，不把“读不到”当成错误弹窗。
 */
private fun readPairingClipboard(context: Context): String? = runCatching {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
    if (clip == null || clip.itemCount == 0) {
        null
    } else {
        clip.getItemAt(0).text?.takeIf { it.length <= 16 * 1024 }?.toString()
    }
}.getOrNull()

internal class PickedPrivateKey(val name: String, val text: String)

/** 私钥文件读取上限与配置校验一致，避免把超大文件读进内存。 */
internal fun readPrivateKey(context: Context, uri: Uri): PickedPrivateKey {
    val name = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "所选私钥文件"
    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > RemoteHostConfig.MAX_PRIVATE_KEY_BYTES) {
                throw IllegalArgumentException("私钥文件过大（上限 64 KiB），请选择正确的私钥")
            }
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    } ?: throw IllegalArgumentException("无法读取所选文件，请重新选择")
    val text = bytes.toString(Charsets.UTF_8)
    if (text.isBlank()) throw IllegalArgumentException("私钥文件为空，请重新选择")
    return PickedPrivateKey(name, text)
}
