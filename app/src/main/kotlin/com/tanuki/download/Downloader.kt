package com.tanuki.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Base64

private const val MAX_REDIRECTS = 5
private const val BUFFER_SIZE = 65536
private const val DISK_RESERVE = 64L * 1024 * 1024
private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private val SHA256_HEX = Regex("[0-9a-f]{64}")
private val SHA512_INTEGRITY = Regex("sha512-[A-Za-z0-9+/]{86}==")
private val CONTENT_RANGE = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$")
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private val ALLOWED_HOSTS = setOf(
    "nodejs.org", "cdimage.ubuntu.com", "registry.npmjs.org", "registry.npmmirror.com",
    "npmmirror.com", "cdn.npmmirror.com", "repo.huaweicloud.com", "mirrors.huaweicloud.com",
    "mirrors.tuna.tsinghua.edu.cn", "mirrors4.tuna.tsinghua.edu.cn", "mirrors6.tuna.tsinghua.edu.cn",
    "mirrors.ustc.edu.cn", "mirrors.nju.edu.cn", "mirror.nju.edu.cn", "mirror.lzu.edu.cn",
    "mirrors.bfsu.edu.cn", "mirrors.aliyun.com", "mirrors.cloud.tencent.com", "mirrors.sjtug.sjtu.edu.cn"
)

class DownloadHttpException(val status: Int, host: String) : IllegalStateException(
    when {
        status == 404 || status == 410 -> "下载失败 HTTP $status: $host（文件未同步或已删除）"
        status == 429 -> "下载失败 HTTP 429: $host（请求过于频繁，已指数退避）"
        status in 500..599 -> "下载失败 HTTP $status: $host（服务端暂时不可用，已指数退避）"
        status == 403 -> "下载失败 HTTP 403: $host（源拒绝访问）"
        else -> "下载失败 HTTP $status: $host"
    }
)
class DownloadLimitException : IllegalStateException("下载内容超过安全大小限制")

/**
 * Downloads one already-chosen URL over HTTPS. Mirror selection and fallback stay with the caller:
 * this class only fetches the URL it is given, follows at most [MAX_REDIRECTS] redirects inside
 * [ALLOWED_HOSTS], resumes only on a matching `Content-Range`, and commits nothing before the
 * length and digest checks pass.
 */
