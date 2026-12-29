// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tanuki.ui.ActionRow
import com.tanuki.ui.TanukiGlyph
import com.tanuki.ui.TanukiHeader
import com.tanuki.ui.TanukiIcon
import java.util.Locale
import kotlinx.coroutines.*

/** 不使用可恢复的选择器状态。重建窗口后旧文件的选择、确认和写入资格都失效。 */
private class Picker(val saveName: String?) {
    val key = java.util.UUID.randomUUID().toString()
    val result = CompletableDeferred<Uri?>()
}

private class Consent(val name: String, val size: Long?, val upload: Boolean) {
    val result = CompletableDeferred<Boolean>()
}

private fun bytesText(bytes: Long?): String = when {
    bytes == null -> "大小未知"
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes 字节"
}

private fun elapsedText(millis: Long) =
    if (millis < 1000) "$millis 毫秒" else (millis / 1000).toString() + " 秒"

private fun directoryLabel(directory: String) =
    if (directory.isEmpty()) "项目根目录" else "项目 / $directory"

private fun fileIssue(error: Exception, phase: FilePhase): String {
    if (error is DesktopFileUnconfirmed) return "电脑可能已保存，请刷新目录核对"
    val code = (error as? HostFailure)?.code
    if (phase == FilePhase.EXPORT) return when (code) {
        "conflict" -> "目标已有内容，请创建新文件"
        else -> "未确认写入成功，请检查保存位置，文档提供方可能留有临时内容"
    }
    return when (code) {
        "forbidden" -> if (phase == FilePhase.CACHE) "请避开隐藏文件、凭据和特殊文件名"
            else "电脑未授权或文件受到保护"
        "not_found" -> "电脑上的文件或目录已移动，请刷新"
        "stale" -> "文件、目录或授权已变化，请刷新"
        "capacity" -> if (phase == FilePhase.CACHE) "文件超过单文件上限"
            else "文件、目录或电脑剩余配额超出限制"
        "conflict" -> "同名文件已存在或校验不一致，未覆盖原文件"
        "busy" -> "电脑正在处理其他操作，请稍后重试"
        "unsupported" -> "此磁盘暂不支持安全新建文件"
        "identity" -> "电脑身份有变化，请重新核对配对"
        "protocol", "invalid_request" -> "电脑返回的文件信息不完整，请刷新"
        "cancelled" -> "电脑已取消操作"
        "offline", "unavailable", "internal" -> "电脑暂时不可用，请检查连接"
        else -> "无法访问所选文件或手机缓存，请检查存储空间和授权"
    }
}

/** 仅允许当前窗口开启时的那次连接。自动恢复后即使主机名和授权相同，也要求重新打开窗口。 */
internal class DesktopFileConnection(
    private val host: DesktopHost, limits: DesktopFileLimits, dispatcher: CoroutineDispatcher,
) {
    private val anchor = host.anchor
    private val epoch = host.connectionEpoch
    private val ticket = host.ticket
    private var disposed = false
    private fun bound() = host.connected() && host.anchor == anchor &&
        host.connectionEpoch == epoch && host.ticket == ticket

    fun live() = !disposed && bound()

    fun close() {
        disposed = true
    }

    val transfer = DesktopFileTransfer(
        host.device.workspaceId, host.device.permissions, limits,
        live = { withContext(dispatcher) { live() } },
        cleanupAllowed = { withContext(dispatcher) { bound() } },
    ) { call ->
        withContext(dispatcher) {
            // 窗口关闭后仍可在原连接回收未发布的上传，禁止继续任何其他调用。
            hostCheck(bound() && (!disposed || call.method == "files.upload.cancel"), "stale")
            host.fileCall(call)
        }
    }
}

