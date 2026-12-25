package com.tanuki

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.download.Downloader
import com.tanuki.download.DownloadHttpException
import com.tanuki.runtime.RuntimeManager
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest

class DownloadRecoveryTest {
    @Test fun interruptedOfficialDownloadCanBeVerifiedAfterRetry(): Unit = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"download-${System.nanoTime()}").apply { mkdirs() }
        val target = File(directory,"ubuntu.tar.gz")
        try {
            Downloader { done, _ -> if(done >= 512*1024) throw CancellationException("deliberate download interruption") }.fetch(RuntimeManager.UBUNTU_URL,target,RuntimeManager.UBUNTU_SHA)
            fail("download did not stop")
        } catch(_:CancellationException) { }
        assertFalse(target.exists())
        val retained = File(target.path+".part").length()
        assertTrue(retained >= 512*1024)
        var first:Long? = null
        Downloader { done, _ -> if(first==null)first=done }.fetch(RuntimeManager.UBUNTU_URL,target,RuntimeManager.UBUNTU_SHA)
        assertEquals(RuntimeManager.UBUNTU_SHA,Downloader.hash(target))
        Log.i("TANUKI_PROBE","DOWNLOAD_RETRY_OK retained=$retained firstRetryProgress=$first verifiedBytes=${target.length()}")
        RuntimeManager.deleteTree(directory)
    }

    /** 只把合成字节交给正式下载器，在安卓文件系统验证断点保留、来源隔离与离线提交。 */
    @Test fun fallbackOutageKeepsTheVerifiedSourceAndOfflineCompletion(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "download-fallback-").toFile()
        val target = File(directory, "node.tar.gz")
        val primary = "https://nodejs.org/dist/douya-test.tar.gz"
        val fallback = "https://repo.huaweicloud.com/nodejs/douya-test.tar.gz"
        val bytes = ByteArray(150_123) { (it % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val tag = "\"archive-v1\""
        val size = bytes.size.toLong()
        val part = File(target.path + ".part")
        val requests = mutableListOf<String>()
        fun transfer(progress: (Long, Long) -> Unit) = Downloader({ address ->
            val previous = if (address.toString() == primary) part.length() else 0L
            object : HttpURLConnection(address) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode(): Int {
                    assertEquals(if (previous > 0L) "bytes=$previous-" else null, getRequestProperty("Range"))
                    assertEquals(if (previous > 0L) tag else null, getRequestProperty("If-Range"))
                    return when {
                        address.toString() == fallback -> HTTP_NOT_FOUND
                        previous > 0L -> HTTP_PARTIAL
                        else -> HTTP_OK
                    }
                }
                override fun getHeaderField(name: String) = when (name) {
                    "ETag" -> tag
                    "Content-Range" -> "bytes $previous-${bytes.lastIndex}/$size"
                    else -> null
                }
                override fun getContentLengthLong() = size - previous
                override fun getInputStream() = bytes.inputStream(previous.toInt(), bytes.size - previous.toInt())
            }.also { requests += if (address.toString() == primary) "primary-$previous" else "fallback" }
        }, progress, retryDelay = { error("合成数据不应重试") })
        try {
            target.writeText("previous")
            val first = runCatching {
                transfer { done, _ -> if (done > 0) throw CancellationException("中断") }
                    .fetch(primary, target, sha, size)
            }.exceptionOrNull()
            assertTrue(first is CancellationException)
            val saved = part.length()
            assertTrue(saved in 1 until size)
            val rejected = runCatching {
                transfer { _, _ -> fail("不可用镜像不能接管断点") }.fetch(fallback, target, sha, size)
            }.exceptionOrNull()
            assertEquals(404, (rejected as DownloadHttpException).status)
            assertEquals(saved, part.length())
            assertEquals(primary, Downloader.interruptedSource(target, size, listOf(fallback, primary)))
            val observed = mutableListOf<Long>()
            val stopped = runCatching {
                transfer { done, _ ->
                    observed += done
                    if (done == size) throw CancellationException("校验前中断")
                }.fetch(primary, target, sha, size)
            }.exceptionOrNull()
            assertTrue(stopped is CancellationException)
            assertEquals(saved, observed.first())
            assertEquals(size, part.length())
            assertEquals("previous", target.readText())
            val offline = Downloader({ error("完整包应在本地校验") }) { _, _ -> }
            assertArrayEquals(bytes, offline.fetch(primary, target, sha, size).readBytes())
            assertEquals(listOf("primary-0", "fallback", "primary-$saved"), requests)
            for (suffix in listOf(".part", ".etag", ".source")) assertFalse(File(target.path + suffix).exists())
            Log.i("TANUKI_PROBE", "DOWNLOAD_FALLBACK_OK resumed=$saved verifiedBytes=$size")
        } finally { RuntimeManager.deleteTree(directory) }
    }
}
