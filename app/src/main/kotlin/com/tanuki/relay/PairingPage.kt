package com.tanuki.relay

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.tanuki.ui.TanukiGlyph
import com.tanuki.ui.ActionRow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class PairStep { ORIGIN, RESOLVE, HOST, BEGIN, CLAIM, WAIT }

/** 单次配对代次，不进入 SavedState、历史记录、剪贴板或外部扫码 Intent。 */
private class PairFlow(first: PairCode) {
    var step by mutableStateOf(PairStep.ORIGIN)
    var code: PairCode? = first
    var session: PairSession? = null
    var attempt: PairAttempt? = null
    var digits by mutableStateOf<String?>(null)
    var error by mutableStateOf<PairProblem?>(null)
    var retry by mutableIntStateOf(0)
    var retryReady by mutableStateOf(false)
    var claimed = false
    var abandoned = false

    fun leave() {
        abandoned = true
        digits = null
        code = null
        session = null
        attempt?.close()
    }
}

// 配对链接和登录资料只由电脑页管理。只接收已验证的连接结果，不把启动页面当成连接成功。
@Composable
internal fun rememberComputerVisit(onVerified: () -> Unit): (String) -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) onVerified()
    }
    return { id -> launcher.launch(RelayActivity.visit(context, id)) }
}


internal enum class ComputerEntry { SCAN, PASTE, GUIDE }

/** 请求只存在于本次连接页。返回按钮、图片识别及旧相机回调不能关闭下一次扫码。 */
internal class ComputerScanSession {
    class Request(val entry: ComputerEntry)
    var request by mutableStateOf<Request?>(null)
        private set

    fun open(entry: ComputerEntry = ComputerEntry.SCAN) {
        if (request == null) request = Request(entry)
    }

    fun close(owner: Request) {
        if (request === owner) request = null
    }
}

@Composable
internal fun ComputerEntryCard(
    enabled: Boolean,
    scanner: ComputerScanSession,
    onAddress: () -> Unit,
    guideFirst: Boolean = true,
    onStart: () -> Unit = {},
    onCode: (ComputerCode) -> Unit
) {
    val allowed by rememberUpdatedState(enabled)
    val current by rememberUpdatedState(scanner)
    fun idle() = allowed && current === scanner && scanner.request == null
    fun open(entry: ComputerEntry) {
        if (!idle()) return
        onStart()
        scanner.open(entry)
    }
    @Composable
    fun PreparationRow() {
        ActionRow("电脑怎么准备？", if (guideFirst) "下载豆芽电脑端，或使用 SSH" else null,
            enabled = idle(), glyph = TanukiGlyph.Desktop, onClick = { open(ComputerEntry.GUIDE) })
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            if (guideFirst) {
                PreparationRow()
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            ActionRow("输入电脑地址", "电脑开启 SSH 后，填写地址和用户名", enabled = idle(),
                glyph = TanukiGlyph.Terminal, onClick = { if (idle()) onAddress() })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("扫码连接电脑", "豆芽电脑端、局域网 SSH 或远程配对码", enabled = idle(),
                glyph = TanukiGlyph.Scan, onClick = { open(ComputerEntry.SCAN) })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("粘贴连接信息", "配对链接或 SSH 命令", enabled = idle(),
                glyph = TanukiGlyph.Paste, onClick = { open(ComputerEntry.PASTE) })
            if (!guideFirst) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                PreparationRow()
            }
        }
    }
    val visit = scanner.request ?: return
    if (!enabled) {
        LaunchedEffect(visit) { scanner.close(visit) }
        return
    }
    key(visit) {
        fun active() = allowed && current === scanner && scanner.request === visit
        ComputerScanner(
            start = visit.entry,
            onCancel = { scanner.close(visit) },
            onAddress = {
                if (active()) {
                    scanner.close(visit)
                    onAddress()
                }
            }
        ) { target ->
            pairRequire(active(), "请先完成当前连接")
            onCode(target)
            scanner.close(visit)
        }
    }
}

