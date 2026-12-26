package com.tanuki

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.download.DownloadHttpException
import com.tanuki.download.Downloader
import com.tanuki.runtime.Paths
import com.tanuki.runtime.RuntimeCatalog
import com.tanuki.runtime.RuntimeComponent
import com.tanuki.runtime.RuntimeSourceChoices
import com.tanuki.runtime.baseFingerprint
import com.tanuki.runtime.resumeUbuntuBase
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只使用临时文件和回环 HTTP。没有真实镜像、账号、DSH 或安装动作。 */
class InstallRecoveryDeviceTest {
    private fun isolated(block: suspend (Paths) -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val flag = InstrumentationRegistry.getArguments().getString("douyaFixture")
        assumeTrue("需显式指定隔离夹具", flag == "isolated")
        val host = InstrumentationRegistry.getInstrumentation().targetContext
        check(benchmarkDevice(flag, host.packageName, host.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull())) { "仅允许专用 ARM64 测试模拟器" }
        val root = Files.createTempDirectory(host.cacheDir.toPath(), "install-recovery-").toFile()
        try {
            val paths = Paths(object : ContextWrapper(host) { override fun getFilesDir() = root })
            block(paths)
            assertFalse(File(paths.state, "installed.json").exists())
            assertTrue(paths.engines.list()!!.isEmpty())
        } finally { check(root.deleteRecursively()) }
    }

    @Test fun interruptedUbuntuCommitNeverClaimsACompleteEnvironment() = isolated { paths ->
        val marker = RuntimeCatalog.ubuntu.first().let { "${it.version} ${it.sha256}" }
        val free = 700L * 1024 * 1024
        val pending = File(paths.root, ".base-uncommitted")
        val verified = File(paths.root, ".base-verified")
        check(paths.root.mkdir())
        pending.writeText(marker)
        val aborted = runCatching { resumeUbuntuBase(paths.root, free) { throw CancellationException() } }
        assertTrue(aborted.exceptionOrNull() is CancellationException)
        assertFalse(verified.exists())
        assertEquals(marker, pending.readText())
        assertTrue(resumeUbuntuBase(paths.root, free) {})
        assertFalse(pending.exists())
        assertEquals(marker, verified.readText())
        assertTrue(resumeUbuntuBase(paths.root, free) { fail("不应重复提交") })
        assertNull(baseFingerprint(paths.root, paths.node, marker, "fixture", "fixture", 1))
    }

    @Test fun truncatedFallbackKeepsThePrimaryRangeOnAndroid() = isolated { paths ->
        val primary = "https://nodejs.org/dist/fixture.tar.gz"
        val mirror = "https://repo.huaweicloud.com/nodejs/fixture.tar.gz"
        val payload = ByteArray(196_721) { (it % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it.toInt() and 255) }
        val file = File(paths.downloads, "fixture.tar.gz")
        val size = payload.size.toLong()
        val saved = 98_321
        val tag = "\"same-etag\""
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val socket = ServerSocket(0, 4, loopback)
        val requests = listOf(0 to saved, 0 to 451, 451 to 2048, 2048 to 0, saved to payload.size)
        // 两个地址均仅路由至此回环对端。备用源先短传两次，再拒绝重试。
        val serve = FutureTask<Unit> {
            for ((start, end) in requests) {
                val peer = try { socket.accept() } catch (error: SocketException) {
                    if (socket.isClosed) break else throw error
                }
                peer.use {
                    peer.soTimeout = 5_000
                    val reader = peer.getInputStream().bufferedReader(Charsets.US_ASCII)
                    check(reader.readLine().startsWith("GET /fixture "))
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = checkNotNull(reader.readLine())
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    assertEquals(if (start > 0) "bytes=$start-" else null, headers["range"])
                    assertEquals(if (start > 0) tag else null, headers["if-range"])
                    val code = when { end == 0 -> 404; start == 0 -> 200; else -> 206 }
                    val response = buildString {
                        append("HTTP/1.1 $code Fixture\r\nConnection: close\r\nETag: $tag\r\n")
                        if (code == 206) append("Content-Range: bytes $start-${payload.lastIndex}/$size\r\n")
                        append("Content-Length: ${if (code == 404) 0 else size - start}\r\n\r\n")
                    }
                    val output = peer.getOutputStream()
                    output.write(response.toByteArray(Charsets.US_ASCII))
                    if (end > start) output.write(payload, start, end - start)
                }
            }
        }
        thread(name = "douya-install-loopback", isDaemon = true) { socket.use { serve.run() } }
        try {
            val attempts = mutableListOf<String>()
            suspend fun fetch(source: String, interrupt: Boolean = false) = Downloader({ address ->
                check(address.toString() == source)
                attempts += source
                URL("http://127.0.0.1:${socket.localPort}/fixture").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            }, { _, _ -> }, retryDelay = { if (interrupt) throw CancellationException() }).fetch(source, file, sha, size)
            val first = runCatching { fetch(primary, interrupt = true) }
            assertTrue(first.exceptionOrNull() is CancellationException)
            val component = RuntimeComponent.NODE
            val choices = RuntimeSourceChoices(paths)
            choices.select(component, "huawei")
            val selected = choices.choice(component)
            val rejected = runCatching { fetch(mirror) }.exceptionOrNull()
            assertEquals(404, (rejected as DownloadHttpException).status)
            assertFalse(file.exists())
            assertEquals(primary, Downloader.interruptedSource(file, size, listOf(mirror, primary)))
            // 模拟备用镜像在写满后、核验前中断。错误整包不能盖过主源的有效断点。
            val fallback = File(file.path + ".fallback.part")
            assertEquals(2048L, fallback.length())
            fallback.writeBytes(payload.copyOf().apply { this[lastIndex] = -1 })
            assertFalse(Downloader.recoverArchive(file, sha, size))
            assertEquals(primary, Downloader.interruptedSource(file, size, listOf(mirror, primary)))
            assertArrayEquals(payload, fetch(primary).readBytes())
            assertFalse(choices.remember(component, "official", selected.mode))
            val reopened = RuntimeSourceChoices(paths)
            assertEquals("manual", reopened.choice(component).mode)
            assertEquals("huawei", reopened.choice(component).id)
            assertEquals(listOf(primary, mirror, mirror, mirror, primary), attempts)
            assertEquals(listOf(file), paths.downloads.listFiles()!!.toList())
        } finally {
            socket.close()
            serve.get(6, TimeUnit.SECONDS)
        }
    }
}
