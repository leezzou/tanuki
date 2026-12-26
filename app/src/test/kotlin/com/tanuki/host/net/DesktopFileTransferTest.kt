// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopFileTransferTest {
    private val project = "workspace-1"
    private val uploadId = "01234567-89ab-4def-8123-0123456789ab"
    private val limits = DesktopFileLimits(40, 4, 2, true)
    private val rights = listOf("files.read", "files.write")
    private val path = "文档/demo.txt"
    private val payload = "abcdefghi".toByteArray()
    private val entry = DesktopFileEntry("demo.txt", false, payload.size.toLong())
    private val revision = "a".repeat(43)
    private val digest = MessageDigest.getInstance("SHA-256").digest(payload)
        .joinToString("") { "%02x".format(it) }

    private fun suite(test: suspend (File) -> Unit) = runBlocking {
        val cache = Files.createTempDirectory("douya-file-").toFile()
        try {
            test(cache)
            assertTrue(cache.list()!!.isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    private fun link(
        permissions: List<String> = rights,
        cap: DesktopFileLimits = limits,
        current: suspend () -> Boolean = { true },
        call: suspend (HostCall) -> JSONObject,
    ) = DesktopFileTransfer(project, permissions, cap, current) {
        assertEquals(project, it.params.getString("workspaceId"))
        assertEquals("", it.agentId)
        assertEquals("", it.sessionId)
        assertEquals("", it.taskId)
        assertEquals(0L, it.seq)
        call(it)
    }

    private suspend fun rejects(code: String, block: suspend () -> Unit) {
        try {
            block()
            fail("未拒绝不合法操作")
        } catch (e: HostFailure) {
            assertEquals(code, e.code)
        }
    }

    private fun block(offset: Int, bytes: ByteArray = payload): JSONObject {
        val end = minOf(bytes.size, offset + limits.maxChunk)
        return JSONObject().put("path", path).put("size", bytes.size)
            .put("offset", offset).put("nextOffset", end).put("version", revision)
            .put("eof", end == bytes.size)
            .put("data", Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)))
    }

    private fun receipt(offset: Int, done: Boolean = false) =
        JSONObject().put("uploadId", uploadId).put("path", path)
            .put("size", payload.size).put("offset", offset)
            .put("done", done).put("sha256", digest)

    private suspend fun DesktopFileTransfer.send(cache: File, size: Long? = null) {
        val input = payload.inputStream()
        upload("文档", "demo.txt", size, cache, { input.read(it) }) {}
    }

    @Test fun listIsScopedAndUsesTheNegotiatedPage() = suite {
        val row = JSONObject().put("name", "e\u0301.txt").put("directory", false)
            .put("size", 100).put("modifiedAt", 1234)
        val next = "2.$revision"
        val wire = link { call ->
            assertEquals("files.list", call.method)
            assertEquals(2, call.params.getInt("limit"))
            val root = call.params.getString("path")
            assertEquals("", root)
            val more = call.params.optString("cursor") == next
            val rows = JSONArray()
            if (!more) rows.put(JSONObject().put("name", "文档").put("directory", true)
                .put("size", 0).put("modifiedAt", 55))
            rows.put(row)
            JSONObject().put("path", root).put("entries", rows).put("nextCursor", if (more) "" else next)
        }
        val first = wire.list("")
        assertEquals(2, first.entries.size)
        assertEquals("e\u0301.txt", first.entries.last().name)
        assertEquals(next, first.next)
        assertEquals("", wire.list("", next).next)
        assertFalse(first.entries.last().toString().contains("txt"))
    }

    @Test fun rejectsBadPathsReceiptsAndPermissionsBeforeSending() = suite { cache ->
        val never: suspend (HostCall) -> JSONObject = { error("不应访问电脑") }
        val wire = link(call = never)
        for (path in listOf("/", "a/../b", "a//b", ".git", "a\\b", "C:temp", "secrets", "NUL.txt",
            "file.pem.bak", "x\u202etxt", "secret-key.txt", "x ".repeat(90))) {
            rejects("forbidden") { wire.list(path) }
        }
        rejects("forbidden") { wire.upload("", ".env", null, cache, { error("不应读取") }) {} }
        rejects("forbidden") { link(listOf("chat"), call = never).list("") }
        rejects("forbidden") { link(listOf("files.read"), call = never).send(cache) }
        rejects("unsupported") { link(cap = limits.copy(sameVolume = false), call = never).send(cache) }
        rejects("stale") { link(current = { false }, call = never).send(cache) }
        rejects("capacity") { wire.send(cache, 41) }
        rejects("capacity") { link(cap = limits.copy(maxFile = 6), call = never).send(cache) }
        rejects("stale") { wire.send(cache, 8) }
        rejects("capacity") { wire.download("", DesktopFileEntry("large", false, 41), cache, {}) {} }
        for (bad in listOf("..", "x/y", "private.pem", "\u202e.txt")) {
            rejects("protocol") {
                link {
                    JSONObject().put("path", "").put("nextCursor", "").put("entries", JSONArray().put(
                        JSONObject().put("name", bad).put("directory", false).put("size", 1).put("modifiedAt", 0)))
                }.list("")
            }
        }
    }

    @Test fun verifiedDownloadIsAtomicAndEmptyFilesAreChecked() = suite { cache ->
        for (bytes in listOf(payload, byteArrayOf())) {
            val offsets = mutableListOf<Int>()
            val progress = mutableListOf<Long>()
            link {
                assertEquals("files.read", it.method)
                val p = it.params
                assertEquals(path, p.getString("path"))
                assertEquals(limits.maxChunk, p.getInt("limit"))
                val offset = p.getInt("offset")
                assertEquals(if (offset == 0) "" else revision, p.optString("version"))
                offsets += offset
                block(offset, bytes)
            }.download("文档", DesktopFileEntry(entry.name, false, bytes.size.toLong()), cache, {
                progress += it.count
            }) {
                assertTrue(it.isFile && !it.name.endsWith(".part"))
                assertArrayEquals(bytes, it.readBytes())
                assertEquals(1, it.parentFile!!.list()!!.size)
            }
            assertEquals(if (bytes.isEmpty()) listOf(0) else listOf(0, 4, 8), offsets)
            assertEquals(bytes.size.toLong(), progress.last())
            assertTrue(cache.list()!!.isEmpty())
        }
    }

    @Test fun staleOrDamagedContentNeverReachesAndroid() = suite { cache ->
        for ((key, value) in listOf("version" to "b".repeat(43), "path" to "other", "data" to "YWJjZA",
            "offset" to 3, "nextOffset" to 9, "eof" to true, "size" to 12, "size" to "9")) {
            var requests = 0
            try {
                link { block(it.params.getInt("offset")).apply { if (++requests == 2) put(key, value) } }
                    .download("文档", entry, cache, {}) { fail("不应写入手机") }
                fail("不应接受变更")
            } catch (e: HostFailure) {
                assertTrue(e.code == "protocol" || e.code == "stale")
            }
            assertEquals(2, requests)
            assertTrue(cache.list()!!.isEmpty())
        }
        var live = true
        var requests = 0
        rejects("stale") {
            link(current = { live }) {
                requests++
                live = false
                block(0)
            }.download("文档", entry, cache, {}) { fail("不应通过") }
        }
        assertEquals(1, requests)
    }

    @Test fun failedExportAndPickerCancellationDiscardTheCheckedCopy() = suite { cache ->
        for (failure in listOf(IOException(), CancellationException())) {
            try {
                link { block(it.params.getInt("offset")) }.download("文档", entry, cache, {}) {
                    throw failure
                }
                fail("不能报告成功")
            } catch (e: Exception) {
                // 启用协程栈恢复时，跨调度器抛出的异常可被复制，原异常保留在直接原因里。
                assertEquals(failure.javaClass, e.javaClass)
                assertSame(failure, if (e === failure) e else e.cause)
            }
            assertTrue(cache.list()!!.isEmpty())
        }
    }

    @Test fun uploadVerifiesEveryAckAndTheOriginalDigest() = suite { cache ->
        var size = 0
        val sent = mutableSetOf<String>()
        val steps = mutableListOf<String>()
        link {
            assertTrue(sent.add(it.id))
            steps += it.method.substringAfterLast('.')
            val p = it.params
            when (it.method) {
                "files.upload.begin" -> {
                    assertEquals(digest, p.getString("sha256"))
                    assertEquals(path, p.getString("path"))
                    assertEquals(payload.size, p.getInt("size"))
                    receipt(0)
                }
                "files.upload.chunk" -> {
                    assertEquals(uploadId, p.getString("uploadId"))
                    assertEquals(size, p.getInt("offset"))
                    val bytes = Base64.getDecoder().decode(p.getString("data"))
                    assertArrayEquals(payload.copyOfRange(size, minOf(size + 4, payload.size)), bytes)
                    size += bytes.size
                    receipt(size)
                }
                "files.upload.finish" -> {
                    assertEquals(uploadId, p.getString("uploadId"))
                    assertEquals(payload.size, size)
                    receipt(size, true)
                }
                else -> error("不应访问额外方法")
            }
        }.send(cache)
        assertEquals(listOf("begin", "chunk", "chunk", "chunk", "finish"), steps)
    }

    @Test fun zeroByteUploadAndPartialReads() = suite { cache ->
        val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val steps = mutableListOf<String>()
        link {
            steps += it.method.substringAfterLast('.')
            receipt(0, steps.size == 2).put("sha256", emptyHash).put("size", 0)
        }.upload("文档", "demo.txt", 0, cache, { -1 }) {}
        assertEquals(listOf("begin", "finish"), steps)
        val input = payload.inputStream()
        var n = 0
        link {
            when (it.method) {
                "files.upload.begin" -> receipt(0)
                "files.upload.chunk" -> receipt(minOf(++n * 4, 9))
                "files.upload.finish" -> receipt(9, true)
                else -> error("未预期的方法")
            }
        }.upload("文档", "demo.txt", 9, cache, { input.read(it, 0, 1) }) {}
        assertEquals(3, n)
    }

    @Test fun badAcknowledgementAndCancelCleanUpOnlyTheOriginalUpload() = suite { cache ->
        for (failure in listOf("wrong-id", "wrong-hash", "wrong-offset", "cancel", "conflict", "disconnect")) {
            val steps = mutableListOf<String>()
            var active = true
            try {
                link(current = { active }) {
                    steps += it.method.substringAfterLast('.')
                    when (it.method) {
                        "files.upload.begin" -> receipt(0)
                        "files.upload.chunk" -> when (failure) {
                            "wrong-id" -> receipt(4).put("uploadId", uploadId.reversed())
                            "wrong-hash" -> receipt(4).put("sha256", "0".repeat(64))
                            "wrong-offset" -> receipt(5)
                            "cancel" -> throw CancellationException()
                            "conflict" -> throw HostFailure("conflict")
                            else -> receipt(4).also { active = false }
                        }
                        "files.upload.cancel" -> {
                            assertEquals(uploadId, it.params.getString("uploadId"))
                            JSONObject().put("cancelled", true)
                        }
                        else -> error("禁止换机、自动重试或发布")
                    }
                }.send(cache)
                fail("未识别失败")
            } catch (e: CancellationException) {
                assertEquals("cancel", failure)
            } catch (e: HostFailure) {
                assertEquals(when (failure) {
                    "disconnect" -> "stale"
                    "conflict" -> "conflict"
                    else -> "protocol"
                }, e.code)
            }
            assertEquals(listOf("begin", "chunk") + if (active) listOf("cancel") else emptyList(), steps)
            assertTrue(cache.list()!!.isEmpty())
        }
    }

    @Test fun lostFinishReplyOnlyChecksTheSameReceiptAndNeverReplaysWrites() = suite { cache ->
        for (confirmed in listOf(true, false)) {
            val steps = mutableListOf<String>()
            var offset = 0
            try {
                link {
                    steps += it.method.substringAfterLast('.')
                    when (it.method) {
                        "files.upload.begin" -> receipt(0)
                        "files.upload.chunk" -> receipt(minOf(++offset * 4, 9))
                        "files.upload.finish" -> throw HostFailure("offline")
                        "files.upload.status" -> {
                            assertEquals(uploadId, it.params.getString("uploadId"))
                            if (confirmed) receipt(9, true) else throw HostFailure("offline")
                        }
                        else -> error("不能重新提交或取消未知提交")
                    }
                }.send(cache)
                assertTrue(confirmed)
            } catch (_: DesktopFileUnconfirmed) {
                assertFalse(confirmed)
            }
            assertEquals(listOf("begin", "chunk", "chunk", "chunk", "finish", "status"), steps)
            assertTrue(cache.list()!!.isEmpty())
        }
    }

    @Test fun ordinaryFileNameCannotSendRecognizableSecretsEvenAcrossReads() = suite { cache ->
        for (text in listOf("header\napi_Key=" + "syntheticValue", "-----BEGIN " + "PRIVATE KEY-----")) {
            val input = text.byteInputStream()
            rejects("forbidden") {
                link { error("本机应在上传前拒绝") }
                    .upload("", "notes.txt", null, cache, { input.read(it, 0, 3) }) {}
            }
        }
    }

    @Test fun writesOnlyToEmptyDestinationsAndRollsBackCancelledCopies() = suite { cache ->
        val source = File(cache, "from")
        val output = File(cache, "to")
        source.writeBytes(ByteArray(65537) { 31 })
        output.writeText("keep")
        rejects("conflict") {
            java.io.FileOutputStream(output, true).use { exportDesktopFile(source, it) {} }
        }
        assertEquals("keep", output.readText())
        try {
            output.outputStream().use { target ->
                exportDesktopFile(source, target) {
                    if (it.count > 0L) throw CancellationException()
                }
            }
            fail("未处理取消")
        } catch (_: CancellationException) {}
        assertEquals(0, output.length())
        output.outputStream().use { exportDesktopFile(source, it) {} }
        assertArrayEquals(source.readBytes(), output.readBytes())
        assertTrue(source.delete())
        assertTrue(output.delete())
    }

    @Test fun cancellationInterruptsInFlightChunkWithoutChangingOwners() = suite { cache ->
        withTimeout(5000) {
            for (connected in listOf(true, false)) {
                coroutineScope {
                    val entered = CompletableDeferred<Unit>()
                    val active = java.util.concurrent.atomic.AtomicBoolean(true)
                    val steps = mutableListOf<String>()
                    val job = launch {
                        link(current = { active.get() }) {
                            steps += it.method.substringAfterLast('.')
                            when (it.method) {
                                "files.upload.begin" -> receipt(0)
                                "files.upload.chunk" -> {
                                    entered.complete(Unit)
                                    awaitCancellation()
                                }
                                "files.upload.cancel" -> JSONObject().put("cancelled", true)
                                else -> error("不应继续上传")
                            }
                        }.send(cache)
                    }
                    entered.await()
                    active.set(connected)
                    job.cancelAndJoin()
                    assertEquals(listOf("begin", "chunk") + if (connected) listOf("cancel") else emptyList(), steps)
                    assertTrue(cache.list()!!.isEmpty())
                }
            }
        }
    }

    @Test fun lostChunkAckMayOnlyResumeFromTheOriginalExactOffset() = suite { cache ->
        val offsets = mutableListOf<Int>()
        var checked = 0
        link {
            when (it.method) {
                "files.upload.begin" -> receipt(0)
                "files.upload.chunk" -> {
                    val offset = it.params.getInt("offset")
                    offsets += offset
                    if (offset == 4) throw HostFailure("offline")
                    receipt(minOf(offset + 4, payload.size))
                }
                "files.upload.status" -> {
                    assertEquals(uploadId, it.params.getString("uploadId"))
                    checked++
                    receipt(8)
                }
                "files.upload.finish" -> receipt(9, true)
                else -> error("不能重开任务")
            }
        }.send(cache)
        assertEquals(listOf(0, 4, 8), offsets)
        assertEquals(1, checked)
    }

    @Test fun worstCaseEscapedBase64StaysBelowTheFileEnvelopeLimit() = suite { cache ->
        val bytes = ByteArray(65_536) { -1 }
        val input = bytes.inputStream()
        var hash = ""
        var offset = 0
        link(cap = limits.copy(maxFile = 65_536, maxChunk = 65_536)) {
            when (it.method) {
                "files.upload.begin" -> hash = it.params.getString("sha256")
                "files.upload.chunk" -> {
                    val encoded = it.params.getString("data")
                    // 部分 Android JSON 实现把每个斜杠变成两个 ASCII 字节。
                    assertTrue(encoded.length + encoded.count { c -> c == '/' } <= 126 * 1024)
                    val part = Base64.getDecoder().decode(encoded)
                    assertArrayEquals(bytes.copyOfRange(offset, offset + part.size), part)
                    offset += part.size
                }
                "files.upload.finish" -> assertEquals(bytes.size, offset)
                else -> error("不能丢失数据")
            }
            receipt(offset, it.method == "files.upload.finish").put("size", bytes.size).put("sha256", hash)
        }.upload("文档", entry.name, bytes.size.toLong(), cache, { input.read(it) }) {}
    }

    @Test fun refusesMixedPagesWithoutKeepingTheirCursors() = suite {
        val row = JSONObject().put("name", "a.txt").put("directory", false).put("size", 1)
        val one = JSONArray().put(row)
        val repeats = JSONArray().put(row).put(row)
        for ((folder, items, next) in listOf(
            Triple("other", one, ""), Triple("", one, "3.$revision"),
            Triple("", repeats, ""), Triple("", one, "bad"),
        )) {
            rejects("protocol") {
                link {
                    JSONObject().put("path", folder).put("entries", items).put("nextCursor", next)
                }.list("")
            }
        }
    }

    @Test fun missingChunkAckCannotSkipOrReplayAChunk() = suite { cache ->
        val steps = mutableListOf<String>()
        rejects("protocol") {
            link {
                steps += it.method.substringAfterLast('.')
                when (it.method) {
                    "files.upload.begin" -> receipt(0)
                    "files.upload.chunk" -> throw HostFailure("offline")
                    "files.upload.status" -> receipt(0)
                    "files.upload.cancel" -> JSONObject().put("cancelled", true)
                    else -> error("不能继续上传")
                }
            }.send(cache)
        }
        assertEquals(listOf("begin", "chunk", "status", "cancel"), steps)
    }

    @Test fun unknownStartMustNotCancelOrReplayAnotherUpload() = suite { cache ->
        for (code in listOf("offline", "protocol")) {
            var requests = 0
            rejects(code) {
                link {
                    assertEquals("files.upload.begin", it.method)
                    requests++
                    if (code == "offline") throw HostFailure(code)
                    receipt(0).put("path", "different")
                }.send(cache)
            }
            assertEquals(1, requests)
        }
    }
}