/** 所有电脑码共用一条本地识别路径，只在独立确认页同意后才访问网络。 */
@Composable
internal fun ComputerPairing(
    enabled: Boolean, scanner: ComputerScanSession, onSshRelay: (String) -> Unit, onAddress: (String) -> Unit,
    hasSshHistory: Boolean = false, onOpenDesktop: () -> Unit = {}, onVerified: () -> Unit
) {
    val visit = rememberComputerVisit(onVerified)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hosts = remember(context) { PairedHosts(context) }
    val desktop = remember(context) { DesktopHosts(context) }
    var entries by remember { mutableStateOf<List<PairedComputer>>(emptyList()) }
    var failure by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var flow by remember(scanner) { mutableStateOf<PairFlow?>(null) }
    var pending by remember { mutableStateOf<PairedComputer?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var link by remember(scanner) { mutableStateOf<DesktopLink?>(null) }
    val desktops = (context.applicationContext as com.tanuki.TanukiApp).runtime.hosts.desktops
    var invitation by remember(scanner) { mutableStateOf<com.tanuki.host.net.HostInvitation?>(null) }
    val opening by rememberUpdatedState(onOpenDesktop)
    val currentScanner by rememberUpdatedState(scanner)
    val accept by rememberUpdatedState(enabled)
    val available = enabled && flow == null && link == null && pending == null && invitation == null && !deleting
    val idle = available && scanner.request == null

    fun connect(id: String) {
        if (currentScanner !== scanner) return
        if (!accept) { failure = "请先完成当前连接"; return }
        try {
            visit(id)
        } catch (_: Exception) { failure = "无法打开已配对电脑，请重试" }
    }
    LaunchedEffect(hosts, reload) {
        val result = mutableListOf<PairedComputer>()
        try {
            result += desktop.list().map { PairedComputer(it.id, it.name, "DSH Go · 同一 Wi-Fi", false, true) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure = "无法读取局域网配对记录，请检查系统密钥库" }
        try {
            result += hosts.list().map { PairedComputer(it.id, it.host.name, it.origin, it.expired, false) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure = "无法读取远程配对记录，请检查系统密钥库" }
        entries = result
    }
    LaunchedEffect(hosts) { PairedHosts.invalidations.collect { reload++ } }
    if (entries.isNotEmpty()) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("已配对的电脑", style = MaterialTheme.typography.titleSmall)
                entries.forEach { entry ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                            Text(entry.summary,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { pending = entry }, enabled = idle) { Text("忘记") }
                        FilledTonalButton(onClick = { connect(entry.id) }, enabled = idle && !entry.expired) {
                            Text("连接")
                        }
                    }
                }
            }
        }
    }
    if (desktops != null) {
        PairedDesktopList(desktops, idle) { if (currentScanner === scanner && accept) opening() }
        invitation?.let { invite ->
            DesktopInvitation(desktops, invite, { invitation = null }) {
                if (invitation === invite && currentScanner === scanner && accept) {
                    invitation = null
                    opening()
                }
            }
        }
    }
    ComputerEntryCard(
        enabled = available, scanner = scanner, onAddress = { onAddress("") }, onStart = { failure = null },
        guideFirst = !hasSshHistory && entries.isEmpty()
    ) { target ->
        when (target) {
            is ComputerCode.Host -> if (desktops == null) failure = "电脑连接暂不可用" else invitation = target.invitation
            is ComputerCode.Desktop -> link = target.link
            is ComputerCode.Remote -> flow = PairFlow(target.code)
            is ComputerCode.Ssh -> onSshRelay(target.link)
            is ComputerCode.DirectSsh -> onAddress(target.link)
        }
    }
    failure?.let { message ->
        Text(message, color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { failure = null; reload++ }) { Text("刷新") }
    }
    link?.let { current ->
        key(current) {
            DesktopConfirm(current, desktop, onClose = { link = null; reload++ }) { id ->
                if (link === current) {
                    link = null
                    reload++
                    connect(id)
                }
            }
        }
    }
    pending?.let { item ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("忘记这台电脑？") },
            text = { Text("将断开「${item.label}」并删除本机配对记录。服务器授权请在电脑上另行撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    deleting = true
                    scope.launch {
                        try {
                            if (item.desktop) desktop.forget(item.id) else hosts.forget(item.id)
                            reload++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failure = "未能删除本机记录，请重试"
                        } finally { deleting = false }
                    }
                }) { Text("忘记", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } }
        )
    }
    flow?.let { current ->
        key(current) {
            PairSecureDialog(hosts, current, onCancel = {
                if (flow === current) {
                    val attempt = current.attempt
                    if (attempt != null && current.claimed && !attempt.closed) {
                        val cancel = hosts.cancellation(attempt)
                        scope.launch { runCatching { cancel() } }
                    }
                    current.leave()
                    flow = null
                    reload++
                }
            }, onReady = { id ->
                if (flow === current) {
                    current.leave()
                    flow = null
                    reload++
                    connect(id)
                }
            })
        }
    }
}