private class DesktopFileWindow(
    host: DesktopHost, limits: DesktopFileLimits, private val context: Context, private val scope: CoroutineScope,
) {
    val location = host.name + " · " + host.device.cwd.substringAfterLast('/').substringAfterLast('\\')
    private val connection = DesktopFileConnection(host, limits, Dispatchers.Main.immediate)
    private val documents = DesktopFileDocuments(context)
    private val transfer = connection.transfer
    val uploadable = transfer.canUpload
    val maximum = transfer.maxSize
    var directory by mutableStateOf("")
        private set
    var page by mutableStateOf<DesktopFilePage?>(null)
        private set
    private var cursors by mutableStateOf(listOf(""))
    val pageNumber get() = cursors.size
    var picker by mutableStateOf<Picker?>(null)
        private set
    var consent by mutableStateOf<Consent?>(null)
        private set
    var progress by mutableStateOf<FileProgress?>(null)
        private set
    val busy get() = progress != null
    var stopping by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var expired by mutableStateOf(!connection.live())
        private set
    var elapsed by mutableLongStateOf(0)
        private set
    private var started = 0L
    private var job: Job? = null
    private var uploaded = false

    private fun requireWindow() {
        hostCheck(!expired && connection.live(), "stale")
    }

    internal fun tick(): Boolean {
        if (!connection.live() && !expired) {
            expired = true
            stop()
            page = null
            directory = ""
            cursors = listOf("")
        }
        if (busy) elapsed = SystemClock.elapsedRealtime() - started
        return !expired && connection.live()
    }

    fun stop() {
        if (busy) stopping = true
        job?.cancel()
        picker?.result?.cancel()
        consent?.result?.cancel()
        picker = null
        consent = null
    }

    fun dispose() {
        connection.close()
        stop()
    }

    private suspend fun report(value: FileProgress) = withContext(Dispatchers.Main.immediate) {
        requireWindow()
        progress = value
    }

    private fun run(phase: FilePhase, operation: suspend () -> String) {
        if (busy || !tick()) return
        uploaded = false
        stopping = false
        message = ""
        elapsed = 0L
        started = SystemClock.elapsedRealtime()
        progress = FileProgress(phase)
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                requireWindow()
                message = operation()
            } catch (_: CancellationException) {
                message = when {
                    uploaded -> "已上传到电脑，请刷新查看"
                    progress?.phase == FilePhase.COMMIT -> "电脑可能已保存，请刷新目录核对"
                    progress?.phase == FilePhase.EXPORT -> "已停止写入，请检查手机保存位置"
                    else -> "已取消"
                }
            } catch (e: Exception) {
                if ((e as? HostFailure)?.code in setOf("stale", "forbidden", "identity", "not_found")) {
                    page = null
                    cursors = listOf("")
                }
                message = if (uploaded) "已上传到电脑，请刷新查看" else fileIssue(e, progress?.phase ?: phase)
            } finally {
                elapsed = SystemClock.elapsedRealtime() - started
                progress = null
                stopping = false
                tick()
            }
        }
    }

    private suspend fun load(folder: String, history: List<String>) {
        report(FileProgress(FilePhase.LIST))
        val result = transfer.list(folder, history.last())
        requireWindow()
        directory = folder
        page = result
        cursors = history
    }

    fun refresh() = run(FilePhase.LIST) {
        load(directory, listOf(""))
        ""
    }

    fun turn(next: Boolean) = run(FilePhase.LIST) {
        val history = if (next) {
            val cursor = page?.next.orEmpty()
            validHost(cursor.isNotEmpty() && cursor !in cursors)
            cursors + cursor
        } else cursors.dropLast(1)
        validHost(history.isNotEmpty())
        load(directory, history)
        ""
    }

    fun parent() = run(FilePhase.LIST) {
        load(directory.substringBeforeLast('/', ""), listOf(""))
        ""
    }

    private suspend fun confirm(name: String, size: Long?, upload: Boolean) {
        report(FileProgress(FilePhase.CHECK))
        val request = Consent(name, size, upload)
        try {
            consent = request
            if (!request.result.await()) throw CancellationException()
            requireWindow()
        } finally {
            if (consent === request) consent = null
        }
    }

    private suspend fun choose(filename: String? = null): Uri = withContext(Dispatchers.Main.immediate) {
        requireWindow()
        progress = FileProgress(if (filename == null) FilePhase.PICK else FilePhase.DESTINATION)
        val request = Picker(filename)
        try {
            picker = request
            val uri = request.result.await() ?: throw CancellationException()
            requireWindow()
            uri
        } finally {
            if (picker === request) picker = null
        }
    }

    fun accept(request: Picker, uri: Uri?) {
        if (picker === request && tick()) request.result.complete(uri)
    }

    fun upload() = run(FilePhase.PICK) {
        hostCheck(uploadable, "forbidden")
        val uri = choose()
        report(FileProgress(FilePhase.CACHE))
        val chosen = documents.describe(uri)
        requireWindow()
        desktopChild(directory, chosen.name)
        hostCheck(chosen.size == null || chosen.size <= maximum, "capacity")
        confirm(chosen.name, chosen.size, true)
        report(FileProgress(FilePhase.CACHE, 0, chosen.size))
        documents.send(uri, chosen, directory, transfer, ::report)
        uploaded = true
        load(directory, listOf(""))
        "已上传到电脑"
    }

    fun open(entry: DesktopFileEntry) = run(if (entry.directory) FilePhase.LIST else FilePhase.CHECK) {
        hostCheck(page?.entries?.any { it === entry } == true, "stale")
        val path = desktopChild(directory, entry.name)
        if (entry.directory) {
            load(path, listOf(""))
            ""
        } else {
            confirm(entry.name, entry.size, false)
            val cache = withContext(Dispatchers.IO) { context.cacheDir }
            transfer.download(directory, entry, cache, ::report) { verified ->
                val uri = choose(entry.name)
                report(FileProgress(FilePhase.EXPORT, 0, entry.size))
                documents.receive(uri, verified, ::report)
            }
            "已下载到手机"
        }
    }
}

