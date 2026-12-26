// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class DesktopFileEntry(val name: String, val directory: Boolean, val size: Long)
internal class DesktopFilePage(val entries: List<DesktopFileEntry>, val next: String)
internal class DesktopFileUnconfirmed : Exception()

internal enum class FilePhase(val label: String) {
    LIST("浏览文件"), PICK("选择要上传的文件"), CHECK("确认文件"), CACHE("读取手机文件"),
    UPLOAD("上传到电脑"), COMMIT("校验并保存到电脑"), DOWNLOAD("从电脑下载"),
    DESTINATION("选择保存位置"), EXPORT("写入手机"),
}
internal class FileProgress(val phase: FilePhase, val count: Long = 0, val total: Long? = null)
private typealias Report = suspend (FileProgress) -> Unit

/** 与电脑端使用相同的项目路径规则。保留 macOS 返回的原始 Unicode 拼写。 */
private object DesktopNames {
    private val chars = Regex("""[\p{L}\p{M}\p{N} ._+@,()\[\]-]+""")
    private val reserved = Regex("""^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?: *\.|$)""")
    private val sensitive = Regex(
        """(?:^|[ ._@+-])(?:accounts?|creds?|credentials?|cookies?|id_(?:rsa|dsa|ed\d+|ecdsa)|private|""" +
            """(?:api|access|secret|signing|private)[ ._-]?keys?|secrets?|tokens?|passwords?|passwds?|""" +
            """keystores?|keychains?|(?:access|refresh|id)tokens?|vaults?|oauth\w*|auth|ssh|gpg|gnupg|""" +
            """aws|gcloud|service[ ._-]?accounts?|google-services|googleservice-info|adminsdk\w*)(?:$|[ ._@+-])"""
    )
    private val suffix = Regex(
        """\.(?:pem|pfx|p12|key|keystore|jks|asc|kdbx?|gpg|db|db3|sqlite\d?|env|p8|der|ovpn|ppk|""" +
            """p7b|cer|crt|keychain-db|lnk|url|scf)(?:$|[._-])"""
    )
    private val hidden = setOf(
        "gradle.properties", "local.properties", "netrc", "npmrc", "pypirc", "gitconfig", "authorized_keys",
        "authorized_keys2", "known_hosts", "sshd_config", "kubeconfig", "login data", "web data",
        "appdata", "system32", "programdata", "windows", "library", "keychains", "autorun.inf", "desktop.ini"
    )

    fun valid(name: String): Boolean {
        if (name.length !in 1..150 || name.toByteArray().size > 150) return false
        val n = Normalizer.normalize(name, Normalizer.Form.NFC)
        val lower = n.lowercase(Locale.ROOT)
        return n.trim() == n && !n.startsWith('.') && !n.endsWith('.') && chars.matches(n) &&
            Normalizer.isNormalized(n, Normalizer.Form.NFKC) && lower !in hidden &&
            !reserved.containsMatchIn(lower) && !sensitive.containsMatchIn(lower) && !suffix.containsMatchIn(lower)
    }

    fun directory(path: String) {
        if (path.isEmpty()) return
        hostCheck(path.length <= 1024 && path.toByteArray().size <= 1024 &&
            path.count { it == '/' } < 24 && path.split('/').all(::valid), "forbidden")
    }
}


/** 与电脑两侧同样拦截常见凭据格式。仅作为附加保护，不能识别任意项目里的所有敏感内容。 */
private class DesktopFileCheck {
    private var tail = ""

    fun inspect(bytes: ByteArray, size: Int) {
        val text = tail + String(bytes, 0, size, Charsets.ISO_8859_1)
        hostCheck(!key.containsMatchIn(text) && !assignment.containsMatchIn(text), "forbidden")
        tail = text.takeLast(512)
    }

    private companion object {
        val key = Regex("""-----BEGIN (?:[A-Z0-9]{1,32} ){0,4}PRIVATE KEY-----""")
        val assignment = Regex(
            """(?:^|[\r\n{,])[ \t]*(?:export[ \t]+)?["']?(?:[\w.-]{0,80}_)?""" +
                """(?:api[_-]?key|secret[_-]?key|private[_-]?key|access[_-]?token|refresh[_-]?token|""" +
                """aws_secret_access_key|password)["']?[ \t]*[:=][ \t]*["']?[a-zA-Z0-9_+./~=-]{8}""",
            RegexOption.IGNORE_CASE
        )
    }
}

internal fun desktopChild(directory: String, name: String): String {
    hostCheck(DesktopNames.valid(name), "forbidden")
    DesktopNames.directory(directory)
    return (if (directory.isEmpty()) name else "$directory/$name").also(DesktopNames::directory)
}

