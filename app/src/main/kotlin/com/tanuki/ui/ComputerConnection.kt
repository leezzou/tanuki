package com.tanuki.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.tanuki.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val HOST_KEY_HELP = "Mac 或 Linux 在电脑终端运行下方命令。核对其中一条 SHA256 与手机完全一致。"
internal const val HOST_KEY_COMMAND = "for key in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf \"\$key\"; done"

@Composable
internal fun HostKeyHelp(addressCard: Boolean = false) {
    var manual by remember(addressCard) { mutableStateOf(!addressCard) }
    if (addressCard) {
        Text("请在电脑二维码下方找到 SHA256，逐字核对上面的完整指纹。", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { manual = !manual }) {
            Text(if (manual) "收起核对命令" else "电脑没有显示指纹？")
        }
        if (!manual) return
    }
    var windows by remember { mutableStateOf(false) }
    Text(if (windows) "在电脑的 PowerShell 运行下方命令，核对其中一条 SHA256 与手机完全一致。" else HOST_KEY_HELP,
        style = MaterialTheme.typography.bodySmall)
    SelectionContainer {
        Text(if (windows) "Get-ChildItem \"\$env:ProgramData\\ssh\\ssh_host_*_key.pub\" | ForEach-Object { ssh-keygen -lf \$_.FullName }" else HOST_KEY_COMMAND,
            style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    }
    TextButton(onClick = { windows = !windows }) { Text(if (windows) "查看 Mac / Linux 命令" else "查看 Windows 命令") }
}

/** 确认只清掉这个地址的旧记录。再次连接时仍走完整的首次确认。 */
@Composable
internal fun HostKeyRecoveryAction(review: HostKeyReview, c: TanukiUiCallbacks, enabled: Boolean) {
    var open by remember(review) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text("核对电脑身份")
    }
    if (!open) return
    var checked by remember(review) { mutableStateOf(false) }
    var saving by remember(review) { mutableStateOf(false) }
    var failed by remember(review) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Dialog(
        onDismissRequest = { if (!saving) open = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false)
    ) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("这台电脑的密钥已变化", style = MaterialTheme.typography.titleMedium)
                Text(review.address)
                Text("旧指纹", style = MaterialTheme.typography.labelLarge)
                Text(review.previous, style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                Text("新指纹 · 尚未信任", style = MaterialTheme.typography.labelLarge)
                Text(review.observed, style = MaterialTheme.typography.bodySmall,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                HostKeyHelp()
                Text("此地址和端口的所有用户共用旧指纹。登录配置和现有连接将保留，下次连接仍需确认身份。",
                    style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.toggleable(checked, enabled = enabled && !saving && !failed,
                        role = Role.Checkbox, onValueChange = { checked = it }).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Checkbox(checked, onCheckedChange = null, enabled = enabled && !saving && !failed)
                    Text("已在电脑上核对新指纹，确认是本人更换", style = MaterialTheme.typography.bodySmall)
                }
                if (failed) Text("记录已变化或未能保存。请关闭并重新核对电脑。", color = MaterialTheme.colorScheme.error)
                Button(
                    enabled = enabled && checked && !saving && !failed,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (!enabled || !checked || saving || failed) return@Button
                        saving = true
                        scope.launch {
                            try {
                                if (c.forgetChangedHostKey(review)) open = false else failed = true
                            } finally {
                                saving = false
                            }
                        }
                    }
                ) { Text("仅忘记旧指纹") }
                TextButton(onClick = { open = false }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
                    Text("暂不处理")
                }
            }
        }
    }
}

/** 临时输入不放入 SavedState，也不在主机、认证方式或对话框之间复用。 */
@Composable
internal fun ComputerDialog(
    initialAddress: String,
    model: TanukiUiModel,
    c: TanukiUiCallbacks,
    onClose: () -> Unit,
    onConnected: () -> Unit,
    onScan: (() -> Unit)? = null,
    onPaste: (() -> Unit)? = null,
    handshake: ComputerHandshake = directHandshake
) {
    // 更换地址卡要清空输入，但在前一次拨号退出前仍需阻止二次检查。
    val scope = rememberCoroutineScope()
    val checker = remember(scope, handshake) { ComputerConnectionCheck(scope, handshake) }
    val safe = initialAddress.takeIf(ComputerTarget::acceptsDraft).orEmpty()
    key(safe, safe == initialAddress) {
        ComputerForm(safe, model, c, onClose, onConnected, onScan, onPaste, checker)
    }
}