@Composable
private fun FileRequests(window: DesktopFileWindow) {
    window.picker?.let { request ->
        // 每次选择器有独立的注册和回调。上一个窗口的迟到结果绝不能交给下一次操作。
        key(request.key) {
            val launch: () -> Unit = if (request.saveName == null) {
                val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
                    window.accept(request, it)
                }
                val send: () -> Unit = { open.launch(arrayOf("*/*")) }
                send
            } else {
                val create = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("application/octet-stream")
                ) { window.accept(request, it) }
                val send: () -> Unit = { create.launch(request.saveName) }
                send
            }
            LaunchedEffect(request) {
                if (window.picker === request && window.tick()) {
                    try {
                        launch()
                    } catch (_: Exception) {
                        request.result.completeExceptionally(HostFailure("storage"))
                    }
                }
            }
        }
    }
    window.consent?.let { request ->
        val cancel: () -> Unit = { request.result.complete(false) }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(if (request.upload) "上传到电脑？" else "下载到手机？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(request.name)
                    Text(bytesText(request.size))
                    Text(window.location)
                    Text(directoryLabel(window.directory))
                    if (request.upload) Text("仅新建文件，不覆盖同名文件。请确认文件可分享。")
                    else Text("校验完成后选择手机保存位置。")
                }
            },
            confirmButton = {
                TextButton(onClick = { request.result.complete(true) }) {
                    Text(if (request.upload) "上传" else "下载")
                }
            },
            dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
        )
    }
}

