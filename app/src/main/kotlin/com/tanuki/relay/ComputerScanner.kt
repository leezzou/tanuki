package com.tanuki.relay

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.tanuki.runtime.ComputerTarget
import com.tanuki.runtime.RemoteWizardValidation
import com.tanuki.ui.ComputerPreparation
import com.tanuki.ui.TanukiResponsiveActionRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ComputerCode {
    class Remote(val code: PairCode) : ComputerCode
    class Desktop(val link: DesktopLink) : ComputerCode
    class Host(val invitation: com.tanuki.host.net.HostInvitation) : ComputerCode
    class Ssh(val link: String) : ComputerCode
    class DirectSsh(val link: String) : ComputerCode
}

/** 只有用户主动粘贴才接受系统给出的 SSH 命令。规范化为单独字段，不执行或保存原命令。 */
internal fun readPastedComputerCode(value: String): ComputerCode {
    val original = try { return readComputerCode(value) } catch (e: PairProblem) { e }
    val raw = value.trim(' ', '\r', '\n')
    val explicit = raw.startsWith("ssh ") || raw.startsWith("ssh://")
    if (!explicit && ("://" in raw || raw.none { it == '@' || it == '.' || it == ':' })) throw original
    val target = ComputerTarget.parse(value)
        ?: throw PairProblem("请粘贴一行 SSH 登录地址或电脑生成的配对链接")
    val login = target.user?.let { "$it@" }.orEmpty()
    return ComputerCode.DirectSsh(login + target.address)
}

/** 找回已配对电脑时，只接受豆芽电脑端生成的码，避免转入其他协议的登录或授权。 */
internal fun readRecoveryCode(value: String): ComputerCode.Host {
    pairRequire(value.length in 1..8192, "请使用电脑生成的配对码")
    val raw = value.trim()
    pairRequire(raw.startsWith("douya-host://"), "请扫原电脑上豆芽电脑端的新二维码")
    return try {
        ComputerCode.Host(com.tanuki.host.net.HostInvitation.parse(raw))
    } catch (_: Exception) {
        throw PairProblem("豆芽配对信息不完整，请在电脑端按 p 重新生成")
    }
}

internal fun readComputerCode(value: String): ComputerCode {
    pairRequire(value.length in 1..8192, "请使用电脑生成的配对码")
    val raw = value.trim()
    if (raw.startsWith("douya-host://")) return readRecoveryCode(raw)
    if (raw.startsWith("ssh://")) {
        // 先核对数值内网地址，再复用手输解析。扫码只预填登录表单，不接受凭据和信任指令。
        val lan = raw == value.trim(' ', '\r', '\n') && desktopAddress(raw.substringAfter('@', "")) != null
        val target = if (lan) ComputerTarget.parse(raw) else null
        pairRequire(target?.user != null && raw == "ssh://${target.user}@${target.host}:${target.port}",
            "请使用豆芽生成的局域网 SSH 二维码，或返回手动输入地址")
        return ComputerCode.DirectSsh(raw)
    }
    DesktopLink.parse(raw)?.let { return ComputerCode.Desktop(it) }
    if (raw.startsWith("tanuki-relay://")) {
        pairRequire(RemoteWizardValidation.relayLink(raw) == null, "SSH 中继码无效，请在电脑上重新生成")
        return ComputerCode.Ssh(raw)
    }
    return try {
        ComputerCode.Remote(PairCode.read(raw, System.currentTimeMillis()))
    } catch (_: Exception) {
        throw PairProblem("无法识别配对码，请在电脑上刷新后重试")
    }
}

@Composable
internal fun SecureComputerSheet(
    title: String, close: () -> Unit, closeLabel: String = "取消", content: @Composable ColumnScope.() -> Unit
) {
    Dialog(onDismissRequest = close, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = close) { Text(closeLabel) }
                }
                content()
            }
        }
    }
}

private enum class ScanStep { PREPARE, SCAN, HELP }

