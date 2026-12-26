package com.tanuki

import com.tanuki.download.DownloadHttpException
import com.tanuki.download.Downloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 使用真实 HTTP 字节流与磁盘文件。仅在现有测试连接入口把合成地址路由到回环，不改生产信任边界。 */
class DownloadLoopbackTest {
    private val url = "https://nodejs.org/dist/douya-fixture.tar.gz"
    private val mirror = "https://repo.huaweicloud.com/nodejs/douya-fixture.tar.gz"
    private val bytes = ByteArray(8192) { (it % 251).toByte() }
    private val old = ByteArray(bytes.size) { 37 }
    private val offset = 3001
    private val tag = "\"archive-v2\""
    private val previous = "\"archive-v1\""
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private data class Reply(
        val data: ByteArray, val tag: String?, val start: Int = 0, val end: Int = data.size,
        val status: Int = if (start == 0) 200 else 206,
    )

    private data class Request(val range: String? = null, val validator: String? = null)

    private inner class Server(private val replies: List<Reply>) : Closeable {
        private val socket = ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        val seen = CopyOnWriteArrayList<Request>()
        val waits = mutableListOf<Int>()
        private val serving = FutureTask<Unit> {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: SocketException) {
                    if (socket.isClosed) break else throw e
                }
                client.use { connection ->
                    connection.soTimeout = 3_000
                    val reader = connection.getInputStream().bufferedReader(Charsets.US_ASCII)
                    check(reader.readLine().startsWith("GET /fixture "))
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: error("请求头不完整")
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    check(headers["accept-encoding"] == "identity")
                    val reply = replies[seen.size]
                    seen += Request(headers["range"], headers["if-range"])
                    // 故意只发送前缀后关闭连接。客户端需要用实际落盘长度恢复。
                    val head = buildString {
                        append("HTTP/1.1 ${reply.status} Fixture\r\nConnection: close\r\n")
                        append("Content-Length: ${reply.data.size - reply.start}\r\n")
                        if (reply.tag != null) append("ETag: ${reply.tag}\r\n")
                        if (reply.status == 206)
                            append("Content-Range: bytes ${reply.start}-${reply.data.lastIndex}/${reply.data.size}\r\n")
                        append("\r\n")
                    }
                    connection.getOutputStream().write(head.toByteArray(Charsets.US_ASCII) +
                        reply.data.copyOfRange(reply.start, reply.end))
                }
            }
        }
        init { thread(isDaemon = true, name = "douya-download-fixture") { serving.run() } }

        suspend fun fetch(target: File, source: String = url, progress: (Long, Long) -> Unit = { _, _ -> }): File =
            Downloader({ requested ->
                check(requested.toString() == source)
                URL("http://127.0.0.1:${socket.localPort}/fixture").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            }, progress, retryDelay = { waits += it }).fetch(source, target, sha, bytes.size.toLong())

        override fun close() {
            socket.close()
            serving.get(4, TimeUnit.SECONDS)
        }
    }

    private fun fixture(vararg replies: Reply, block: suspend Server.(File) -> Unit): Unit = runBlocking {
        val base = Files.createTempDirectory("douya-loopback").toFile()
        val target = File(base, "downloads/cache.tar.gz")
        try {
            Server(replies.toList()).use { server -> server.block(target) }
        } finally { base.deleteRecursively() }
    }

    private fun resumed(etag: String = tag) = Request("bytes=$offset-", etag)

    @Test(timeout = 15_000) fun truncatedResponseResumesFromTheExactDiskOffset() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, tag, start = offset),
    ) { file ->
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed()), seen)
        assertEquals(listOf(1), waits)
        for (suffix in listOf(".part", ".etag", ".source")) assertFalse(File(file.path + suffix).exists())
    }

    @Test(timeout = 15_000) fun outageExhaustsRetriesThenANewDownloaderResumes() = fixture(
        Reply(bytes, tag, end = offset), Reply(byteArrayOf(), tag, status = 503),
        Reply(byteArrayOf(), tag, status = 503), Reply(bytes, tag, start = offset),
    ) { file ->
        val failure = runCatching { fetch(file) }.exceptionOrNull()
        assertEquals(503, (failure as DownloadHttpException).status)
        assertEquals(listOf(1, 2), waits)
        assertFalse(file.exists())
        assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed(), resumed(), resumed()), seen)
    }

    @Test(timeout = 15_000) fun anOfflineFallbackMustNotDestroyAnExistingResumableArchive() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        val offline = Downloader({ throw java.io.IOException("合成离线 $mirror") }, { _, _ -> }, retryDelay = {})
        val failure = runCatching { offline.fetch(mirror, file, sha, bytes.size.toLong()) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertFalse(failure?.message.orEmpty().contains(mirror))
        assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed()), seen)
    }

    private suspend fun Server.interrupt(file: File) {
        val failure = runCatching {
            fetch(file) { done, _ -> if (done == offset.toLong()) throw CancellationException("模拟断网") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
    }

    @Test(timeout = 15_000) fun rejectedOrEmptyFallbackResponsesLeaveTheFirstMirrorResumable() {
        val missing = Reply(byteArrayOf(), null, status = 404)
        for (failed in listOf(
            listOf(missing),
            List(3) { Reply(byteArrayOf(), null, status = 416) },
            List(3) { Reply(bytes, tag, start = offset) },
            List(3) { Reply(old, previous, end = 0) },
            listOf(Reply(old.copyOf(offset), previous)),
        )) fixture(Reply(bytes, tag, end = offset), *failed.toTypedArray(), Reply(bytes, tag, start = offset)) { file ->
            interrupt(file)
            assertTrue(runCatching { fetch(file, mirror) }.isFailure)
            assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
            assertArrayEquals(bytes, fetch(file).readBytes())
            assertEquals(List(1 + failed.size) { Request() } + resumed(), seen)
        }
    }

    @Test(timeout = 15_000) fun shorterFallbackOutagePreservesTheBestCheckpointAcrossRestarts() = fixture(
        Reply(bytes, tag, end = offset), Reply(old, tag, end = 127),
        Reply(byteArrayOf(), tag, status = 503), Reply(byteArrayOf(), tag, status = 503),
        Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        val failure = runCatching { fetch(file, mirror) }.exceptionOrNull()
        assertEquals(503, (failure as DownloadHttpException).status)
        assertEquals(url, Downloader.interruptedSource(file, bytes.size.toLong(), listOf(mirror, url)))
        assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
        assertArrayEquals(bytes, fetch(file).readBytes())
        // 备用源只使用自己拿到的 127 字节。两个镜像恰好给出相同 ETag，也不能拼接。
        val retry = Request("bytes=127-", tag)
        assertEquals(listOf(Request(), Request(), retry, retry, resumed()), seen)
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
    }

    @Test(timeout = 15_000) fun longerFallbackCanSurviveAThirdSourceAndResumeIndependently() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, previous, end = 6000),
        Reply(old, null, end = 7000), Reply(bytes, previous, start = 6000),
    ) { file ->
        interrupt(file)
        val third = "https://mirrors.ustc.edu.cn/nodejs/douya-fixture.tar.gz"
        for ((source, limit) in listOf(mirror to 6000L, third to 7000L)) {
            val failure = runCatching {
                fetch(file, source) { done, _ -> if (done == limit) throw CancellationException("断流") }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(file.exists())
            assertEquals(mirror, Downloader.interruptedSource(file, bytes.size.toLong(), listOf(url, third, mirror)))
            assertTrue(file.parentFile!!.listFiles()!!.count { it.name.endsWith(".part") } <= 2)
        }
        assertArrayEquals(bytes, fetch(file, mirror).readBytes())
        assertEquals(listOf(Request(), Request(), Request(), Request("bytes=6000-", previous)), seen)
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
    }

    @Test(timeout = 15_000) fun wrongDigestFromTheFallbackMustNotLoseProgressOrReplaceTheOldCache() = fixture(
        Reply(bytes, tag, end = offset), Reply(old, previous), Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        file.writeText("上次安装")
        val failure = runCatching { fetch(file, mirror) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("SHA-256"))
        assertEquals("上次安装", file.readText())
        assertEquals(url, Downloader.interruptedSource(file, bytes.size.toLong(), listOf(mirror, url)))
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), Request(), resumed()), seen)
    }

    @Test(timeout = 15_000) fun corruptFullFallbackDoesNotOutrankAResumablePrimaryAfterRestart() = fixture(
        Reply(bytes, tag, end = offset), Reply(old, previous), Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        val size = bytes.size.toLong()
        val stop = runCatching {
            fetch(file, mirror) { done, _ -> if (done == size) throw CancellationException("校验前退出") }
        }.exceptionOrNull()
        assertTrue(stop is CancellationException)
        assertEquals(size, File(file.path + ".fallback.part").length())
        assertFalse(Downloader.recoverArchive(file, sha, size))
        val preferred = Downloader.interruptedSource(file, size, listOf(mirror, url))
        assertEquals(url, preferred)
        assertArrayEquals(bytes, fetch(file, requireNotNull(preferred)).readBytes())
        assertEquals(listOf(Request(), Request(), resumed()), seen)
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
    }

    @Test(timeout = 15_000) fun completedFallbackCommitsOfflineFromEitherSource() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, null),
    ) { file ->
        interrupt(file)
        val failure = runCatching {
            fetch(file, mirror) { done, _ -> if (done == bytes.size.toLong()) throw CancellationException("中断") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertFalse(file.exists())
        // 整包由离线校验接管，不参与断点排序。下面的离线读取仍须优先提交它。
        assertEquals(url, Downloader.interruptedSource(file, bytes.size.toLong(), listOf(url, mirror)))
        val offline = Downloader({ error("完整包应在本地校验") }) { _, _ -> }
        assertArrayEquals(bytes, offline.fetch(url, file, sha, bytes.size.toLong()).readBytes())
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
    }

    @Test(timeout = 15_000) fun redirectedFallbackFilesCannotInvalidateTheFirstCheckpoint() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        val other = File(file.parentFile, "other").apply { writeText("保留") }
        for (suffix in listOf(".part", ".etag", ".source")) {
            val link = Files.createSymbolicLink(File(file.path + ".fallback" + suffix).toPath(), other.toPath())
            val offline = Downloader({ throw AssertionError("应先拒绝重定向") }) { _, _ -> }
            val failure = runCatching { offline.fetch(mirror, file, sha, bytes.size.toLong()) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(Files.isSymbolicLink(link))
            assertEquals("保留", other.readText())
            Files.delete(link)
        }
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed()), seen)
    }

    @Test(timeout = 15_000) fun processDeathAfterCommitLeavesOnlyTheVerifiedArchiveOnReuse() {
        for (install in listOf(true, false)) fixture(Reply(bytes, tag, end = offset), Reply(bytes, previous)) { file ->
            interrupt(file)
            val failure = runCatching {
                fetch(file, mirror) { done, _ -> if (done == bytes.size.toLong()) throw CancellationException() }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            // 复现目标改名成功、清理旧分片和来源标识前进程退出。
            Files.move(File(file.path + ".fallback.part").toPath(), file.toPath())
            assertEquals(offset.toLong(), File(file.path + ".part").length())
            if (install) {
                assertTrue(Downloader.recoverArchive(file, sha, bytes.size.toLong()))
            } else {
                val offline = Downloader({ error("缓存命中时不应联网") }) { _, _ -> }
                assertEquals(file, offline.fetch(url, file, sha, bytes.size.toLong()))
            }
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
        }
    }

    @Test(timeout = 15_000) fun anUnverifiedTargetKeepsBothCheckpointsUntilResumeSucceeds() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, previous, end = 1500), Reply(bytes, tag, start = offset),
    ) { file ->
        interrupt(file)
        val stop = runCatching {
            fetch(file, mirror) { done, _ -> if (done == 1500L) throw CancellationException() }
        }.exceptionOrNull()
        assertTrue(stop is CancellationException)
        file.writeBytes(old)
        assertFalse(Downloader.recoverArchive(file, sha, bytes.size.toLong()))
        assertEquals(offset.toLong(), File(file.path + ".part").length())
        assertEquals(1500L, File(file.path + ".fallback.part").length())
        assertArrayEquals(old, file.readBytes())
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), Request(), resumed()), seen)
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
    }

    @Test(timeout = 15_000) fun aCompleteOrphanedFallbackNeedsNoSourceOrSpeedSample() = fixture { file ->
        file.parentFile!!.mkdirs()
        file.writeBytes(old)
        File(file.path + ".part").writeBytes(old.copyOf(offset))
        File(file.path + ".fallback.part").writeBytes(bytes)
        assertTrue(Downloader.recoverArchive(file, sha, bytes.size.toLong()))
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(listOf(file), file.parentFile!!.listFiles()!!.toList())
        assertTrue(seen.isEmpty())
    }

    @Test(timeout = 15_000) fun automaticSelectionOnlyPrefersReusableBytesFromAKnownSource() =
        fixture(Reply(bytes, tag, end = offset)) { file ->
            interrupt(file)
            fun preferred() = Downloader.interruptedSource(file, bytes.size.toLong(), listOf(mirror, url))
            assertEquals(url, preferred())
            assertNull(Downloader.interruptedSource(file, bytes.size.toLong(), listOf(mirror)))
            assertNull(Downloader.interruptedSource(file, offset - 1L, listOf(url)))
            assertNull(Downloader.interruptedSource(file, offset.toLong(), listOf(url)))
            val verifier = File(file.path + ".etag")
            verifier.writeText("W/$tag")
            assertNull(preferred())
            verifier.delete()
            assertNull(preferred())
            val external = File(file.parentFile, "fixture").apply { writeText(tag) }
            Files.createSymbolicLink(verifier.toPath(), external.toPath())
            assertNull(preferred())
            assertTrue(runCatching { fetch(file) }.exceptionOrNull() is IllegalStateException)
            assertEquals(tag, external.readText())
        }

    @Test(timeout = 15_000) fun switchingToAHealthyMirrorNeverAppendsEvenWithAnIdenticalValidator() =
        fixture(Reply(old, tag, end = offset), Reply(bytes, tag, end = offset), Reply(bytes, tag, start = offset)) { file ->
            assertTrue(runCatching {
                fetch(file) { done, _ -> if (done == offset.toLong()) throw CancellationException("暂停") }
            }.exceptionOrNull() is CancellationException)
            assertArrayEquals(bytes, fetch(file, mirror).readBytes())
            assertEquals(listOf(Request(), Request(), resumed()), seen)
        }

    @Test(timeout = 15_000) fun cancellationJustBeforeHashingCanFinishOfflineWithTheExpectedLengthAndDigest() =
        fixture(Reply(bytes, tag)) { file ->
            val failure = runCatching {
                fetch(file) { done, _ -> if (done == bytes.size.toLong()) throw CancellationException("暂停") }
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(file.exists())
            val offline = Downloader({ error("已下载完整归档，应在本地校验") }) { _, _ -> }
            assertArrayEquals(bytes, offline.fetch(url, file, sha, bytes.size.toLong()).readBytes())
            assertEquals(listOf(Request()), seen)
            for (suffix in listOf(".part", ".etag", ".source")) assertFalse(File(file.path + suffix).exists())
        }

    @Test(timeout = 15_000) fun aVerifiedPartialWithoutDeclaredLengthStillFinishesOffline() = fixture { file ->
        file.parentFile!!.mkdirs()
        File(file.path + ".part").writeBytes(bytes)
        val offline = Downloader({ error("匹配已知摘要时无需联网") }) { _, _ -> }
        assertArrayEquals(bytes, offline.fetch(url, file, sha).readBytes())
        assertTrue(seen.isEmpty())
    }

    @Test(timeout = 15_000) fun wrongDigestOnAnExistingFullLengthPartialCannotReplaceThePreviousArchive() =
        fixture(Reply(bytes, tag)) { file ->
            file.parentFile!!.mkdirs()
            file.writeText("上次安装")
            File(file.path + ".part").writeBytes(old)
            val offline = Downloader({ throw java.io.IOException("合成离线") }, { _, _ -> }, retryDelay = {})
            assertTrue(runCatching { offline.fetch(url, file, sha, bytes.size.toLong()) }.isFailure)
            assertEquals("上次安装", file.readText())
            assertArrayEquals(bytes, fetch(file).readBytes())
            assertEquals(listOf(Request()), seen)
        }

    @Test(timeout = 15_000) fun malformedValidatorNeverBecomesAnIfRangeHeader() =
        fixture(Reply(old, "unquoted", end = offset), Reply(bytes, tag)) { file ->
            assertArrayEquals(bytes, fetch(file).readBytes())
            assertEquals(listOf(Request(), Request()), seen)
        }

    @Test(timeout = 15_000) fun ignoredRangeRestartsWithTheEntireNewRepresentation() = fixture(
        Reply(old, previous, end = offset), Reply(bytes, tag),
    ) { file ->
        val starts = mutableListOf<Long>()
        val result = fetch(file) { done, _ -> if (done == 0L) starts += done }
        assertEquals(listOf(0L, 0L), starts)
        assertArrayEquals(bytes, result.readBytes())
        assertEquals(listOf(Request(), resumed(previous)), seen)
    }

    @Test(timeout = 15_000) fun ignoredRangeCannotRelabelOlderBytesIfCancelledAtRestart() = fixture(
        Reply(old, previous, end = offset), Reply(bytes, tag), Reply(bytes, tag),
    ) { file ->
        var starts = 0
        val stopped = runCatching {
            fetch(file) { done, _ ->
                if (done == 0L && ++starts == 2) throw CancellationException("取消全量重试")
            }
        }.exceptionOrNull()
        assertTrue(stopped is CancellationException)
        assertFalse(file.exists())
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed(previous), Request()), seen)
    }

    @Test(timeout = 15_000) fun changedOrWeakValidatorsOnPartialResponsesForceANewDownload() {
        for (replacement in listOf(tag, "W/$previous", "invalid", null)) fixture(
            Reply(old, previous, end = offset), Reply(bytes, replacement, start = offset), Reply(bytes, tag),
        ) { file ->
            assertArrayEquals(bytes, fetch(file).readBytes())
            assertEquals(listOf(Request(), resumed(previous), Request()), seen)
        }
    }

    @Test(timeout = 15_000) fun cancelledJobRetainsResumableBytesAndTheExistingCache() = fixture(
        Reply(bytes, tag, end = offset), Reply(bytes, tag, start = offset),
    ) { file ->
        file.parentFile!!.mkdirs()
        file.writeBytes(old)
        kotlinx.coroutines.coroutineScope {
            val job = launch {
                val owner = coroutineContext.job
                fetch(file) { done, _ -> if (done == offset.toLong()) owner.cancel() }
            }
            job.join()
            assertTrue(job.isCancelled)
        }
        assertArrayEquals(old, file.readBytes())
        assertArrayEquals(bytes.copyOf(offset), File(file.path + ".part").readBytes())
        assertEquals(1, seen.size)
        assertArrayEquals(bytes, fetch(file).readBytes())
        assertEquals(listOf(Request(), resumed()), seen)
    }

    @Test(timeout = 15_000) fun cancelledInstallCannotAdvanceFromAVerifiedCache() = fixture { file ->
        file.parentFile!!.mkdirs()
        file.writeBytes(bytes)
        var advanced = false
        kotlinx.coroutines.coroutineScope {
            launch {
                coroutineContext.job.cancel()
                fetch(file)
                advanced = true
            }.join()
        }
        assertFalse(advanced)
        assertTrue(seen.isEmpty())
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test(timeout = 15_000) fun wrongDigestDoesNotReplaceThePreviousArchive() =
        fixture(Reply(old, previous)) { file ->
            file.parentFile!!.mkdirs()
            file.writeText("prior fixture")
            val failure = runCatching { fetch(file) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("SHA-256"))
            assertEquals("prior fixture", file.readText())
            assertFalse(File(file.path + ".part").exists())
            assertFalse(File(file.path + ".etag").exists())
            assertEquals(listOf(Request()), seen)
        }
}
