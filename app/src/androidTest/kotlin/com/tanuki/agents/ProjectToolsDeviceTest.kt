package com.tanuki.agents

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 只在当前测试的临时目录操作。无需安装 Linux、DSH、其他 Agent 或任何账号。 */
class ProjectToolsDeviceTest {
    // 默认测试目录位于带 setgid 的 Android 缓存区。使用与真实工作区相同的非共享 filesDir。
    @get:Rule val temp = TemporaryFolder(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.filesDir
    )

    @org.junit.After fun noDrafts() {
        assertTrue(temp.root.listFiles()!!.none { it.name.startsWith(".douya-project-") })
    }
    private val workspace by lazy { temp.newFolder("workspaces") }
    private val project by lazy { File(workspace, "示例").apply { check(mkdir()) } }
    private val mutation = Mutex()
    private var changes = 0
    private var local = true
    private var active = true
    private var enough = true
    private val tools by lazy {
        ProjectBroker(workspace, mutation, { local }, { enough }) { changes++ }
    }

    private suspend fun call(
        method: String,
        path: String = "",
        text: String? = null,
        approve: suspend (ProjectRequest) -> Boolean = { true },
    ) = tools.invoke(
        if (method == "create") "workspace_write" else "workspace_read", method,
        JSONObject().put("path", path).also { if (text != null) it.put("text", text) },
        project.name, { active }, approve,
    )

    private fun result(reply: JSONObject): JSONObject {
        assertTrue(reply.toString(), reply.getBoolean("ok"))
        return reply.getJSONObject("result")
    }

    private fun denied(reply: JSONObject, code: String? = null) {
        assertFalse(reply.toString(), reply.getBoolean("ok"))
        assertFalse(reply.has("result"))
        if (code != null) assertEquals(code, reply.getJSONObject("error").getString("code"))
    }

    @Test fun approvedCreateListReadAndNoOverwrite() = runBlocking {
        val sub = File(project, "src").apply { check(mkdir()) }
        val body = "你好，豆芽\n"
        val size = body.toByteArray().size
        val relative = "src/示例.kt"
        val file = File(project, relative)
        val created = result(call("create", relative, body) { request ->
            assertEquals(ProjectRequest("示例", "create", relative, body, size), request)
            assertFalse(mutation.isLocked)
            assertFalse(file.exists())
            true
        })
        assertEquals(size, created.getInt("bytes"))
        assertTrue(created.getBoolean("created"))
        assertEquals(body, file.readText())
        assertEquals(1, changes)
        assertEquals(1, sub.list()!!.size)
        val directory = result(call("list")).getJSONArray("entries").getJSONObject(0)
        assertEquals("src", directory.getString("name"))
        assertTrue(directory.getBoolean("directory"))
        val entry = result(call("list", "src")).getJSONArray("entries").getJSONObject(0)
        assertEquals("示例.kt", entry.getString("name"))
        assertFalse(entry.getBoolean("directory"))
        val read = result(call("read", relative) {
            assertEquals(size, it.bytes)
            assertNull(it.text)
            true
        })
        assertEquals(body, read.getString("text"))
        denied(call("create", relative, "replacement"))
        assertEquals(body, file.readText())
        assertEquals(1, changes)
    }

    @Test fun approvalDenialCancellationCapacityAndRemoteAreFailClosed() = runBlocking {
        val target = File(project, "main.py")
        denied(call("create", target.name, "ok") { false }, "permission_denied")
        denied(call("create", target.name, "ok") { active = false; true }, "tool_disabled")
        active = true
        denied(call("create", target.name, "ok") { local = false; true }, "tool_disabled")
        denied(call("list") { fail("远程不能弹出本机授权"); false }, "tool_disabled")
        local = true
        enough = false
        denied(call("create", target.name, "ok"), "insufficient_storage")
        enough = true
        val pending = CompletableDeferred<Unit>()
        val job = launch { call("create", target.name, "ok") { pending.complete(Unit); awaitCancellation() } }
        withTimeout(5000) { pending.await() }
        job.cancelAndJoin()
        assertFalse(target.exists())
        assertEquals(0, changes)
        assertFalse(mutation.isLocked)
    }

    @Test fun refusesSymbolicHardAndDanglingLinksAndPrivateNames() = runBlocking {
        val outside = temp.newFolder("outside")
        val secret = File(outside, "data").apply { writeText("fixture") }
        Files.createSymbolicLink(File(project, "folder").toPath(), outside.toPath())
        Files.createSymbolicLink(File(project, "direct").toPath(), secret.toPath())
        Files.createSymbolicLink(File(project, "missing").toPath(), File(outside, "unused").toPath())
        // 部分 Android 策略直接禁止创建硬链接，允许时验证读写都被拒绝。
        val alias = File(project, "alias")
        try {
            Files.createLink(alias.toPath(), secret.toPath())
            denied(call("read", "alias"))
            denied(call("create", "alias", "bad"))
        } catch (_: java.nio.file.AccessDeniedException) {
            assertFalse(alias.exists())
        }
        for (name in listOf(".env", "credentials.json", "id_rsa", "signing.key")) {
            File(project, name).writeText("fixture")
            denied(call("read", name))
        }
        for (name in listOf("folder/data", "direct", "missing")) {
            denied(call("read", name))
            denied(call("create", name, "bad"))
        }
        denied(call("create", "folder/blocked", "bad"))
        assertEquals(0, result(call("list")).getJSONArray("entries").length())
        assertEquals("fixture", secret.readText())
        assertEquals(1, outside.list()!!.size)
    }

