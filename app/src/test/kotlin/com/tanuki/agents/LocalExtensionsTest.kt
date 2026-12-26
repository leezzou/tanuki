package com.tanuki.agents

import com.tanuki.runtime.BackendMaintenance
import com.tanuki.runtime.BackendProbe
import com.tanuki.runtime.launchTarget
import com.tanuki.runtime.runtimePicker
import com.tanuki.runtime.AgentPipe
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.SecretVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalExtensionsTest {
    private class Vault : SecretVault {
        var bytes: String? = null
        var broken = false
        override fun get(name: String) = bytes
        override fun put(name: String, value: String) {
            check(!broken)
            bytes = value
        }
        override fun remove(name: String) { bytes = null }
    }

    private val base = mapOf("name" to "math", "op" to "create", "revision" to 0L,
        "agents" to listOf("CODEX","CLAUDE"))
    private val service = base + mapOf("http" to false, "command" to "node", "args" to listOf("--stdin","fixture-argument"))
    private val skill = base + mapOf("description" to "说明","body" to "fixture-private")
    private fun rejected(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun settingsWorkBeforeInstallAndNeverExposePrivateFields() {
        val vault = Vault()
        val catalog = LocalCatalog(vault)
        catalog.mutate(false,service)
        catalog.mutate(true,skill + ("revision" to 1))
        val url = "https://example.invalid/local"
        catalog.mutate(false,base + mapOf("name" to "web","revision" to 2,"http" to true,"url" to url))
        val stored = LocalCatalog(vault).read()
        assertEquals(3L, stored.revision)
        val summary = stored.view(LocalProbeAccess.BLOCKED).toString()
        for (field in listOf("fixture-argument","fixture-private",url))
            assertFalse(summary.contains(field))
        assertEquals(2,stored.visible(AgentProgram.CLAUDE,false).size)
        assertEquals("fixture-private",stored.visible(AgentProgram.CODEX,true).single().body)
        assertTrue(stored.visible(AgentProgram.GEMINI,false).isEmpty())
        assertTrue(stored.visible(AgentProgram.CUSTOM,true).isEmpty())
    }

    @Test fun probeRequiresAnAvailableSelectionEvenWhenARepairLoaderCanRunNode() {
        val options = listOf(
            BackendProbe("APP",true,12,privileged = false),
            BackendProbe("BROKEN",false,null,privileged = false),
            BackendProbe("PRIVILEGED",true,1,privileged = true),
        )
        var reads = 0
        val prepared = object : BackendMaintenance {
            override fun baseReady(): Boolean { reads++; return true }
        }
        fun access(id: String?, manual: Boolean = true, granted: Boolean = false) =
            localProbeAccess {
                runtimePicker(options,id,manual,granted).launchTarget(7)
                prepared
            }
        assertEquals(LocalProbeAccess.SELECTION, access("PRIVILEGED"))
        assertEquals(LocalProbeAccess.SELECTION, access("BROKEN"))
        assertEquals(LocalProbeAccess.SELECTION, access("MISSING"))
        assertEquals(LocalProbeAccess.SELECTION, localProbeAccess {
            runtimePicker(emptyList(),null,false,false).launchTarget(7)
            prepared
        })
        assertEquals(0,reads)
        assertEquals(LocalProbeAccess.READY, access("PRIVILEGED", granted = true))
        assertEquals(LocalProbeAccess.READY, access("APP"))
        assertEquals(LocalProbeAccess.READY, access("BROKEN", manual = false))
        assertEquals(3,reads)
    }

    @Test fun httpOnlyProbeUsesStoredTransportAndCannotEnableTools() {
        val catalog = LocalCatalog(Vault())
        val cmd = service + mapOf("command" to "npx", "agents" to emptyList<String>())
        catalog.mutate(false,cmd)
        val url = "https://example.invalid/mcp"
        catalog.mutate(false,base + mapOf("revision" to 1L, "name" to "web", "http" to true,
            "url" to url, "agents" to emptyList<String>()))
        val library = catalog.read()
        val command = requireNotNull(library.find(false,"math"))
        val web = requireNotNull(library.find(false,"web"))
        val note = LocalEntry.create(true,skill)
        for (access in LocalProbeAccess.entries) {
            assertEquals(access in setOf(LocalProbeAccess.HTTP_ONLY, LocalProbeAccess.READY), access.permits(web))
            assertEquals(access == LocalProbeAccess.READY, access.permits(command))
            assertFalse(access.permits(note))
            val frame = library.view(access)
            assertEquals(access.permits(command), frame["ready"])
            assertEquals(access.permits(web), frame["httpReady"])
            assertEquals(access == LocalProbeAccess.SELECTION, frame["probeIssue"] == "selection")
            for (field in listOf("fixture-argument", "npx", url)) assertFalse(frame.toString().contains(field))
            assertTrue(library.visible(AgentProgram.CODEX,false).isEmpty())
        }
        assertEquals(2L, library.revision)
    }

    @Test fun staleWriteFailureAndRevocationAreFailClosed() {
        val vault = Vault()
        val catalog = LocalCatalog(vault)
        catalog.mutate(true,skill)
        val before = catalog.read()
        val change = base + mapOf("revision" to 1,"op" to "access","agents" to listOf("CLAUDE"))
        vault.broken = true
        rejected { catalog.mutate(true,change) }
        assertSame(before,catalog.current)
        vault.broken = false
        catalog.mutate(true,change)
        rejected { catalog.mutate(true,change + ("agents" to listOf("CODEX"))) }
        val removed = catalog.read()
        assertTrue(removed.visible(AgentProgram.CODEX,true).isEmpty())
        assertTrue(removed.visible(AgentProgram.CLAUDE,true).isNotEmpty())
        catalog.mutate(true,change + mapOf("revision" to 2, "agents" to emptyList<String>()))
        rejected { catalog.mutate(true,change + mapOf("op" to "enabled","revision" to 3,"enabled" to true)) }
        assertFalse(LocalCatalog(vault).read().rows.single().enabled)
        catalog.mutate(true,change + mapOf("op" to "remove","revision" to 3))
        assertTrue(LocalCatalog(vault).read().rows.isEmpty())
    }

    @Test fun invalidInputNeverChangesTheVault() {
        val vault = Vault()
        val catalog = LocalCatalog(vault)
        for (url in listOf("https://me:secret@example.org/mcp","http://outside.invalid/","http://localhost:70000/",
                "http://127.0.0.1?ignored","https://example.org/#key","file:///proc/self"))
            rejected { catalog.mutate(false, base + mapOf("url" to url,"http" to true)) }
        for (name in listOf("../other","other/name","prototype","constructor","","a".repeat(65)))
            rejected { catalog.mutate(true,skill + ("name" to name)) }
        for (cmd in listOf("node -e 'x'","/bin/../node","bad\nname",""))
            rejected { catalog.mutate(false,service + ("command" to cmd)) }
        rejected { catalog.mutate(true,skill + ("body" to "文".repeat(6000))) }
        rejected { catalog.mutate(false,service + ("agents" to listOf("CUSTOM"))) }
        rejected { catalog.mutate(false,service + ("args" to List(65){"x"})) }
        assertNull(vault.bytes)
    }

    @Test fun requestBindsConversationNonceAndCannotReplay() = runBlocking {
        val control = LocalApprovals()
        val pending = async(start=CoroutineStart.UNDISPATCHED) {
            control.ask("thread","允许","math","42"){true}
        }
        val row = control.state.value.getValue("thread")
        val id = row.getValue("request") as String
        assertFalse(control.decide("other",id,true))
        assertFalse(control.decide("thread","wrong",true))
        assertFalse(control.ask("thread","另一个","math","43"){true})
        assertTrue(control.decide("thread",id,true))
        assertTrue(pending.await())
        assertTrue(control.state.value.isEmpty())
        assertFalse(control.decide("thread",id,true))
        val denied = async(start=CoroutineStart.UNDISPATCHED) { control.ask("thread","请求","a","b"){true} }
        val next = control.state.value.getValue("thread")["request"] as String
        assertNotEquals(id,next)
        assertFalse(control.decide("thread",id,true))
        assertTrue(control.decide("thread",next,false))
        assertFalse(denied.await())
    }

    @Test fun cancellationDeadlineAndConcurrentRevocationRemoveCard() = runBlocking {
        val short = LocalApprovals(20)
        assertFalse(short.ask("thread","读","work",""){true})
        assertTrue(short.state.value.isEmpty())
        val control = LocalApprovals()
        var active = true
        val wait = async(start=CoroutineStart.UNDISPATCHED) { control.ask("t","读","work",""){active} }
        active = false
        control.decide("t",control.state.value.getValue("t")["request"] as String,true)
        assertFalse(wait.await())
        assertTrue(control.state.value.isEmpty())
        val cancelled = launch(start=CoroutineStart.UNDISPATCHED) { control.ask("t","读","work",""){true} }
        cancelled.cancelAndJoin()
        assertTrue(control.state.value.isEmpty())
    }

    @Test fun closingAndReselectingAProjectInvalidatesPendingRevision() {
        val grants = ProjectSelections()
        grants.grant("CODEX",0L,"notes")
        val initial = grants.current("CODEX")
        assertNull(grants.current("CLAUDE").name)
        grants.grant("CODEX",1L,null)
        rejected { grants.grant("CODEX",1L,"notes") }
        grants.grant("CODEX",2L,"notes")
        assertNotEquals(initial,grants.current("CODEX"))
        assertNull(ProjectSelections().current("CODEX").name)
    }

    private class FakePipe(val messages: String) : AgentPipe {
        var stopped = false
        override val input = ByteArrayInputStream(messages.toByteArray())
        override val output = ByteArrayOutputStream()
        override fun close() { stopped = true }
    }

    @Test fun runnerHandshakePacketsAndMalformedInputAreBounded() = runBlocking {
        val pipe = FakePipe("{\"ready\":true}\n{\"ok\":true,\"result\":{\"tools\":[]}}\n{\"ok\":true,\"result\":{\"x\":3}}\n")
        val link = McpLink(pipe)
        assertEquals(0,link.open("{}"){true}.getJSONArray("tools").length())
        assertEquals(3,link.call("read",JSONObject()){true}.getInt("x"))
        link.finish()
        assertTrue(pipe.stopped)
        val lines = pipe.output.toString().trim().lines()
        assertEquals(listOf("open","call"),lines.map { JSONObject(it).getString("type") })
        for (bad in listOf("bad\n","{}\n","{\"ready\":true}\n{}\n","x".repeat(1024*1024+1))) {
            val failure = FakePipe(bad)
            assertTrue(runCatching { McpLink(failure).open("{}"){true} }.isFailure)
            assertTrue(failure.stopped)
        }
    }

    @Test fun hangingServerCannotKeepLeaseAfterTimeout() = runBlocking {
        val inputPipe = PipedInputStream()
        val closing = PipedOutputStream(inputPipe)
        val stopped = AtomicBoolean(false)
        val pipe = object : AgentPipe {
            override val input = inputPipe
            override val output = ByteArrayOutputStream()
            override fun close() { stopped.set(true); closing.close() }
        }
        assertTrue(runCatching { McpLink(pipe,80).open("{}"){true} }.isFailure)
        assertTrue(stopped.get())
    }
}