class Downloader private constructor(
    private val connection: (URL) -> HttpURLConnection,
    private val progress: (Long, Long) -> Unit,
    private val allowedHosts: Set<String>,
    private val retryDelay: suspend (Int) -> Unit,
    private val applicationUpdate: Boolean = false,
) {
    internal constructor(connection: (URL) -> HttpURLConnection, progress: (Long, Long) -> Unit) :
        this(connection, progress, ALLOWED_HOSTS, { delay(DownloadRetryPolicy.delayMillis(it)) })
    internal constructor(connection: (URL) -> HttpURLConnection, progress: (Long, Long) -> Unit,
                         retryDelay: suspend (Int) -> Unit) :
        this(connection, progress, ALLOWED_HOSTS, retryDelay)
    constructor(progress: (Long, Long) -> Unit) :
        this({ it.openConnection() as HttpURLConnection }, progress, ALLOWED_HOSTS,
            { delay(DownloadRetryPolicy.delayMillis(it)) })

    suspend fun fetch(url: String, target: File, sha256: String, expectedBytes: Long = -1): File {
        require(SHA256_HEX.matches(sha256)) { "SHA-256 校验值格式无效" }
        return download(url, target, DigestCheck("SHA-256", "SHA-256", hexToBytes(sha256)),
            expectedBytes.declaredSize(), keepMirror = !applicationUpdate && expectedBytes > 0,
            apkSource = if (applicationUpdate) applicationSource(url, sha256, expectedBytes) else null)
    }

    /** Strict npm SRI: exactly `sha512-<base64>` decoding to 64 bytes; weak or mixed algorithms are rejected. */
    suspend fun fetchIntegrity(url: String, target: File, integrity: String, expectedBytes: Long = -1,
                               maxBytes: Long = Long.MAX_VALUE): File =
        download(url, target, DigestCheck("SHA-512", "SHA-512", sha512Integrity(integrity)), expectedBytes.declaredSize(), maxBytes)

    private suspend fun download(url: String, target: File, check: DigestCheck, expected: Long?,
                                 maxBytes: Long = Long.MAX_VALUE, keepMirror: Boolean = false,
                                 apkSource: String? = null): File {
        currentCoroutineContext().ensureActive()
        require(maxBytes > 0)
        if (expected != null && expected > maxBytes) throw DownloadLimitException()
        val parent = target.absoluteFile.parentFile ?: throw IllegalStateException("下载目标路径无效")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IllegalStateException("无法创建下载目录")
        parse(url, "下载地址无效")
        val cache = Cache(target, expected, maxBytes, keepMirror, progress)
        if (cache.recover(check)) return target
        val slots = cache.slots
        val sourceIdentity = apkSource ?: sourceKey(url)
        val slot = if (keepMirror) selectPartial(slots, sourceIdentity, checkNotNull(expected)) else slots.first()
        val part = slot.part
        val validator = slot.validator
        val source = slot.source
        fun sameSource() = slot.sourceId() == sourceIdentity
        var attempt = 0
        while (true) {
            attempt++
            currentCoroutineContext().ensureActive()
            denySymlinks(target, part, validator, source)
            // 另一镜像拿到有效响应之前，保留旧分片及其原始来源，但不发送旧站的续传请求头。
            val resume = if (sameSource() && part.length() <= maxBytes && (expected == null || part.length() < expected))
                resumePoint(part, validator) else ResumePoint(0L, null)
            val outcome = try {
                attemptOnce(url, part, validator, resume, expected, maxBytes) {
                    denySymlinks(source)
                    source.writeText(sourceIdentity)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (tooLarge: DownloadLimitException) {
                if (sameSource()) { part.delete(); validator.delete() }
                throw tooLarge
            } catch (http: DownloadHttpException) {
                // 404/410 立即交给上层换源；429/5xx 在本层先做两次指数退避。
                if (attempt < DownloadRetryPolicy.MAX_ATTEMPTS && DownloadRetryPolicy.retryable(http.status)) {
                    retryDelay(attempt)
                    continue
                }
                throw http
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                // Keep the partial file plus ETag so the next attempt can resume.
                if (attempt >= DownloadRetryPolicy.MAX_ATTEMPTS) {
                    // 上游异常文本可能带完整重定向地址。只反馈可操作的错误类别。
                    val reason = when (error) {
                        is java.net.SocketTimeoutException -> "下载超时"
                        is java.net.UnknownHostException -> "无法解析下载源"
                        is javax.net.ssl.SSLException -> "安全连接失败"
                        else -> "网络或存储异常"
                    }
                    throw IOException("下载中断（已重试 ${DownloadRetryPolicy.MAX_ATTEMPTS - 1} 次）：$reason，请检查网络或切换下载源")
                }
                retryDelay(attempt)
                continue
            }
            if (outcome is Outcome.Restart) {
                if (attempt >= DownloadRetryPolicy.MAX_ATTEMPTS) throw IllegalStateException("续传失败，请重试")
                continue
            }
            val written = (outcome as Outcome.Written).length
            denySymlinks(target, part, validator, source)
            if (part.length() != written) { part.delete(); validator.delete(); throw IllegalStateException("下载内容长度不一致") }
            if (expected != null && written != expected) { part.delete(); validator.delete(); throw IllegalStateException("下载内容长度与声明不一致") }
            if (!check.verify(part)) { part.delete(); validator.delete(); throw IllegalStateException("${check.label} 校验失败") }
            cache.commit(slot, written)
            return target
        }
    }

    /** 重试前先检查本地完整归档。只有通过摘要校验后才清理两份断点。 */
    private class Cache(
        private val target: File,
        private val expected: Long?,
        private val maxBytes: Long,
        private val keepMirror: Boolean,
        private val progress: (Long, Long) -> Unit,
    ) {
        val slots = partials(target, keepMirror)

        suspend fun recover(check: DigestCheck): Boolean {
            currentCoroutineContext().ensureActive()
            denySymlinks(target)
            if (target.exists() && !target.isFile) throw IllegalStateException("下载目标不是普通文件")
            slots.forEach { it.validate() }
            if (target.isFile && target.length() <= maxBytes && (expected == null || target.length() == expected) && check.verify(target)) {
                // 上次可能在改名之后、回收其他镜像的分片之前退出。
                if (keepMirror) cleanup()
                return true
            }
            // 归档已写完但尚未校验。即使续传标识缺失，也可以离线核验整个文件。
            for (entry in slots) {
                val retained = entry.part.length()
                if (entry.part.isFile && retained in 1..maxBytes && (expected == null || retained == expected) && check.verify(entry.part)) {
                    commit(entry, retained)
                    return true
                }
            }
            return false
        }

        suspend fun commit(slot: Partial, written: Long) {
            currentCoroutineContext().ensureActive()
            denySymlinks(target)
            slots.forEach { it.validate() }
            val part = slot.part
            check(part.length() == written) { "下载内容长度不一致" }
            // 哈希通过后才把临时文件原子提交为目标；失败不会留下半个“已下载”文件。
            try { Files.move(part.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(part.toPath(), target.toPath(), REPLACE_EXISTING) }
            cleanup()
            progress(written, written)
        }

        private fun cleanup() {
            for (slot in slots) for (file in listOf(slot.part, slot.validator, slot.source)) {
                if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) file.delete()
            }
        }
    }

    private suspend fun attemptOnce(url: String, part: File, validator: File, resume: ResumePoint, expected: Long?,
                                    maxBytes: Long, recordSource: () -> Unit): Outcome {
        fun discardResume(): Outcome.Restart {
            if (resume.offset > 0) { part.delete(); validator.delete() }
            return Outcome.Restart
        }
        val conn = open(url, resume.offset, resume.validator)
        try {
            currentCoroutineContext().ensureActive()
            val code = conn.responseCode
            if (code == HTTP_RANGE_NOT_SATISFIABLE) return discardResume()
            val etag = strongEtag(conn.getHeaderField("ETag"))
            val resumed = code == HttpURLConnection.HTTP_PARTIAL
            val start = if (resumed) resume.offset else 0L
            val total = when (code) {
                HttpURLConnection.HTTP_OK -> conn.contentLengthLong.takeIf { it >= 0 } ?: expected ?: -1L
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    if (resume.offset <= 0L || resume.validator == null || range == null ||
                        range.start != resume.offset || range.total == null || range.end + 1 != range.total) {
                        return discardResume()
                    }
                    // 部分镜像忽略 If-Range。只有同一个强 ETag 才允许追加，否则重新请求完整文件。
                    if (etag != resume.validator) return discardResume()
                    range.total
                }
                else -> throw DownloadHttpException(code, conn.url.host)
            }
            if (total > maxBytes || start > maxBytes) throw DownloadLimitException()
            if (expected != null && total >= 0 && total != expected) {
                discardResume()
                throw IllegalStateException("下载大小与声明不一致")
            }
            if (resumed && total >= 0 && start >= total) return discardResume()
            conn.inputStream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                // 有的镜像返回 200 后立即断开。先收到数据，再切换分片，避免只收到了头就丢掉原进度。
                val context = currentCoroutineContext()
                fun readChunk(done: Long): Int {
                    context.ensureActive()
                    val count = input.read(buffer)
                    context.ensureActive()
                    if (count > 0) {
                        if (count.toLong() > maxBytes - done) throw DownloadLimitException()
                        if (total >= 0 && count.toLong() > total - done) throw IllegalStateException("下载内容超出声明长度")
                        if (part.parentFile!!.usableSpace <= DISK_RESERVE) throw IllegalStateException("空间不足，下载已停止；项目不会被删除")
                    }
                    return count
                }
                var count = readChunk(start)
                if (count < 0 && (total > start || part.length() > 0)) throw IOException("下载内容不完整")
                denySymlinks(part, validator)
                RandomAccessFile(part, "rw").use { out ->
                    if (resumed) {
                        if (out.length() != start) throw IllegalStateException("续传文件长度不一致")
                    } else {
                        // 先清空旧字节，再记录来源与标识。任意一步中断都不能把旧字节标成新来源。
                        out.setLength(0)
                        recordSource()
                        if (etag != null) validator.writeText(etag) else Files.deleteIfExists(validator.toPath())
                    }
                    out.seek(start)
                    progress(start, total)
                    var done = start
                    context.ensureActive()
                    while (count >= 0) {
                        if (count > 0) {
                            out.write(buffer, 0, count)
                            done += count
                            progress(done, total)
                        }
                        count = readChunk(done)
                    }
                    out.fd.sync()
                    if (total >= 0 && done != total) throw IOException("下载内容不完整")
                    return Outcome.Written(done)
                }
            }
        } finally { conn.disconnect() }
    }

    private fun open(raw: String, offset: Long, ifRange: String?): HttpURLConnection {
        var url = parse(raw, "下载地址无效")
        var hops = 0
        while (true) {
            val conn = connection(url)
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 30000
            conn.readTimeout = 30000
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0L) {
                conn.setRequestProperty("Range", "bytes=$offset-")
                ifRange?.let { conn.setRequestProperty("If-Range", it) }
            }
            val code = try { conn.responseCode } catch (failure: IOException) { conn.disconnect(); throw failure }
            if (code !in REDIRECT_CODES) return conn
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (location.isNullOrBlank()) throw IllegalStateException("下载重定向缺少目标")
            if (hops >= MAX_REDIRECTS) throw IllegalStateException("下载重定向次数过多")
            hops++
            val next = try { URL(url, location.trim()) } catch (_: MalformedURLException) { throw IllegalStateException("下载重定向目标无效") }
            url = parse(next.toString(), "下载重定向目标无效")
        }
    }

    private fun parse(raw: String, invalid: String): URL {
        val url = try { URL(raw) } catch (_: MalformedURLException) { throw IllegalStateException(invalid) }
        if (url.protocol != "https") throw IllegalStateException("下载源必须使用 HTTPS")
        if (url.userInfo != null) throw IllegalStateException("下载源不得包含凭据")
        val host = url.host?.lowercase()
        if (host.isNullOrEmpty() || host !in allowedHosts) throw IllegalStateException("下载源不在允许列表：${host ?: "未知"}")
        if (url.port != -1 && url.port != 443) throw IllegalStateException("下载源端口不受支持：$host")
        return url
    }

    private fun resumePoint(part: File, validator: File): ResumePoint {
        if (!part.isFile || !validator.isFile) return ResumePoint(0L, null)
        val etag = readStrongEtag(validator) ?: return ResumePoint(0L, null)
        val length = part.length()
        return if (length > 0L) ResumePoint(length, etag) else ResumePoint(0L, null)
    }

    private class DigestCheck(val label: String, private val algorithm: String, private val expected: ByteArray) {
        suspend fun verify(file: File): Boolean {
            val context = currentCoroutineContext()
            val actual = digest(file, algorithm) { context.ensureActive() }
            context.ensureActive()
            return MessageDigest.isEqual(actual, expected)
        }
    }

    private sealed class Outcome {
        data class Written(val length: Long) : Outcome()
        object Restart : Outcome()
    }

    private data class ResumePoint(val offset: Long, val validator: String?)

    companion object {
        /** 基础环境安装在测速之前复用已核验的完整包，缺少完整包时保留原断点。 */
        internal suspend fun recoverArchive(target: File, sha256: String, expected: Long): Boolean {
            require(expected > 0 && SHA256_HEX.matches(sha256)) { "归档大小或 SHA-256 校验值无效" }
            return Cache(target, expected, Long.MAX_VALUE, keepMirror = true) { _, _ -> }
                .recover(DigestCheck("SHA-256", "SHA-256", hexToBytes(sha256)))
        }

        /** 完整归档先离线校验。自动选源只比较可续传的分片，下载时再核对地址、强 ETag 和 Content-Range。 */
        internal fun interruptedSource(target: File, expected: Long, urls: List<String>): String? {
            return partials(target, keepMirror = true).mapNotNull { slot ->
                val key = slot.reusableId(expected) ?: return@mapNotNull null
                val url = urls.firstOrNull { sourceKey(it) == key } ?: return@mapNotNull null
                url to slot.part.length()
            }.maxByOrNull { it.second }?.first
        }

        // 同名附件被替换时，即使服务器复用标识也不能把旧版本的字节当成当前进度。
        private fun applicationSource(url: String, sha256: String, expected: Long) =
            sourceKey("apk\n$expected\n$sha256\n$url")

        /** 仅供应用更新展示磁盘进度。完整分片仍要先校验，未完成的分片必须有强 ETag。 */
        internal suspend fun applicationBytes(target: File, url: String, sha256: String, expected: Long): Long {
            if (expected <= 0 || Files.isSymbolicLink(target.toPath())) return 0L
            val slot = Partial(target.path)
            if (!Files.isRegularFile(slot.part.toPath(), NOFOLLOW_LINKS)) return 0L
            val length = slot.part.length()
            val id = if (length == expected) slot.sourceId() else slot.reusableId(expected)
            if (id != applicationSource(url, sha256, expected)) return 0L
            if (length == expected && applicationHash(slot.part) != sha256) return 0L
            return length
        }

        internal suspend fun applicationHash(file: File): String {
            val context = currentCoroutineContext()
            return digest(file, "SHA-256") { context.ensureActive() }.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        // 应用 APK 的来源与 Ubuntu/Node/npm 完全分离，不扩大既有运行环境下载边界。
        internal fun applicationUpdates(connection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
                                        progress: (Long, Long) -> Unit): Downloader =
            Downloader(connection, progress,
                setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"),
                { delay(DownloadRetryPolicy.delayMillis(it)) }, applicationUpdate = true)
        fun hash(file: File): String = digest(file, "SHA-256").joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** 每份断点独立绑定自己的来源和强 ETag。跨镜像时只比较进度，不拼接字节。 */
private class Partial(prefix: String) {
    val part = File("$prefix.part")
    val validator = File("$prefix.etag")
    val source = File("$prefix.source")

    fun validate() {
        denySymlinks(part, validator, source)
        check(!part.exists() || part.isFile) { "下载缓存不是普通文件" }
        check(!validator.exists() || validator.isFile) { "下载校验缓存不是普通文件" }
        check(!source.exists() || source.isFile) { "下载来源缓存不是普通文件" }
    }

    fun sourceId(): String? {
        if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || source.length() != 64L) return null
        return source.readText()
    }

    fun reusableId(expected: Long): String? {
        if (!Files.isRegularFile(part.toPath(), NOFOLLOW_LINKS) || part.length() !in 1L until expected) return null
        if (!Files.isRegularFile(validator.toPath(), NOFOLLOW_LINKS) || readStrongEtag(validator) == null) return null
        return try { sourceId()?.takeIf(SHA256_HEX::matches) } catch (_: IOException) { null }
    }
}

private fun partials(target: File, keepMirror: Boolean): List<Partial> = buildList {
    add(Partial(target.path))
    if (keepMirror) add(Partial(target.path + ".fallback"))
}

/** 已知长度的基础镜像最多保留两份分片，换第三个源时复用较短或无效的那份。 */
private fun selectPartial(slots: List<Partial>, id: String, expected: Long): Partial {
    // 完整分片已在调用方验证过；还留在这里的完整文件校验失败，不算可续传进度。
    val usable = slots.associateWith { it.reusableId(expected) }
    return slots.firstOrNull { usable[it] == id }
        ?: slots.minBy { if (usable[it] == null) 0L else it.part.length() }
}

private fun sourceKey(url: String) = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it.toInt() and 255) }

