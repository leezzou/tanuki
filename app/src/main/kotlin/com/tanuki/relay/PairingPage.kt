package com.tanuki.relay

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.tanuki.ui.TanukiGlyph
import com.tanuki.ui.TanukiHeader
import com.tanuki.ui.TanukiIcon
import com.tanuki.ui.workbenchBackground
import com.tanuki.ui.design.TanukiButton
import com.tanuki.ui.design.TanukiOutlinedButton
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class PairStep { SCAN, ORIGIN, RESOLVE, HOST, BEGIN, CLAIM, WAIT }

/** 单次配对代次，不进入 SavedState、历史记录、剪贴板或外部扫码 Intent。 */
private class PairFlow {
    var step by mutableStateOf(PairStep.SCAN)
    var code: PairCode? = null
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PairingPage(onBack: () -> Unit, onConnect: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hosts = remember(context) { PairedHosts(context) }
    var entries by remember { mutableStateOf<List<PairEntry>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var flow by remember { mutableStateOf<PairFlow?>(null) }
    var pending by remember { mutableStateOf<PairEntry?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var decoding by remember { mutableStateOf(false) }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && flow == null && !decoding) {
            decoding = true
            scope.launch {
                try {
                    val code = withContext(Dispatchers.IO) {
                        pairRequire(uri.scheme == "content")
                        checkNotNull(context.contentResolver.openInputStream(uri)).use(::pairCodeImage)
                    }
                    if (flow == null) flow = PairFlow().also { it.code = code; it.step = PairStep.ORIGIN }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (problem: PairProblem) {
                    failure = problem.message
                } catch (_: Exception) {
                    failure = "无法识别这张图片，请选择 DSH Remote 配对码"
                } finally { decoding = false }
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) flow = PairFlow() else failure = "未获得相机权限，也可以从图片识别配对码"
    }
    fun scan() {
        failure = null
        when {
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ->
                failure = "未检测到相机，可以从图片识别配对码"
            context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ->
                permission.launch(Manifest.permission.CAMERA)
            else -> flow = PairFlow()
        }
    }
    LaunchedEffect(hosts, reload) {
        try {
            entries = hosts.list()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            entries = emptyList()
            failure = "无法读取配对记录，请检查手机的系统密钥库"
        }
    }
    LaunchedEffect(hosts) { PairedHosts.invalidations.collect { reload++ } }
    BackHandler(enabled = flow == null) { onBack() }
    Scaffold(
        modifier = Modifier.fillMaxSize().workbenchBackground(),
        containerColor = Color.Transparent,
        topBar = { TanukiHeader("DSH Remote", nested = true, back = onBack, description = "返回") }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (entries?.isEmpty() == true) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 36.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
                        TanukiIcon(TanukiGlyph.Desktop, tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(22.dp).size(42.dp))
                    }
                    Text("配对电脑", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("在电脑上打开 DSH Remote 的设备配对码",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (!entries.isNullOrEmpty()) {
                Text("我的电脑", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            TanukiButton(onClick = ::scan, enabled = flow == null && !deleting && !decoding, modifier = Modifier.fillMaxWidth()) {
                TanukiIcon(TanukiGlyph.Scan, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("扫码配对")
            }
            TanukiOutlinedButton(onClick = {
                failure = null
                try { imagePicker.launch("image/*") }
                catch (_: Exception) { failure = "无法打开图片选择器，请改用扫码" }
            }, enabled = flow == null && !deleting && !decoding, modifier = Modifier.fillMaxWidth()) {
                if (decoding) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    TanukiIcon(TanukiGlyph.Photo, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(if (decoding) "正在识别配对码" else "从图片识别")
            }
            failure?.let { message ->
                Text(message, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { failure = null; reload++ }) { Text("关闭") }
            }
            entries.orEmpty().forEach { entry ->
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                )) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(entry.host.name, style = MaterialTheme.typography.titleMedium)
                        Text(entry.origin, style = MaterialTheme.typography.bodySmall)
                        if (entry.expired) Text("授权已过期，请重新扫码", color = MaterialTheme.colorScheme.error)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { pending = entry }, enabled = !deleting && !decoding) { Text("忘记") }
                            Spacer(Modifier.width(8.dp))
                            FilledTonalButton(onClick = { onConnect(entry.id) }, enabled = !entry.expired && !deleting) {
                                Text("连接")
                            }
                        }
                    }
                }
            }
        }
    }
    pending?.let { item ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("忘记这台电脑？") },
            text = { Text("将断开「${item.host.name}」并删除本机配对记录。服务器授权请在电脑上另行撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    deleting = true
                    scope.launch {
                        try {
                            hosts.forget(item.id)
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
                    onConnect(id)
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
                        PairStep.SCAN -> "扫描设备配对码"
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
                    PairStep.SCAN -> PairScanner(flow)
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

@Composable
private fun PairScanner(flow: PairFlow) {
    Text("将电脑上的二维码对准取景框。")
    AndroidView(
        modifier = Modifier.fillMaxWidth().aspectRatio(1f),
        factory = { context ->
            BarcodeView(context).apply {
                decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                addStateListener(object : CameraPreview.StateListener {
                    override fun previewSized() = Unit
                    override fun previewStarted() = Unit
                    override fun previewStopped() = Unit
                    override fun cameraClosed() = Unit
                    override fun cameraError(error: Exception) {
                        if (!flow.abandoned && flow.step == PairStep.SCAN) {
                            flow.error = PairProblem("无法打开相机，请检查权限后重试", retry = true)
                        }
                    }
                })
                decodeSingle { result ->
                    if (flow.abandoned || flow.step != PairStep.SCAN) return@decodeSingle
                    try {
                        flow.code = PairCode.read(result.text, System.currentTimeMillis())
                        flow.step = PairStep.ORIGIN
                    } catch (_: Exception) {
                        flow.error = PairProblem("配对码无效或已过期，请刷新后重试", retry = true)
                    }
                }
                post { if (isAttachedToWindow && !flow.abandoned) resume() }
            }
        },
        onRelease = { it.stopDecoding(); it.pause() }
    )
}
