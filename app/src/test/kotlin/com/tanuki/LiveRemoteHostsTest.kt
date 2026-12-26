package com.tanuki

import com.tanuki.runtime.*
import com.tanuki.chat.showSelectedSsh
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** 使用内存配置和可控延时的假 SSH 通道，不拨号、不访问手机配置。 */
class LiveRemoteHostsTest {
    @OptIn(InternalCoroutinesApi::class)
    private class Clock : CoroutineDispatcher(), Delay {
        private val ticks = mutableListOf<CancellableContinuation<Unit>>()
        private val delayed = mutableListOf<Runnable>()
        var paused = false
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) delayed.add(block) else block.run()
        }
        fun resumeAll() {
            paused = false
            delayed.toList().also { delayed.clear() }.forEach { it.run() }
        }
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            synchronized(ticks) { ticks += continuation }
        }
        fun tick() {
            val batch = synchronized(ticks) { ticks.toList().also { ticks.clear() } }
            batch.filter { it.isActive }.forEach { it.resume(Unit) }
        }
    }

    private class Memory : KeyValueStore, SecretVault {
        private val data = mutableMapOf<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun clear() = data.clear()
        override fun get(name: String) = getString(name)
        override fun put(name: String, value: String) = putString(name, value)
        override fun remove(key: String) { data.remove(key) }
    }

    private class Pipe(label: String) : SshPty {
        override val input = ByteArrayInputStream(label.toByteArray())
        override val output = ByteArrayOutputStream()
        override val exitCode: Int? = null
        var closed = false
        override fun resize(cols: Int, rows: Int) = Unit
        override fun close() { closed = true }
    }

    private class Link(val name: String, override val localPort: Int, managedLogin: Boolean) : SshTunnel {
        override val managed = if (managedLogin)
            ManagedDshProtocol.ready("READY " + "a".repeat(32) + " 4321 synthetic-managed") else null
        var stops = 0
        override suspend fun stopManaged() { stops++ }
        var online = true
        var closes = 0
        var wait: suspend () -> Unit = {}
        val pipes = mutableListOf<Pipe>()
        override fun isAlive() = online
        override fun close() { closes++; online = false; pipes.forEach { it.close() } }
        override suspend fun openAgent(program: List<String>) = Pipe(name).also { pipes += it; wait() }
        override suspend fun openPty(cols: Int, rows: Int) = openAgent(emptyList())
    }

    private val clock = Clock()
    private val scope = CoroutineScope(SupervisorJob() + clock)
    private val store = RemoteHostStorage(Memory(), Memory(), Memory())
    private val original = RemoteHostConfig("a.example.invalid", user = "fixture", auth = RemoteAuthType.PASSWORD,
        password = "synthetic-password-a", sshOnly = true)
    private val other = original.copy(host = "b.example.invalid", password = "synthetic-password-b")
    private val links = mutableListOf<Link>()
    private var reused: Link? = null
    private val machine = RemoteHostMachine().apply { localConnected("local", "local-only") }
    private val transport = object : SshTransport {
        override suspend fun probeHostKey(config: RemoteHostConfig) = HostKeyProbe("fixture-" + config.host)
        override suspend fun open(config: RemoteHostConfig, expectedFingerprint: String) =
            reused ?: Link(config.host, if (config.sshOnly) 0 else 22000 + links.size, config.managed)
                .also { links += it }
    }
    private var rejectedScope: String? = null
    private val scopes = mutableListOf<String>()
    private var probes = 0
    private val profiles = RemoteHostProfileStore(Memory(), Memory())
    private val controller = RemoteHostController(store, transport, scope, machine, httpProbe = { probes++; true },
        activateScope = { scopes += it; check(it != rejectedScope) }, profileStore = profiles)
    private val online get() = controller.activeHosts.value
    private val selected get() = controller.ui.value.status
    private val RemoteHostStatus.id get() = checkNotNull(agentConnectionId)
    private suspend fun connect(config: RemoteHostConfig): RemoteHostStatus {
        val first = controller.attempt(config, true)
        val result = if (first is RemoteAttemptResult.HostKeyConfirmation) controller.confirmHostKeyNow() else first
        check(result is RemoteAttemptResult.Success)
        return selected
    }
    private suspend fun open(host: RemoteHostStatus) = controller.openAgent(listOf("codex"), host.id)
    private suspend fun read(host: RemoteHostStatus) = open(host).use { it.input.readBytes().decodeToString() }

    @After fun cleanup() { controller.close(); scope.cancel() }

    @Test fun duplicateLoginLabelsRequireReviewAndNeverDialOnDrawerTap() = runBlocking {
        controller.saveProfile("主工作区", original, null, false)
        controller.saveProfile("另一份连接", original, null, false)
        val saved = controller.ui.value.profiles
        val a = saved.single { it.name == "主工作区" }
        val b = saved.single { it.name == "另一份连接" }
        assertNotEquals(a.id, b.id)
        controller.reviewProfile(a)
        assertTrue(links.isEmpty())
        assertEquals(a, controller.consumeReview())
        assertNull(controller.consumeReview())
        assertTrue(controller.attempt(a.config, true, profileId = a.id) is RemoteAttemptResult.HostKeyConfirmation)
        assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
        val live = selected
        assertEquals(a.id, controller.profileFor(live))
        assertEquals("fixture@a.example.invalid:22", controller.connectionLabel(live))
        assertTrue(controller.replacesCurrent(b.config))
        assertFalse(controller.replacesCurrent(b.config.copy(user = "fixture2")))
        controller.reviewProfile(b)
        assertEquals(b, controller.consumeReview())
        assertEquals(a.id, controller.profileFor(live))
        controller.reviewProfile(b)
        assertTrue(controller.selectConnected(live.id, null))
        assertTrue(controller.selectConnected(null, live.id))
        assertNull(controller.consumeReview())
        controller.reviewProfile(b)
        controller.saveProfile("已修改", other, b.id, false)
        assertNull(controller.consumeReview())
        assertTrue(runCatching { controller.reviewProfile(b) }.isFailure)
        assertEquals(1, links.size)
        assertEquals(original.host, read(live))
    }

    @Test fun savedAndNamedActionsSwitchOnlyTheExactLiveLogin() = runBlocking {
        controller.saveProfile("主机 A", original, null, false)
        controller.saveProfile("同地址的其他记录", original, null, false)
        val a = controller.ui.value.profiles.single { it.name == "主机 A" }
        val copy = controller.ui.value.profiles.single { it.name != "主机 A" }
        assertTrue(controller.attempt(a.config, true, profileId = a.id) is RemoteAttemptResult.HostKeyConfirmation)
        assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
        val live = selected
        val pipe = open(live) as Pipe
        assertTrue(controller.selectConnected(live.id, null))
        val home = controller.ui.value
        assertEquals(live.id, controller.attached(home, null))
        assertEquals(live.id, controller.attached(home, a))
        assertNull(controller.attached(home, copy))
        assertTrue(controller.returnTo(home, null, live.id))
        assertEquals(live.id, selected.id)
        val b = connect(other)
        val second = controller.ui.value
        assertFalse(controller.returnTo(home, a, live.id))
        assertEquals(live.id, controller.attached(second, a))
        assertTrue(controller.returnTo(second, a, live.id))
        assertTrue(controller.selectConnected(live.id, b.id))
        val before = controller.ui.value
        controller.saveProfile(a.name, a.config.copy(password = "different-fixture"), a.id, false)
        val next = controller.ui.value
        assertFalse(controller.returnTo(before, a, live.id))
        assertNull(controller.attached(next, next.profiles.single { it.id == a.id }))
        assertEquals(b.id, selected.id)
        assertEquals(2, links.size)
        assertFalse(pipe.closed)
        pipe.close()
    }

    @Test fun onlySelectingTheLiveSshPageCanReplaceADesktopConversation() = runBlocking {
        var desktop = true
        var opened = 0
        fun show(visible: RemoteHostStatus) = controller.showSelectedSsh(visible,
            leaveDesktop = { desktop = false },
            open = { assertFalse(desktop); opened++ })
        val phone = selected
        assertFalse(show(phone))
        val a = connect(original)
        assertTrue(show(a))
        assertFalse(desktop)
        desktop = true
        val b = connect(other)
        assertFalse(show(a))
        assertTrue(desktop)
        assertTrue(controller.selectConnected(b.id, a.id))
        assertFalse(show(b))
        assertTrue(desktop)
        assertTrue(show(selected))
        assertEquals(2, opened)
        assertFalse(desktop)
        desktop = true
        assertTrue(controller.disconnectConnected(a.id))
        assertFalse(show(a))
        assertFalse(show(selected))
        assertEquals(2, opened)
        assertTrue(desktop)
    }

    @Test fun selectingTwoComputersAndPhoneDoesNotRedialOrMoveAgentChannels() = runBlocking {
        val a = connect(original)
        val pipe = open(a) as Pipe
        val b = connect(other)
        assertEquals(listOf(a, b), online)
        assertTrue(controller.keeps(a) && controller.keeps(b))
        assertFalse(controller.keeps(a.copy(fingerprint = b.fingerprint)))
        assertFalse(controller.keeps(a.copy(agentScope = b.agentScope)))
        assertFalse(controller.keeps(a.copy(agentConnectionId = b.id)))
        assertFalse(controller.keeps(RemoteHostStatus()))
        assertFalse(online.toString().contains("synthetic-password"))
        assertEquals(original.host, read(a))
        assertEquals(other.host, read(b))
        assertFalse(controller.selectConnected(a.id, null))
        assertFalse(controller.selectConnected(b.id, -1))
        assertEquals(b, selected)
        assertTrue(controller.selectConnected(b.id, null))
        assertEquals(RemotePhase.LOCAL, selected.phase)
        assertEquals("local", machine.origin)
        assertTrue(controller.selectConnected(null, a.id))
        assertEquals(a, selected)
        assertNotSame(a, selected)
        assertNull(machine.origin)
        assertEquals(other, store.load())
        assertNull(controller.ui.value.saved)
        assertTrue(controller.selectConnected(a.id, b.id))
        assertEquals(other, controller.ui.value.saved)
        assertFalse(pipe.closed)
        assertTrue(links.all { it.closes == 0 })
        assertEquals(2, links.size)
        assertEquals(0, probes)
    }

    @Test fun aBackgroundDropAndLateTickCannotTouchTheForegroundOrNextAttempt() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        val next = original.copy(host = "c.example.invalid")
        assertTrue(controller.attempt(next, true) is RemoteAttemptResult.HostKeyConfirmation)
        val pending = controller.ui.value
        assertFalse(controller.selectConnected(b.id, a.id))
        links.first().online = false
        assertFalse(controller.keeps(a))
        clock.tick()
        assertEquals(listOf(b), online)
        assertSame(pending, controller.ui.value)
        assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
        val c = selected
        clock.tick()
        assertEquals(listOf(b, c), online)
        assertEquals(1, links.first().closes)
        assertEquals(other.host, read(b))
        assertEquals(next.host, read(c))
        links.last().online = false
        clock.tick()
        assertEquals(RemotePhase.FALLBACK, selected.phase)
        assertEquals(listOf(b), online)
        assertTrue(controller.selectConnected(null, b.id))
        assertEquals(other.host, read(b))
    }

    @Test fun disconnectAndClearAffectOnlyTheirExactConnection() = runBlocking {
        val a = connect(original)
        val stale = controller.forgetAction(controller.ui.value)
        val b = connect(other)
        assertTrue(controller.selectConnected(b.id, a.id))
        stale()
        controller.forgetNow()
        assertEquals(other, store.load())
        assertEquals(listOf(a, b), online)
        assertTrue(controller.selectConnected(a.id, null))
        controller.forgetNow()
        assertNull(store.load())
        assertNull(store.knownFingerprint(checkNotNull(other.hostIdentity())))
        assertNotNull(store.knownFingerprint(checkNotNull(original.hostIdentity())))
        assertEquals(listOf(a), online)
        assertEquals(RemotePhase.LOCAL, selected.phase)
        assertFalse(controller.disconnectConnected(b.id))
        assertTrue(controller.selectConnected(null, a.id))
        val fresh = connect(other)
        assertTrue(controller.disconnectConnected(a.id))
        assertEquals(fresh, selected)
        assertEquals(listOf(fresh), online)
        assertTrue(runCatching { open(a) }.isFailure)
        assertTrue(controller.disconnectConnected(fresh.id))
        assertEquals(RemotePhase.LOCAL, selected.phase)
        assertTrue(online.isEmpty())
        assertEquals(other, store.load())
        assertTrue(links.all { it.closes == 1 })
    }

    @Test fun reconnectRetiresTheSameLoginAndRejectsLateAgentWithoutBlockingOtherHosts() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        links.first().wait = { ready.complete(Unit); release.await() }
        val pending = async { runCatching { open(a) } }
        try {
            withTimeout(2500) {
                ready.await()
                assertEquals(other.host, read(b))
                assertTrue(controller.selectConnected(b.id, a.id))
                val fresh = connect(original.copy(host = original.host.uppercase(), remoteDshPort = 3210))
                assertNotEquals(a.id, fresh.id)
                assertTrue(controller.keeps(fresh) && controller.keeps(b))
                assertFalse(controller.keeps(a))
                assertFalse(controller.disconnectConnected(a.id))
                assertTrue(runCatching { open(a) }.isFailure)
                assertEquals(2, online.size)
            }
        } finally { release.complete(Unit) }
        assertTrue(pending.await().isFailure)
        assertTrue(links.first().pipes.single().closed)
        assertEquals(other.host, read(b))
    }

    @Test fun oldPageCannotOpenPtyAfterSelectingAwayAndBackEvenWhenItsHostIsOnline() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        assertTrue(runCatching { controller.openSshPty(a.id, 80, 24) { true } }.isFailure)
        val opened = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        links.last().wait = { opened.complete(Unit); done.await() }
        val pending = async { runCatching { controller.openSshPty(b.id, 80, 24) { true } } }
        try {
            withTimeout(2500) {
                opened.await()
                assertTrue(controller.selectConnected(b.id, a.id))
                assertTrue(controller.selectConnected(a.id, b.id))
            }
        } finally { done.complete(Unit) }
        assertTrue(pending.await().isFailure)
        assertTrue(links.last().pipes.single().closed)
        assertEquals(b, selected)
        assertEquals(other.host, read(b))
    }

    @Test fun dshCookieScopeAndEndpointMustSwitchTogetherOrStayPut() = runBlocking {
        val a = connect(original.copy(sshOnly = false, token = "fixture-a-secret"))
        val first = machine.authenticatedUrl
        val b = connect(other.copy(sshOnly = false, token = "fixture-b-secret"))
        val second = machine.authenticatedUrl
        assertNotEquals(first, second)
        assertFalse(online.toString().contains("secret"))
        rejectedScope = a.cookieScope
        assertFalse(controller.selectConnected(b.id, a.id))
        assertEquals(b, selected)
        assertEquals(second, machine.authenticatedUrl)
        assertEquals(b.cookieScope, scopes.last())
        rejectedScope = null
        assertTrue(controller.selectConnected(b.id, a.id))
        assertEquals(first, machine.authenticatedUrl)
        assertEquals(a.cookieScope, scopes.last())
        assertTrue(controller.selectConnected(a.id, null))
        assertEquals("local-only", machine.authenticatedUrl)
        assertEquals(DshCookieIsolation.LOCAL_SCOPE, scopes.last())
        assertTrue(controller.selectConnected(null, b.id))
        assertEquals(second, machine.authenticatedUrl)
        assertEquals(2, probes)
        assertEquals(2, links.size)
        assertTrue(links.all { it.closes == 0 })
    }

    @Test fun relayRoomAndDisplayNameAreNotLoginIdentity() = runBlocking {
        fun encoded(count: Int, value: Int) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(count) { value.toByte() })
        val pairing = RemoteRelayPairing("relay.example.invalid", 443, encoded(16, 2), encoded(32, 3), "a".repeat(32))
        val relay = other.copy(host = original.host, relay = pairing)
        val direct = connect(original)
        val via = connect(relay)
        assertEquals(direct.host, via.host)
        assertNotEquals(direct.agentScope, via.agentScope)
        assertFalse(online.toString().contains(pairing.token))
        val fresh = connect(relay.copy(host = "另一个名称", relay = pairing.copy(roomId = encoded(16, 4))))
        assertFalse(controller.keeps(via))
        assertTrue(controller.keeps(direct) && controller.keeps(fresh))
        assertEquals(listOf(direct, fresh), online)
        assertTrue(controller.selectConnected(fresh.id, direct.id))
        assertTrue(controller.attempt(relay, true) is RemoteAttemptResult.Failure)
        assertEquals(3, links.size)
        assertEquals(listOf(direct, fresh), online)
        assertEquals(direct, selected)
    }

    @Test fun lateDisconnectFromAnOldPageCannotCloseAnActiveOrReturnedPage() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        clock.paused = true
        controller.disconnect()
        assertTrue(controller.selectConnected(b.id, a.id))
        assertTrue(controller.selectConnected(a.id, b.id))
        clock.resumeAll()
        assertEquals(b, selected)
        assertEquals(listOf(a, b), online)
        controller.disconnect()
        assertEquals(RemotePhase.LOCAL, selected.phase)
        assertEquals(listOf(a), online)
        assertTrue(controller.keeps(a))
        assertFalse(controller.keeps(b))
    }

    @Test fun aTransportCannotLendOneAuthenticatedTunnelToAnotherComputer() = runBlocking {
        val a = connect(original)
        reused = links.single()
        store.trustFingerprint(other.host, other.sshPort, "fixture-b")
        for (keep in listOf(true, false)) {
            assertTrue(controller.attempt(other, keep) is RemoteAttemptResult.Failure)
            assertEquals(a, selected)
            assertEquals(listOf(a), online)
            assertEquals(original, store.load())
            assertEquals(original.host, read(a))
            assertEquals(0, links.single().closes)
        }
    }

    @Test fun losingTheReselectedComputerDoesNotOfferTheOtherLoginAsRecovery() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        assertTrue(controller.selectConnected(b.id, a.id))
        links.first().online = false
        clock.tick()
        assertEquals(RemotePhase.FALLBACK, selected.phase)
        assertNull(controller.ui.value.saved)
        assertNull(controller.recoveryTarget(controller.ui.value, RemoteRecoverySource.SAVED))
        assertEquals(other, store.load())
        assertEquals(listOf(b), online)
        assertTrue(controller.selectConnected(null, b.id))
        assertEquals(other, controller.ui.value.saved)
        assertEquals(other.host, read(b))
    }

    @Test fun returningToManagedHostDoesNotReviveOldStopApproval() = runBlocking {
        val a = connect(original.copy(sshOnly = false, managed = true))
        val b = connect(other)
        assertTrue(controller.selectConnected(b.id, a.id))
        clock.paused = true
        controller.stopManagedRemote(a.id)
        assertTrue(controller.selectConnected(a.id, b.id))
        assertTrue(controller.selectConnected(b.id, a.id))
        clock.resumeAll()
        assertEquals(0, links.first().stops)
        assertEquals(listOf(a, b), online)
        controller.stopManagedRemote(a.id)
        assertEquals(1, links.first().stops)
        assertEquals(listOf(b), online)
        assertTrue(controller.keeps(b))
    }

    @Test fun scopeCancellationRetiresAllTunnels() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        scope.coroutineContext.job.cancelAndJoin()
        assertTrue(online.isEmpty())
        assertTrue(links.all { it.closes == 1 })
        assertFalse(controller.keeps(a) || controller.keeps(b))
    }

    @Test fun delayedDisconnectCannotCancelANewerHostKeyPrompt() = runBlocking {
        val a = connect(original)
        clock.paused = true
        controller.disconnect()
        assertTrue(controller.attempt(other, true) is RemoteAttemptResult.HostKeyConfirmation)
        val pending = controller.ui.value
        clock.resumeAll()
        assertSame(pending, controller.ui.value)
        assertTrue(controller.keeps(a))
        assertTrue(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
        assertEquals(2, online.size)
    }

    @Test fun anAuthenticationTestCreatesNoSlotAndConfirmedUsersStaySeparate() = runBlocking {
        val a = connect(original)
        val second = original.copy(user = "second", password = "synthetic-second")
        assertTrue(controller.attempt(second, false) is RemoteAttemptResult.Success)
        assertEquals(listOf(a), online)
        assertEquals(1, links.last().closes)
        assertEquals(original, store.load())
        val b = connect(second)
        assertEquals(listOf(a, b), online)
        assertNotEquals(a.agentScope, b.agentScope)
        assertFalse(controller.keeps(a.copy(agentConnectionId = b.id)))
        assertTrue(controller.disconnectConnected(b.id))
        assertTrue(controller.keeps(a))
        assertTrue(controller.selectConnected(null, a.id))
        assertEquals(original.host, read(a))
    }

    @Test fun closingTwiceRetiresAllOnlineHostsAndDoesNotResurrectTunnels() = runBlocking {
        val a = connect(original)
        val b = connect(other)
        controller.close()
        controller.close()
        assertTrue(online.isEmpty())
        assertTrue(links.all { it.closes == 1 })
        assertFalse(controller.keeps(a) || controller.keeps(b))
        assertFalse(controller.selectConnected(null, b.id))
        assertTrue(runCatching { open(a) }.isFailure)
        assertTrue(controller.attempt(original, true) is RemoteAttemptResult.Failure)
        clock.tick()
        assertEquals(2, links.size)
    }
}
