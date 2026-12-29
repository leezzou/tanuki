package com.tanuki.update

import com.tanuki.download.DownloadHttpException
import com.tanuki.download.Downloader
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/** 每次下载都从已写入的首个位置重新计时，不能把旧分片大小算入本次速度。 */
internal class ApkTransferMeter {
    private var previous = -1L
    private var position = 0L
    private var started = 0L
    private var last = 0L
    private var rate = 0L

    fun sample(done: Long, now: Long): Long {
        if (previous < 0 || done <= previous || now - last !in 0 until STALE_MS) {
            position = done
            started = now
            rate = 0
        } else if (now - started >= 750L) {
            rate = (done - position) * 1_000 / (now - started)
            position = done
            started = now
        }
        previous = done
        last = now
        return rate
    }

    companion object { const val STALE_MS = 4_000L }
}

internal object ApkTransfer {
    suspend fun retained(asset: AppUpdateAsset, target: File): Long = try {
        Downloader.applicationBytes(target, asset.url, asset.sha256, asset.bytes)
    } catch (_: IOException) { 0L }
    catch (_: SecurityException) { 0L }

    /** 分片可能已改名而校验阶段仍未发布。不能只凭文件长度把旧安装包计入下载量。 */
    suspend fun pausedBytes(asset: AppUpdateAsset, target: File): Long {
        val complete = try {
            java.nio.file.Files.isRegularFile(target.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                target.length() == asset.bytes && Downloader.applicationHash(target) == asset.sha256
        } catch (_: IOException) { false }
        catch (_: SecurityException) { false }
        return if (complete) asset.bytes else retained(asset,target)
    }

    /** 暂停时在独立 I/O 协程中立即断开当前请求，不等阻塞读取超时，也不影响其他下载。 */
    suspend fun fetch(
        asset: AppUpdateAsset, target: File,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        progress: (Long, Long) -> Unit
    ): File = coroutineScope {
        val owner = currentCoroutineContext()
        val active = AtomicReference<HttpURLConnection?>()
        val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { runCatching { active.getAndSet(null)?.disconnect() } }
        }
        try {
            Downloader.applicationUpdates(connection = { url ->
                owner.ensureActive()
                open(url).also {
                    active.set(it)
                    if (!owner.isActive) {
                        runCatching { active.getAndSet(null)?.disconnect() }
                        owner.ensureActive()
                    }
                }
            }, progress = progress).fetch(asset.url, target, asset.sha256, asset.bytes)
        } finally {
            active.set(null)
            watcher.cancel()
        }
    }
}

/** 只展示这些固定原因，异常正文可能含有临时附件地址、路径或服务响应。 */
internal enum class ApkTransferIssue(val text: String) {
    MISSING("这个版本的安装包已不可用，请重新检查更新。"),
    LIMITED("下载请求过于频繁，请稍后重试。"),
    REJECTED("下载服务拒绝了请求，请重新检查更新或更换网络。"),
    SECURITY("无法建立安全连接，请检查网络和系统时间。"),
    TIMEOUT("下载超时，请检查网络后重试。"),
    NETWORK("下载连接中断，请检查网络后重试。"),
    STORAGE("存储空间不足，腾出空间后重试。"),
    FOREGROUND("更新未能开始，请保持应用在前台后重试。"),
    INTEGRITY("安装包完整性或签名校验失败，请重新检查更新。"),
    BUSY("本机任务仍在运行，结束任务后再安装。"),
    OTHER("无法完成更新，请重试或重新检查版本。");

    companion object {
        fun from(error: Exception): ApkTransferIssue {
            val reason = error.message.orEmpty()
            return when {
                error is DownloadHttpException -> when (error.status) {
                    404, 410 -> MISSING
                    403 -> REJECTED
                    429 -> LIMITED
                    else -> NETWORK
                }
                "空间不足" in reason || "ENOSPC" in reason || "No space left" in reason -> STORAGE
                error is javax.net.ssl.SSLException || "安全连接失败" in reason -> SECURITY
                error is java.net.SocketTimeoutException || "下载超时" in reason -> TIMEOUT
                error is IOException -> NETWORK
                "运行环境正在使用" in reason -> BUSY
                listOf("SHA-256", "校验", "签名", "APK", "更新文件", "下载大小", "内容长度").any { it in reason } -> INTEGRITY
                else -> OTHER
            }
        }
    }
}