@Composable
private fun PairSecureDialog(
    hosts: PairedHosts,
    flow: PairFlow,
    onCancel: () -> Unit,
    onReady: (String) -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val foreground = state == Lifecycle.State.RESUMED
    val currentReady by rememberUpdatedState(onReady)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var progress by remember { mutableStateOf<String?>(null) }
    var approved by remember { mutableStateOf(false) }
    DisposableEffect(flow) { onDispose { flow.leave() } }
    LaunchedEffect(foreground, flow.step, flow.retry) {
        if (!foreground || flow.abandoned || flow.error != null) return@LaunchedEffect
        try {
            when (flow.step) {
                PairStep.RESOLVE -> {
                    flow.session = hosts.resolve(checkNotNull(flow.code))
                    flow.code = null
                    flow.step = PairStep.HOST
                }
                PairStep.BEGIN -> {
                    flow.attempt = hosts.begin(checkNotNull(flow.session))
                    flow.step = PairStep.CLAIM
                }
                PairStep.CLAIM -> {
                    val attempt = checkNotNull(flow.attempt)
                    if (!flow.claimed || System.currentTimeMillis() < attempt.session.expires) {
                        flow.claimed = true
                        try {
                            flow.digits = hosts.claim(attempt)
                        } catch (error: PairProblem) {
                            if (error.code !in listOf("PAIRING_CLOSED", "AUTHORIZATION_SYNC_PENDING")) throw error
                        }
                    }
                    flow.step = PairStep.WAIT
                }
                PairStep.WAIT -> {
                    while (!flow.abandoned && lifecycle.currentState == Lifecycle.State.RESUMED) {
                        val result = try {
                            hosts.status(checkNotNull(flow.attempt))
                        } catch (error: PairProblem) {
                            if (!error.retry || System.currentTimeMillis() >= checkNotNull(flow.session).recoverUntil) throw error
                            progress = error.message
                            delay(error.waitMs)
                            continue
                        }
                        progress = null
                        if (result.connectedId != null) {
                            if (!flow.abandoned && lifecycle.currentState == Lifecycle.State.RESUMED) {
                                currentReady(result.connectedId)
                            }
                            break
                        }
                        approved = result.state == "approved"
                        if (approved) flow.digits = null
                        delay(2_500)
                    }
                }
                else -> Unit
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            flow.digits = null
            flow.error = error as? PairProblem ?: PairProblem("无法完成配对，请重新扫码")
        }
    }
    LaunchedEffect(foreground, flow.error) {
        flow.retryReady = false
        if (foreground && flow.error?.retry == true) {
            delay(checkNotNull(flow.error).waitMs)
            flow.retryReady = true
        }
    }
    LaunchedEffect(foreground) {
        while (foreground) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false, dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(when (flow.step) {
                        PairStep.ORIGIN, PairStep.RESOLVE -> "核对服务器"
                        PairStep.HOST, PairStep.BEGIN -> "核对电脑"
                        else -> "完成配对"
                    }, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = onCancel) { Text("取消") }
                }
                if (!foreground) return@Column
                val error = flow.error
                if (error != null) {
                    Text(error.message.orEmpty(), color = MaterialTheme.colorScheme.error)
                    if (error.retry) {
                        Button(onClick = { flow.error = null; flow.retry++ }, enabled = flow.retryReady) { Text("重试") }
                    } else {
                        TextButton(onClick = onCancel) { Text("返回") }
                    }
                } else when (flow.step) {
                    PairStep.ORIGIN -> {
                        PairFact("服务器", checkNotNull(flow.code).origin)
                        Text("确认后只向此服务器查询配对信息。")
                        Button(onClick = { flow.step = PairStep.RESOLVE }, modifier = Modifier.fillMaxWidth()) {
                            Text("确认服务器")
                        }
                    }
                    PairStep.HOST -> {
                        val session = checkNotNull(flow.session)
                        Text(session.host.name, style = MaterialTheme.typography.headlineSmall)
                        PairFact("服务器", session.origin)
                        PairFact("电脑 ID", session.host.id)
                        PairFact("公钥指纹 · SHA-256", session.host.fingerprint.chunked(8).joinToString(" "))
                        Text("与电脑显示的信息逐项核对，完全一致后再继续。")
                        Button(onClick = { flow.step = PairStep.BEGIN }, enabled = now < session.expires,
                            modifier = Modifier.fillMaxWidth()) {
                            Text(if (now >= session.expires) "配对码已过期" else "一致，领取验证码")
                        }
                    }
                    PairStep.WAIT -> {
                        val remain = ((checkNotNull(flow.session).expires - now).coerceAtLeast(0) + 999) / 1_000
                        val digits = flow.digits
                        if (!approved && digits != null && remain > 0) {
                            Text("在电脑上输入以下验证码")
                            Text(digits.chunked(4).joinToString(" "), fontSize = 34.sp,
                                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                            Text("剩余 $remain 秒 · 仅能提交一次")
                        } else Text(if (approved) "验证通过，等待电脑完成登记" else "正在确认绑定结果")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        progress?.let { Text(it) }
                    }
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun PairFact(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}

// 仅在已核对的桌面配对记录和连接上展示电脑公钥指纹首组。短指纹不用于认证或查找。
private val desktopIdentity = Regex("desktop:([0-9a-f]{8})[0-9a-f]{56}")
internal fun desktopPublicMark(pairingId: String): String? =
    desktopIdentity.matchEntire(pairingId)?.groupValues?.get(1)

internal class PairedComputer(
    val id: String, val name: String, detail: String, val expired: Boolean, val desktop: Boolean
) {
    private val mark = if (desktop) desktopPublicMark(id) else null
    val summary = when {
        expired -> "授权已过期，请重新扫码"
        mark != null -> "DSH Go · $mark"
        else -> detail
    }
    val label = if (mark == null) name else "$name · $mark"
}
