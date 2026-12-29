// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import com.tanuki.runtime.AesGcmSecretVault
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 只用合成地址和内存回包，不从操作系统读取任何网卡或用户配置。 */
class DesktopRoutesTest {
    @Rule @JvmField val directory = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun store() = EncryptedHostVault({ directory.root }) { AesGcmSecretVault(key, it) }
    private val home = DesktopAddress.parse("192.168.1.33:48428")
    private val remote = DesktopAddress.parse("100.68.5.4:48428")
    private val v6 = DesktopAddress.parse("[fd12:34::5]:48428")
    private val device = HostWireFixture.credential(agents = listOf("CODEX")).atAddress(home)

    private class Synthetic : HostWire, DesktopPreferences {
        private var paused = true
        override fun paused(id: String) = paused
        override fun pause(id: String, value: Boolean) { paused = value }
        val calls = mutableListOf<Pair<String,String>>()
        var answer: suspend (HostCredential) -> JSONObject = { HostWireFixture.paired() }
        override suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential =
            error("已配对的地址检查不应签发新邀请")

        override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
            calls += device.endpoint to call.method
            return when (call.method) {
                "host.info" -> answer(device)
                "host.agents" -> JSONObject().put("agents", JSONArray().put(JSONObject()
                    .put("id","CODEX").put("name","Codex").put("available",true).put("version","1.0.0")))
                "sessions.list" -> if (call.params.has("cursor")) awaitCancellation() else JSONObject()
                    .put("sessions", JSONArray().put(HostWireFixture.summary(1, "already-running")))
                    .put("cursor", "a".repeat(64))
                "session.events" -> awaitCancellation()
                "host.revoke" -> JSONObject().put("revoked", true)
                else -> error("意外调用")
            }
        }
    }

    private fun exercise(block: suspend Synthetic.(DesktopNetwork, PairedDesktop) -> Unit) = runBlocking {
        withTimeout(7000L) {
            store().write(listOf(device))
            val host = Synthetic()
            val net = DesktopNetwork(this, host, store(), host) {}
            try {
                net.awaitReady()
                host.block(net, net.links.value.paired.single())
            } finally { net.close() }
        }
    }

    @Test fun onlyExplicitPrivateNumbersCanBeRetained() {
        for (entry in listOf(home, remote, v6, DesktopAddress.parse("172.30.2.7:33"),
            DesktopAddress.parse("10.2.3.4:22"))) assertTrue(entry.canRemember)
        for (entry in listOf("127.0.0.1:8", "[::1]:1", "[::ffff:192.168.1.1]:8",
            "[fe80::4]:3", "169.254.1.1:8", "192.0.2.1:3", "100.128.1.1:3", "172.32.0.1:3")) {
            assertFalse(DesktopAddress.parse(entry).canRemember)
        }
        val record = JSONObject().put("savedRoutes", JSONArray(listOf(remote.text, v6.text)))
        assertEquals(listOf(remote.text, v6.text), readDesktopRoutes(record))
        for (invalid in listOf(listOf("hostname:4"), listOf(remote.text,remote.text),
            listOf(v6.text,"[FD12:0034:0:0::5]:48428"), listOf(remote.text,home.text,v6.text))) {
            assertTrue(readDesktopRoutes(JSONObject().put("savedRoutes", JSONArray(invalid))).isEmpty())
        }
    }

    @Test fun checksOneExactAddressWithoutChangingStatusGrantOrStoredData() = exercise { net, before ->
        val file = directory.root.listFiles()!!.single { it.length() > 0 }
        val prior = file.readBytes()
        val check = checkNotNull(net.checkRoute(before, remote))
        assertTrue(check.verifiedMs!! >= 0)
        assertEquals("", check.problem)
        assertEquals(listOf(remote.text to "host.info"), calls)
        assertEquals(before, net.links.value.paired.single())
        assertEquals("paused", before.phase)
        assertTrue(net.links.value.problem.isEmpty())
        assertArrayEquals(prior, file.readBytes())
        assertTrue(before.savedRoutes.isEmpty())
        assertFalse(check.toString().contains(remote.text))
        assertNull(net.checkRoute(before.copy(fingerprint = "invalid"), home))
        assertNull(net.checkRoute(before.copy(permissions = emptyList()), home))
        assertNull(net.checkRoute(before, DesktopAddress.parse("192.0.2.1:3")))
        assertEquals(1, calls.size)
    }

    @Test fun changedScopeAndWireFailuresHaveLocalMessagesAndNeverStartAnotherRoute() = exercise { net, before ->
        val messages = hashSetOf<String>()
        for (code in listOf("identity","forbidden","offline","protocol","stale")) {
            answer = { if (code == "stale") HostWireFixture.paired().put("cwd","/other") else throw HostFailure(code) }
            val check = checkNotNull(net.checkRoute(before, remote))
            assertNull(check.verifiedMs)
            assertTrue(check.problem.isNotBlank() && messages.add(check.problem))
            HostWireFixture.checkRedacted(check.problem)
            assertEquals(before, net.links.value.paired.single())
        }
        answer = { throw IllegalStateException("sensitive-fixture") }
        HostWireFixture.checkRedacted(checkNotNull(net.checkRoute(before, remote)).problem)
        assertEquals(List(6) { remote.text to "host.info" }, calls)
        assertTrue(net.links.value.problem.isEmpty())
    }

    @Test fun checkIsCancelledOrDiscardedWhenPageSessionOrOwnershipChanges() = exercise { net, before ->
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            answer = { gate.await(); HostWireFixture.paired() }
            val one = async(start = CoroutineStart.UNDISPATCHED) { net.checkRoute(before,remote) }
            assertNull(net.checkRoute(before, home))
            assertEquals(1, calls.size)
            net.show(before.anchor)
            net.leave()
            gate.complete(Unit)
            assertNull(one.await())
            answer = { awaitCancellation() }
            val checking = async(start = CoroutineStart.UNDISPATCHED) { net.checkRoute(before,home) }
            checking.cancelAndJoin()
            answer = { HostWireFixture.paired() }
            assertNotNull(net.checkRoute(before,home)?.verifiedMs)
            val revokeGate = CompletableDeferred<Unit>()
            answer = { revokeGate.await(); HostWireFixture.paired() }
            val old = async(start = CoroutineStart.UNDISPATCHED) { net.checkRoute(before, remote) }
            net.remove(before.anchor,true).join()
            revokeGate.complete(Unit)
            assertNull(old.await())
            assertTrue(net.links.value.paired.isEmpty())
        }
    }

    @Test fun lateReplyOrFailedCheckCannotSuspendRunningWorkOrForgetTheCurrentConnection() = exercise { net, first ->
        net.relocate(first, remote, rememberPrevious = true) { true }.join()
        net.resume(first.anchor)
        val host = net.byAnchor(first.anchor)
        while (!host.connected()) yield()
        net.show(first.anchor, HostWireFixture.SESSION)
        val live = net.links.value.paired.single()
        val ticket = host.ticket
        val epoch = host.connectionEpoch
        val owner = host.device
        assertEquals(1, live.running)
        answer = { throw HostFailure("identity") }
        assertNull(checkNotNull(net.checkRoute(live, v6)).verifiedMs)
        assertEquals(live, net.links.value.paired.single())
        net.forgetRoute(live,home).join()
        val without = net.links.value.paired.single()
        assertEquals(live.copy(savedRoutes = emptyList()), without)
        assertSame(owner, host.device)
        assertEquals(ticket, host.ticket)
        assertEquals(epoch, host.connectionEpoch)
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            answer = { gate.await(); throw HostFailure("offline") }
            val delayed = async(start = CoroutineStart.UNDISPATCHED) { net.checkRoute(without, home) }
            net.action(host.panel() + ("op" to "new"))
            net.action(host.panel() + mapOf("op" to "select", "target" to HostWireFixture.SESSION))
            gate.complete(Unit)
            assertNull(delayed.await())
        }
        assertEquals(without, net.links.value.paired.single())
        assertEquals("running", host.current?.status)
        assertTrue(host.connected())
        assertTrue(calls.none { (_, method) -> method.startsWith("task.") })
        assertFalse(net.links.value.editing)
    }

    @Test fun changingTheActiveSessionDuringRelocationCannotSaveAnOldChoice() = exercise { net, first ->
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        answer = { asked.complete(Unit); release.await(); HostWireFixture.paired() }
        val moving = net.relocate(first,remote,rememberPrevious = true) { true }
        asked.await()
        net.show(first.anchor)
        release.complete(Unit)
        moving.join()
        assertEquals(first, net.links.value.paired.single())
        assertTrue(store().read().single().sameBinding(device))
        assertEquals(listOf(remote.text to "host.info"), calls)
    }

    @Test fun leavingAndReturningBeforeVerificationFinishesRequiresNewConfirmation() = exercise { net, first ->
        var resumed = true
        val page = DesktopRoutePage { resumed }
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        answer = { asked.complete(Unit); release.await(); HostWireFixture.paired() }
        val permission = page.capture()
        val move = net.relocate(first, remote, rememberPrevious = true, foreground = permission)
        asked.await()
        resumed = false
        page.leave()
        resumed = true
        assertFalse(permission())
        release.complete(Unit)
        move.join()
        assertTrue(net.canEdit)
        assertEquals(first, net.links.value.paired.single())
        assertTrue(store().read().single().sameBinding(device))
        assertTrue(store().apply { read() }.savedRoutes(device).isEmpty())
        assertEquals(listOf(remote.text to "host.info"), calls)

        net.relocate(first, remote, foreground = page.capture()).join()
        assertEquals(remote.text, net.links.value.paired.single().endpoint)
        assertEquals(2, calls.size)
    }

    @Test fun expiredOrUnfocusedPageCannotEvenBeginRelocation() = exercise { net, first ->
        var focused = false
        val page = DesktopRoutePage { focused }
        val absent = page.capture()
        focused = true
        net.relocate(first, remote, foreground = absent).join()
        val disposed = page.capture()
        page.leave()
        net.relocate(first, remote, foreground = disposed).join()
        assertTrue(calls.isEmpty())
        assertTrue(net.canEdit)
        assertEquals(first, net.links.value.paired.single())
    }

    @Test fun changingAddressRequiresFreshVerificationAndOptInAndForgetOnlyRemovesBookmark() = exercise { net, first ->
        assertNotNull(net.checkRoute(first, remote)?.verifiedMs)
        answer = { HostWireFixture.paired().put("permissions",JSONArray(listOf("chat","install"))) }
        net.relocate(first, remote, rememberPrevious = true) { true }.join()
        assertEquals(first, net.links.value.paired.single())
        assertEquals(2, calls.size)
        answer = { HostWireFixture.paired() }
        net.relocate(first,remote) { true }.join()
        val next = net.links.value.paired.single()
        assertEquals(remote.text,next.endpoint)
        assertTrue(next.savedRoutes.isEmpty())
        net.relocate(next,home,rememberPrevious = true) { true }.join()
        val saved = net.links.value.paired.single()
        assertEquals(listOf(remote.text),saved.savedRoutes)
        assertEquals(home.text,saved.endpoint)
        assertFalse(saved.toString().contains(remote.text))
        assertFalse(directory.root.listFiles()!!.any { remote.text in it.readText() })
        val reopened = store()
        val restored = reopened.read().single()
        assertEquals(saved.savedRoutes, reopened.savedRoutes(restored))
        assertTrue(restored.sameBinding(device))
        val original = net.byAnchor(saved.anchor).device
        val requests = calls.size
        net.forgetRoute(saved,remote).join()
        assertTrue(net.links.value.paired.single().savedRoutes.isEmpty())
        assertSame(original,net.byAnchor(saved.anchor).device)
        assertEquals(requests,calls.size)
        HostWireFixture.failure("stale") { reopened.rememberAndReplace(restored,v6) }
        assertNull(net.checkRoute(saved,remote))
        assertEquals(requests,calls.size)
    }

    @Test fun bookmarkLimitOwnerIsolationAndRemovalDoNotChangeOtherCredentials() = runBlocking {
        val other = HostWireFixture.credential(UUID.randomUUID().toString(),UUID.randomUUID().toString())
        val vault = store()
        vault.write(listOf(device,other))
        vault.rememberAndReplace(device,remote)
        val remoteDevice = device.atAddress(remote)
        vault.rememberAndReplace(remoteDevice,v6)
        val newest = device.atAddress(v6)
        assertEquals(listOf(remote.text,home.text),vault.savedRoutes(newest))
        assertTrue(vault.savedRoutes(other).isEmpty())
        assertTrue(vault.savedRoutes(device).isEmpty())
        assertTrue(vault.savedRoutes(HostWireFixture.credential().atAddress(v6)).isEmpty())
        HostWireFixture.failure("stale") { vault.forgetRoute(device,home) }
        HostWireFixture.failure("conflict") { vault.rememberAndReplace(newest,home) }
        assertTrue(vault.read().first().sameBinding(newest))
        vault.write(listOf(other))
        vault.write(listOf(device,other))
        assertTrue(vault.savedRoutes(device).isEmpty())
        assertTrue(store().read().last().sameBinding(other))
    }
}