@Composable
private fun FileMeter(progress: FileProgress, elapsed: Long, stopping: Boolean, cancel: () -> Unit) {
    val committing = progress.phase == FilePhase.COMMIT
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(progress.phase.label + " · " + elapsedText(elapsed), Modifier.weight(1f))
            TextButton(onClick = cancel, enabled = !stopping) {
                Text(if (stopping) "停止中" else if (committing) "停止等待" else "取消")
            }
        }
        val total = progress.total
        if (total != null && total > 0 && !committing) {
            LinearProgressIndicator(progress = { (progress.count.toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (total != null || progress.count != 0L) {
            Text(bytesText(progress.count) + if (total == null) "" else " / " + bytesText(total),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FileDirectory(window: DesktopFileWindow) {
    val scroll = rememberLazyListState()
    val busy = window.busy
    val page = window.page
    LaunchedEffect(page, busy, window.expired) { scroll.scrollToItem(0) }
    LazyColumn(
        state = scroll, modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp),
    ) {
        item {
            Text(window.location, style = MaterialTheme.typography.titleMedium)
            Text(directoryLabel(window.directory), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (window.expired) {
            item {
                Text("电脑连接已变化，请返回重新打开文件并核对传输结果。",
                    Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.error)
            }
            return@LazyColumn
        }
        item {
            val progress = window.progress
            if (progress != null) FileMeter(progress, window.elapsed, window.stopping, window::stop)
            else if (window.message.isNotBlank()) {
                Text(window.message + " · " + elapsedText(window.elapsed), Modifier.padding(vertical = 12.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (window.directory.isNotEmpty()) {
                    TextButton(onClick = window::parent, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text("上一层")
                    }
                }
                if (window.uploadable) {
                    FilledTonalButton(onClick = window::upload, enabled = !busy && page != null,
                        modifier = Modifier.weight(1f)) { Text("上传到此处") }
                }
            }
            Text((if (window.uploadable) "" else "只读 · ") + "单文件上限 " + bytesText(window.maximum),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp))
            HorizontalDivider()
        }
        if (!busy && page == null) {
            item { TextButton(onClick = window::refresh) { Text("重新加载") } }
        }
        if (page != null) {
            if (page.entries.isEmpty()) {
                item { Text("没有可显示的文件", Modifier.padding(vertical = 24.dp)) }
            }
            items(page.entries) { entry ->
                val tooLarge = !entry.directory && entry.size > window.maximum
                ActionRow(
                    title = entry.name,
                    detail = when {
                        entry.directory -> "文件夹"
                        tooLarge -> bytesText(entry.size) + " · 超出下载上限"
                        else -> bytesText(entry.size) + " · 下载到手机"
                    },
                    enabled = !busy && !tooLarge,
                    glyph = if (entry.directory) TanukiGlyph.Folder else TanukiGlyph.Download,
                ) { window.open(entry) }
            }
            if (window.pageNumber > 1 || page.next.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { window.turn(false) }, enabled = !busy && window.pageNumber > 1) {
                            Text("上一页")
                        }
                        Text(window.pageNumber.toString())
                        TextButton(onClick = { window.turn(true) }, enabled = !busy && page.next.isNotEmpty()) {
                            Text("下一页")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopFiles(selection: DesktopFileSelection, close: () -> Unit) = key(selection) {
    val host = selection.host
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val window = remember {
        val limits = host.fileLimits
        if (selection.valid && "files.read" in host.device.permissions && limits != null) {
            DesktopFileWindow(host, limits, context, scope)
        } else null
    }
    val back: () -> Unit = {
        when {
            window == null || window.expired || window.stopping -> close()
            window.busy -> window.stop()
            window.directory.isNotEmpty() -> window.parent()
            else -> close()
        }
    }
    Dialog(onDismissRequest = back, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false,
    )) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).navigationBarsPadding()) {
            TanukiHeader("电脑文件", true, back) {
                if (window != null && !window.expired && !window.busy) {
                    IconButton(onClick = window::refresh) { TanukiIcon(TanukiGlyph.Refresh, "刷新目录") }
                }
            }
            if (window == null) {
                Text(if ("files.read" !in host.device.permissions) "请先在电脑上授权读取项目文件"
                    else "请先连接电脑，再重新打开文件", Modifier.padding(20.dp))
            } else {
                DisposableEffect(window) { onDispose(window::dispose) }
                LaunchedEffect(window) {
                    window.refresh()
                    while (isActive && window.tick()) delay(if (window.busy) 300 else 1200)
                }
                FileDirectory(window)
                FileRequests(window)
            }
        }
    }
}