@Composable
internal fun ComputerScanner(
    start: ComputerEntry, onCancel: () -> Unit, onAddress: () -> Unit,
    recovering: Boolean = false, onCode: (ComputerCode) -> Unit,
) {
    var step by remember { mutableStateOf(if (start == ComputerEntry.GUIDE) ScanStep.PREPARE else ScanStep.SCAN) }
    var manual by remember { mutableStateOf(start == ComputerEntry.PASTE) }
    // 帮助和相机不叠放。离开扫码页即注销识别回调、销毁预览并清空本次输入。
    if (step != ScanStep.SCAN) {
        val source = step
        val scanning = source == ScanStep.HELP
        // 同一页可能多次进出帮助。已退出的页面不能再切换配对方式。
        var showing by remember(source) { mutableStateOf(true) }
        DisposableEffect(source) { onDispose { showing = false } }
        fun changeMode(paste: Boolean) {
            if (showing && step == source) {
                manual = paste
                step = ScanStep.SCAN
            }
        }
        SecureComputerSheet(
            if (scanning) "二维码在哪？" else "电脑怎么准备？",
            close = {
                if (showing && step == source) {
                    if (scanning) step = ScanStep.SCAN else onCancel()
                }
            },
            closeLabel = if (scanning) "返回扫码" else "取消"
        ) {
            ComputerPreparation(
                onAddress = { if (showing && step == source) onAddress() },
                onScan = { changeMode(paste = false) },
                onPaste = { changeMode(paste = true) },
                fromScanner = scanning
            )
        }
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val currentCode by rememberUpdatedState(onCode)
    val camera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    var permitted by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var reading by remember { mutableStateOf(false) }
    var pasted by remember(lifecycle, manual) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var closed by remember(lifecycle) { mutableStateOf(false) }
    val mode = remember(lifecycle, manual) { Any() }
    val currentMode by rememberUpdatedState(mode)
    fun active() = !closed && currentMode === mode && step == ScanStep.SCAN
    fun canType() = active() && manual && !reading && lifecycle.currentState == Lifecycle.State.RESUMED
    DisposableEffect(lifecycle) { onDispose { closed = true } }
    DisposableEffect(lifecycle, manual) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) pasted = ""
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); pasted = "" }
    }
    fun accept(text: String, typed: Boolean = false) {
        if (!active() || typed != manual || (typed && !canType())) return
        pasted = ""
        try {
            val code = when {
                recovering -> readRecoveryCode(text)
                typed -> readPastedComputerCode(text)
                else -> readComputerCode(text)
            }
            try { currentCode(code) }
            catch (failure: Exception) {
                if (code is ComputerCode.Desktop) code.link.close()
                throw failure
            }
            closed = true
        } catch (e: PairProblem) { error = e.message }
        catch (_: Exception) { error = "配对码无效，请刷新后重新扫码" }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (closed || manual || step != ScanStep.SCAN) return@rememberLauncherForActivityResult
        permitted = granted
        if (!granted) error = "未获得相机权限，可从图片识别或粘贴链接"
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (closed || !reading || step != ScanStep.SCAN) return@rememberLauncherForActivityResult
        if (uri == null) { reading = false; return@rememberLauncherForActivityResult }
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    pairRequire(uri.scheme == "content")
                    checkNotNull(context.contentResolver.openInputStream(uri)).use(::pairImageText)
                }
                accept(text)
            } catch (e: CancellationException) { throw e }
            catch (e: PairProblem) { error = e.message }
            catch (_: Exception) { error = "无法识别图片，请选择包含完整配对码的图片" }
            finally { reading = false }
        }
    }
    val title = when {
        manual -> if (recovering) "粘贴电脑端新链接" else "粘贴连接信息"
        recovering -> "扫码找回电脑"
        else -> "扫码连接电脑"
    }
    SecureComputerSheet(title, close = {
        if (active()) {
            pasted = ""
            closed = true
            onCancel()
        }
    }) {
        if (!manual && !reading) {
            Text(if (recovering) "在原电脑的豆芽电脑端按 p，扫描新二维码。"
                else "只扫自己电脑上的码。没有二维码时，在豆芽电脑端按 p 生成。", style = MaterialTheme.typography.bodyMedium)
            TanukiResponsiveActionRow {
                if (!recovering) TextButton(onClick = {
                    if (active() && !manual && !reading) step = ScanStep.HELP
                }) { Text("二维码在哪？") }
                TextButton(onClick = {
                    if (active() && !manual && !reading) {
                        closed = true
                        onAddress()
                    }
                }) { Text("直接输入电脑地址") }
            }
        }
        if (manual) {
            OutlinedTextField(pasted, onValueChange = {
                if (!canType()) return@OutlinedTextField
                if (it.length <= 8192) { pasted = it; error = null }
                else { pasted = ""; error = "链接过长，请重新复制" }
            }, modifier = Modifier.fillMaxWidth(), label = { Text(if (recovering) "原电脑的新配对链接" else "SSH 地址或电脑配对链接") },
                supportingText = { Text("仅识别连接信息，不会执行命令或自动连接") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Button(onClick = { accept(pasted, typed = true) }, enabled = pasted.isNotBlank() && !reading,
                modifier = Modifier.fillMaxWidth()) { Text("识别链接") }
        } else if (reading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在识别配对码")
        } else if (camera && permitted && state == Lifecycle.State.RESUMED && error == null) {
            // 每个可见代次只接收一帧。页面退出或转入后台即停止解码并释放摄像头。
            fun visible() = step == ScanStep.SCAN && !closed && !reading && !manual && error == null &&
                lifecycle.currentState == Lifecycle.State.RESUMED
            AndroidView(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).aspectRatio(1f),
                factory = { owner ->
                    BarcodeView(owner).apply {
                        // 逐帧交替识别深浅色底，桌面深色模式无需先截图反色。
                        decoderFactory = DefaultDecoderFactory(
                            listOf(BarcodeFormat.QR_CODE),mapOf(DecodeHintType.TRY_HARDER to true),
                            null,Intents.Scan.MIXED_SCAN
                        )
                        addStateListener(object : CameraPreview.StateListener {
                            override fun previewSized() = Unit
                            override fun previewStarted() = Unit
                            override fun previewStopped() = Unit
                            override fun cameraClosed() = Unit
                            override fun cameraError(cause: Exception) {
                                if (isAttachedToWindow && visible())
                                    error = "相机暂不可用，请从图片识别或重新扫码"
                            }
                        })
                        decodeSingle { result ->
                            if (isAttachedToWindow && visible()) accept(result.text)
                        }
                        post { if (isAttachedToWindow && visible()) resume() }
                    }
                },
                onRelease = { it.stopDecoding(); it.pause() }
            )
        } else if (!camera) {
            Text("当前设备没有相机，可从图片识别。")
        } else if (!permitted) {
            Button(onClick = {
                if (closed || reading || manual || step != ScanStep.SCAN) return@Button
                error = null
                try { permission.launch(Manifest.permission.CAMERA) }
                catch (_: Exception) { error = "相机不可用，请从图片识别" }
            }, modifier = Modifier.fillMaxWidth()) { Text("打开相机扫码") }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
            if (!manual && camera && permitted) {
                TextButton(onClick = { error = null }) { Text("重新扫码") }
            }
        }
        OutlinedButton(onClick = {
            if (!active() || reading) return@OutlinedButton
            error = null
            manual = false
            pasted = ""
            reading = true
            try { picker.launch("image/*") }
            catch (_: Exception) { reading = false; error = "无法打开图片选择器" }
        }, enabled = !reading, modifier = Modifier.fillMaxWidth()) { Text("从图片识别") }
        TextButton(onClick = {
            if (!active() || reading) return@TextButton
            pasted = ""
            manual = !manual
            error = null
        }, enabled = !reading) {
            Text(if (manual) "改用扫码" else "粘贴配对链接")
        }
    }
}

