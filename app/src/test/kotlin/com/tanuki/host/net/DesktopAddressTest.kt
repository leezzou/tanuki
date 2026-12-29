// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 更换网络时需要保住原有设备授权和每台电脑各自的会话，探测失败不能覆盖可用连接。 */
class DesktopAddressTest {
    private val sample = HostWireFixture
    private val original = sample.credential(agents = listOf("CODEX"))
    private val next = DesktopAddress.parse("192.0.2.8:4040")

    private inner class Store : HostWire, HostVault, DesktopPreferences {
        var devices = listOf(original)
        val addresses = mutableListOf<String>()
        val methods = mutableListOf<String>()
        var readInfo: suspend () -> JSONObject = { sample.paired() }
        var beforeSave: suspend () -> Unit = {}
        var submit = CompletableDeferred<JSONObject>()
        var paused = true
        var writes = 0
        var pairings = 0
        override fun paused(id: String) = paused
        override fun pause(id: String, value: Boolean) { paused = value }
        override suspend fun read() = devices
        override suspend fun replaceAddress(expected: HostCredential, address: DesktopAddress) {
            write(devices.withVerifiedAddress(expected, address))
        }
        override suspend fun write(all: List<HostCredential>) {
            beforeSave()
            writes++
            devices = all
        }
        override suspend fun pair(invite: HostInvitation, phoneName: String): HostCredential {
            pairings++
            throw AssertionError("更改地址不应请求新授权")
        }
        override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
            check(device.hostId == original.hostId && device.deviceId == original.deviceId)
            addresses += device.endpoint
            methods += call.method
            return when (call.method) {
                "host.info" -> if (device === original) sample.paired() else readInfo()
                "host.agents" -> JSONObject().put("agents", JSONArray().put(JSONObject()
                    .put("id","CODEX").put("name","Codex").put("available",true).put("version","1.0.0")))
                "sessions.list" -> if (call.params.has("cursor")) awaitCancellation() else
                    JSONObject().put("sessions", JSONArray().put(sample.summary())).put("cursor","a".repeat(64))
                "session.events" -> awaitCancellation()
                "task.send" -> submit.await()
                else -> throw AssertionError("意外的请求")
            }
        }
    }

    private fun exercise(block: suspend Store.(DesktopNetwork, PairedDesktop) -> Unit) = runBlocking {
        withTimeout(7000L) {
            val store = Store()
            val net = DesktopNetwork(this,store,store,store) {}
            try {
                net.awaitReady()
                store.block(net,net.links.value.paired.single())
                assertEquals(0,store.pairings)
                assertFalse(net.links.value.editing)
            } finally { net.close() }
        }
    }

    @Test fun strictAddressesAndInvitationsKeepTheOriginalBinding() {
        for (text in listOf("example.net:9999","0x7f000001:445","127.1:22","127.0.0.1:0",
            "127.0.0.1:65536","127.0.0.1:080","[127.0.0.1]:123","::1:435","[fe80::1%wlan0]:80",
            "192.0.2.8:99/","https://192.0.2.8:80","192.0.2.8:494\n","192.0.2.8:80#x",sample.link())) {
            assertThrows(HostFailure::class.java) { DesktopAddress.parse(text) }
        }
        val six = DesktopAddress.parse("[2001:db8::1]:65535")
        assertEquals("[2001:db8::1]:65535",six.text)
        assertEquals("192.0.2.8:4040",next.text)
        val invite = HostInvitation.parse(sample.link("192.0.2.8",4040))
        assertEquals(next.text, DesktopAddress.verified(original,invite).text)
        val mismatch = HostInvitation.parse(sample.link(fingerprint = sample.invite))
        assertEquals("identity",assertThrows(HostFailure::class.java) { DesktopAddress.verified(original,mismatch) }.code)
        val other = HostInvitation.parse(sample.link().replace(sample.HOST,sample.DEVICE))
        assertThrows(HostFailure::class.java) { DesktopAddress.verified(original,other) }
        assertTrue(original.atAddress(six).atAddress(DesktopAddress.parse(original.endpoint)).sameBinding(original))
        assertFalse(original.atAddress(six).sameBinding(original))
        assertFalse(six.toString().contains("db8"))
    }

    @Test fun pausedProfileOnlyValidatesExplicitDestinationWithoutResumingOrRePairing() = exercise { net, old ->
        val host = net.all.single()
        val oldTicket = host.ticket
        net.relocate(old,next).join()
        assertEquals("",net.links.value.problem)
        assertEquals(listOf(next.text),addresses)
        assertEquals(listOf("host.info"),methods)
        assertEquals(1,writes)
        assertTrue(paused)
        assertEquals("paused",host.phase)
        assertSame(host,net.byAnchor(old.anchor))
        assertNotEquals(oldTicket,host.ticket)
        // 凭据库从刚解密的原记录生成新地址，重载后的凭据是等价的独立对象。
        assertTrue(host.device.sameBinding(devices.single()))
        assertEquals(next.text,net.links.value.paired.single().endpoint)
        assertTrue(host.device.atAddress(DesktopAddress.parse(old.endpoint)).sameBinding(original))
        net.relocate(old,DesktopAddress.parse("192.0.2.9:4444")).join()
        assertNotEquals("",net.links.value.problem)
        assertEquals(1,writes)
        assertEquals(1,methods.size)
    }

    @Test fun identityAccessWorkspaceAndWriteFailuresNeverReplacePreviousRoute() = exercise { net, old ->
        val host = net.all.single()
        for (fail in listOf<suspend () -> JSONObject>(
            { throw HostFailure("identity") }, { throw HostFailure("offline") }, { throw HostFailure("forbidden") },
            { sample.paired().put("hostId",sample.DEVICE) }, { sample.paired().put("revision","moved") },
            { sample.paired().put("platform","darwin") }, { sample.paired().put("cwd","/wrong") },
            { sample.paired().put("permissions",JSONArray().put("chat").put("install")) },
            { sample.paired().put("agents",JSONArray().put("CLAUDE")) },
        )) {
            readInfo = fail
            net.relocate(old,next).join()
            assertTrue(net.links.value.problem.isNotEmpty())
            assertSame(original,host.device)
            assertSame(original,devices.single())
            assertEquals(old.endpoint,net.links.value.paired.single().endpoint)
        }
        readInfo = { sample.paired() }
        beforeSave = { throw HostFailure("storage") }
        net.relocate(old,next).join()
        assertEquals(0,writes)
        assertSame(original,host.device)
        assertSame(original,devices.single())
        assertEquals(desktopProblem("storage"),net.links.value.problem)
        assertTrue(methods.all { it == "host.info" })
    }

    @Test fun changingAddressWhileAnActionIsPendingCannotInvalidateAcknowledgements() = exercise { net, old ->
        val host = net.all.single()
        net.resume(old.anchor)
        while (!host.connected()) yield()
        net.show(old.anchor,sample.SESSION)
        val probe = CompletableDeferred<JSONObject>()
        readInfo = { probe.await() }
        val moving = net.relocate(old,next)
        while (addresses.lastOrNull() != next.text) yield()
        net.action(host.panel() + mapOf("op" to "send", "text" to "测试"))
        while ("task.send" !in methods) yield()
        probe.complete(sample.paired())
        moving.join()
        assertEquals(0,writes)
        assertEquals(desktopProblem("busy"),net.links.value.problem)
        assertSame(original,host.device)
        assertTrue(host.connected())
        assertEquals(1,methods.count { it == "task.send" })
    }

    @Test fun sameDeviceKeepsFocusAndDraftButInvalidatesOldUiAfterAtomicSave() = exercise { net, old ->
        val host = net.all.single()
        net.resume(old.anchor)
        while (!host.connected()) yield()
        net.show(old.anchor,sample.SESSION)
        val stale = host.panel() + mapOf("op" to "draft", "text" to "原草稿")
        net.action(stale)
        val epoch = host.connectionEpoch
        val saving = CompletableDeferred<Unit>()
        val commit = CompletableDeferred<Unit>()
        beforeSave = { saving.complete(Unit);commit.await() }
        val moving = net.relocate(old,next)
        saving.await()
        assertFalse(host.connected())
        assertSame(original,host.device)
        net.resume(old.anchor)
        assertFalse(host.connected())
        assertThrows(IllegalStateException::class.java) { net.action(stale) }
        commit.complete(Unit)
        moving.join()
        while (!host.connected()) yield()
        assertSame(host,net.current)
        assertEquals(sample.SESSION,host.current?.id)
        assertEquals("原草稿",host.panel()["draft"])
        assertTrue(host.connectionEpoch > epoch)
        assertThrows(IllegalStateException::class.java) { net.action(stale + ("text" to "过时输入")) }
        assertEquals("原草稿",host.panel()["draft"])
        assertEquals(next.text,addresses.last())
        assertEquals(next.text,host.device.endpoint)
        assertEquals(1,writes)
    }
}
