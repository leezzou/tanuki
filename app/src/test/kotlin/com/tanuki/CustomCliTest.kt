package com.tanuki

import com.tanuki.agents.CliSession
import com.tanuki.chat.*
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import com.tanuki.runtime.AesGcmSecretVault
import com.tanuki.runtime.KeyValueStore
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CustomCliTest {
    private class TestStore : KeyValueStore {
        var record: String? = null
        override fun getString(key: String) = record
        override fun putString(key: String, value: String) { record = value }
        override fun remove(key: String) { record = null }
        override fun clear() { record = null }
    }

    private val files = TestStore()
    private val vault = AesGcmSecretVault(SecretKeySpec(ByteArray(32) { 7 }, "AES"), files)
    private var now = 1L
    private var active = true
    private var generation = 1L
    private var window = 0L
    private var stamp = "original"
    private var body = "print(input())"
    private val source = object : CustomScriptSource {
        override fun projects() = listOf("Demo")
        override fun list(project: String, path: String) = mapOf("entries" to emptyList<String>())
        override fun read(project: String, path: String): CustomScriptFile {
            check(project == "Demo" && path == "bin/demo.py")
            return CustomScriptFile(stamp, body.toByteArray())
        }
    }
    private fun create() = CustomCli(vault, { files.record != null }, source, { generation to window }, { now }, { active })
    private val cli = create()
    private var revision = "path"
    private fun action(op: String, vararg args: Pair<String, Any?>) =
        cli.perform(mapOf("scope" to "phone", "id" to "chat", "revision" to revision, "op" to op, *args))
    private fun preview() = action("preview", "project" to "Demo", "path" to "bin/demo.py")
    private fun confirm(row: Map<String, Any?>) = action("import", "ticket" to row["ticket"])
    private fun installed() = confirm(preview()).also { revision = it["revision"] as String }
    private fun rejected(block: () -> Any?) { assertTrue(runCatching(block).isFailure) }

    @Test fun previewNeverInstallsAndOnlyOneMatchingConfirmationCanImport() {
        val original = cli.load()
        assertTrue(original.enabled)
        assertNull(original.script)
        val row = preview()
        assertNull(files.record)
        assertEquals(body, row["body"])
        assertEquals("demo.py", row["name"])
        assertEquals("python", row["kind"])
        assertEquals(body.length, row["bytes"])
        assertEquals(64, (row["sha256"] as String).length)
        rejected { action("import", "ticket" to row["ticket"], "body" to "print(42)") }
        val entry = preview()
        val installed = confirm(entry)
        assertNull(installed["body"])
        assertNull(installed["ticket"])
        assertEquals("demo.py", installed["name"])
        assertFalse(files.record!!.contains(body))
        assertFalse(files.record!!.contains("demo.py"))
        assertEquals(body, create().load().script!!.body)
        revision = installed["revision"] as String
        rejected { confirm(entry) }
        val init = JSONObject()
        cli.load().attach(init)
        val wire = init.getJSONObject("customScript")
        assertFalse(wire.has("path"))
        assertEquals(row["sha256"], wire.getString("sha256"))
        rejected { cli.load().attach(JSONObject().put("apiKey", "synthetic")) }
    }

    @Test fun confirmationTiedToOneFileDirectoryScopeAndSession() {
        val old = preview()
        val current = preview()
        rejected { confirm(old) }
        rejected { action("import", "scope" to "new", "ticket" to current["ticket"]) }
        rejected { action("import", "id" to "other", "ticket" to preview()["ticket"]) }
        val changed = preview()
        stamp = "other_inode"
        rejected { confirm(changed) }
        stamp = "original"
        rejected { confirm(changed) }
        val rewrite = preview()
        body = "print(123)"
        rejected { confirm(rewrite) }
        val beforeSwitch = preview()
        generation++
        rejected { confirm(beforeSwitch) }
        val changedSession = preview()
        window += 2
        rejected { confirm(changedSession) }
        val expired = preview()
        now += 300_001L
        rejected { confirm(expired) }
        val away = preview()
        active = false
        rejected { confirm(away) }
        assertNull(files.record)
    }

    @Test fun replaceDisableRemoveAndExplicitPathDoNotResurrectOldHistory() {
        installed()
        val first = cli.load()
        assertTrue(first.accepts(revision, first.identity))
        assertFalse(first.accepts("path", null))
        assertFalse(first.accepts(null, ""))
        assertFalse(first.accepts(null, null))
        val blocked = action("disable")
        assertFalse(cli.load().accepts(null, first.identity))
        rejected { action("remove") }
        revision = blocked["revision"] as String
        revision = action("enable")["revision"] as String
        assertTrue(cli.load().accepts(null, first.identity))
        assertFalse(cli.load().accepts(first.revision, null))
        val another = create()
        installed()
        assertNotEquals(first.identity, another.load().identity)
        assertFalse(another.load().accepts(null, first.identity))
        revision = action("remove")["revision"] as String
        assertFalse(another.load().enabled)
        assertNull(another.load().script)
        assertFalse(another.load().accepts(null, first.identity))
        rejected { action("remove") }
        revision = action("enable")["revision"] as String
        assertTrue(another.load().accepts(revision, null))
        assertFalse(another.load().accepts(null, ""))
    }

    @Test fun failedDecryptionDoesNotActivatePathAndSecondWindowCannotOverwriteAChange() {
        val preview = preview()
        val other = create()
        other.perform(mapOf("scope" to "other", "id" to "chat", "revision" to "path", "op" to "disable"))
        rejected { confirm(preview) }
        files.record = "unreadable"
        rejected { cli.load() }
        rejected { preview() }
        assertEquals("unreadable", files.record)
    }

    @Test fun readableUtf8AcrossTheBoundaryNoHiddenCommandsOrReservedNames() {
        for (ext in listOf("py", "js", "cjs", "mjs", "sh", "bash")) {
            val text = "#!ok\r\n" + "a".repeat(65530)
            assertEquals(65536, CustomScript("demo.$ext", text.toByteArray()).bytes)
        }
        for (text in listOf(" ", "x\u0000", "x\u202e", "x\r", "x\u200b", "a".repeat(65537), "汉".repeat(21846)))
            rejected { CustomScript("demo.py", text.toByteArray()) }
        for (name in listOf("app", ".demo.py", "demo.zip", "../bin.py", "token.js", "id_rsa.py"))
            rejected { CustomScript(name, "print(1)".toByteArray()) }
        rejected { CustomScript("demo.py", byteArrayOf(0xc1.toByte())) }
        rejected { action("list", "project" to "Demo", "path" to "a/../b") }
        rejected { action("preview", "project" to "Demo", "path" to "auth/x.py") }
        rejected { action("preview", "project" to "not-granted", "path" to "bin/demo.py") }
    }

    @Test fun customLaunchFailureDoesNotPromptForOfficialCliOrLeakStderr() = runBlocking {
        val pipe = object : AgentPipe {
            override val input = ByteArrayInputStream("""{"type":"error","message":"synthetic-details"}""".toByteArray() + 10.toByte())
            override val output = ByteArrayOutputStream()
            override fun close() = Unit
        }
        val session = CliSession(AgentProgram.CUSTOM, pipe, false) { fail() }
        val failure = runCatching { session.run() }.exceptionOrNull()
        assertTrue(failure is CliSession.Failure)
        assertFalse(failure!!.message!!.contains("官方"))
        assertFalse(failure.message!!.contains("synthetic-details"))
        assertTrue(failure.message!!.contains("自定义 CLI"))
    }

    @Test fun leavingPreviewCancelsOnlyTheMatchingTicket() {
        val first = preview()
        action("discard", "ticket" to first["ticket"])
        rejected { confirm(first) }
        val next = preview()
        action("discard", "ticket" to first["ticket"])
        assertEquals("demo.py", confirm(next)["name"])
    }
}