    @Test fun cannotRedirectProjectOrParentWhileUserConsiders() = runBlocking {
        val other = temp.newFolder("other")
        val source = File(project, "src").apply { check(mkdir()) }
        val old = File(project, "before")
        denied(call("create", "src/new", "only here") {
            check(source.renameTo(old))
            Files.createSymbolicLink(source.toPath(), other.toPath())
            true
        }, "project_changed")
        assertFalse(File(old, "new").exists())
        assertFalse(File(other, "new").exists())
        denied(call("create", "new", "not redirected") {
            check(project.renameTo(File(workspace, "old")))
            check(project.mkdir())
            true
        }, "project_changed")
        assertFalse(File(project, "new").exists())
        assertFalse(File(workspace, "old/new").exists())
    }

    @Test fun cannotRedirectOrModifyTheApprovedRead() = runBlocking {
        val file = File(project, "notes").apply { writeText("original") }
        denied(call("read", "notes") { file.writeText("different"); true }, "project_changed")
        denied(call("read", "notes") {
            check(file.renameTo(File(project, "old")))
            file.writeText("replacement")
            true
        }, "project_changed")
        denied(call("read", "notes") {
            val alias = File(project, "alias")
            try {
                Files.createLink(alias.toPath(), file.toPath())
            } catch (_: java.nio.file.AccessDeniedException) {
                // 禁用硬链接的 Android 设备仍须真的制造审批期间的链接替换并验证拒绝。
                check(!alias.exists() && file.delete())
                Files.createSymbolicLink(file.toPath(), File(project, "old").toPath())
                check(Files.isSymbolicLink(file.toPath()))
            }
            true
        }, "project_changed")
    }

    @Test fun rejectsMalformedBinaryAndOversizeFilesAndLimitsListing() = runBlocking {
        val file = File(project, "notes")
        for (data in listOf(byteArrayOf(0), byteArrayOf(-1, -2), "\u202e".toByteArray())) {
            file.writeBytes(data)
            denied(call("read", "notes"), "unsupported_text")
        }
        file.writeBytes(ByteArray(16385) { 'a'.code.toByte() })
        denied(call("read", "notes"))
        repeat(140) { File(project, "file$it").writeText("x") }
        val list = result(call("list"))
        assertTrue(list.getBoolean("truncated"))
        assertTrue(list.getJSONArray("entries").length() <= 128)
    }

    @Test fun simultaneousNewFilesPublishExactlyOneCompleteBody() = runBlocking {
        val first = "a".repeat(16384)
        val second = "好".repeat(5000)
        val started = CompletableDeferred<Unit>()
        val unlock = CompletableDeferred<Unit>()
        val earlier = async {
            call("create", "race", first) { started.complete(Unit); unlock.await(); true }
        }
        withTimeout(5000) { started.await() }
        val later = call("create", "race", second)
        unlock.complete(Unit)
        assertTrue(result(later).getBoolean("created"))
        denied(earlier.await())
        assertEquals(second, File(project, "race").readText())
        assertEquals(1, changes)
        assertEquals(1, project.list()!!.size)
    }

    @Test fun aLinkInjectedDuringApprovalCannotBeWrittenThrough() = runBlocking {
        val other = temp.newFile("target").apply { writeText("untouched") }
        denied(call("create", "link", "bad") {
            Files.createSymbolicLink(File(project, "link").toPath(), other.toPath())
            true
        })
        assertEquals("untouched", other.readText())
        assertTrue(Files.isSymbolicLink(File(project, "link").toPath()))
    }

    @Test fun revocationDuringQuotaCheckAndWorkspaceReplacementAbort() = runBlocking {
        val gate = ProjectBroker(workspace, mutation, { true }, { active = false; true }) {
            fail("撤销授权后不应提交")
        }
        val params = JSONObject().put("path", "blocked").put("text", "nothing")
        denied(gate.invoke("workspace_write", "create", params, project.name, { active }) { true },
            "tool_disabled")
        active = true
        assertFalse(File(project, "blocked").exists())
        val saved = File(temp.root, "saved")
        denied(call("create", "no-copy", "unchanged") {
            check(workspace.renameTo(saved))
            check(project.mkdirs())
            true
        }, "project_changed")
        assertFalse(File(project, "no-copy").exists())
        assertFalse(File(saved, "示例/no-copy").exists())
    }

    @Test fun supportsEmptyTextAndPreservesLineEndings() = runBlocking {
        for ((name, value) in mapOf("empty" to "", "lines" to "甲\r\n乙\r\n")) {
            assertTrue(result(call("create", name, value)).getBoolean("created"))
            assertEquals(value, File(project, name).readText())
            assertEquals(value, result(call("read", name)).getString("text"))
        }
    }

    @Test fun approvalCannotRewriteTheSnapshot() = runBlocking {
        val params = JSONObject().put("path", "wanted").put("text", "exact")
        val reply = tools.invoke("workspace_write", "create", params, project.name, { true }) {
            params.put("path", "wrong").put("text", "wrong content")
            true
        }
        assertTrue(result(reply).getBoolean("created"))
        assertEquals("exact", File(project, "wanted").readText())
        assertFalse(File(project, "wrong").exists())
    }
}