/** 只绑定一份不可变授权。每块都复查连接，不能在断开后把操作继续到新电脑或新配对。 */
internal class DesktopFileTransfer(
    private val workspace: String,
    permissions: List<String>,
    private val limits: DesktopFileLimits,
    private val live: suspend () -> Boolean,
    private val cleanupAllowed: suspend () -> Boolean = live,
    private val call: suspend (HostCall) -> JSONObject,
) {
    private val read = "files.read" in permissions
    private val write = "files.write" in permissions
    val canUpload = write && limits.sameVolume
    private val chunk = minOf(limits.maxChunk, 65_536)
    val maxSize = minOf(limits.maxFile, 64L * 1024 * 1024, 4096L * chunk)
    private val pageSize = minOf(limits.maxPage, 100)
    private val cursorPattern = Regex("""[1-9][0-9]{0,3}\.[A-Za-z0-9_-]{43}""")
    private val versionPattern = Regex("[a-zA-Z0-9_-]{43}")

    private suspend fun checkLive() {
        currentCoroutineContext().ensureActive()
        hostCheck(live(), "stale")
    }

    private suspend fun rpc(method: String, args: JSONObject): JSONObject {
        checkLive()
        val request = HostCall("files.$method", args.put("workspaceId", workspace))
        return call(request).also { checkLive() }
    }

    suspend fun list(directory: String, cursor: String = ""): DesktopFilePage = withContext(Dispatchers.IO) {
        hostCheck(read, "forbidden")
        DesktopNames.directory(directory)
        val args = JSONObject().put("path", directory).put("limit", pageSize)
        if (cursor.isNotEmpty()) {
            validHost(cursor.matches(cursorPattern))
            args.put("cursor", cursor)
        }
        val result = rpc("list", args)
        validHost(result.opt("path") == directory)
        val names = hashSetOf<String>()
        val rows = result.rows("entries", pageSize).map {
            val name = it.literal("name", 150)
            val folder = it.flag("directory")
            val size = it.number("size")
            validHost(DesktopNames.valid(name) && names.add(name) && (!folder || size == 0L))
            DesktopFileEntry(name, folder, size)
        }
        val next = result.literal("nextCursor", 50, empty = true)
        if (next.isNotEmpty()) {
            val start = cursor.substringBefore('.').toIntOrNull() ?: 0
            validHost(next.matches(cursorPattern) && rows.isNotEmpty() &&
                next.substringBefore('.').toInt() == start + rows.size && start + rows.size < 8192)
        }
        DesktopFilePage(rows, next)
    }

    /** 私有缓存只用随机目录，未校验的部分永远不交给系统文件选择器或电脑。 */
    private suspend fun staged(
        cache: File,
        write: suspend (FileOutputStream) -> Long,
        use: suspend (File) -> Unit,
    ) {
        checkLive()
        val folder = Files.createTempDirectory(cache.toPath(), "dy-transfer-")
        val part = folder.resolve("body.part")
        val ready = folder.resolve("body")
        try {
            val length = FileOutputStream(part.toFile()).use { output ->
                val count = write(output)
                output.fd.sync()
                count
            }
            checkLive()
            hostCheck(length == Files.size(part), "storage")
            Files.move(part, ready, StandardCopyOption.ATOMIC_MOVE)
            checkLive()
            use(ready.toFile())
        } finally {
            // 不递归删除目录。无论成功、取消或失败只回收本操作创建的两个文件。
            runCatching { Files.deleteIfExists(part) }
            runCatching { Files.deleteIfExists(ready) }
            runCatching { Files.deleteIfExists(folder) }
        }
    }

    suspend fun download(
        directory: String, entry: DesktopFileEntry, cache: File, report: Report, deliver: suspend (File) -> Unit,
    ) = withContext(Dispatchers.IO) {
        hostCheck(read && !entry.directory, "forbidden")
        val path = desktopChild(directory, entry.name)
        val size = entry.size
        hostCheck(size in 0..maxSize, "capacity")
        staged(cache, { output ->
            var offset = 0L
            var version: String? = null
            val check = DesktopFileCheck()
            report(FileProgress(FilePhase.DOWNLOAD, 0, size))
            do {
                val args = JSONObject().put("path", path).put("offset", offset).put("limit", chunk)
                version?.let { args.put("version", it) }
                val result = rpc("read", args)
                val current = result.literal("version", 43)
                validHost(result.opt("path") == path && versionPattern.matches(current))
                hostCheck((version == null || current == version) && result.number("size") == size, "stale")
                version = current
                val expected = minOf(size - offset, chunk.toLong()).toInt()
                val encoded = result.literal("data", (expected + 2) / 3 * 4, empty = expected == 0)
                val bytes = try {
                    Base64.getDecoder().decode(encoded)
                } catch (_: IllegalArgumentException) {
                    throw HostFailure("protocol")
                }
                validHost(bytes.size == expected && Base64.getEncoder().encodeToString(bytes) == encoded &&
                    result.number("offset") == offset && result.number("nextOffset") == offset + expected &&
                    result.flag("eof") == (offset + expected == size))
                check.inspect(bytes, expected)
                output.write(bytes)
                offset += expected
                report(FileProgress(FilePhase.DOWNLOAD, offset, size))
            } while (offset < size)
            offset
        }, deliver)
    }

    suspend fun upload(
        directory: String, name: String, size: Long?, cache: File, readBytes: suspend (ByteArray) -> Int,
        report: Report,
    ) = withContext(Dispatchers.IO) {
        hostCheck(write, "forbidden")
        hostCheck(limits.sameVolume, "unsupported")
        val path = desktopChild(directory, name)
        hostCheck(size == null || size in 0..maxSize, "capacity")
        val digest = MessageDigest.getInstance("SHA-256")
        staged(cache, { output ->
            val buffer = ByteArray(65_536)
            val check = DesktopFileCheck()
            var count = 0L
            report(FileProgress(FilePhase.CACHE, 0, size))
            while (true) {
                checkLive()
                val n = readBytes(buffer)
                if (n == -1) break
                hostCheck(n in 1..buffer.size, "storage")
                count += n
                hostCheck(count <= maxSize, "capacity")
                hostCheck(size == null || count <= size, "stale")
                check.inspect(buffer, n)
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
                report(FileProgress(FilePhase.CACHE, count, size))
            }
            hostCheck(size == null || size == count, "stale")
            count
        }) { file ->
            val hash = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            publish(file, path, hash, report)
        }
    }

    private suspend fun publish(file: File, path: String, digest: String, report: Report) {
        val size = file.length()
        report(FileProgress(FilePhase.UPLOAD, 0, size))
        val begin = rpc("upload.begin", JSONObject().put("path", path).put("size", size).put("sha256", digest))
        val id = begin.literal("uploadId", 36)
        validHost(hostIdPattern.matches(id))
        fun args() = JSONObject().put("uploadId", id)
        fun ack(value: JSONObject, offset: Long, done: Boolean) {
            validHost(value.opt("uploadId") == id && value.opt("path") == path &&
                value.opt("sha256") == digest && value.number("size") == size &&
                value.number("offset") == offset && value.flag("done") == done)
        }
        // begin 必须完整通过校验，避免根据一个无关标识删除别的传输。
        ack(begin, 0, false)
        var canCancel = true
        try {
            DataInputStream(file.inputStream()).use { input ->
                var offset = 0L
                while (offset < size) {
                    checkLive()
                    val bytes = ByteArray(minOf(chunk.toLong(), size - offset).toInt())
                    input.readFully(bytes)
                    val data = Base64.getEncoder().encodeToString(bytes)
                    // 兼容将所有斜杠转义的 JSON 编码器，给 128 KiB 的信封预留 2 KiB。
                    val parts = if (data.length + data.count { it == '/' } > 126 * 1024) {
                        val middle = bytes.size / 2
                        listOf(bytes.copyOfRange(0, middle), bytes.copyOfRange(middle, bytes.size))
                            .map { it.size to Base64.getEncoder().encodeToString(it) }
                    } else listOf(bytes.size to data)
                    for ((count, encoded) in parts) {
                        val next = offset + count
                        val reply = try {
                            rpc("upload.chunk", args().put("offset", offset).put("data", encoded))
                        } catch (e: HostFailure) {
                            // 分块响应丢失时只查原上传。只有下一偏移、路径和摘要完全对应才继续。
                            if (e.code != "offline") throw e
                            rpc("upload.status", args())
                        }
                        ack(reply, next, false)
                        offset = next
                        report(FileProgress(FilePhase.UPLOAD, offset, size))
                    }
                }
            }
            report(FileProgress(FilePhase.COMMIT, size, size))
            checkLive()
            canCancel = false
            try {
                ack(rpc("upload.finish", args()), size, true)
            } catch (e: HostFailure) {
                if (e.code in setOf("forbidden", "conflict", "unsupported", "capacity", "not_found")) {
                    canCancel = true
                    throw e
                }
                // 只在原连接上补查一次只读回执。不能因应答丢失重发写入，亦不能声称已取消。
                if (e.code in setOf("offline", "unavailable", "internal") && live()) {
                    try {
                        ack(rpc("upload.status", args()), size, true)
                        return
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // 仍无法确认时让用户刷新电脑目录核对。
                    }
                }
                throw DesktopFileUnconfirmed()
            }
        } finally {
            if (canCancel) withContext(NonCancellable) {
                withTimeoutOrNull(2500L) {
                    runCatching {
                        if (cleanupAllowed()) {
                            val request = HostCall("files.upload.cancel", args().put("workspaceId", workspace))
                            validHost(call(request).flag("cancelled"))
                        }
                    }
                }
            }
        }
    }
}