@Composable
internal fun DesktopConfirm(
    link: DesktopLink, hosts: DesktopHosts, onClose: () -> Unit, onReady: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val currentReady by rememberUpdatedState(onReady)
    var checking by remember(link) { mutableStateOf(true) }
    var review by remember(link) { mutableStateOf<DesktopPairReview?>(null) }
    val firstPair = remember(link) { DesktopPairConsent() }
    val change = review as? DesktopAddressReview
    val different = review == DesktopPairReview.DifferentComputer
    val requireCheck = change != null || different
    var checked by remember(link) { mutableStateOf(false) }
    var updated by remember(link) { mutableStateOf<DesktopEntry?>(null) }
    var job by remember(link) { mutableStateOf<Job?>(null) }
    var busy by remember(link) { mutableStateOf(false) }
    var error by remember(link) { mutableStateOf<String?>(null) }
    var closed by remember(link) { mutableStateOf(false) }
    fun cancelPair() = (review as? DesktopAddressReview)?.cancel() ?: firstPair.cancel()
    fun close() {
        if (closed || !cancelPair()) return
        closed = true
        job?.cancel()
        link.close()
        onClose()
    }
    DisposableEffect(link) {
        onDispose {
            closed = true
            cancelPair()
            job?.cancel()
            link.close()
        }
    }
    LaunchedEffect(link) {
        try {
            review = hosts.reviewAddress(link)
        } catch (e: CancellationException) { throw e }
        catch (e: PairProblem) { error = e.message }
        catch (_: Exception) { error = "无法读取已配对电脑，请返回列表刷新" }
        finally { checking = false }
    }
    val done = updated
    val title = when {
        done != null -> "电脑地址已更新"
        change != null -> "更新电脑地址"
        different -> "电脑公钥不同"
        else -> "确认电脑"
    }
    SecureComputerSheet(title, close = ::close, closeLabel = if (done == null) "取消" else "完成") {
        if (checking) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("正在核对本机配对记录")
            return@SecureComputerSheet
        }
        if (done != null) {
            Text(done.name, style = MaterialTheme.typography.titleLarge)
            Text(done.addresses.single(), fontFamily = FontFamily.Monospace)
            Text("已验证原配对身份，已有会话记录不变。")
            Button(onClick = { if (!closed) currentReady(done.id) }, modifier = Modifier.fillMaxWidth()) {
                Text("连接电脑")
            }
            return@SecureComputerSheet
        }
        Text(change?.original?.name ?: link.name, style = MaterialTheme.typography.titleLarge)
        if (change != null) {
            Text("原地址", style = MaterialTheme.typography.labelLarge)
            Text(change.original.addresses.joinToString("\n"), fontFamily = FontFamily.Monospace)
            if (link.nameSpecified && link.name != change.original.name) Text("扫码名称  ${link.name}")
            Text("新地址", style = MaterialTheme.typography.labelLarge)
            Text(change.target.addresses.joinToString("\n"), fontFamily = FontFamily.Monospace)
            Text("使用原配对验证电脑，仅保存验证通过的新地址。保留原配对和上次会话记录。")
        } else {
            Text(link.addresses.joinToString("\n"), fontFamily = FontFamily.Monospace)
            if (different) {
                Text("与已配对电脑的名称或地址重复，公钥不同。无法更新原配对。请确认这是另一台电脑。",
                    color = MaterialTheme.colorScheme.error)
            } else if (error == null) Text("只使用自己电脑提供的配对码，核对名称和局域网地址。配对信息加密保存在本机。")
        }
        Text("电脑公钥指纹", style = MaterialTheme.typography.labelLarge)
        Text(link.fingerprint.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall)
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (change != null) "正在验证原配对和新地址" else "正在核对电脑身份并配对")
        } else if (error != null) {
            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            Button(onClick = ::close) { Text("返回电脑列表") }
        } else {
            if (requireCheck) {
                Row(
                    Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = { checked = it })
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Checkbox(checked,onCheckedChange = null)
                    Text(if (different) "这是另一台电脑，保留原配对" else "已核对是同一台电脑，确认更新地址")
                }
            }
            Button(onClick = {
                if (!busy && !closed && review != null && (!requireCheck || checked)) {
                    busy = true
                    job = scope.launch {
                        try {
                            if (change == null) {
                                val entry = hosts.pair(link,firstPair)
                                if (!closed) currentReady(entry.id)
                            } else {
                                val entry = change.confirm()
                                if (!closed) updated = entry
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: PairProblem) { error = e.message }
                        catch (_: Exception) {
                            error = if (change != null) "未能验证新地址，原配对已保留"
                                else "配对未完成，请确认电脑在线并刷新配对码"
                        } finally { busy = false }
                    }
                }
            }, enabled = review != null && (!requireCheck || checked), modifier = Modifier.fillMaxWidth()) {
                Text(when {
                    change != null -> "验证并更新地址"
                    different -> "新增另一台电脑"
                    else -> "配对并选择助手"
                })
            }
        }
    }
}