private fun Long.declaredSize(): Long? = takeIf { it > 0 }

private fun digest(file: File, algorithm: String, checkActive: () -> Unit = {}): ByteArray {
    val digest = MessageDigest.getInstance(algorithm)
    file.inputStream().use { input ->
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            checkActive()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest()
}

private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { index ->
    ((Character.digit(hex[index * 2], 16) shl 4) or Character.digit(hex[index * 2 + 1], 16)).toByte()
}

private fun sha512Integrity(integrity: String): ByteArray {
    val value = integrity.trim()
    require(SHA512_INTEGRITY.matches(value)) { "仅接受 sha512-<base64> 完整性校验值" }
    val decoded = try { Base64.getDecoder().decode(value.removePrefix("sha512-")) } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("sha512 完整性校验值无效")
    }
    require(decoded.size == 64) { "sha512 完整性校验值长度无效" }
    return decoded
}

internal data class ContentRange(val start: Long, val end: Long, val total: Long?)

/** 只接受 `bytes start-end/total` 或 `bytes start-end/(star)`；边界不合法时返回 null 触发整包重下。 */
internal fun parseContentRange(raw: String?): ContentRange? {
    val match = CONTENT_RANGE.find(raw?.trim() ?: return null) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val totalText = match.groupValues[3]
    val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
    if (start < 0L || end < start) return null
    if (total != null && total <= end) return null
    return ContentRange(start, end, total)
}

private fun strongEtag(raw: String?): String? {
    val value = raw?.trim() ?: return null
    // 只接受完整、带双引号的单个强实体标识，弱标识及畸形缓存均从零开始。
    if (value.length !in 2..512 || value.first() != '"' || value.last() != '"') return null
    for (i in 1 until value.lastIndex) {
        val c = value[i].code
        if (c != 0x21 && c !in 0x23..0x7e && c !in 0x80..0xff) return null
    }
    return value
}

private fun readStrongEtag(file: File): String? = try {
    if (file.length() > 1024L) null else strongEtag(file.readText())
} catch (_: IOException) { null }

private fun denySymlinks(vararg files: File) {
    for (file in files) if (Files.isSymbolicLink(file.toPath())) throw IllegalStateException("下载路径被重定向，已停止：${file.name}")
}
