package com.tanuki

import com.tanuki.ui.ApplicationUpdatePresentation
import com.tanuki.update.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 全部连接由测试提供，只读写合成临时文件，不请求发布服务或系统安装器。 */
class ApkTransferTest {
    private val bytes = ByteArray(160_000) { (it % 249).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val asset = AppUpdateAsset("com.test.app", "0.1.73", 78, 26, "sample.apk", sha,
        bytes.size.toLong(), "c".repeat(64), "https://github.com/leezzou/tanuki/releases/download/v0.1.73/sample.apk")

    private fun fixture(block: suspend CoroutineScope.(File) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("douya-apk").toFile()
        try { block(File(dir, "update.apk")) } finally { dir.deleteRecursively() }
    }

    private open inner class Response(url: URL, val tag: String? = "\"ok\"") : HttpURLConnection(url) {
        private val start get() = getRequestProperty("Range")?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = if (start > 0) 206 else 200
        override fun getContentLengthLong() = bytes.size.toLong() - start
        override fun getHeaderField(name: String?) = when (name) {
            "Content-Range" -> "bytes " + start + "-" + (bytes.lastIndex) + "/" + bytes.size
            "ETag" -> tag
            else -> null
        }
        override fun getInputStream() = bytes.inputStream(start, bytes.size - start)
    }

    private suspend fun pause(file: File, etag: String? = "\"ok\"") {
        try {
            ApkTransfer.fetch(asset, file, { Response(it, etag) }) { done, _ ->
                if (done > 0) throw CancellationException("暂停")
            }
            fail()
        } catch (_: CancellationException) { }
    }

    @Test fun 完整文件改名后立即暂停须重新核对摘要再显示下载量() = fixture { file ->
        ApkTransfer.fetch(asset, file, { Response(it) }) { _,_ -> }
        assertEquals(0L, ApkTransfer.retained(asset,file))
        assertEquals(asset.bytes, ApkTransfer.pausedBytes(asset,file))
        assertEquals(0L, ApkTransfer.pausedBytes(asset.copy(bytes = asset.bytes + 1),file))
        assertEquals(0L, ApkTransfer.pausedBytes(asset.copy(sha256 = "a".repeat(64)),file))
        val alt = File(file.parentFile,"linked.apk")
        Files.createSymbolicLink(alt.toPath(),file.toPath())
        assertEquals(0L, ApkTransfer.pausedBytes(asset,alt))
        file.writeBytes(ByteArray(bytes.size))
        assertEquals(0L, ApkTransfer.pausedBytes(asset,file))
        file.delete()
        pause(file)
        val partial = ApkTransfer.pausedBytes(asset,file)
        assertTrue(partial in 1 until asset.bytes)
        assertEquals(ApkTransfer.retained(asset,file),partial)
    }

    @Test fun 暂停与重建只复用同一来源大小哈希和强标识的真实已写字节() = fixture { file ->
        pause(file)
        val partial = ApkTransfer.retained(asset, file)
        assertEquals(File(file.path + ".part").length(), partial)
        assertTrue(partial in 1 until asset.bytes)
        assertEquals(0L, ApkTransfer.retained(asset.copy(sha256 = "a".repeat(64)), file))
        assertEquals(0L, ApkTransfer.retained(asset.copy(bytes = asset.bytes + 1), file))
        assertEquals(0L, ApkTransfer.retained(asset.copy(url = asset.url.replace(".73/", ".74/")), file))
        lateinit var next: Response
        val seen = mutableListOf<Long>()
        ApkTransfer.fetch(asset, file, { Response(it).also { row -> next = row } }) { n, _ -> seen.add(n) }
        assertEquals("bytes=" + partial + "-", next.getRequestProperty("Range"))
        assertEquals("\"ok\"", next.getRequestProperty("If-Range"))
        assertEquals(partial, seen.first())
        assertEquals(0L, ApkTransfer.retained(asset, file))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun 弱标识不承诺保留进度且重新请求不附带旧范围() = fixture { file ->
        pause(file, "W/\"weak\"")
        assertEquals(0L, ApkTransfer.retained(asset, file))
        lateinit var next: Response
        ApkTransfer.fetch(asset, file, { Response(it).also { row -> next = row } }) { _, _ -> }
        assertNull(next.getRequestProperty("Range"))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun 连接失败保留分片且损坏的续传结果不能提交() = fixture { file ->
        pause(file)
        val retained = ApkTransfer.retained(asset, file)
        check(retained > 0)
        try {
            ApkTransfer.fetch(asset, file, { url -> object : Response(url) {
                override fun getResponseCode() = 403
            } }) { _, _ -> }
            fail()
        } catch (_: com.tanuki.download.DownloadHttpException) { }
        assertEquals(retained, ApkTransfer.retained(asset, file))
        java.io.RandomAccessFile(File(file.path + ".part"), "rw").use { it.write(91) }
        try {
            ApkTransfer.fetch(asset, file, { Response(it) }) { _, _ -> }
            fail()
        } catch (e: IllegalStateException) { assertTrue(e.message.orEmpty().contains("SHA-256")) }
        assertFalse(file.exists())
        assertEquals(0L, ApkTransfer.retained(asset, file))
    }

    @Test fun 暂停能够断开阻塞中的更新请求且不清除之前的断点() = fixture { file ->
        pause(file)
        val saved = ApkTransfer.retained(asset, file)
        val waiting = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val task = launch(Dispatchers.IO) {
            ApkTransfer.fetch(asset, file, { url -> object : Response(url) {
                override fun getResponseCode(): Int {
                    waiting.countDown()
                    if (!closed.await(4, TimeUnit.SECONDS)) error("更新请求未停止")
                    throw SocketException()
                }
                override fun disconnect() { closed.countDown() }
            } }) { _, _ -> }
        }
        assertTrue(waiting.await(2, TimeUnit.SECONDS))
        withTimeout(2_000) { task.cancelAndJoin() }
        assertEquals(0L, closed.count)
        assertEquals(saved, ApkTransfer.retained(asset, file))
    }

    @Test fun 已写完整但尚未校验的分片离线恢复时仍要校验摘要() = fixture { file ->
        try {
            ApkTransfer.fetch(asset, file, { Response(it) }) { n, total ->
                if (n == total) throw CancellationException()
            }
        } catch (_: CancellationException) { }
        assertEquals(asset.bytes, ApkTransfer.retained(asset, file))
        assertFalse(file.exists())
        ApkTransfer.fetch(asset, file, { error("不应联网") }) { _, _ -> }
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun 速度只计算本次已写增量且暂停停顿和回退不沿用旧速度() {
        val meter = ApkTransferMeter()
        assertEquals(0L, meter.sample(60_000, 1_000))
        assertEquals(0L, meter.sample(61_000, 1_015))
        assertEquals(2_048L, meter.sample(62_048, 2_000))
        val state = AppUpdateState(AppUpdatePhase.DOWNLOADING, received = 62_048, total = asset.bytes,
            bytesPerSecond = 2_048, lastByteAt = 2_000, startedAt = 1_000)
        val current = requireNotNull(ApplicationUpdatePresentation.progress(state, 2_000))
        assertTrue(current.amount.contains("38%"))
        assertTrue(current.detail.contains("2.0 KiB/s") && current.detail.contains("约 48 秒"))
        assertFalse(requireNotNull(ApplicationUpdatePresentation.progress(state, 8_000)).detail.contains("/s"))
        assertFalse(requireNotNull(ApplicationUpdatePresentation.progress(state.copy(phase = AppUpdatePhase.CANCELLED), 2_100)).detail.contains("/s"))
        assertEquals(0L, meter.sample(63_000, 9_000))
        assertEquals(0L, meter.sample(0, 10_000))
        val almost = requireNotNull(ApplicationUpdatePresentation.progress(state.copy(total = 268_435_456,
            received = 268_435_455), 2_000))
        assertTrue(almost.amount.startsWith("99%") && almost.fraction < 1f)
        assertNull(ApplicationUpdatePresentation.progress(state.copy(total = 0), 2_000))
    }

    @Test fun 刷新错误按固定类别提示不泄漏服务返回和地址() {
        val privateText = "https://example.invalid/?synthetic=not-for-display"
        val inputs = listOf(java.net.UnknownHostException(privateText), java.net.SocketTimeoutException(privateText),
            javax.net.ssl.SSLException(privateText), UpdateHttpError(429), IllegalStateException(privateText))
        val labels = inputs.map(ApkReleaseLookup::failureMessage)
        assertEquals(inputs.size, labels.toSet().size)
        assertFalse(labels.any { it.contains("synthetic") })
    }

    @Test fun 刷新入口在启动请求前发出一次状态且同一请求只执行一次() = runBlocking {
        val refresh = ApkRefresh(this)
        var starts = 0
        var launches = 0
        val done = CompletableDeferred<Unit>()
        val watchers = List(3) {
            async(start = CoroutineStart.UNDISPATCHED) {
                refresh.run(onStart = { starts++ }) {
                    launches++
                    done.await()
                    ApkUpdateCheckState()
                }
            }
        }
        assertEquals(1, starts)
        assertEquals(0, launches)
        done.complete(Unit)
        watchers.awaitAll()
        assertEquals(1, launches)
        refresh.run(onStart = { starts++ }) { ApkUpdateCheckState() }
        assertEquals(2, starts)
    }

    @Test fun 读取旧快照时不展示原始错误且已知版本仍可继续下载() {
        val previous = ApkUpdateCheckState(status = UpdateCheckStatus.FAILED, lastError = "old/private",
            available = true, candidate = asset, latestCode = asset.versionCode)
        assertFalse(ApplicationUpdatePresentation.checkError(previous).contains("private"))
        val state = AppUpdateState(AppUpdatePhase.CANCELLED, candidate = asset, received = 1, total = asset.bytes)
        assertEquals(state, ApplicationUpdatePresentation.resolve(state, previous))
        assertEquals(state, ApplicationUpdatePresentation.resolve(state, previous.copy(status = UpdateCheckStatus.CHECKING)))
        val failure = AppUpdateFailure.from(state.copy(phase = AppUpdatePhase.FAILED,
            message = ApkTransferIssue.NETWORK.text))!!
        assertEquals("继续下载", failure.primaryAction.label)
        assertEquals(ApkTransferIssue.NETWORK.text, failure.reason)
    }

    @Test fun 不支持范围时收到新数据后才重置续传进度() = fixture { file ->
        pause(file)
        val retained = ApkTransfer.retained(asset, file)
        val seen = mutableListOf<Long>()
        ApkTransfer.fetch(asset, file, { url -> object : Response(url) {
            override fun getResponseCode(): Int {
                assertEquals("bytes=" + retained + "-", getRequestProperty("Range"))
                return 200
            }
            override fun getContentLengthLong() = bytes.size.toLong()
            override fun getInputStream() = bytes.inputStream()
        } }) { n, _ -> seen.add(n) }
        assertEquals(0L, seen.first())
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun 中断未完成的整包受损或缓存路径异常时不展示虚假进度() = fixture { file ->
        try {
            ApkTransfer.fetch(asset, file, { Response(it) }) { n, total ->
                if (n == total) throw CancellationException()
            }
        } catch (_: CancellationException) { }
        val part = File(file.path + ".part")
        java.io.RandomAccessFile(part, "rw").use { it.write(55) }
        assertEquals(0L, ApkTransfer.retained(asset, file))
        part.delete()
        val other = File(file.parent, "other").apply { writeBytes(bytes) }
        Files.createSymbolicLink(part.toPath(), other.toPath())
        assertEquals(0L, ApkTransfer.retained(asset, file))
        assertArrayEquals(bytes, other.readBytes())
    }
}