@Composable
private fun ComputerForm(
    initialAddress: String, model: TanukiUiModel, c: TanukiUiCallbacks, onClose: () -> Unit,
    onConnected: () -> Unit, onScan: (() -> Unit)?, onPaste: (() -> Unit)?, checker: ComputerConnectionCheck
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val checkState = checker.state.collectAsState().value
    var target by remember { mutableStateOf(initialAddress) }
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var key by remember { mutableStateOf<PickedPrivateKey?>(null) }
    var pass by remember { mutableStateOf("") }
    var useKey by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf(false) }
    var invalidUser by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf<RemoteHostConfig?>(null, referentialEqualityPolicy()) }
    var cancelledId by remember { mutableStateOf<Long?>(null) }
    val parsed = remember(target) { ComputerTarget.parse(target) }
    // 使用本次提交的对象身份，不能由历史同名连接的迟到结果确认成功。
    val mine = submitted != null && submitted === model.remoteAttemptConfig
    val pending = model.remotePendingFingerprint.takeIf { mine }
    val failure = model.remoteFailure.takeIf { mine }
    val busy = model.remoteBusy || reading
    val cancelId = model.remoteCancellableId.takeIf { mine }
    var confirmSwitch by remember { mutableStateOf<Int?>(null) }
    val canGuide = !busy && model.remotePendingFingerprint == null && confirmSwitch == null
    val currentGuide by rememberUpdatedState(canGuide)
    val showingGuide = help && canGuide
    val canCheck = canGuide && !help && (submitted == null || mine && failure?.retryable == true)
    // 只在同一次表单、同一个目标和同一主机状态下接受点击及检查结果。
    val visit = remember(parsed, canCheck, model.remote.agentConnectionId, model.remote.agentScope,
        model.remote.phase, model.remoteAttemptReceipt) { Any() }
    val currentVisit by rememberUpdatedState(visit)
    var checkedHere by remember(checker, visit) { mutableStateOf(false) }
    DisposableEffect(checker, visit) { onDispose { checker.clear() } }
    // 身份确认和连接优先，旧页面回调不能把正在确认的连接改成扫码。
    LaunchedEffect(canGuide) { if (!canGuide) help = false }
    DisposableEffect(Unit) { onDispose { help = false } }
    fun edit() { submitted = null; cancelledId = null; problem = ""; rejected = false }
    fun rejectDraft() {
        // 不转送或暂存误贴的链接，也不能让用户用上一个地址和密码误连。
        checker.clear()
        edit()
        target = ""; account = ""; password = ""; key = null; pass = ""
        invalidUser = false
        rejected = true
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || !useKey) {
            reading = false
            return@rememberLauncherForActivityResult
        }
        // 只有用户确实选了另一个文件才作废旧凭据，读取失败也不能拿旧文件重试。
        edit()
        key = null
        pass = ""
        reading = true
        scope.launch {
            try {
                key = withContext(Dispatchers.IO) { readPrivateKey(context, uri) }
                problem = ""
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = "未能读取私钥，请选择 64 KiB 以内的私钥文件" }
            finally { reading = false }
        }
    }

    fun close() {
        if (showingGuide) { help = false; return }
        if (reading) return
        if (cancelId != null) {
            if (!c.cancelRemoteAttempt(cancelId)) return
        } else if (busy || pending != null) return
        checker.clear()
        onClose()
    }
    fun submit(replacing: Int? = null) {
        if (help || busy || checker.state.value.busy || model.remotePendingFingerprint != null || failure?.retryable == false) return
        val destination = parsed ?: run {
            problem = "请输入电脑 IP、主机名或 SSH 登录地址"
            return
        }
        val user = destination.user ?: account.trim()
        if (user.isEmpty()) { problem = "请输入电脑的登录用户名"; return }
        if (useKey && key == null) { problem = "请选择 SSH 私钥"; return }
        val config = destination.config(user,if (useKey) RemoteAuthType.PRIVATE_KEY else RemoteAuthType.PASSWORD,
            password,key?.text.orEmpty(),pass)
        config.validationError()?.let { problem = it; return }
        checker.clear()
        val currentId = model.remote.agentConnectionId
        if (model.remote.sshConnected && currentId != null && currentId != replacing) {
            confirmSwitch = currentId
            return
        }
        problem = ""
        cancelledId = null
        submitted = config
        c.connectRemoteHost(config,null)
    }
    LaunchedEffect(mine,model.remoteAttemptSucceeded,model.remote.sshConnected) {
        if (mine && model.remoteAttemptSucceeded && model.remote.sshConnected) onConnected()
    }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
        dismissOnClickOutside = false
    )) {
        Surface(Modifier.fillMaxSize(),color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
                .widthIn(max = 640.dp).padding(horizontal = 20.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 66.dp), verticalAlignment = Alignment.CenterVertically) {
                    val title = when {
                        pending != null -> "确认电脑身份"
                        showingGuide -> "电脑怎么准备？"
                        else -> "连接电脑"
                    }
                    Text(title, style = MaterialTheme.typography.titleLarge,modifier = Modifier.weight(1f))
                    TextButton(onClick = ::close,enabled = !busy || cancelId != null) {
                        Text(when {
                            busy && cancelId != null -> "取消连接"
                            showingGuide -> "返回"
                            else -> "取消"
                        })
                    }
                }
                val scroll = rememberScrollState()
                LaunchedEffect(pending, cancelId, help) {
                    if (pending != null || help) scroll.scrollTo(0)
                }
                Column(Modifier.weight(1f).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (pending != null) {
                        HostKeyConfirmationCard(
                            pending, model.remotePendingHost, cancelId, c,
                            addressCard = initialAddress.startsWith("ssh://") &&
                                target == initialAddress && submitted?.sshPort == 22,
                            onCancelled = { id ->
                                // 仅清除控制器刚撤销的那次提交。保留当前表单，禁止旧卡片解锁后续请求。
                                if (submitted === model.remoteAttemptConfig && id == model.remoteAttemptReceipt) {
                                    submitted = null
                                    cancelledId = id
                                }
                            }
                        )
                    } else if (showingGuide) {
                        ComputerPreparation(
                            onAddress = { help = false },
                            onScan = onScan?.let { launch ->
                                {
                                    if (help && currentGuide) {
                                        help = false
                                        launch()
                                    }
                                }
                            }
                        )
                    } else {
                        val outcome = checkState.result.takeIf { checkedHere }
                        val checking = outcome == ComputerCheckResult.CHECKING
                        TanukiResponsiveActionRow {
                            TextButton(onClick = { if (currentGuide) help = true }, enabled = canGuide) {
                                Text(if (outcome?.failed == true) "如何开启远程登录？" else "地址和用户名在哪？")
                            }
                            TextButton(
                                enabled = canCheck && parsed != null && (!checkState.busy || checking),
                                onClick = {
                                    if (parsed != null && visit === currentVisit && canCheck &&
                                        checker.state.value === checkState) {
                                        if (checking) checker.clear()
                                        else if (checker.start(parsed)) {
                                            checkedHere = true
                                            edit()
                                        }
                                    }
                                }
                            ) { Text(if (checking) "取消检查" else "检查连接") }
                        }
                        if (cancelledId != null && cancelledId == model.remoteAttemptReceipt &&
                            model.remoteAttemptConfig == null && model.remoteMessage.isNotBlank()) {
                            Text(model.remoteMessage, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (initialAddress.isNotEmpty() && initialAddress == target) {
                            Text(
                                if (initialAddress.startsWith("ssh://")) "请核对电脑地址和用户名，确认手机与电脑在同一局域网"
                                else "请核对电脑地址与端口后再登录",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        OutlinedTextField(value = target, onValueChange = {
                            if (!ComputerTarget.acceptsDraft(it)) rejectDraft() else {
                                if (target != it) {
                                    checker.clear()
                                    password = ""; key = null; pass = ""
                                }
                                target = it
                                invalidUser = false
                                edit()
                            }
                        },modifier = Modifier.fillMaxWidth(),enabled = !busy,singleLine = true,
                            label = { Text("电脑地址") }, placeholder = { Text("192.168.1.20 或 Mac.local") },
                            supportingText = { Text(if (parsed == null) "也可粘贴 ssh 用户名@地址，支持指定端口"
                                else "${parsed.host} · SSH ${parsed.port}") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        if (rejected) {
                            Text("这里只能填写 SSH 地址和用户名，未识别的内容已清空。",
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            if (onPaste != null) {
                                TextButton(enabled = canGuide, onClick = {
                                    if (rejected && currentGuide && visit === currentVisit) onPaste()
                                }) { Text("去粘贴连接信息") }
                            }
                        }
                        if (canCheck && checkState.busy && outcome == null) {
                            Text("正在结束上次检查…", style = MaterialTheme.typography.bodySmall)
                        }
                        if (canCheck) outcome?.let { result ->
                            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(result.message, style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = when {
                                    result.failed -> MaterialTheme.colorScheme.error
                                    checking -> MaterialTheme.colorScheme.onSurfaceVariant
                                    else -> MaterialTheme.colorScheme.primary
                                })
                        }
                        OutlinedTextField(value = parsed?.user ?: account,
                            onValueChange = {
                                if (it.length > 64 || !it.trim().matches(Regex("[A-Za-z0-9._-]*"))) {
                                    // 非短用户名丢弃本次登录内容，但不用重填地址。链接或混合凭据仍清空整张表。
                                    if (it.any { ch -> !ch.isLetterOrDigit() && ch !in " ._-\\" }) rejectDraft()
                                    else {
                                        account = ""; password = ""; key = null; pass = ""
                                        invalidUser = true
                                        edit()
                                    }
                                } else {
                                    if (it != account) { password = ""; key = null; pass = "" }
                                    invalidUser = false
                                    account = it
                                    edit()
                                }
                            },
                            label = { Text("电脑用户名") }, singleLine = true, isError = invalidUser,
                            supportingText = if (!invalidUser) null else {
                                { Text("请填电脑的短用户名，可用 1–64 位英文字母、数字、点、下划线或短横线。") }
                            },
                            readOnly = parsed?.user != null, enabled = !busy,
                            trailingIcon = parsed?.user?.let { current ->
                                @Composable {
                                    TextButton(onClick = {
                                        checker.clear()
                                        account = current
                                        target = parsed.address
                                        edit()
                                    }, enabled = !busy) { Text("修改") }
                                }
                            },
                            modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (keyMode in listOf(false,true)) {
                                FilterChip(selected = useKey == keyMode,enabled = !busy,onClick = {
                                    if (useKey != keyMode) {
                                        password = ""; key = null; pass = ""
                                        useKey = keyMode; edit()
                                    }
                                },label = { Text(if (keyMode) "私钥" else "密码") })
                            }
                        }
                        if (useKey) {
                            OutlinedButton(onClick = {
                                reading = true
                                try { picker.launch(arrayOf("*/*")) } catch (_: Exception) {
                                    reading = false
                                    problem = "系统文件选择器不可用"
                                }
                            },enabled = !busy) { Text(key?.name ?: "选择私钥文件") }
                        }
                        OutlinedTextField(value = if (useKey) pass else password, onValueChange = {
                            if (it.length <= 1024) {
                                if (useKey) pass = it else password = it
                                edit()
                            }
                        }, label = { Text(if (useKey) "私钥口令（可选）" else "电脑登录密码") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),enabled = !busy && (!useKey || key != null),
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                        if (!useKey) Text("Windows 请用账户密码，不能用开机 PIN。", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("连接成功后，登录信息加密保存在这台手机上。",style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (busy) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(if (reading) "正在读取私钥" else model.remoteStage?.label ?: "正在连接电脑")
                        } else if (problem.isNotEmpty() || failure != null || (mine && model.remoteError.isNotEmpty())) {
                            Text(problem.ifEmpty { failure?.reason ?: model.remoteError },color = MaterialTheme.colorScheme.error)
                            failure?.suggestion?.takeIf { it.isNotBlank() }?.let { Text(it,style = MaterialTheme.typography.bodyMedium) }
                        } else if (mine && !model.remoteAttemptSucceeded && model.remoteMessage.isNotBlank()) {
                            Text(model.remoteMessage, style = MaterialTheme.typography.bodyMedium)
                        }
                        failure?.changedKey?.let { HostKeyRecoveryAction(it, c, !busy) }
                        if (failure?.retryable != false) Button(onClick = { submit() },
                            enabled = !busy && !checkState.busy && model.remotePendingFingerprint == null && (!useKey || key != null),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(if (busy) "请稍候" else if (failure != null) "重新连接" else "连接")
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }
        }
    }
    confirmSwitch?.let { connection ->
        AlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            onDismissRequest = { confirmSwitch = null },
            title = { Text("切换电脑？") },
            text = { Text("新连接成功后会断开「${model.remote.host}」，运行中的任务和电脑终端可能中断。") },
            confirmButton = { TextButton(onClick = {
                confirmSwitch = null
                if (model.remote.agentConnectionId == connection) submit(connection)
            }) { Text("继续连接") } },
            dismissButton = { TextButton(onClick = { confirmSwitch = null }) { Text("取消") } }
        )
    }
}
