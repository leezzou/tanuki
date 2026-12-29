// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.tanuki.relay.desktopIo
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class PhoneDocument(val name: String, val size: Long?)

/** 只消费本次系统选择器返回的文档。不解析本地路径、不接收网页 URI、不获取持久授权。 */
internal class DesktopFileDocuments(private val context: Context) {
    private val resolver = context.contentResolver

    private fun checkDocument(uri: Uri) {
        val authority = uri.authority
        hostCheck(uri.scheme == "content" && !authority.isNullOrBlank() && '@' !in authority &&
            authority != context.packageName && !authority.startsWith(context.packageName + ".") &&
            !DocumentsContract.isTreeUri(uri) && DocumentsContract.isDocumentUri(context, uri), "storage")
    }

    private fun abort(action: () -> Unit) {
        Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { action() } }
    }

    suspend fun describe(uri: Uri): PhoneDocument {
        val stop = CancellationSignal()
        return desktopIo(abort = { abort(stop::cancel) }) {
            checkDocument(uri)
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, columns, null, null, null, stop)?.use {
                hostCheck(it.moveToFirst(), "storage")
                val key = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                hostCheck(key >= 0 && it.getType(key) == Cursor.FIELD_TYPE_STRING, "storage")
                val name = it.getString(key) ?: throw HostFailure("storage")
                desktopChild("", name)
                val length = it.getColumnIndex(OpenableColumns.SIZE)
                val size = if (length >= 0 && it.getType(length) == Cursor.FIELD_TYPE_INTEGER) {
                    it.getLong(length).takeIf { n -> n >= 0 }
                } else null
                hostCheck(!it.moveToNext(), "storage")
                PhoneDocument(name, size)
            } ?: throw HostFailure("storage")
        }
    }

    private suspend fun withDocument(
        uri: Uri, mode: String, use: suspend (ParcelFileDescriptor) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val stop = CancellationSignal()
        val owned = AtomicReference<ParcelFileDescriptor?>()
        try {
            val descriptor = desktopIo(abort = { abort(stop::cancel) }) {
                checkDocument(uri)
                val item = resolver.openFileDescriptor(uri, mode, stop) ?: throw HostFailure("storage")
                owned.set(item)
                item
            }
            currentCoroutineContext().ensureActive()
            use(descriptor)
        } finally {
            // 处理拿到描述符和恢复协程之间的取消窗口。
            runCatching { owned.getAndSet(null)?.close() }
        }
    }

    suspend fun send(
        uri: Uri, chosen: PhoneDocument, directory: String, transfer: DesktopFileTransfer,
        report: suspend (FileProgress) -> Unit,
    ) {
        val current = describe(uri)
        hostCheck(current.name == chosen.name && current.size == chosen.size, "stale")
        withDocument(uri, "r") { descriptor ->
            val actual = descriptor.statSize.takeIf { it >= 0 }
            hostCheck(chosen.size == null || actual == null || chosen.size == actual, "stale")
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                transfer.upload(directory, chosen.name, actual ?: chosen.size, context.cacheDir, { buffer ->
                    desktopIo(abort = { abort(stream::close) }) {
                        stream.read(buffer).also {
                            if (it == -1) {
                                if (descriptor.canDetectErrors()) descriptor.checkError()
                                stream.close()
                            }
                        }
                    }
                }, report)
            }
        }
    }

    suspend fun receive(uri: Uri, file: File, report: suspend (FileProgress) -> Unit) {
        // rw 不截断文件。提供方必须能校验空文件且支持回退，不写入内容或长度不明的目标。
        withDocument(uri, "rw") { descriptor ->
            hostCheck(descriptor.statSize >= 0L, "storage")
            hostCheck(descriptor.statSize == 0L, "conflict")
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                exportDesktopFile(file, output, report)
            }
        }
    }
}

/** 系统文档通常不支持原子替换。只从校验后的缓存写入新文档，失败时尽量回退本次写入。 */
internal suspend fun exportDesktopFile(
    file: File, output: FileOutputStream, report: suspend (FileProgress) -> Unit,
) {
    val channel = output.channel
    hostCheck(channel.size() == 0L && channel.position() == 0L, "conflict")
    val total = file.length()
    var count = 0L
    try {
        report(FileProgress(FilePhase.EXPORT, 0, total))
        file.inputStream().use { from ->
            val buffer = ByteArray(65_536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = from.read(buffer)
                if (read == -1) break
                hostCheck(read > 0 && count + read <= total, "storage")
                output.write(buffer, 0, read)
                count += read
                report(FileProgress(FilePhase.EXPORT, count, total))
            }
        }
        output.fd.sync()
        hostCheck(count == total && channel.size() == total, "storage")
        currentCoroutineContext().ensureActive()
    } catch (e: Exception) {
        runCatching {
            if (channel.size() == channel.position() && channel.size() <= total) {
                channel.truncate(0L)
                output.fd.sync()
            }
        }
        throw e
    }
}
