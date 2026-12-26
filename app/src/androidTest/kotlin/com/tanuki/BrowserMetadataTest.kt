package com.tanuki

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.browser.BrowserDownloadRequest
import com.tanuki.browser.BrowserLibrary
import com.tanuki.browser.BrowserStartup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class BrowserMetadataTest {
    // 只使用独立合成数据，不能访问日常浏览器目录。
    private fun fixture(block: (Context, File) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "metadata-test-").toFile()
        val context = object : ContextWrapper(target) { override fun getFilesDir() = root }
        val file = File(root, "browser-data/library.json")
        check(file.parentFile!!.mkdirs())
        try { block(context, file) } finally { root.deleteRecursively() }
    }

    @Test fun startupReadsRevocationTabsAndInterruptedDownloadsBeforePublication() = fixture { context, file ->
        val saved = """{"history":[{"url":"https://example.test/","title":"visit"}],
            "bookmarks":[{"id":"book","url":"https://example.test/"}],
            "downloads":[{"id":"fixture","name":"demo","status":"下载中","received":7}],
            "tabs":[{"id":"tab","url":"https://example.test/"}],
            "selectedTab":"tab","aiControlEnabled":false,"padding":"${"p".repeat(1024 * 1024)}"}"""
        file.writeText(saved)
        val owner = Thread.currentThread()
        val startup = BrowserStartup(
            load = {
                assertNotSame(owner, Thread.currentThread())
                BrowserLibrary(context)
            },
            create = { library ->
                assertSame(owner, Thread.currentThread())
                assertFalse(library.temporary)
                assertFalse(library.state.value.aiControlEnabled)
                library
            },
            closed = { false }
        )
        val library = runBlocking { requireNotNull(startup.acquire { true }) }
        try {
            val state = library.state.value
            assertEquals("visit", state.history.single().title)
            assertEquals("book", state.bookmarks.single().id)
            assertEquals("已中断", state.downloads.single().status)
            assertEquals(7L, state.downloads.single().received)
            assertEquals("tab", state.selectedTab)
            assertEquals("tab", state.tabs.single().id)
            assertEquals(saved, file.readText())
        } finally { library.close() }
    }

    @Test fun backupWithoutBaseIsRecoveredInsteadOfStartingEmpty() = fixture { context, file ->
        File(file.path + ".bak").writeText("""{"aiControlEnabled":false,"history":[{"url":"https://example.test/"}]}""")
        val library = BrowserLibrary(context)
        try {
            assertFalse(library.temporary)
            assertFalse(library.state.value.aiControlEnabled)
            assertEquals("https://example.test/", library.state.value.history.single().url)
        } finally { library.close() }
    }

    @Test fun damagedLibraryRemainsIntactDuringTemporaryBrowsing() = fixture { context, file ->
        for (contents in listOf("{", """{"tabs":42}""", """{"aiControlEnabled":"unknown"}""")) {
            file.writeText(contents)
            val library = BrowserLibrary(context)
            try {
                assertTrue(library.temporary)
                assertFalse(library.state.value.aiControlEnabled)
                library.visit("https://example.test/", "temporary")
                assertEquals("temporary", library.state.value.history.single().title)
                library.flush()
            } finally { library.close() }
            assertEquals(contents, file.readText())
        }
    }

    @Test fun oversizedLibraryIsNeverReplacedByEmptyState() = fixture { context, file ->
        val length = 16L * 1024 * 1024 + 1
        RandomAccessFile(file, "rw").use { it.setLength(length) }
        val library = BrowserLibrary(context)
        try {
            assertTrue(library.temporary)
            assertFalse(library.state.value.aiControlEnabled)
        } finally { library.close() }
        assertEquals(length, file.length())
    }

    @Test fun unreadableOrStagedOnlyLibraryRefusesFileWritesBeforeNetwork() = fixture { context, file ->
        val downloads = File(file.parentFile, "downloads").apply { mkdirs() }
        val previous = File(downloads, "74c799ca-1474-4d05-b6b0-da0c8c80a8f7").apply { writeText("existing") }
        for (index in listOf(file, File(file.path + ".new"))) {
            index.writeText(if (index == file) "{" else """{"aiControlEnabled":true}""")
            val original = index.readBytes()
            val library = BrowserLibrary(context)
            try {
                assertTrue(library.temporary)
                assertFalse(library.state.value.aiControlEnabled)
                library.visit("https://example.test/", "temporary")
                assertEquals("temporary", library.state.value.history.single().title)
                val request = BrowserDownloadRequest("https://example.test/test", "item", "text/plain", 4L)
                assertThrows(IllegalStateException::class.java) {
                    library.download(request, { throw AssertionError("不应检查地址") }, { throw AssertionError("不应读取 Cookie") })
                }
                assertThrows(IllegalStateException::class.java) { library.saveScreenshot(byteArrayOf(1, 2)) }
                assertThrows(IllegalStateException::class.java) { library.removeDownload(previous.name) }
                assertTrue(library.state.value.downloads.isEmpty())
                assertTrue(library.transfers.state.value.isEmpty())
            } finally { library.close() }
            assertArrayEquals(original, index.readBytes())
            if (index != file) assertFalse(file.exists())
            assertEquals(listOf(previous), downloads.listFiles()!!.toList())
            assertEquals("existing", previous.readText())
            assertTrue(index.delete())
        }
    }

    private fun finished(library: BrowserLibrary, id: String) = runBlocking {
        withTimeout(10_000) {
            library.state.first { state ->
                state.downloads.any { it.id == id && it.status !in setOf("等待中", "下载中") }
            }.downloads.single { it.id == id }
        }
    }

    @Test fun screenshotCompletionRequiresDurableIndexAndPreservesOlderFilesOnFailure() = fixture { context, file ->
        val library = BrowserLibrary(context)
        try {
            val bytes = byteArrayOf(1, 2, 3)
            val original = library.saveScreenshot(bytes)
            assertEquals("已完成", finished(library, original).status)
            // 不先调用 flush 或 close，发布完成时就必须可以凭磁盘索引找回。
            val reopened = BrowserLibrary(context)
            try { assertArrayEquals(bytes, reopened.file(original).readBytes()) } finally { reopened.close() }
            val sidecar = File(file.path + ".new").apply { check(mkdir()) }
            val sentinel = File(sidecar, "existing").apply { writeText("untouched") }
            val failed = library.saveScreenshot(byteArrayOf(9))
            val row = finished(library, failed)
            assertEquals("失败", row.status)
            assertTrue(row.error.orEmpty().contains("索引"))
            assertEquals("untouched", sentinel.readText())
            assertEquals(listOf(original), File(file.parentFile, "downloads").list()!!.toList())
            assertArrayEquals(bytes, library.file(original).readBytes())
            assertTrue(sentinel.delete())
            assertTrue(sidecar.delete())
            val retry = library.saveScreenshot(bytes)
            assertEquals("已完成", finished(library, retry).status)
            assertArrayEquals(bytes, library.file(retry).readBytes())
        } finally { library.close() }
    }

    @Test fun concurrentScreenshotsPreserveEachOtherAndTheRevokedPermission() = fixture { context, file ->
        File(file.path + ".bak").writeText("""{"aiControlEnabled":false}""")
        val library = BrowserLibrary(context)
        try {
            val images = (1..4).associate { n ->
                val bytes = ByteArray(2048) { n.toByte() }
                library.saveScreenshot(bytes) to bytes
            }
            for (id in images.keys) assertEquals("已完成", finished(library, id).status)
            val reopened = BrowserLibrary(context)
            try {
                assertFalse(reopened.temporary)
                assertFalse(reopened.state.value.aiControlEnabled)
                assertEquals(4, reopened.state.value.downloads.size)
                images.forEach { (id, bytes) -> assertArrayEquals(bytes, reopened.file(id).readBytes()) }
            } finally { reopened.close() }
        } finally { library.close() }
    }

    @Test fun downloadCannotCompleteWhenIndexBecomesUnwritableDuringTransfer() = fixture { context, file ->
        val library = BrowserLibrary(context)
        try {
            BrowserFixtureServer().use { server ->
                val request = BrowserDownloadRequest(server.base + "/file", "item", "text/plain", -1)
                val id = library.download(request, { it.startsWith(server.base + "/") }) {
                    // 已通过下载准入，模拟传输中出现不可写的索引。
                    File(file.path + ".new").apply { check(mkdir()) }.resolve("existing").writeText("preserved")
                    null
                }
                val row = finished(library, id)
                assertEquals("失败", row.status)
                assertTrue(row.error.orEmpty().contains("索引"))
                assertEquals(1, server.requests.get())
                assertEquals("preserved", File(file.path + ".new/existing").readText())
                assertTrue(File(file.parentFile, "downloads").list()!!.isEmpty())
            }
        } finally { library.close() }
    }

    @Test fun redirectedAtomicSidecarsAreRejectedBeforeRecovery() = fixture { context, file ->
        val original = """{"aiControlEnabled":false}"""
        file.writeText(original)
        val other = File(file.parentFile, "other.json").apply { writeText("{}") }
        for (suffix in listOf(".new", ".bak")) {
            val link = Files.createSymbolicLink(File(file.path + suffix).toPath(), other.toPath())
            try {
                val library = BrowserLibrary(context)
                try {
                    assertTrue(library.temporary)
                    assertFalse(library.state.value.aiControlEnabled)
                } finally { library.close() }
                assertEquals(original, file.readText())
                assertEquals("{}", other.readText())
            } finally { Files.deleteIfExists(link) }
        }
    }
}
